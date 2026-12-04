package org.mytube.providers

import org.mytube.core.CloudCredentials
import org.mytube.core.StorageProvider
import org.mytube.core.StoredObject

/**
 * S3-compatible storage provider (spec §5.1-5.3) using AWS SigV4-signed REST
 * requests over an injectable HTTP boundary (path-style addressing, so any
 * S3-compatible endpoint works without DNS setup).
 *
 * - Objects live in a single [prefix] inside [bucket]; object names are opaque
 *   — encryption and random naming are the caller's concern (spec §6.1).
 * - Listing uses ListObjectsV2 with `prefix=[prefix/]listPrefix`.
 * - [getRange] uses HTTP Range headers where supported, enabling seek-friendly
 *   downloads (spec §12.3).
 * - Credentials: [CloudCredentials.ApiKey] maps to access key id + secret;
 *   other credential kinds are rejected.
 */
class S3StorageProvider(
    private val baseUrl: String,
    private val bucket: String,
    private val prefix: String,
    credentials: CloudCredentials,
    private val region: String,
    private val httpClient: S3Http,
    private val clock: () -> Long = { System.currentTimeMillis() / 1000L },
) : StorageProvider {

    init {
        require(baseUrl.startsWith("http://") || baseUrl.startsWith("https://")) {
            "baseUrl must be an http(s) URL"
        }
        require(bucket.isNotBlank()) { "bucket must not be blank" }
    }

    /** Injectable HTTP boundary so tests can serve canned S3 responses. */
    interface S3Http {
        /**
         * Performs a request; returns status code, headers (lower-case keys),
         * and body. Never throws for HTTP-level error statuses — the provider
         * maps them to typed exceptions.
         */
        fun request(
            method: String,
            url: String,
            headers: Map<String, String>,
            body: ByteArray?,
        ): Triple<Int, Map<String, List<String>>, ByteArray>
    }

    private val accessKeyId: String
    private val secretKey: String

    init {
        when (credentials) {
            is CloudCredentials.ApiKey -> {
                accessKeyId = credentials.keyId
                secretKey = credentials.secret
            }
            else -> throw IllegalArgumentException(
                "S3 requires API-key credentials (access key id + secret)"
            )
        }
    }

    private fun keyPath(objectName: String): String {
        val p = prefix.trim('/')
        val n = objectName.trimStart('/')
        return if (p.isEmpty()) n else "$p/$n"
    }

    private fun signed(method: String, objectName: String, query: Map<String, String>, payload: ByteArray?): SigV4.SignedRequest {
        val payloadHash = if (payload == null || payload.isEmpty()) {
            SigV4.emptyPayloadHash()
        } else {
            SigV4.payloadHash(payload)
        }
        return SigV4.sign(method, baseUrl, bucket, keyPath(objectName), query, payloadHash, accessKeyId, secretKey, region, now = clock())
    }

    private fun execute(method: String, objectName: String, query: Map<String, String>, payload: ByteArray?): Triple<Int, Map<String, List<String>>, ByteArray> {
        val req = signed(method, objectName, query, payload)
        return httpClient.request(method, req.url, req.headers, payload)
    }

    override fun checkAccess() {
        // A cheap signed call: list with max-keys=1 at the configured prefix.
        val (status, _, body) = execute("GET", "", mapOf("list-type" to "2", "max-keys" to "1"), null)
        when {
            status == 200 || status == 204 -> Unit
            status == 401 || status == 403 -> throw StoragePermissionException("S3 access check failed: $status")
            status == 404 -> throw StorageNotFoundException("S3 bucket not found: 404")
            else -> throw StorageOperationException("S3 access check failed: HTTP $status: ${body.decodeToString().take(200)}")
        }
    }

    override fun list(listPrefix: String): List<StoredObject> {
        val q = mutableMapOf("list-type" to "2")
        val fullPrefix = (listOf(prefix.trim('/')) + listOf(listPrefix.trim('/')).filter { it.isNotEmpty() })
            .filter { it.isNotEmpty() }.joinToString("/")
        if (fullPrefix.isNotEmpty()) q["prefix"] = fullPrefix
        val objects = mutableListOf<StoredObject>()
        var token: String? = null
        do {
            val query = q.toMutableMap()
            if (token != null) query["continuation-token"] = token
            val (status, _, body) = execute("GET", "", query, null)
            if (status != 200) {
                when (status) {
                    401, 403 -> throw StoragePermissionException("S3 list failed: $status")
                    else -> throw StorageOperationException("S3 list failed: HTTP $status")
                }
            }
            val parsed = S3ListParser.parse(body.decodeToString())
            objects += parsed.first
            token = parsed.second
        } while (token != null)
        return objects
    }

    override fun get(objectName: String): ByteArray {
        val (status, _, body) = execute("GET", objectName, emptyMap(), null)
        return when (status) {
            200 -> body
            404 -> throw StorageNotFoundException("Object not found: $objectName")
            401, 403 -> throw StoragePermissionException("S3 get failed: $status")
            else -> throw StorageOperationException("S3 get failed: HTTP $status")
        }
    }

    /** Range read (spec §12.3); [startInclusive]..[endInclusive]. */
    fun getRange(objectName: String, startInclusive: Long, endInclusive: Long): ByteArray {
        val req = signed("GET", objectName, emptyMap(), null)
        val headers = req.headers + mapOf("Range" to "bytes=$startInclusive-$endInclusive")
        val (status, _, body) = httpClient.request("GET", req.url, headers, null)
        return when {
            status == 206 || status == 200 -> body
            status == 404 -> throw StorageNotFoundException("Object not found: $objectName")
            status == 401 || status == 403 -> throw StoragePermissionException("S3 range read failed: $status")
            status == 416 -> throw StorageOperationException("Requested range out of bounds: $objectName")
            else -> throw StorageOperationException("S3 range read failed: HTTP $status")
        }
    }

    override fun put(objectName: String, content: ByteArray): String? {
        val (status, headers, body) = execute("PUT", objectName, emptyMap(), content)
        when {
            status == 200 || status == 201 -> return headers["etag"]?.firstOrNull()?.trim('"')
            status == 401 || status == 403 -> throw StoragePermissionException("S3 put failed: $status")
            else -> throw StorageOperationException("S3 put failed: HTTP $status: ${body.decodeToString().take(200)}")
        }
    }

    override fun delete(objectName: String) {
        val (status, _, _) = execute("DELETE", objectName, emptyMap(), null)
        // 204 normal; 404 tolerated per port contract ("deleting a missing object must not fail").
        when (status) {
            204, 200, 404 -> Unit
            401, 403 -> throw StoragePermissionException("S3 delete failed: $status")
            else -> throw StorageOperationException("S3 delete failed: HTTP $status")
        }
    }
}

