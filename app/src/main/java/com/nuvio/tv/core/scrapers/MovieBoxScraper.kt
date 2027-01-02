package com.nuvio.tv.core.scrapers

import android.util.Base64
import com.nuvio.tv.domain.model.LocalScraperResult
import com.nuvio.tv.domain.model.Subtitle
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * MovieBox through its anonymous visitor client (the one Cinemaos_Next_Backend/lib/moviebox-api23.ts uses): a signed
 * request (HMAC-MD5) to one host with a visitor token the service hands out, then play-info per language (original +
 * dubs, concurrently) and per-link captions. The older client this replaced only gets placeholder videos now. Many
 * popular films come back as 15 minute previews; those are dropped.
 */
class MovieBoxScraper(private val http: CinemaHttp) : CinemaScraper {
    override val id = "cinemaos-moviebox"
    override val name = "CinemaOS · MovieBox"
    override val description = "MovieBox streams (MP4 / DASH, multi-language)"
    override val budgetMs = 26_000L

    private class MbStream(
        val url: String,
        val format: String,
        val quality: String,
        val qualityNum: Int,
        val language: String,
        val headers: Map<String, String>,
        val cdnThrottled: Boolean,
        val subjectId: String? = null,
        val streamId: String = "",
        val sizeBytes: Long = 0L,
        val durationSec: Int = 0
    )

    private class Cap(val url: String, val label: String)
    private class Subj(val id: String, val lang: String)

    private val deviceId = (1..32).map { "0123456789abcdef"[kotlin.random.Random.nextInt(16)] }.joinToString("")
    private val clientInfo = """{"package_name":"com.community.oneroom","version_name":"4.0.03.1028.03","version_code":50020120,"os":"android","os_version":"13","install_ch":"ps","install_store":"ps","device_id":"$deviceId","gaid":"${java.util.UUID.randomUUID()}","brand":"samsung","model":"SM-A042F","system_language":"in","net":"NETWORK_4G","region":"ID","timezone":"Asia/Makassar","sp_code":"51001","X-Child-UID":"","X-Client-Build":"$CLIENT_BUILD","X-Play-Mode":"1","X-Idle-Data":"1","X-Family-Mode":"1","X-Content-Mode":"0"}"""

    @Volatile private var cachedToken: String? = null
    private val tokenLock = Mutex()
    @Volatile private var pausedUntil = 0L
    private val resultCache = ConcurrentHashMap<String, Pair<Long, List<LocalScraperResult>>>()

    // ---- signing -------------------------------------------------------------------------------

    private fun md5Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("MD5").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun md5Hex(s: String) = md5Hex(s.toByteArray(Charsets.UTF_8))

    /** The service checks the query in alphabetical order. */
    private fun sortedQuery(path: String): String {
        val q = path.indexOf('?')
        return if (q < 0) path else path.substring(0, q) + "?" + path.substring(q + 1).split('&').sorted().joinToString("&")
    }

