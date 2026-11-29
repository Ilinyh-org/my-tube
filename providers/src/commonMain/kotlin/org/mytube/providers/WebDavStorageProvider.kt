package org.mytube.providers

import org.mytube.core.CloudCredentials
import org.mytube.core.StorageProvider
import org.mytube.core.StoredObject

/**
 * WebDAV storage provider (spec §5.1-5.3) over an injectable HTTP boundary.
 *
 * - All objects live in a single server-side [prefix] collection
 *   (`baseUrl/prefix/objectName`); object names are opaque — encryption and
 *   random naming are the caller's concern (spec §6.1).
 * - Listing uses PROPFIND Depth:1 and skips collections.
 * - [getRange] uses HTTP Range headers where the server supports them,
 *   enabling seek-friendly downloads later (spec §12.3).
 * - Credentials are held locally only and never emitted in logs or stored
 *   data (spec §3.1 #5).
 */
class WebDavStorageProvider(
    private val baseUrl: String,
    private val prefix: String,
    credentials: CloudCredentials,
    private val httpClient: WebDavHttp,
) : StorageProvider {

    init {
        require(baseUrl.startsWith("http://") || baseUrl.startsWith("https://")) {
            "baseUrl must be an http(s) URL"
        }
    }

    /** Injectable HTTP boundary so tests can serve canned WebDAV responses. */
    interface WebDavHttp {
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

    private val authHeader: String = when (credentials) {
        is CloudCredentials.Basic -> basicAuth(credentials.username, credentials.password)
        is CloudCredentials.BearerToken -> "Bearer ${credentials.token}"
        is CloudCredentials.ApiKey ->
            throw IllegalArgumentException("WebDAV supports Basic or Bearer credentials, not API keys")
    }

    private val collectionUrl: String =
        listOf(baseUrl.trimEnd('/'), prefix.trimStart('/')).filter { it.isNotEmpty() }.joinToString("/")

    private fun objectUrl(objectName: String): String = "$collectionUrl/${objectName.trimStart('/')}"

    private fun authed(vararg extra: Pair<String, String>): Map<String, String> =
        (mapOf("Authorization" to authHeader) + extra.toMap())

    override fun checkAccess() {
        val (status, _, _) = httpClient.request(
            "PROPFIND", collectionUrl, authed("Depth" to "0"), null,
        )
        mapStatus(status, "checkAccess")
    }

    override fun list(prefix: String): List<StoredObject> {
        val (status, _, body) = httpClient.request(
            "PROPFIND", collectionUrl, authed("Depth" to "1"), null,
        )
        mapStatus(status, "list")
        return MultiStatusParser.parse(body.decodeToString())
            .asSequence()
            .filter { !it.isCollection }
            .map { it.href.substringAfterLast('/').percentDecode().trimEnd('/') }
            .filter { it.isNotEmpty() }
            .map { StoredObject(objectName = it, sizeBytes = 0L) }
            .toList()
    }

    override fun get(objectName: String): ByteArray {
        val (status, _, body) = httpClient.request(
            "GET", objectUrl(objectName), authed(), null,
        )
        mapStatus(status, "get('$objectName')")
        return body
    }

    /** Range read: 206 Partial Content or full-body 200 fallback (server permitting). */
    fun getRange(objectName: String, startInclusive: Long, endInclusive: Long): ByteArray {
        val (status, _, body) = httpClient.request(
            "GET", objectUrl(objectName),
            authed("Range" to "bytes=$startInclusive-$endInclusive"), null,
        )
        when {
            status == 404 -> throw StorageNotFoundException("get('$objectName'): not found (HTTP 404)")
            status !in 200..299 -> throw StorageOperationException("get('$objectName') range: HTTP $status")
        }
        return body
    }

    override fun put(objectName: String, content: ByteArray): String? {
        val (status, headers, _) = httpClient.request(
            "PUT", objectUrl(objectName), authed(), content,
        )
        mapStatus(status, "put('$objectName')")
        return headers["etag"]?.firstOrNull()
    }

    override fun delete(objectName: String) {
        val (status, _, _) = httpClient.request(
            "DELETE", objectUrl(objectName), authed(), null,
        )
        if (status == 404) return // deleting a missing object must not fail (§5 rules)
        mapStatus(status, "delete('$objectName')")
    }

    private fun mapStatus(status: Int, what: String) {
        when (status) {
            in 200..299 -> return
            401, 403 -> throw StoragePermissionException(
                "$what: access denied (HTTP $status) — check credentials/permissions",
            )
            404 -> throw StorageNotFoundException("$what: not found (HTTP 404)")
            else -> throw StorageOperationException("$what: HTTP $status")
        }
    }

    private fun basicAuth(user: String, password: String): String {
        val raw = "$user:$password".encodeToByteArray()
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
        val sb = StringBuilder()
        var i = 0
        while (i < raw.size) {
            val b0 = raw[i].toInt() and 0xFF
            val b1 = if (i + 1 < raw.size) raw[i + 1].toInt() and 0xFF else -1
            val b2 = if (i + 2 < raw.size) raw[i + 2].toInt() and 0xFF else -1
            sb.append(alphabet[b0 ushr 2])
            sb.append(alphabet[((b0 and 3) shl 4) or (if (b1 >= 0) b1 ushr 4 else 0)])
            sb.append(if (b1 >= 0) alphabet[((b1 and 15) shl 2) or (if (b2 >= 0) b2 ushr 6 else 0)] else '=')
            sb.append(if (b2 >= 0) alphabet[b2 and 63] else '=')
            i += 3
        }
        return "Basic $sb"
    }

    private fun String.percentDecode(): String = replace(Regex("%([0-9A-Fa-f]{2})")) { m ->
        m.groupValues[1].toInt(16).toChar().toString()
    }
}
