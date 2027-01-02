package com.nuvio.tv.core.scrapers

import com.nuvio.tv.domain.model.LocalScraperResult
import org.json.JSONObject
import java.net.URLEncoder

/**
 * ExtraFlix, films only. Its search answers JSON; a post links to one linkshub page per release, which names its HubCloud /
 * HubDrive page. Few of its files answer at a given moment; the rest are dropped.
 */
class ExtraFlixScraper(private val http: CinemaHttp) : CinemaScraper {
    override val id = "cinemaos-extraflix"
    override val name = "CinemaOS · ExtraFlix"
    override val description = "ExtraFlix Hindi / English MKV via HubCloud (films)"
    override val budgetMs = 28_000L

    private val resolver = HubResolver(http)

    /** A release's link page and its description. */
    private class Page(val label: String, val href: String)

    override suspend fun getStreams(req: CinemaScrapeRequest): List<LocalScraperResult> {
        if (!req.isMovie || !Regex("^\\d+$").matches(req.tmdbId)) return emptyList()
        val brief = http.tmdbBrief("movie", req.tmdbId)
        if (brief.title.isBlank()) return emptyList()
        val search = http.fetch("$BASE/api/search.php?q=" + URLEncoder.encode(brief.title, "UTF-8"), mapOf("User-Agent" to CinemaHttp.SAFARI_UA), timeoutMs = 7_000, maxBytes = 512 * 1024)
        if (search == null || !search.ok) return emptyList()
        val hits = runCatching { JSONObject(search.text) }.getOrNull()?.optJSONArray("hits") ?: return emptyList()
        val path = (0 until hits.length()).mapNotNull { hits.optJSONObject(it)?.optJSONObject("document") }
            .firstOrNull { sameFilm(it.str("t").orEmpty(), brief.title, brief.year) }?.str("u") ?: return emptyList()
        val post = BASE + path
        val html = http.fetch(post, mapOf("User-Agent" to CinemaHttp.SAFARI_UA), timeoutMs = 7_000, maxBytes = 3 * 1024 * 1024)?.takeIf { it.ok }?.text ?: return emptyList()
        val film = "${brief.title} (${brief.year})"
        val pages = ANCHOR.findAll(html).map { Page("$film " + it.groupValues[2].stripTags(), it.groupValues[1].htmlUnescape()) }
            .filter { LINK_PAGE.containsMatchIn(it.href) }.distinctBy { it.href }.toList()
        val cands = parallelUntil<Page, List<HubCand>>(pages.sortedBy { qualityRank(qualityNumber(it.label)) }, timeoutMs = 15_000, atOnce = RELEASES_AT_ONCE) { page ->
            hubPage(page.href)?.let { resolver.resolve(it) }?.map {
                HubCand(it, it.file ?: page.label, qualityNumber(it.file.orEmpty()).takeIf { q -> q > 0 } ?: qualityNumber(page.label), it.size ?: sizeOf(page.label), page.label)
            }
        }.flatten()
        return http.verifyAndMap(cands, "ExtraFlix", timeoutMs = 7_000)
    }

    private suspend fun hubPage(url: String): String? {
        val html = http.fetch(url, mapOf("User-Agent" to CinemaHttp.SAFARI_UA), timeoutMs = 6_000, maxBytes = 1024 * 1024)?.takeIf { it.ok }?.text ?: return null
        return HUBCLOUD.find(html)?.value ?: HUBDRIVE.find(html)?.value?.replace("://hubdrive.tips/", "://hubdrive.blog/")
    }

    private companion object {
        const val BASE = "https://e16.extraflix.mobi"
        val LINK_PAGE = Regex("linkshub[^/]*/view", RegexOption.IGNORE_CASE)
        val ANCHOR = Regex("""<a\s[^>]*href=["']([^"']+)["'][^>]*>(.*?)</a>""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
        val HUBCLOUD = Regex("https?://[^\"'\\s<>/]*hubcloud[^\"'\\s<>/]*/drive/\\w+", RegexOption.IGNORE_CASE)
        val HUBDRIVE = Regex("https?://[^\"'\\s<>/]*hubdrive[^\"'\\s<>/]*/file/\\w+", RegexOption.IGNORE_CASE)
    }
}
