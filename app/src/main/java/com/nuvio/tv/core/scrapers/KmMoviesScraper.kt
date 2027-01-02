package com.nuvio.tv.core.scrapers

import com.nuvio.tv.domain.model.LocalScraperResult
import java.net.URLEncoder

/**
 * KMMovies, films only. A post links to one magiclinks page per release, which names its HubCloud page. About a third of its
 * files answer at a given moment; the rest are dropped.
 */
class KmMoviesScraper(private val http: CinemaHttp) : CinemaScraper {
    override val id = "cinemaos-kmmovies"
    override val name = "CinemaOS · KMMovies"
    override val description = "KMMovies Hindi / English MKV via HubCloud (films)"
    override val budgetMs = 28_000L

    private val resolver = HubResolver(http)

    /** A release's link page and its description. */
    private class Page(val label: String, val href: String)

    override suspend fun getStreams(req: CinemaScrapeRequest): List<LocalScraperResult> {
        if (!req.isMovie || !Regex("^\\d+$").matches(req.tmdbId)) return emptyList()
        val brief = http.tmdbBrief("movie", req.tmdbId)
        if (brief.title.isBlank()) return emptyList()
        val search = http.fetch("$BASE/?s=" + URLEncoder.encode(brief.title, "UTF-8"), mapOf("User-Agent" to CinemaHttp.SAFARI_UA), timeoutMs = 7_000, maxBytes = 3 * 1024 * 1024)
        if (search == null || !search.ok) return emptyList()
        val post = POST.findAll(search.text).firstOrNull { sameFilm(it.groupValues[1].htmlUnescape(), brief.title, brief.year) }
            ?.groupValues?.get(2) ?: return emptyList()
        val html = http.fetch(post, mapOf("User-Agent" to CinemaHttp.SAFARI_UA), timeoutMs = 7_000, maxBytes = 3 * 1024 * 1024)?.takeIf { it.ok }?.text ?: return emptyList()
        val film = "${brief.title} (${brief.year})"
        val pages = ANCHOR.findAll(html).map { Page("$film " + it.groupValues[2].stripTags(), it.groupValues[1].htmlUnescape()) }
            .filter { LINK_PAGE.containsMatchIn(it.href) }.distinctBy { it.href }.toList()
        val cands = parallelUntil<Page, List<HubCand>>(pages.sortedBy { qualityRank(qualityNumber(it.label)) }, timeoutMs = 15_000, atOnce = RELEASES_AT_ONCE) { page ->
            hubPage(page.href)?.let { resolver.resolve(it) }?.map {
                HubCand(it, it.file ?: page.label, qualityNumber(it.file.orEmpty()).takeIf { q -> q > 0 } ?: qualityNumber(page.label), it.size ?: sizeOf(page.label), page.label)
            }
        }.flatten()
        return http.verifyAndMap(cands, "KMMovies", timeoutMs = 7_000)
    }

    private suspend fun hubPage(url: String): String? {
        val html = http.fetch(url, mapOf("User-Agent" to CinemaHttp.SAFARI_UA), timeoutMs = 6_000, maxBytes = 1024 * 1024)?.takeIf { it.ok }?.text ?: return null
        // The address in its pages is an old HubCloud domain; the same ids answer on the current one.
        return HUBCLOUD.find(html)?.value?.replace(HUBCLOUD_HOST, "//hubcloud.mov/") ?: HUBDRIVE.find(html)?.value?.replace("://hubdrive.tips/", "://hubdrive.blog/")
    }

    private companion object {
        const val BASE = "https://kmmovies.guru"
        val POST = Regex("""aria-label="([^"]+)">\s*<a href="([^"]+)"""")
        val LINK_PAGE = Regex("https?://w3\\.magiclinks\\.", RegexOption.IGNORE_CASE)
        val ANCHOR = Regex("""<a\s[^>]*href=["']([^"']+)["'][^>]*>(.*?)</a>""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
        val HUBCLOUD = Regex("https?://[^\"'\\s<>/]*hubcloud[^\"'\\s<>/]*/drive/\\w+", RegexOption.IGNORE_CASE)
        val HUBCLOUD_HOST = Regex("//[^/]*hubcloud[^/]*/", RegexOption.IGNORE_CASE)
        val HUBDRIVE = Regex("https?://[^\"'\\s<>/]*hubdrive[^\"'\\s<>/]*/file/\\w+", RegexOption.IGNORE_CASE)
    }
}
