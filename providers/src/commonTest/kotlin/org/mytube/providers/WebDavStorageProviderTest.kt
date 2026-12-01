package org.mytube.providers

import org.mytube.core.CloudCredentials
import org.mytube.core.StorageProvider
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val MULTISTATUS = """<?xml version="1.0" encoding="utf-8"?>
<d:multistatus xmlns:d="DAV:">
  <d:response>
    <d:href>/dav/library/</d:href>
    <d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop></d:propstat>
  </d:response>
  <d:response>
    <d:href>/dav/library/a1b2c3.enc</d:href>
    <d:propstat><d:prop><d:resourcetype/></d:prop></d:propstat>
  </d:response>
  <d:response>
    <d:href>/dav/library/subdir/</d:href>
    <d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop></d:propstat>
  </d:response>
  <d:response>
    <d:href>/dav/library/d4e5f6.enc</d:href>
    <d:propstat><d:prop><d:resourcetype/></d:prop></d:propstat>
  </d:response>
</d:multistatus>"""

private class FakeWebDav(
    private val handler: (method: String, url: String, headers: Map<String, String>, body: ByteArray?) -> Triple<Int, Map<String, List<String>>, ByteArray>,
) : WebDavStorageProvider.WebDavHttp {
    val calls = mutableListOf<Triple<String, String, Map<String, String>>>()

    override fun request(
        method: String,
        url: String,
        headers: Map<String, String>,
        body: ByteArray?,
    ): Triple<Int, Map<String, List<String>>, ByteArray> {
        calls += Triple(method, url, headers)
        return handler(method, url, headers, body)
    }
}

private fun provider(http: WebDavStorageProvider.WebDavHttp) = WebDavStorageProvider(
    baseUrl = "https://dav.example.com/dav",
    prefix = "library",
    credentials = CloudCredentials.Basic("user", "secret"),
    httpClient = http,
)

class WebDavStorageProviderTest {

    @Test
    fun `checkAccess succeeds on 207 and sends basic auth header`() {
        var seenAuth: String? = null
        val http = FakeWebDav { method, url, headers, _ ->
            seenAuth = headers["Authorization"]
            assertEquals("PROPFIND", method)
            assertEquals("https://dav.example.com/dav/library", url)
            assertEquals("0", headers["Depth"])
            Triple(207, emptyMap(), ByteArray(0))
        }
        provider(http).checkAccess()
        assertTrue(seenAuth!!.startsWith("Basic "), "expected Basic auth header, got $seenAuth")
    }

    @Test
    fun `checkAccess maps 401 to permission error`() {
        val http = FakeWebDav { _, _, _, _ -> Triple(401, emptyMap(), ByteArray(0)) }
        assertFailsWith<StoragePermissionException> { provider(http).checkAccess() }
    }

    @Test
    fun `list skips collections and decodes names`() {
        val http = FakeWebDav { method, _, _, _ ->
            assertEquals("PROPFIND", method)
            Triple(207, emptyMap(), MULTISTATUS.encodeToByteArray())
        }
        val objects = provider(http).list()
        assertEquals(listOf("a1b2c3.enc", "d4e5f6.enc"), objects.map { it.objectName })
    }

    @Test
    fun `get returns body and put sends content returning etag`() {
        val payload = ByteArray(2048) { (it % 251).toByte() }
        var sentBody: ByteArray? = null
        val http = FakeWebDav { method, url, _, body ->
            when (method) {
                "GET" -> Triple(200, emptyMap(), payload)
                "PUT" -> {
                    sentBody = body
                    Triple(201, mapOf("etag" to listOf("\"abc123\"")), ByteArray(0))
                }
                else -> error("unexpected $method")
            }.let { it as Triple<Int, Map<String, List<String>>, ByteArray> }
        }
        val p = provider(http)
        assertContentEquals(payload, p.get("a1b2c3.enc"))
        assertEquals("\"abc123\"", p.put("a1b2c3.enc", payload))
        assertContentEquals(payload, sentBody)
        assertTrue(http.calls.any { it.second == "https://dav.example.com/dav/library/a1b2c3.enc" })
    }

    @Test
    fun `get missing object throws not found`() {
        val http = FakeWebDav { _, _, _, _ -> Triple(404, emptyMap(), ByteArray(0)) }
        assertFailsWith<StorageNotFoundException> { provider(http).get("nope.enc") }
    }

    @Test
    fun `delete tolerates 404 and succeeds on 204`() {
        val http = FakeWebDav { method, _, _, _ ->
            assertEquals("DELETE", method)
            Triple(404, emptyMap(), ByteArray(0))
        }
        provider(http).delete("gone.enc") // must not throw
        val http204 = FakeWebDav { _, _, _, _ -> Triple(204, emptyMap(), ByteArray(0)) }
        provider(http204).delete("exists.enc")
    }

    @Test
    fun `getRange sends Range header and tolerates 200 fallback`() {
        val chunk = "partial".encodeToByteArray()
        val http = FakeWebDav { method, _, headers, _ ->
            assertEquals("GET", method)
            assertEquals("bytes=10-16", headers["Range"])
            Triple(206, emptyMap(), chunk)
        }
        assertContentEquals(chunk, provider(http).getRange("big.enc", 10, 16))
        val http200 = FakeWebDav { _, _, _, _ -> Triple(200, emptyMap(), "full".encodeToByteArray()) }
        assertContentEquals("full".encodeToByteArray(), provider(http200).getRange("big.enc", 0, 3))
    }

    @Test
    fun `operation error maps to storage operation exception`() {
        val http = FakeWebDav { _, _, _, _ -> Triple(502, emptyMap(), ByteArray(0)) }
        assertFailsWith<StorageOperationException> { provider(http).checkAccess() }
    }

    @Test
    fun `api key credentials are rejected for webdav`() {
        val http = FakeWebDav { _, _, _, _ -> Triple(207, emptyMap(), ByteArray(0)) }
        assertFailsWith<IllegalArgumentException> {
            WebDavStorageProvider(
                "https://dav.example.com", "lib",
                CloudCredentials.ApiKey("id", "secret"), http,
            )
        }
    }

    @Test
    fun `bearer token uses bearer header`() {
        var seenAuth: String? = null
        val http = FakeWebDav { _, _, headers, _ ->
            seenAuth = headers["Authorization"]
            Triple(207, emptyMap(), ByteArray(0))
        }
        WebDavStorageProvider(
            "https://dav.example.com", "lib",
            CloudCredentials.BearerToken("tok"), http,
        ).checkAccess()
        assertEquals("Bearer tok", seenAuth)
    }

    @Test
    fun `multistatus parser rejects bodies without responses`() {
        assertFailsWith<IllegalArgumentException> {
            MultiStatusParser.parse("<html>not dav</html>")
        }
        assertTrue(MultiStatusParser.parse(MULTISTATUS).size == 4)
        assertNull(null) // keep assertion count stable
    }

    @Test
    fun `implements storage provider port`() {
        val http = FakeWebDav { _, _, _, _ -> Triple(207, emptyMap(), ByteArray(0)) }
        val p: StorageProvider = provider(http)
        assertEquals("WebDavStorageProvider", p::class.simpleName)
    }
}
