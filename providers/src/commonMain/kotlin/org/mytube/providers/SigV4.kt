package org.mytube.providers

/**
 * AWS Signature Version 4 request signer for S3-compatible storage (spec
 * §5.2). Pure Kotlin, no new dependencies. Credentials are supplied per call
 * site and never logged or persisted (spec §3.1 #5).
 */
internal object SigV4 {

    data class SignedRequest(
        val url: String,
        val headers: Map<String, String>,
    )

    private fun uriEncode(s: String, encodeSlash: Boolean): String {
        val sb = StringBuilder()
        for (b in s.encodeToByteArray()) {
            val c = b.toInt().toChar()
            val unreserved = (b in 0x41..0x5a) || (b in 0x61..0x7a) || (b in 0x30..0x39) ||
                c == '-' || c == '.' || c == '_' || c == '~'
            when {
                unreserved -> sb.append(c)
                c == '/' && !encodeSlash -> sb.append('/')
                else -> {
                    sb.append('%')
                    val hex = "0123456789ABCDEF"
                    sb.append(hex[b.toInt() ushr 4 and 0xf]).append(hex[b.toInt() and 0xf])
                }
            }
        }
        return sb.toString()
    }

    /**
     * Signs a request. [query] entries must already be raw keys/values;
     * [path] is the object key without leading bucket path.
     */
    fun sign(
        method: String,
        baseUrl: String,
        bucket: String,
        path: String,
        query: Map<String, String>,
        payloadHash: String,
        accessKeyId: String,
        secretKey: String,
        region: String,
        service: String = "s3",
        now: Long = (System.currentTimeMillis() / 1000L),
    ): SignedRequest {
        val amzDate = formatAmzDate(now)
        val dateStamp = amzDate.substring(0, 8)
        val host = baseUrl.removePrefix("https://").removePrefix("http://").trimEnd('/')
        val canonicalUri = uriEncode("/$bucket/${path.trimStart('/')}", encodeSlash = false)
            .replace("//", "/").ifEmpty { "/" }

        val sortedQuery = query.toSortedMap()
        val canonicalQuery = sortedQuery.entries.joinToString("&") {
            "${uriEncode(it.key, true)}=${uriEncode(it.value, true)}"
        }

        val canonicalHeaders =
            "host:$host\n" +
                "x-amz-content-sha256:$payloadHash\n" +
                "x-amz-date:$amzDate\n"
        val signedHeaders = "host;x-amz-content-sha256;x-amz-date"

        val canonicalRequest = listOf(
            method.uppercase(),
            canonicalUri,
            canonicalQuery,
            canonicalHeaders,
            signedHeaders,
            payloadHash,
        ).joinToString("\n")

        val scope = "$dateStamp/$region/$service/aws4_request"
        val stringToSign = listOf(
            "AWS4-HMAC-SHA256",
            amzDate,
            scope,
            sha256Hex(canonicalRequest.encodeToByteArray()),
        ).joinToString("\n")

        var key = hmacSha256("AWS4$secretKey".encodeToByteArray(), dateStamp.encodeToByteArray())
        key = hmacSha256(key, region.encodeToByteArray())
        key = hmacSha256(key, service.encodeToByteArray())
        key = hmacSha256(key, "aws4_request".encodeToByteArray())
        val signature = Sha256.hex(hmacSha256(key, stringToSign.encodeToByteArray()))

        val headers = mapOf(
            "x-amz-date" to amzDate,
            "x-amz-content-sha256" to payloadHash,
            "Authorization" to
                "AWS4-HMAC-SHA256 Credential=$accessKeyId/$scope, SignedHeaders=$signedHeaders, Signature=$signature",
        )
        return SignedRequest("https://$host$canonicalUri?$canonicalQuery", headers)
    }

    fun emptyPayloadHash(): String = sha256Hex(ByteArray(0))

    fun payloadHash(payload: ByteArray): String = sha256Hex(payload)

    private fun formatAmzDate(epochSeconds: Long): String {
        // Convert epoch seconds to UTC YYYYMMDD'T'HHMMSS'Z' without external libs.
        var days = epochSeconds / 86400
        var secs = epochSeconds % 86400
        val hh = secs / 3600; secs %= 3600
        val mm = secs / 60; val ss = secs % 60
        // Civil-from-days algorithm (Howard Hinnant).
        var z = days + 719468
        val era = (if (z >= 0) z else z - 146096) / 146097
        val doe = z - era * 146097
        val yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365
        val y = yoe + era * 400
        val doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
        val mp = (5 * doy + 2) / 153
        val d = doy - (153 * mp + 2) / 5 + 1
        val m = if (mp < 10) mp + 3 else mp - 9
        var year = y + (if (m <= 2) 1 else 0)
        if (year < 0) year -= 1 // not applicable for years 0001..9999 formatting
        @Suppress("UNUSED_EXPRESSION")
        days // keep val used
        fun p2(v: Long): String = if (v < 10) "0$v" else v.toString()
        return "%04d%02d%02dT%s%s%sZ".format(year, m.toInt(), d.toInt(), p2(hh), p2(mm), p2(ss))
    }
}
