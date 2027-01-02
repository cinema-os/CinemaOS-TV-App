package com.nuvio.tv.core.scrapers

import com.nuvio.tv.domain.model.LocalScraperResult
import com.nuvio.tv.domain.model.Subtitle
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.net.URI

/**
 * RadicalMovies: its catalogue names every file by TMDB id (about 4,700 films and a few hundred episodes), and
 * `/api/stream-token` turns an entry into a direct H.264 MP4. The catalogue is a few MB, so only the needed fields
 * are kept, for [CATALOG_TTL_MS].
 */
class RadicalMoviesScraper(private val http: CinemaHttp) : CinemaScraper {
    override val id = "cinemaos-radicalmovies"
    override val name = "CinemaOS · RadicalMovies"
    override val description = "RadicalMovies direct MP4 (mostly films, 1080p)"
    override val budgetMs = 15_000L

    override suspend fun getStreams(req: CinemaScrapeRequest): List<LocalScraperResult> =
        try {
            withTimeoutOrNull(14_000L) { run(req) } ?: emptyList()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            emptyList()
        }

    private class Entry(val id: String, val quality: String)

    private val lock = Mutex()
    private var catalog: Map<String, List<Entry>> = emptyMap()
    private var loadedAt = 0L

    private suspend fun run(req: CinemaScrapeRequest): List<LocalScraperResult> {
        val key = if (req.isMovie) "movie:${req.tmdbId}" else "tv:${req.tmdbId}:${req.season}:${req.episode}"
        val entries = loadCatalog()[key] ?: return emptyList()
        val found = parallelUntil<Entry, LocalScraperResult>(entries, 7_000L) { resolve(it) }
        return found.distinctBy { it.url }
    }

    private suspend fun resolve(entry: Entry): LocalScraperResult? {
        val answer = http.fetch(
            "$API/stream-token", HEADERS + ("Content-Type" to "application/json"), method = "POST",
            body = JSONObject().put("jobId", entry.id).toString(), timeoutMs = 5_000, maxBytes = 256 * 1024
        )?.takeIf { it.ok } ?: return null
        val data = runCatching { JSONObject(answer.text) }.getOrNull() ?: return null
        val url = absolute(data.str("url")) ?: return null
        if (!http.isVideo(url, HEADERS, timeoutMs = 5_000)) return null
        return LocalScraperResult(
            name = "RadicalMovies · ${entry.quality}",
            title = "RadicalMovies · ${entry.quality} · MP4",
            url = url,
            quality = entry.quality,
            provider = "RadicalMovies",
            type = "mp4",
            headers = HEADERS,
            subtitles = subtitles(data)
        )
    }

    private fun subtitles(data: JSONObject): List<Subtitle> {
        val tracks = data.optJSONArray("subtitleTracks") ?: return emptyList()
        val out = ArrayList<Subtitle>()
        for (i in 0 until tracks.length()) {
            val t = tracks.optJSONObject(i) ?: continue
            // WebVTT behind a `.mp4` name: the players tell the format from the content.
            val url = absolute(t.str("url")) ?: continue
            val lang = t.str("lang") ?: "und"
            val label = t.str("label") ?: lang
            out += Subtitle(
                id = "radicalmovies-$lang-$i", url = url, lang = lang, addonName = "RadicalMovies", addonLogo = null,
                isStreamProvided = true, label = label
            )
        }
        return out
    }

    private fun absolute(path: String?): String? =
        path?.let { runCatching { URI("$CDN/").resolve(it).toString() }.getOrNull() }?.takeIf { it.startsWith("https://", true) }

    private suspend fun loadCatalog(): Map<String, List<Entry>> = lock.withLock {
        if (catalog.isNotEmpty() && System.currentTimeMillis() - loadedAt < CATALOG_TTL_MS) return@withLock catalog
        val r = http.fetch("$API/catalog", HEADERS, timeoutMs = 9_000, maxBytes = 12 * 1024 * 1024)
        val fresh = if (r != null && r.ok) parse(r.text) else emptyMap()
        if (fresh.isNotEmpty()) {
            catalog = fresh
            loadedAt = System.currentTimeMillis()
        }
        catalog
    }

    private companion object {
        const val SITE = "https://radicalmovies.org"
        const val API = "https://api.radicalmovies.org/api"
        const val CDN = "https://cdn.radicalmovies.org"
        const val CATALOG_TTL_MS = 60 * 60 * 1000L
        const val START = "{\"id\":\""
        val HEADERS = mapOf(
            "Referer" to "$SITE/",
            "Origin" to SITE,
            "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36"
        )
        val TMDB = Regex("\"tmdbId\":(\\d+)")
        val TYPE = Regex("\"type\":\"(movie|tv)\"")
        val SEASON = Regex("\"season\":(\\d+)")
        val EPISODE = Regex("\"episode\":(\\d+)")
        val QUALITY = Regex("\"quality\":\"(\\d{3,4}p|4K)\"", RegexOption.IGNORE_CASE)

        /** Entry by entry, so a TV box never holds the whole catalogue as JSON objects. */
        private fun parse(text: String): Map<String, List<Entry>> {
            val out = HashMap<String, MutableList<Entry>>()
            var at = text.indexOf(START)
            while (at >= 0) {
                val next = text.indexOf(START, at + START.length)
                val item = text.substring(at, if (next < 0) text.length else next)
                at = next
                val tmdb = TMDB.find(item)?.groupValues?.get(1) ?: continue
                val key = if (TYPE.find(item)?.groupValues?.get(1) == "tv") {
                    val season = SEASON.find(item)?.groupValues?.get(1) ?: continue
                    val episode = EPISODE.find(item)?.groupValues?.get(1) ?: continue
                    "tv:$tmdb:$season:$episode"
                } else {
                    "movie:$tmdb"
                }
                val quality = QUALITY.find(item)?.groupValues?.get(1)?.let { if (it.equals("4K", true)) "2160p" else it } ?: "Auto"
                out.getOrPut(key) { ArrayList() } += Entry(item.substring(START.length).substringBefore('"'), quality)
            }
            return out
        }
    }
}
