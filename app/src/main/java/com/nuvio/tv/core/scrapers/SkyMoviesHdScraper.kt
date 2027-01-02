package com.nuvio.tv.core.scrapers

import com.nuvio.tv.domain.model.LocalScraperResult
import java.net.URLEncoder

/**
 * SkyMoviesHD, films only (its series are whole-season packs). Search lists one post per quality; a post links to
 * howblogs.xyz pages, which name the file's HubCloud / HubDrive page. Plain GETs only.
 */
class SkyMoviesHdScraper(private val http: CinemaHttp) : CinemaScraper {
    override val id = "cinemaos-skymovieshd"
    override val name = "CinemaOS · SkyMoviesHD"
    override val description = "SkyMoviesHD Hindi / English MKV via HubCloud (films)"
    override val budgetMs = 28_000L

    private val resolver = HubResolver(http)
    private val domains = SiteDomains(http)

    /** A howblogs (or HubCloud) page and the release it holds. */
    private class Page(val label: String, val href: String)

    override suspend fun getStreams(req: CinemaScrapeRequest): List<LocalScraperResult> {
        if (!req.isMovie || !Regex("^\\d+$").matches(req.tmdbId)) return emptyList()
        val brief = http.tmdbBrief("movie", req.tmdbId)
        if (brief.title.isBlank()) return emptyList()
        val base = domains.candidates("skymovies", "https://new7.skymovieshd.clinic").firstOrNull() ?: return emptyList()
        val search = http.fetch(
            "$base/search.php?search=" + URLEncoder.encode(brief.title.replace("&", "and"), "UTF-8") + "&cat=All",
            mapOf("User-Agent" to CinemaHttp.SAFARI_UA), timeoutMs = 7_000, maxBytes = 1024 * 1024
        )
        if (search == null || !search.ok) { domains.markDead(base); return emptyList() }
        val posts = links(search.text)
            .filter { it.href.startsWith("/movie/") && sameFilm(it.label, brief.title, brief.year) }
            .distinctBy { it.href }
        val pages = parallelUntil<Page, List<Page>>(posts, timeoutMs = 7_000, atOnce = RELEASES_AT_ONCE) { post ->
            val html = http.fetch(base + post.href.replace(" ", "%20"), mapOf("User-Agent" to CinemaHttp.SAFARI_UA), timeoutMs = 6_000, maxBytes = 1024 * 1024)
                ?.takeIf { it.ok }?.text
            html?.let { files(it, post.label) }
        }.flatten().distinctBy { it.href }
        val cands = parallelUntil<Page, List<HubCand>>(pages.sortedBy { qualityRank(qualityNumber(it.label)) }, timeoutMs = 13_000, atOnce = RELEASES_AT_ONCE) { page ->
            hubPage(page.href)?.let { resolver.resolve(it) }?.map {
                HubCand(it, it.file ?: page.label, qualityNumber(it.file.orEmpty()).takeIf { q -> q > 0 } ?: qualityNumber(page.label), it.size ?: sizeOf(page.label), page.label)
            }
        }.flatten()
        return http.verifyAndMap(cands, "SkyMoviesHD", timeoutMs = 7_000)
    }

    private fun links(html: String): List<Page> =
        ANCHOR.findAll(html).map { Page(it.groupValues[2].stripTags(), it.groupValues[1].htmlUnescape()) }.toList()

    /** "Google Drive Direct Links" is the post's own file; "1080P 10Bit HEVC LINK" and the like are other encodes. */
    private fun files(html: String, post: String): List<Page> {
        val film = post.substringBefore(')') + ")"
        return links(html).mapNotNull { link ->
            when {
                !Regex("howblogs|hubcloud|hubdrive", RegexOption.IGNORE_CASE).containsMatchIn(CinemaHttp.hostOf(link.href)) -> null
                qualityNumber(link.label) > 0 -> Page("$film ${link.label}", link.href)
                link.label.contains("server 0", ignoreCase = true) -> null
                else -> Page(post, link.href)
            }
        }
    }

    private suspend fun hubPage(url: String): String? {
        if (!CinemaHttp.hostOf(url).contains("howblogs", ignoreCase = true)) return url
        val html = http.fetch(url, mapOf("User-Agent" to CinemaHttp.SAFARI_UA), timeoutMs = 6_000, maxBytes = 1024 * 1024)?.takeIf { it.ok }?.text ?: return null
        // hubdrive.tips drops connections; the same file ids answer on hubdrive.blog
        return HUBCLOUD.find(html)?.value ?: HUBDRIVE.find(html)?.value?.replace("://hubdrive.tips/", "://hubdrive.blog/")
    }

    private companion object {
        val ANCHOR = Regex("""<a\s[^>]*href=["']([^"']+)["'][^>]*>(.*?)</a>""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
        val HUBCLOUD = Regex("https?://[^\"'\\s<>/]*hubcloud[^\"'\\s<>/]*/drive/\\w+", RegexOption.IGNORE_CASE)
        val HUBDRIVE = Regex("https?://[^\"'\\s<>/]*hubdrive[^\"'\\s<>/]*/file/\\w+", RegexOption.IGNORE_CASE)
    }
}
