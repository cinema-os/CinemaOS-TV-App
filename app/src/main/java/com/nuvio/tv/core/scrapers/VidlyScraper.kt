package com.nuvio.tv.core.scrapers

import android.util.Base64
import com.nuvio.tv.domain.model.LocalScraperResult
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.net.URI

/**
 * Vidly: the title page carries a short-lived token, `/api/sources` answers with an encoded list of HLS links.
 * Its CDN is slow (720p plays, 1080p can buffer), so auto-play uses it only when nothing else answered.
 * Only its default server is asked: the site refuses clients that send many requests (HTTP 429).
 */
class VidlyScraper(private val http: CinemaHttp) : CinemaScraper {
    override val id = "cinemaos-vidly"
    override val name = "CinemaOS · Vidly"
    override val description = "Vidly HLS (films and series, several audio languages)"
    override val budgetMs = 15_000L

    override suspend fun getStreams(req: CinemaScrapeRequest): List<LocalScraperResult> =
        try {
            withTimeoutOrNull(14_000L) { run(req) } ?: emptyList()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            emptyList()
        }

    private suspend fun run(req: CinemaScrapeRequest): List<LocalScraperResult> {
        if (!Regex("^\\d+$").matches(req.tmdbId)) return emptyList()
        val page = if (req.isMovie) "$SITE/movie/${req.tmdbId}" else "$SITE/tv/${req.tmdbId}/${req.season}/${req.episode}"
        val html = http.fetch(page, HEADERS, timeoutMs = 6_000)?.takeIf { it.ok }?.text ?: return emptyList()
        val token = TOKEN.find(html)?.groupValues?.get(1) ?: return emptyList()
        val query = buildString {
            append("kind=").append(if (req.isMovie) "movie" else "tv")
            append("&provider=orbit&t=").append(token).append("&tmdb=").append(req.tmdbId)
            if (!req.isMovie) append("&s=").append(req.season).append("&e=").append(req.episode)
        }
        val list = sources("$SITE/api/sources?$query", page)?.optJSONArray("streams") ?: return emptyList()
        val found = ArrayList<LocalScraperResult>()
        val seen = HashSet<String>()
        for (i in 0 until list.length()) {
            val s = list.optJSONObject(i) ?: continue
            val url = s.str("url")?.takeIf { it.startsWith("http", true) } ?: continue
            // MovieBox files: refused here, and MovieBox is a source of its own.
            if (CinemaHttp.hostOf(url).endsWith("hakunaymatata.com", true) || !seen.add(url)) continue
            val hls = s.str("type")?.contains("mp4", true) != true
            val quality = Regex("(\\d{3,4})").find(s.str("quality").orEmpty())?.groupValues?.get(1)?.plus("p")
                ?: if (s.str("quality").equals("4k", true)) "2160p" else "Auto"
            // Usually not given: the playlist itself lists the audio tracks.
            val language = s.str("language")?.takeIf { it.length > 2 }
            found += LocalScraperResult(
                name = "Vidly · $quality",
                title = listOfNotNull("Vidly", language, quality).joinToString(" · "),
                url = url,
                quality = quality,
                language = language,
                provider = "Vidly",
                type = if (hls) "hls" else "mp4",
                headers = HEADERS
            )
        }
        val playable = parallelUntil<LocalScraperResult, String>(found, 8_000L) { r ->
            r.url.takeIf { if (r.type == "hls") servesVideo(it) else http.isVideo(it, HEADERS, timeoutMs = 5_000) }
        }
        return found.filter { it.url in playable }
    }

    /** HTTP 503 means the site is still looking; it is asked again twice. */
    private suspend fun sources(url: String, page: String): JSONObject? {
        for (attempt in 0..2) {
            if (attempt > 0) delay(1_500L * attempt)
            val r = http.fetch(url, HEADERS + ("Referer" to page), timeoutMs = 6_000, maxBytes = 1024 * 1024) ?: return null
            if (r.ok) return decode(r.text.trim())
            if (r.code != 503) return null
        }
        return null
    }

    /** Follows the playlist to its first segment: some links answer with a picture in place of the video. */
    private suspend fun servesVideo(master: String): Boolean {
        var url = master
        for (level in 0..1) {
            val r = http.fetch(url, HEADERS, timeoutMs = 3_000, maxBytes = 256 * 1024)?.takeIf { it.ok } ?: return false
            val lines = r.text.lineSequence().map { it.trim() }.toList()
            if (lines.none { it.startsWith("#EXTM3U") }) return false
            val base = r.finalUrl.ifEmpty { url }
            val init = lines.firstOrNull { it.startsWith("#EXT-X-MAP") }?.let { MAP_URI.find(it)?.groupValues?.get(1) }
            val next = init ?: lines.firstOrNull { it.isNotEmpty() && !it.startsWith("#") } ?: return false
            url = runCatching { URI(base).resolve(next).toString() }.getOrNull() ?: return false
            if (lines.any { it.startsWith("#EXT-X-STREAM-INF") }) continue
            // Encrypted segments cannot be recognised from their first bytes.
            val sealed = lines.any { it.startsWith("#EXT-X-KEY") && !it.contains("METHOD=NONE") }
            val segment = http.fetch(url, HEADERS, timeoutMs = 4_000, maxBytes = 400)?.takeIf { it.ok } ?: return false
            return (sealed && init == null) || isMedia(segment.body)
        }
        return false
    }

    private fun isMedia(b: ByteArray): Boolean {
        if (b.size > 188 && b[0] == SYNC && b[188] == SYNC) return true
        if (b.size < 8) return false
        return String(b, 4, 4, Charsets.ISO_8859_1) in setOf("ftyp", "styp", "moof", "sidx", "moov")
    }

    private companion object {
        const val SITE = "https://vidly.pro"
        const val SYNC = 0x47.toByte()
        val TOKEN = Regex("""\\?"token\\?"\s*:\s*\\?"([a-z0-9]+\.[A-Za-z0-9_-]{16,})""", RegexOption.IGNORE_CASE)
        val MAP_URI = Regex("URI=\"([^\"]+)\"")
        val HEADERS = mapOf(
            "Referer" to "$SITE/",
            "Origin" to SITE,
            "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36"
        )
        const val SECRET = "vY7#qL2!mZ9@wK4\$"

        /** `v1.` + base64url(12-byte salt + data), XORed with the sfc32 stream the site's own player uses. */
        fun decode(sealed: String): JSONObject? = runCatching {
            if (!sealed.startsWith("v1.")) return@runCatching JSONObject(sealed)
            val b64 = sealed.substring(3).replace('-', '+').replace('_', '/')
            val raw = Base64.decode(b64 + "=".repeat((4 - b64.length % 4) % 4), Base64.DEFAULT)
            val keys = IntArray(4) { k ->
                var n = 0x811c9dc5.toInt() xor (0x9e3779b9.toInt() * k)
                for (c in SECRET) n = (n xor c.code) * 0x1000193
                for (i in 0 until 12) n = (n xor (raw[i].toInt() and 255)) * 0x1000193
                n
            }
            var (a, b, c, d) = keys
            var word = 0
            val out = ByteArray(raw.size - 12)
            for (i in out.indices) {
                if (i and 3 == 0) {
                    d += 1
                    word = a + b + d
                    a = b xor (b ushr 9)
                    b = c + (c shl 3)
                    c = ((c shl 21) or (c ushr 11)) + word
                }
                out[i] = (raw[i + 12].toInt() xor (word ushr ((i and 3) * 8))).toByte()
            }
            JSONObject(String(out, Charsets.UTF_8))
        }.getOrNull()
    }
}
