package com.nuvio.tv.core.scrapers

import com.nuvio.tv.domain.model.LocalScraperResult
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/**
 * StreamHub (streamhub.treamz.me): a public Stremio addon asked by IMDb id. It searches about twenty sites and answers in
 * around ten seconds with HLS and MP4 links up to 4K: English and Hindi, and German, French, Russian and Ukrainian dubs.
 * Its links run through its own servers and need no headers.
 */
class StreamHubScraper(private val http: CinemaHttp) : CinemaScraper {
    override val id = "cinemaos-streamhub"
    override val name = "CinemaOS · StreamHub"
    override val description = "StreamHub HLS / MP4 (many sites, several dubs, up to 4K)"
    override val budgetMs = 25_000L

    override suspend fun getStreams(req: CinemaScrapeRequest): List<LocalScraperResult> =
        try {
            withTimeoutOrNull(24_000L) { run(req) } ?: emptyList()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            emptyList()
        }

    private suspend fun run(req: CinemaScrapeRequest): List<LocalScraperResult> {
        if (!Regex("^\\d+$").matches(req.tmdbId)) return emptyList()
        val imdb = http.tmdbBrief(if (req.isMovie) "movie" else "tv", req.tmdbId).imdbId
        if (!Regex("^tt\\d+$").matches(imdb)) return emptyList()
        val path = if (req.isMovie) "movie/$imdb" else "series/$imdb:${req.season}:${req.episode}"
        val streams = http.json("$BASE/stream/$path.json", timeoutMs = 20_000)?.optJSONArray("streams") ?: return emptyList()
        return (0 until streams.length()).mapNotNull { streams.optJSONObject(it) }.mapNotNull(::result).distinctBy { it.url }
    }

    private fun result(s: JSONObject): LocalScraperResult? {
        val url = s.str("url")?.takeIf { it.startsWith("https://", true) } ?: return null
        val site = s.str("name") ?: return null
        val about = (s.str("title") ?: s.str("description")).orEmpty().replace(Regex("\\s*\\n\\s*"), " · ")
        val text = "$site · $about"
        val quality = Regex("(?<!\\d)(2160|1440|1080|720|480|360)p").find(text)?.value ?: "Auto"
        val language = LANGUAGES.filter { (mark, _) -> mark.containsMatchIn(text) }.map { it.second }.distinct()
            .joinToString(", ").ifEmpty { null }
        val request = s.optJSONObject("behaviorHints")?.optJSONObject("proxyHeaders")?.optJSONObject("request")
        return LocalScraperResult(
            name = "StreamHub · ${site.substringBefore(" · ")} · $quality",
            title = listOfNotNull(text, language?.takeIf { !text.contains(it, true) }).joinToString(" · "),
            url = url,
            quality = quality,
            language = language,
            provider = "StreamHub",
            // Its /play/ links carry no file name; they are HLS like the rest.
            type = if (Regex("\\.(mp4|mkv)(\\?|$)", RegexOption.IGNORE_CASE).containsMatchIn(url)) "mp4" else "hls",
            headers = buildMap { request?.let { r -> r.keys().forEach { put(it, r.optString(it)) } } }
        )
    }

    private companion object {
        const val BASE = "https://streamhub.treamz.me"
        const val UKRAINIAN_SITES = "AnimeON|UAKino|UASerials|UAFlix|Eneyida|UAFilm|Kinotron|AniTube|AnimeUA"
        val LANGUAGES = listOf(
            Regex("\\bEnglish\\b", RegexOption.IGNORE_CASE) to "English",
            Regex("\\bHindi\\b", RegexOption.IGNORE_CASE) to "Hindi",
            Regex("Deutsch") to "German",
            Regex("Français|^Flemmix") to "French",
            Regex("^(?:HDRezka|HDVB|Collaps|Kodik)\\b") to "Russian",
            Regex("^(?:$UKRAINIAN_SITES)\\b") to "Ukrainian",
        )
    }
}
