package com.nuvio.tv.core.scrapers

import com.nuvio.tv.domain.model.LocalScraperResult
import com.nuvio.tv.domain.model.Subtitle
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

/**
 * Sources that come from one request to cinemaos.in, which answers with the real links and the headers they need.
 * No login.
 *  - "MovieBox HD": the website player's first server, MP4 files with one link per language, up to 4K.
 *  - "Neo": many hosts at once. Its HLS / DASH streams are "Neo"; whole files (MKV / MP4), whose hosts often refuse,
 *    are "Neo Files", so that auto-play never starts with one of those. Both share one answer.
 */
class WebsiteScraper private constructor(
    override val id: String,
    private val label: String,
    override val description: String,
    private val shared: Shared,
    private val wants: (kind: String) -> Boolean = { true },
) : CinemaScraper {
    override val name = "CinemaOS · $label"
    override val budgetMs = 30_000L

    override suspend fun getStreams(req: CinemaScrapeRequest): List<LocalScraperResult> =
        try {
            withTimeoutOrNull(29_000L) { shared.answer(req)?.let(::read) } ?: emptyList()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            emptyList()
        }

    private fun read(data: JSONObject): List<LocalScraperResult> {
        val streams = data.optJSONArray("streams") ?: return emptyList()
        val subtitles = subtitles(data.optJSONArray("subtitles"))
        val out = ArrayList<LocalScraperResult>()
        for (i in 0 until streams.length()) {
            val s = streams.optJSONObject(i) ?: continue
            val kind = s.str("type") ?: "hls"
            if (!wants(kind)) continue
            val url = s.str("url")?.takeIf { it.startsWith("http", true) } ?: continue
            val quality = s.str("quality") ?: "Auto"
            val languages = s.optJSONArray("languages").strings()
            out += LocalScraperResult(
                name = "$label · $quality",
                title = title(s.str("name"), quality, languages, kind),
                url = url,
                quality = quality,
                language = languages.joinToString(", ").ifEmpty { null },
                provider = label,
                type = kind,
                headers = s.optJSONObject("headers").strings(),
                subtitles = subtitles
            )
        }
        return out.distinctBy { it.url to it.language }
    }

    private fun title(name: String?, quality: String, languages: List<String>, kind: String): String =
        if (label == MOVIEBOX) {
            // The shape MovieBox links have everywhere else: the apps read the audio language from its end.
            (listOf("MovieBox", quality) + languages.ifEmpty { listOf("Original") }).joinToString(" · ")
        } else {
            (listOf(name ?: label) + languages + quality + kind.uppercase()).distinct().joinToString(" · ")
        }

    private fun subtitles(list: JSONArray?): List<Subtitle> {
        val out = ArrayList<Subtitle>()
        for (i in 0 until (list?.length() ?: 0)) {
            val t = list?.optJSONObject(i) ?: continue
            val url = t.str("url") ?: continue
            val lang = t.str("language") ?: "und"
            out += Subtitle(
                id = "$id-$i", url = url, lang = lang, addonName = label, addonLogo = null,
                isStreamProvided = true, label = t.str("label") ?: lang
            )
        }
        return out
    }

    private fun JSONArray?.strings(): List<String> =
        if (this == null) emptyList() else (0 until length()).map { optString(it) }.filter { it.isNotBlank() }

    private fun JSONObject?.strings(): Map<String, String> =
        if (this == null) emptyMap() else keys().asSequence().associateWith { optString(it) }.filterValues { it.isNotBlank() }

    /** Sources of one server start together; the second one waits for the first one's request instead of sending its own. */
    private class Shared(private val server: String, private val http: CinemaHttp) {
        private val lock = Mutex()
        private var key = ""
        private var at = 0L
        private var last: JSONObject? = null

        suspend fun answer(req: CinemaScrapeRequest): JSONObject? {
            if (!Regex("^\\d+$").matches(req.tmdbId)) return null
            val query = buildString {
                append("scraper=").append(server).append("&type=").append(if (req.isMovie) "movie" else "tv").append("&tmdbId=").append(req.tmdbId)
                if (!req.isMovie) append("&season=").append(req.season).append("&episode=").append(req.episode)
            }
            return lock.withLock {
                val now = System.currentTimeMillis()
                // An empty or failed answer is only shared with the other source, not kept for the next try.
                if (key == query && now - at < (if (last == null) 3_000L else KEEP_MS)) return@withLock last
                val answer = http.fetch("$API?$query", emptyMap(), timeoutMs = 27_000)?.takeIf { it.ok }
                last = answer?.let { runCatching { JSONObject(it.text) }.getOrNull() }
                    ?.takeIf { (it.optJSONArray("streams")?.length() ?: 0) > 0 }
                key = query
                at = System.currentTimeMillis()
                last
            }
        }
    }

    companion object {
        private const val API = "https://cinemaos.in/api/app/sources"
        private const val KEEP_MS = 10 * 60_000L

        private const val MOVIEBOX = "MovieBox HD"
        private val isFile = { kind: String -> kind == "mkv" || kind == "mp4" }

        fun all(http: CinemaHttp): Array<CinemaScraper> {
            val neo = Shared("neo", http)
            return arrayOf(
                WebsiteScraper("cinemaos-moviebox-hd", MOVIEBOX, "MovieBox files, one per language, up to 4K", Shared("mb2", http)),
                WebsiteScraper("cinemaos-neo", "Neo", "Neo streams (HLS / DASH, multi-language)", neo) { !isFile(it) },
                WebsiteScraper("cinemaos-neo-files", "Neo Files", "Neo's MKV and MP4 files, up to 4K", neo) { isFile(it) },
            )
        }
    }
}
