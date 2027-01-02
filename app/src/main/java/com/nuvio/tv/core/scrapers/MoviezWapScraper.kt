package com.nuvio.tv.core.scrapers

import com.nuvio.tv.domain.model.LocalScraperResult
import java.net.URLEncoder

/**
 * MoviezWap, films only: search -> film page -> one page per file with a signed direct MP4 (up to 720p).
 * Mostly Telugu and Tamil films, and Telugu dubs of others. Plain GETs only.
 */
class MoviezWapScraper(private val http: CinemaHttp) : CinemaScraper {
    override val id = "cinemaos-moviezwap"
    override val name = "CinemaOS · MoviezWap"
    override val description = "MoviezWap direct MP4 (Telugu and Tamil films, up to 720p)"
    override val budgetMs = 20_000L

    private class Link(val label: String, val href: String)

    override suspend fun getStreams(req: CinemaScrapeRequest): List<LocalScraperResult> {
        if (!req.isMovie || !Regex("^\\d+$").matches(req.tmdbId)) return emptyList()
        val brief = http.tmdbBrief("movie", req.tmdbId)
        if (brief.title.isBlank()) return emptyList()

        // the site matches the words as written, so only the part before a subtitle is sent
        val term = brief.title.substringBefore(':').substringBefore(" - ")
            .replace(Regex("\\b(\\p{L})\\.(?=\\p{L}\\b)"), "$1") // K.G.F -> KGF
            .replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()
        if (term.isEmpty()) return emptyList()
        val search = page("$SITE/search.php?q=" + URLEncoder.encode(term, "UTF-8")) ?: return emptyList()
        val posts = links(search)
            .filter { it.href.startsWith("/movie/") && !it.label.contains("trailer", ignoreCase = true) }
            .filter { sameFilm(it.label, brief.title, brief.year) }
            .distinctBy { it.href }
        val files = parallelUntil<Link, List<Link>>(posts, 6_000L) { post ->
            page(SITE + post.href.replace(" ", "%20"))?.let { html ->
                FILE.findAll(html).map { Link(it.groupValues[2].stripTags(), it.groupValues[1]) }.toList()
            }
        }.flatten().distinctBy { it.href }
        return parallelUntil<Link, LocalScraperResult>(files, 10_000L, atOnce = 8) { resolve(it) }
            .sortedByDescending { qualityNumber(it.quality.orEmpty()) }
    }

    private suspend fun resolve(file: Link): LocalScraperResult? {
        val html = page("$SITE/download.php?file=${file.href}") ?: return null
        val url = links(html).firstOrNull { it.label.contains("fast download", ignoreCase = true) && it.href.startsWith("http") }
            ?.href?.replace(" ", "%20") ?: return null
        if (!http.isVideo(url, timeoutMs = 5_000)) return null
        val quality = qualityNumber(file.label).let { if (it > 0) qualityLabel(it) else "SD" }
        val title = file.label.substringBeforeLast(" (").substringBeforeLast('.').replace('-', ' ')
        return LocalScraperResult(
            name = "MoviezWap · $quality",
            title = title,
            language = com.nuvio.tv.core.player.StreamLanguage.normalisedLabel(file.label),
            url = url,
            quality = quality,
            size = sizeOf(file.label),
            provider = "MoviezWap",
            type = "mp4",
            headers = emptyMap()
        )
    }

    private suspend fun page(url: String): String? =
        http.fetch(url, mapOf("User-Agent" to CinemaHttp.SAFARI_UA), timeoutMs = 5_000, maxBytes = 1024 * 1024)?.takeIf { it.ok }?.text

    private fun links(html: String): List<Link> =
        ANCHOR.findAll(html).map { Link(it.groupValues[2].stripTags(), it.groupValues[1].htmlUnescape()) }.toList()

    private companion object {
        const val SITE = "https://www.moviezwap.eat"
        val ANCHOR = Regex("""<a\s[^>]*href=["']([^"']+)["'][^>]*>(.*?)</a>""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
        /** File name and its size, e.g. `dwload.php?file=61646'>RRR-(2022)-...-720p-HQ.Mp4</a> &nbsp; (927 MB)`. */
        val FILE = Regex("""(?:dwload|download)\.php\?file=(\d+)["'][^>]*>([^<]+</a>[^<]*)""", RegexOption.IGNORE_CASE)
    }
}
