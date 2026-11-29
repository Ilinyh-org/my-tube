package org.mytube.providers

/**
 * Minimal parser for WebDAV 207 multistatus responses (RFC 4918), scoped to
 * exactly what [WebDavStorageProvider] needs: the response hrefs and whether
 * each entry is a collection. Deliberately not a general XML parser — the
 * multistatus shape is fixed by the standard, and the flags are recognized
 * regardless of namespace prefix (d:, D:, or none).
 */
internal object MultiStatusParser {

    /** One `<response>` entry of a multistatus body. */
    data class Entry(val href: String, val isCollection: Boolean)

    /**
     * Extracts response entries in document order. Throws
     * [StorageOperationException] if no `<response>` element is found, since
     * a body without one is not a usable multistatus.
     */
    fun parse(body: String): List<Entry> {
        val entries = mutableListOf<Entry>()
        val responseRegex = Regex("<([A-Za-z0-9]*:)?response[\\s\\S]*?</([A-Za-z0-9]*:)?response>", RegexOption.IGNORE_CASE)
        val hrefRegex = Regex("<([A-Za-z0-9]*:)?href[^>]*>([\\s\\S]*?)</([A-Za-z0-9]*:)?href>", RegexOption.IGNORE_CASE)
        val collectionRegex = Regex("<([A-Za-z0-9]*:)?collection\\s*/?>", RegexOption.IGNORE_CASE)
        for (m in responseRegex.findAll(body)) {
            val block = m.value
            val href = hrefRegex.find(block)?.groupValues?.get(2)?.trim() ?: continue
            if (href.isEmpty()) continue
            entries += Entry(href, collectionRegex.containsMatchIn(block))
        }
        require(entries.isNotEmpty()) { "multistatus body contained no <response> entries" }
        return entries
    }
}
