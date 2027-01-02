package com.nuvio.tv.core.scrapers

import com.nuvio.tv.domain.model.LocalScraperResult
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 4Movies: `4movie.sbs/api/hubcloud` answers by TMDB id with one HLS playlist per audio language (`rawUrl`, signed for a
 * few hours). Films only: its series links are dead.
 */
class FourMoviesScraper(private val http: CinemaHttp) : CinemaScraper {
    override val id = "cinemaos-4movies"
    override val name = "CinemaOS · 4Movies"
    override val description = "4Movies HLS (films, one link per audio language)"
    override val budgetMs = 13_000L

    override suspend fun getStreams(req: CinemaScrapeRequest): List<LocalScraperResult> =
        try {
            withTimeoutOrNull(12_000L) { run(req) } ?: emptyList()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            emptyList()
        }

    private suspend fun run(req: CinemaScrapeRequest): List<LocalScraperResult> {
        if (!req.isMovie || !Regex("^\\d+$").matches(req.tmdbId)) return emptyList()
        val query = "tmdb=${req.tmdbId}&type=movie"
        val data = http.json("https://4movie.sbs/api/hubcloud?$query", HEADERS, timeoutMs = 10_000) ?: return emptyList()
        val list = data.optJSONArray("streams") ?: return emptyList()
        val out = ArrayList<LocalScraperResult>()
        val seen = HashSet<String>()
        for (i in 0 until list.length()) {
            val s = list.optJSONObject(i) ?: continue
            val url = s.str("rawUrl") ?: s.str("url") ?: continue
            if (!url.startsWith("http", true) || !seen.add(url)) continue
            val quality = s.str("quality") ?: "Auto"
            val language = s.str("languageName") ?: "English"
            out += LocalScraperResult(
                name = "4Movies · ${if (url.contains(".m3u8")) "HLS" else "File"} · $quality",
                title = "4Movies · $language · $quality",
                url = url,
                quality = quality,
                language = language,
                provider = "4Movies",
                type = if (url.contains(".m3u8")) "hls" else "mp4",
                headers = HEADERS
            )
        }
        // Playlists come from its own CDN; the plain files sit on hosts that often say no, so those are checked.
        val playable = parallelUntil<LocalScraperResult, LocalScraperResult>(out, timeoutMs = 6_000) { r ->
            r.takeIf { it.type == "hls" || http.isVideo(it.url, HEADERS, timeoutMs = 5_000) }
        }.toSet()
        return out.filter { it in playable }
    }

    private companion object {
        val HEADERS = mapOf(
            "Referer" to "https://4movie.sbs/",
            "Origin" to "https://4movie.sbs",
            "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36"
        )
    }
}