    private fun signature(method: String, path: String, body: String?, ts: Long): String {
        val message = if (body == null) {
            "$method\n\n\n\n$ts\n\n$path"
        } else {
            "$method\n\n$JSON_TYPE\n${body.toByteArray(Charsets.UTF_8).size}\n$ts\n${md5Hex(body)}\n$path"
        }
        val mac = Mac.getInstance("HmacMD5")
        mac.init(SecretKeySpec(SIGNING_KEY, "HmacMD5"))
        return "$ts|2|" + Base64.encodeToString(mac.doFinal(message.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
    }

    /** The signature also covers an Accept header, so none may be sent. */
    private fun buildHeaders(method: String, path: String, body: String?, token: String?): Map<String, String> {
        val ts = System.currentTimeMillis()
        val h = LinkedHashMap<String, String>()
        h["User-Agent"] = APP_UA
        h["X-Play-Mode"] = "1"
        h["X-Idle-Data"] = "1"
        h["X-Family-Mode"] = "1"
        h["X-Content-Mode"] = "0"
        h["X-Client-Info"] = clientInfo
        h["X-Client-Status"] = if (token == null) "0" else "1"
        h["X-Child-UID"] = ""
        h["X-Client-Build"] = CLIENT_BUILD
        h["x-tr-signature"] = signature(method, path, body, ts)
        h["X-Client-Token"] = "$ts," + md5Hex(ts.toString().reversed())
        if (token != null) h["Authorization"] = "Bearer $token"
        if (body != null) h["Content-Type"] = JSON_TYPE
        return h
    }

    // ---- token ---------------------------------------------------------------------------------

    private fun jwtExpiry(token: String): Long = try {
        JSONObject(b64UrlDecode(token.split('.')[1])).optLong("exp", 0) * 1000
    } catch (e: Exception) {
        0L
    }

    private fun tokenValid(t: String?) = !t.isNullOrEmpty() && jwtExpiry(t) > System.currentTimeMillis() + 60_000

    private suspend fun getToken(): String? {
        if (tokenValid(cachedToken)) return cachedToken
        return tokenLock.withLock {
            if (tokenValid(cachedToken)) return@withLock cachedToken
            if (isPaused()) return@withLock null
            val path = "$API/bottom-tab"
            val res = http.fetch(HOST + path, buildHeaders("GET", path, null, null), timeoutMs = 6_000, maxBytes = 1)
                ?: return@withLock null
            pauseIfRefused(res.code)
            val token = Regex("\"token\"\\s*:\\s*\"([^\"]+)\"").find(res.header("x-user"))?.groupValues?.get(1)
            if (!tokenValid(token)) return@withLock null
            cachedToken = token
            token
        }
    }

    private fun isPaused() = System.currentTimeMillis() < pausedUntil

    /** Refused or rate limited here: leave the service alone for a while instead of asking for every title. */
    private fun pauseIfRefused(code: Int) {
        if (code in REFUSED) pausedUntil = System.currentTimeMillis() + PAUSE_MS
    }

    // ---- request -------------------------------------------------------------------------------

    private suspend fun call(path: String, body: String? = null): JSONObject? {
        val method = if (body == null) "GET" else "POST"
        val signedPath = sortedQuery(path)
        for (attempt in 0 until 2) {
            if (isPaused()) return null
            val token = getToken() ?: return null
            val res = http.fetch(
                HOST + signedPath,
                buildHeaders(method, signedPath, body, token),
                method = method,
                body = body,
                timeoutMs = 7_000
            ) ?: continue
            if (res.code == 401) {
                if (cachedToken == token) cachedToken = null
                continue
            }
            pauseIfRefused(res.code)
            if (res.code != 200) return null
            val json = runCatching { JSONObject(res.text.trim()) }.getOrNull() ?: return null
            return json.takeIf { it.optInt("code", -1) == 0 }
        }
        return null
    }

    // ---- stream helpers ------------------------------------------------------------------------

    /** Placeholder videos, and the 15 minute previews most popular films are limited to. */
    private fun isBrokenUrl(u: String) =
        u.contains("b164fbfb43477929") || u.contains("macdn.aoneroom.com/other/") || u.contains("/preview/")

    private fun realStreamUrl(rawUrl: String, signCookie: String?): String {
        val cookie = signCookie?.trim()?.removeSuffix(";").orEmpty()
        if (cookie.isNotEmpty()) {
            if (cookie.contains("urlprefix=")) {
                runCatching {
                    val decoded = b64UrlDecode(cookie.split("urlprefix=")[1].split(";")[0].split(":sign=")[0]).trim()
                    if (decoded.startsWith("http")) return (if (decoded.endsWith("/")) decoded else "$decoded/") + "index.mpd"
                }
            }
            if (cookie.contains("CloudFront-Policy=")) {
                runCatching {
                    val b64 = cookie.split("CloudFront-Policy=")[1].split(";")[0].replace('-', '+').replace('_', '/').replace('~', '=')
                    val policy = JSONObject(String(Base64.decode(padB64(b64), Base64.DEFAULT), Charsets.UTF_8))
                    val resource = policy.optJSONArray("Statement")?.optJSONObject(0)?.str("Resource")
                    if (resource != null && resource.startsWith("http")) {
                        val star = resource.lastIndexOf('*')
                        val base = resource.substring(0, if (star < 0) resource.length - 1 else star)
                        return (if (base.endsWith("/")) base else "$base/") + "index.mpd"
                    }
                }
            }
        }
        return rawUrl
    }

    private fun padB64(s: String): String {
        var b = s
        while (b.length % 4 != 0) b += "="
        return b
    }

    private fun b64UrlDecode(s: String): String =
        String(Base64.decode(padB64(s.replace('-', '+').replace('_', '/')), Base64.DEFAULT), Charsets.UTF_8)

    private fun formatOf(url: String, declared: String? = null): String {
        val d = declared.orEmpty().uppercase()
        if (d == "DASH") return "dash"
        if (d == "HLS") return "hls"
        if (Regex("\\.mpd(\\?|$)|/dash/").containsMatchIn(url)) return "dash"
        if (Regex("\\.m3u8(\\?|$)").containsMatchIn(url)) return "hls"
        return "mp4"
    }

    private fun qualityNum(r: String): Int = r.replace(Regex("\\D"), "").toIntOrNull() ?: 0

    private fun JSONObject.anyStr(name: String): String = if (isNull(name)) "" else opt(name).toString()

    // ---- search --------------------------------------------------------------------------------

    private fun norm(s: String) = s.lowercase().replace(Regex("[^a-z0-9]+"), "")
    private fun stripTags(t: String) =
        norm(t.replace(Regex("\\[[^\\]]*\\]"), " ").replace(Regex("\\bS\\d+(\\s*-\\s*S?\\d+)?\\b", RegexOption.IGNORE_CASE), " "))

    private suspend fun findSubject(title: String, year: String, type: String, season: Int, episode: Int): JSONObject? {
        val body = """{"page":1,"perPage":20,"keyword":${JSONObject.quote(title)},"tabId":""}"""
        val r = call("$API/search/v2", body = body)
        val results = r?.optJSONObject("data")?.optJSONArray("results") ?: JSONArray()
        val subjects = ArrayList<JSONObject>()
        for (i in 0 until results.length()) {
            val subs = results.optJSONObject(i)?.optJSONArray("subjects") ?: continue
            for (j in 0 until subs.length()) subs.optJSONObject(j)?.let { subjects += it }
        }
        if (type == "tv") {
            val base = norm(title)
            val byId = LinkedHashMap<String, JSONObject>()
            for (s in subjects) {
                if (s.optInt("subjectType") != 2 || stripTags(s.str("title").orEmpty()) != base) continue
                val sid = s.anyStr("subjectId")
                val prev = byId[sid]
                if (prev == null || (prev.str("title").orEmpty().contains('[') && !s.str("title").orEmpty().contains('['))) byId[sid] = s
            }
            val ordered = byId.values.sortedBy { if (it.str("title").orEmpty().contains('[')) 1 else 0 }
            val checks = coroutineScope {
                ordered.take(5).map { cand ->
                    async {
                        val si = call("$API/season-info?subjectId=${cand.anyStr("subjectId")}")
                        val seasons = si?.optJSONObject("data")?.optJSONArray("seasons")
                        var hit = false
                        if (seasons != null) for (k in 0 until seasons.length()) {
                            val x = seasons.optJSONObject(k) ?: continue
                            if (x.optInt("se", -1) == season && x.optInt("maxEp", 0) >= episode) hit = true
                        }
                        hit
                    }
                }.awaitAll()
            }
            val hitIdx = checks.indexOf(true)
            if (hitIdx >= 0) return ordered[hitIdx]
        }
        val want = if (type == "movie") 1 else 2
        var best: JSONObject? = null
        var bestScore = 0
        for (s in subjects) {
            if (s.optInt("subjectType") != want) continue
            val t = norm(s.str("title").orEmpty())
            val y = s.str("year") ?: s.str("releaseDate").orEmpty().take(4)
            var score = 0
            if (t == norm(title)) score += 50
            else if (t.contains(norm(title)) || norm(title).contains(t)) score += 15
            if (year.isNotEmpty() && y.isNotEmpty() && year == y) score += 35
            if (score > bestScore) {
                bestScore = score
                best = s
            }
        }
        return if (bestScore >= 40) best else null
    }

    // ---- resourceDetectors ---------------------------------------------------------------------

    private fun detectorStreams(detectors: JSONArray?, type: String, season: Int, episode: Int, language: String): List<MbStream> {
        val out = ArrayList<MbStream>()
        if (detectors == null) return out
        for (i in 0 until detectors.length()) {
            val list = detectors.optJSONObject(i)?.optJSONArray("resolutionList") ?: continue
            for (j in 0 until list.length()) {
                val v = list.optJSONObject(j) ?: continue
                val url = v.str("resourceLink").orEmpty()
                if (url.isEmpty() || url.startsWith("magnet:") || isBrokenUrl(url)) continue
                if (type == "tv") {
                    val vs = if (v.isNull("se")) null else v.optInt("se")
                    val ve = if (v.isNull("ep")) null else v.optInt("ep")
                    if (vs != null && ve != null && (vs != season || ve != episode)) continue
                }
                val n = qualityNum(v.anyStr("resolution"))
                out += MbStream(url, formatOf(url), if (n > 0) "${n}p" else "Auto", n, language, mapOf("User-Agent" to APP_UA), false)
            }
        }
        return out
    }

    // ---- subtitles -----------------------------------------------------------------------------

    private suspend fun getSubtitles(subjectId: String, streamId: String): List<Cap> {
        val rs = coroutineScope {
            listOf(
                async { call("$API/get-stream-captions?subjectId=$subjectId&streamId=$streamId") },
                async { call("$API/get-ext-captions?subjectId=$subjectId&resourceId=$streamId&episode=0") }
            ).awaitAll()
        }
        val out = ArrayList<Cap>()
        val seen = HashSet<String>()
        for (r in rs) {
            val caps = r?.optJSONObject("data")?.optJSONArray("extCaptions") ?: continue
            for (i in 0 until caps.length()) {
                val cap = caps.optJSONObject(i) ?: continue
                val url = cap.str("url") ?: continue
                if (!seen.add(url)) continue
                out += Cap(url, cap.str("lanName") ?: cap.str("language") ?: cap.str("lan") ?: "Subtitle")
            }
        }
        return out
    }

    // ---- main ----------------------------------------------------------------------------------

    override suspend fun getStreams(req: CinemaScrapeRequest): List<LocalScraperResult> {
        val type = if (req.isMovie) "movie" else "tv"
        val cacheKey = "$type:${req.tmdbId}:${req.season}:${req.episode}"
        resultCache[cacheKey]?.let { if (System.currentTimeMillis() - it.first < 600_000) return it.second }

        val brief = coroutineScope {
            // warm the (mutex-guarded) token while TMDB resolves
            val tok = async { getToken() }
            val b = async { http.tmdbBrief(type, req.tmdbId) }
            tok.await()
            b.await()
        }
        if (brief.title.isEmpty()) return emptyList()
        val subject = findSubject(brief.title, brief.year, type, req.season, req.episode) ?: return emptyList()
        val subjectId = subject.anyStr("subjectId")

        val detail = call("$API/get?subjectId=$subjectId&se=${if (req.isMovie) 0 else req.season}")
        val d = detail?.optJSONObject("data")
        var originalLang = "Original"
        val subjects = ArrayList<Subj>()
        val dubs = d?.optJSONArray("dubs")
        if (dubs != null) for (i in 0 until dubs.length()) {
            val dub = dubs.optJSONObject(i) ?: continue
            if (dub.optInt("type") == 1) continue // the same audio with burned-in subtitles
            if (dub.anyStr("subjectId") == subjectId) originalLang = dub.str("lanName") ?: "Original"
            else subjects += Subj(dub.anyStr("subjectId"), dub.str("lanName") ?: "")
        }
        subjects.add(0, Subj(subjectId, originalLang))

        val se = if (type == "tv") req.season else 0
        val ep = if (type == "tv") req.episode else 0
        val streams = java.util.Collections.synchronizedList(ArrayList<MbStream>())
        streams.addAll(detectorStreams(d?.optJSONArray("resourceDetectors"), type, req.season, req.episode, originalLang))
        val captions = java.util.Collections.synchronizedList(ArrayList<Cap>())
        val pushCaps: (JSONArray?, JSONArray?) -> Unit = { a, b ->
            for (list in listOf(a, b)) {
                if (list != null) for (i in 0 until list.length()) {
                    val cap = list.optJSONObject(i) ?: continue
                    val url = cap.str("url") ?: cap.str("file") ?: continue
                    captions += Cap(url, cap.str("lanName") ?: cap.str("language") ?: cap.str("name") ?: "Unknown")
                }
            }
        }

        val needed = minOf(subjects.size, maxOf(2, (subjects.size + 1) / 2))
        // wait for the original + most dubs; one hung dub host must not hold the whole result
        parallelUntil<Int, Int>(
            items = subjects.indices.toList(),
            timeoutMs = 16_000,
            enough = { got -> got.size >= needed && (0 in got || streams.isNotEmpty()) }
        ) { idx ->
            withTimeoutOrNull(14_000) {
                try {
                    coroutineScope {
                        // The title's plain MP4s, as a backup; one language is enough.
                        if (idx == 0) launch { scrapeFiles(subjects[idx], type, se, ep, streams) }
                        scrapeSubject(subjects[idx], type, se, ep, streams, pushCaps)
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // a failed language only drops that language
                }
            }
            idx
        }

        // a dub that resolved to the original's file is not a real language version
        val snapshot = synchronized(streams) { streams.toList() }
        val origUrls = snapshot.filter { it.subjectId == subjectId || it.subjectId == null }.map { it.url.substringBefore('?') }.toHashSet()
        val runtimeMin = tmdbRuntimeMinutes(type, req.tmdbId)
        val filtered = snapshot
            .filter { !isTruncated(it, runtimeMin) }
            .filter { !(it.subjectId != null && it.subjectId != subjectId && it.url.substringBefore('?') in origUrls) }
            .sortedWith(compareBy<MbStream> { it.cdnThrottled }.thenByDescending { it.qualityNum })

        // Per-link subtitles (first few unique links only), bounded so they never delay playback by more than a moment.
        val capByUrl = HashMap<String, List<Cap>>()
        val seenRef = HashSet<String>()
        val refs = filtered.filter { it.subjectId != null && it.streamId.isNotEmpty() && seenRef.add(it.subjectId + "|" + it.streamId) }
        withTimeoutOrNull(4_000) {
            coroutineScope {
                refs.take(4).map { st ->
                    async {
                        val caps = runCatching { getSubtitles(st.subjectId!!, st.streamId) }.getOrDefault(emptyList())
                        synchronized(capByUrl) {
                            filtered.forEach { x ->
                                if (x.subjectId == st.subjectId && x.streamId == st.streamId) capByUrl[x.url + "|" + x.streamId] = caps
                            }
                        }
                    }
                }.awaitAll()
            }
        }

        val shared = synchronized(captions) { captions.toList() }.map { Subtitle(it.url, it.url, it.label, "MovieBox", null, true) }
        val seenKeys = HashSet<String>()
        val out = filtered
            .filter { seenKeys.add(it.url + "|" + it.quality + "|" + it.language) }
            .map { st ->
                val own = (synchronized(capByUrl) { capByUrl[st.url + "|" + st.streamId] } ?: emptyList())
                    .map { Subtitle(it.url, it.url, it.label, "MovieBox", null, true) }
                LocalScraperResult(
                    name = "${st.quality} · ${st.format.uppercase()}",
                    title = "MovieBox · ${st.quality} · ${st.language}",
                    url = st.url,
                    quality = st.quality,
                    language = com.nuvio.tv.core.player.StreamLanguage.normalisedLabel(st.language) ?: st.language,
                    provider = "MovieBox",
                    type = st.format,
                    headers = st.headers,
                    subtitles = if (own.isNotEmpty()) own else shared
                )
            }
        if (out.isNotEmpty()) resultCache[cacheKey] = System.currentTimeMillis() to out
        return out
    }

    /** TMDB runtime in minutes (movie runtime / first episode_run_time), or 0 when unknown. */
    private suspend fun tmdbRuntimeMinutes(type: String, tmdbId: String): Int {
        val d = http.tmdbDetails(type, tmdbId) ?: return 0
        val movie = d.optInt("runtime", 0)
        if (movie > 0) return movie
        val arr = d.optJSONArray("episode_run_time")
        if (arr != null && arr.length() > 0) return arr.optInt(0, 0)
        return 0
    }

    /**
     * Half-episode dubs (11 min files of a 22 min episode): drop files whose duration, or failing that their size,
     * implies less than 60% of the TMDB runtime. Without runtime / duration / size nothing is dropped.
     */
    private fun isTruncated(st: MbStream, runtimeMin: Int): Boolean {
        if (runtimeMin <= 0) return false
        val expectedSec = runtimeMin * 60.0
        if (st.durationSec > 0) return st.durationSec < expectedSec * 0.6
        if (st.sizeBytes > 0 && st.qualityNum > 0 && st.format != "dash") {
            val mbps = when {
                st.qualityNum >= 1080 -> 2.5
                st.qualityNum >= 720 -> 1.5
                st.qualityNum >= 480 -> 0.8
                else -> 0.5
            }
            val expectedBytes = expectedSec * mbps * 1_000_000 / 8.0
            return st.sizeBytes < expectedBytes * 0.6
        }
        return false
    }

    private suspend fun scrapeSubject(
        s: Subj,
        type: String,
        se: Int,
        ep: Int,
        streams: MutableList<MbStream>,
        pushCaps: (JSONArray?, JSONArray?) -> Unit
    ) {
        val language = s.lang.ifEmpty { "Original" }
        val data = call("$API/play-info?subjectId=${s.id}&se=$se&ep=$ep")?.optJSONObject("data")
        val list = data?.optJSONArray("streams")
        if (list != null) for (i in 0 until list.length()) {
            val st = list.optJSONObject(i) ?: continue
            val url = realStreamUrl(st.str("url").orEmpty(), st.str("signCookie"))
            if (url.isEmpty() || url.startsWith("magnet:") || isBrokenUrl(url)) continue
            val cookie = st.str("signCookie")?.trim()?.removeSuffix(";").orEmpty()
            val headers = LinkedHashMap<String, String>()
            headers["User-Agent"] = APP_UA
            if (cookie.isNotEmpty()) headers[st.str("signHeaderKey") ?: "Cookie"] = cookie
            for (q in (st.str("resolutions") ?: "Auto").split(',')) {
                val n = qualityNum(q)
                streams += MbStream(
                    url, formatOf(url, st.str("format")), if (n > 0) "${n}p" else "Auto", n, language, headers,
                    data.optInt("cdnThrottleLevel") == 1, s.id, st.anyStr("id"),
                    st.optString("size").toLongOrNull() ?: 0L, st.optInt("duration", 0)
                )
            }
        }
        pushCaps(data?.optJSONArray("captions"), data?.optJSONArray("extCaptions"))
    }

    /** Direct files. Members-only ones are listed without a link and are skipped. */
    private suspend fun scrapeFiles(s: Subj, type: String, se: Int, ep: Int, streams: MutableList<MbStream>) {
        val range = if (type == "tv") "&se=$se&epFrom=$ep&epTo=$ep" else ""
        val list = call(
            "$API/resource/v2?subjectId=${s.id}&page=1&perPage=20&all=0&startPosition=1&endPosition=1&pagerMode=2&resolution=0$range"
        )?.optJSONObject("data")?.optJSONArray("list") ?: return
        for (i in 0 until list.length()) {
            val x = list.optJSONObject(i) ?: continue
            val url = x.str("resourceLink").orEmpty()
            if (!url.startsWith("http") || isBrokenUrl(url)) continue
            if (type == "tv" && (x.optInt("se") != se || x.optInt("ep") != ep)) continue
            val n = x.optInt("resolution")
            streams += MbStream(
                url, formatOf(url), if (n > 0) "${n}p" else "Auto", n, s.lang.ifEmpty { "Original" },
                mapOf("User-Agent" to APP_UA), false, s.id, x.anyStr("resourceId"),
                x.optString("size").toLongOrNull() ?: 0L, x.optInt("duration", 0)
            )
        }
    }

    private companion object {
        const val HOST = "https://api6.aoneroom.com"
        const val API = "/wefeed-mobile-bff/subject-api"
        const val JSON_TYPE = "application/json; charset=utf-8"
        const val CLIENT_BUILD = "1790295177794474333.92ad605f984e2282577d315f9a675bb2"
        const val APP_UA = "com.community.mbox.in/90020126 (Linux; U; Android 13; in_ID; SM-A042F; Build/TP1A.220624.014; Cronet/151.0.7922.83)"
        const val PAUSE_MS = 30 * 60_000L
        val REFUSED = setOf(403, 406, 407, 429, 441)
        val SIGNING_KEY: ByteArray = "efa891974eecd3148df63aa611602defd101259ba521022c57ae0566bd8e"
            .chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    }
}
