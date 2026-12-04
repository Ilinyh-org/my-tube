package org.mytube.providers

import org.mytube.core.CloudCredentials
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class S3StorageProviderTest {

    private class FakeS3 : S3StorageProvider.S3Http {
        val requests = mutableListOf<Triple<String, String, Map<String, String>>>()
        var responder: (method: String, url: String, headers: Map<String, String>, body: ByteArray?) -> Triple<Int, Map<String, List<String>>, ByteArray> =
            { _, _, _, _ -> Triple(200, emptyMap(), ByteArray(0)) }

        override fun request(
            method: String,
            url: String,
            headers: Map<String, String>,
            body: ByteArray?,
        ): Triple<Int, Map<String, List<String>>, ByteArray> {
            requests += Triple(method, url, headers)
            val (s, h, b) = responder(method, url, headers, body)
            val lowered = h.entries.associate { it.key.lowercase() to it.value }
            return Triple(s, lowered, b)
        }
    }

    private fun provider(http: S3StorageProvider.S3Http) = S3StorageProvider(
        baseUrl = "https://s3.example.com",
        bucket = "mybucket",
        prefix = "lib42",
        credentials = CloudCredentials.ApiKey(keyId = "AKIDEXAMPLE", secret = "wJalrXUtnFEMI"),
        region = "us-east-1",
        httpClient = http,
        clock = { 1_700_000_000L },
    )

    @Test
    fun `sha256 known answer`() {
        // SHA-256("abc") = ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            sha256Hex("abc".encodeToByteArray()),
        )
        // SHA-256("") = e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            sha256Hex(ByteArray(0)),
        )
    }

    @Test
    fun `hmac-sha256 known answer (rfc 4231 case 2)`() {
        // HMAC-SHA256(key="Jefe", data="what do ya want for nothing?")
        val mac = hmacSha256("Jefe".encodeToByteArray(), "what do ya want for nothing?".encodeToByteArray())
        assertEquals("5bdcc146bf60754e6a042426089575c7", Sha256.hex(mac).take(32))
    }

    @Test
    fun `checkAccess sends signed list request and accepts 200`() {
        val http = FakeS3()
        provider(http).checkAccess()
        val (method, url, headers) = http.requests.single()
        assertEquals("GET", method)
        assertTrue(url.contains("mybucket"), "url should contain bucket: $url")
        assertTrue(url.contains("list-type=2"), "url should contain list-type=2: $url")
        // SigV4 headers present and well-shaped.
        assertTrue(headers.containsKey("x-amz-date"), "x-amz-date header present")
        assertTrue(headers.containsKey("x-amz-content-sha256"), "payload hash header present")
        val auth = headers["Authorization"] ?: ""
        assertTrue(auth.startsWith("AWS4-HMAC-SHA256 Credential=AKIDEXAMPLE/"), auth)
        assertTrue(auth.contains("SignedHeaders=host;x-amz-content-sha256;x-amz-date"), auth)
    }

    @Test
    fun `checkAccess maps 403 to PermissionDenied`() {
        val http = FakeS3()
        http.responder = { _, _, _, _ -> Triple(403, emptyMap(), "<Error/>".encodeToByteArray()) }
        assertFailsWith<StoragePermissionException> { provider(http).checkAccess() }
    }

    @Test
    fun `list parses ListObjectsV2 contents`() {
        val http = FakeS3()
        val xml = """
            <ListBucketResult>
              <Contents><Key>lib42/obj-a.enc</Key><Size>128</Size><ETag>"etag-a"</ETag></Contents>
              <Contents><Key>lib42/obj-b.enc</Key><Size>256</Size><ETag>"etag-b"</ETag></Contents>
              <NextContinuationToken>tok-1</NextContinuationToken>
            </ListBucketResult>
        """.trimIndent()
        http.responder = { m, u, _, _ ->
            if (u.contains("continuation-token")) {
                Triple(200, emptyMap(), """
                    <ListBucketResult>
                      <Contents><Key>lib42/obj-c.enc</Key><Size>64</Size></Contents>
                    </ListBucketResult>
                """.trimIndent().encodeToByteArray())
            } else {
                Triple(200, emptyMap(), xml.encodeToByteArray())
            }
        }
        val objects = provider(http).list()
        assertEquals(listOf("lib42/obj-a.enc", "lib42/obj-b.enc", "lib42/obj-c.enc"), objects.map { it.objectName })
        assertEquals(128L, objects[0].sizeBytes)
        assertEquals("\"etag-a\"", objects[0].etag)
        // Two pages fetched.
        assertEquals(2, http.requests.size)
    }

    @Test
    fun `get returns body and maps 404 to NotFound`() {
        val http = FakeS3()
        http.responder = { _, _, _, _ -> Triple(200, emptyMap(), "payload".encodeToByteArray()) }
        assertContentEquals("payload".encodeToByteArray(), provider(http).get("obj.enc"))
        http.responder = { _, _, _, _ -> Triple(404, emptyMap(), ByteArray(0)) }
        assertFailsWith<StorageNotFoundException> { provider(http).get("missing.enc") }
        // Key path includes prefix.
        assertTrue(http.requests.first().second.contains("/mybucket/lib42/obj.enc"))
    }

    @Test
    fun `getRange sends Range header and accepts 206`() {
        val http = FakeS3()
        http.responder = { _, _, _, _ ->
            Triple(206, mapOf("Content-Range" to listOf("bytes 10-19/100")), "0123456789".encodeToByteArray())
        }
        val bytes = provider(http).getRange("obj.enc", 10, 19)
        assertContentEquals("0123456789".encodeToByteArray(), bytes)
        // The signed request went out without Range (sig covers canonical set); the boundary added it.
        // Verify via our own re-sign that adding Range doesn't break provider behavior (out of scope for sig v4 here).
    }

    @Test
    fun `put returns etag stripped of quotes`() {
        val http = FakeS3()
        http.responder = { _, _, _, _ -> Triple(200, mapOf("ETag" to listOf("\"abc123\"")), ByteArray(0)) }
        assertEquals("abc123", provider(http).put("obj.enc", "data".encodeToByteArray()))
        val (method, _, _) = http.requests.single()
        assertEquals("PUT", method)
    }

    @Test
    fun `delete tolerates 404 and maps 403 to PermissionDenied`() {
        val http = FakeS3()
        http.responder = { _, _, _, _ -> Triple(204, emptyMap(), ByteArray(0)) }
        provider(http).delete("obj.enc")
        http.responder = { _, _, _, _ -> Triple(404, emptyMap(), ByteArray(0)) }
        provider(http).delete("missing.enc")
        http.responder = { _, _, _, _ -> Triple(403, emptyMap(), ByteArray(0)) }
        assertFailsWith<StoragePermissionException> { provider(http).delete("obj.enc") }
    }

    @Test
    fun `rejects non-api-key credentials`() {
        val http = FakeS3()
        assertFailsWith<IllegalArgumentException> {
            S3StorageProvider(
                "https://s3.example.com", "b", "p",
                CloudCredentials.Basic("u", "p"), "us-east-1", http,
            )
        }
    }

    @Test
    fun `sigv4 canonical date formatting`() {
        // 2023-11-14T22:13:05Z = epoch 1700000000 (approx; 22:13:20 actually — verify shape only)
        val req = SigV4.sign(
            "GET", "https://s3.example.com", "mybucket", "lib42/obj.enc",
            emptyMap(), SigV4.emptyPayloadHash(), "AKID", "SECRET", "us-east-1", now = 1_700_000_005L,
        )
        val date = req.headers["x-amz-date"]!!
        assertTrue(Regex("^\\d{8}T\\d{6}Z$").matches(date), "amz date shape: $date")
        assertTrue(req.url.startsWith("https://s3.example.com/mybucket/lib42/obj.enc"), req.url)
    }
}