/** Parses ListObjectsV2 XML responses: (contents, continuationToken). */
internal object S3ListParser {

    fun parse(xml: String): Pair<List<StoredObject>, String?> {
        val objects = mutableListOf<StoredObject>()
        for (c in splitBlocks(xml, "<Contents>", "</Contents>")) {
            val key = tag(c, "Key") ?: continue
            val size = tag(c, "Size")?.toLongOrNull() ?: 0L
            val etag = tag(c, "ETag")
            objects += StoredObject(objectName = key, sizeBytes = size, etag = etag)
        }
        return objects to tag(xml, "NextContinuationToken")
    }

    private fun splitBlocks(xml: String, open: String, close: String): List<String> {
        val out = mutableListOf<String>()
        var i = xml.indexOf(open)
        while (i >= 0) {
            val end = xml.indexOf(close, i + open.length)
            if (end < 0) break
            out += xml.substring(i + open.length, end)
            i = xml.indexOf(open, end + close.length)
        }
        return out
    }

    private fun tag(block: String, name: String): String? {
        val open = "<$name>"
        val close = "</$name>"
        val i = block.indexOf(open)
        if (i < 0) return null
        val j = block.indexOf(close, i + open.length)
        if (j < 0) return null
        return block.substring(i + open.length, j)
    }
}
