package com.nuvio.tv.core.cinemaos.account

import android.content.Context
import android.util.Log
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.core.tmdb.TmdbService
import com.nuvio.tv.data.local.LibraryPreferences
import com.nuvio.tv.data.local.WatchProgressPreferences
import com.nuvio.tv.data.local.WatchedItemsPreferences
import com.nuvio.tv.domain.model.LibraryEntryInput
import com.nuvio.tv.domain.model.PosterShape
import com.nuvio.tv.domain.model.SavedLibraryItem
import com.nuvio.tv.domain.model.WatchProgress
import com.nuvio.tv.domain.model.WatchedItem
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Syncs Continue Watching and Library with the CinemaOS website (Bearer Firebase ID token).
 * Ported from the website client (Cinemaos-V3):
 *  - lib/services/continue-watching-service.ts  (watch history)
 *  - lib/services/watchlist-service.ts          (watchlist)
 *  - lib/services/storage.ts                    (persistent write queue)
 *  - lib/services/authenticated-fetch.ts        (Bearer token)
 *
 * Id mapping: the site uses TMDB ids (anime: the site's own anime id); the app keys content by
 * IMDb id ("tt..."), "tmdb:<id>" as fallback, and "anime:<id>" for site anime rows.
 * Pulls write to the preference stores directly so they never echo back to the site.
 * Everything is a no-op while signed out.
 *
 * Profiles: the site has no profiles, so every pushed row carries a client-side marker that
 * the phone app shares (see [CinemaOsProfileMarker]). Pulls import only rows whose marker
 * matches the active profile, into that profile's own stores; unmarked rows belong to profile 1.
 */
@Singleton
class CinemaOsSyncService @Inject constructor(
    @ApplicationContext context: Context,
    private val account: CinemaOsAccountManager,
    private val httpClient: OkHttpClient,
    private val tmdbService: TmdbService,
    private val watchProgressPreferences: WatchProgressPreferences,
    private val watchedItemsPreferences: WatchedItemsPreferences,
    private val libraryPreferences: LibraryPreferences,
    private val profileManager: ProfileManager
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pullMutex = Mutex()
    private val flushMutex = Mutex()
    private val json = "application/json".toMediaType()
    private val prefs = context.getSharedPreferences("cinemaos_sync", Context.MODE_PRIVATE)
    private val lastPushAt = ConcurrentHashMap<String, Long>()
    private val pendingPush = ConcurrentHashMap<String, WatchProgress>()

    private val _lastSyncedAt = MutableStateFlow(prefs.getLong(K_LAST_SYNC, 0L))
    val lastSyncedAt: StateFlow<Long> = _lastSyncedAt.asStateFlow()
    private val _isSyncing = MutableStateFlow(false)
    val isSyncing: StateFlow<Boolean> = _isSyncing.asStateFlow()

    /** Pulls on app start (if signed in) and whenever a user signs in; then every 10 min while the app lives. */
    fun start() {
        scope.launch {
            account.session.map { it?.uid }.distinctUntilChanged().collect { uid ->
                // Progress still waiting to be sent belongs to the account that was signed in.
                pendingPush.clear()
                lastPushAt.clear()
                rememberAccount(uid)
                if (uid != null) pullAll()
            }
        }
        // Switching profile: fill the new profile's stores from its own rows.
        scope.launch {
            profileManager.activeProfileId.drop(1).distinctUntilChanged().collect {
                if (account.isSignedIn) pullAll()
            }
        }
        scope.launch {
            while (true) {
                delay(PERIODIC_SYNC_MS)
                if (account.isSignedIn) pullAll()
            }
        }
    }

    /** After signing out, only what is saved from then on belongs to whoever signs in next. */
    private fun rememberAccount(uid: String?) {
        val last = prefs.getString(K_LAST_UID, null)
        if (last == uid) return
        val edit = prefs.edit()
        if (last != null) {
            edit.putLong(K_SIGNED_OUT_AT, System.currentTimeMillis())
            for (pid in 1..ProfileManager.MAX_PROFILES) {
                edit.remove(syncedKey(K_LOCAL_UPLOADED, pid)).remove(syncedKey(K_CLEAR_HISTORY_AT, pid))
            }
        }
        if (uid == null) edit.remove(K_LAST_UID) else edit.putString(K_LAST_UID, uid)
        edit.apply()
    }

    fun pullNow() {
        scope.launch { pullAll() }
    }

    /** Mirrors the website's visibility re-sync: pull only if the last sync is older than [maxAgeMs]. */
    fun onAppResumed(maxAgeMs: Long = RESUME_SYNC_MAX_AGE_MS) {
        if (!account.isSignedIn) return
        if (System.currentTimeMillis() - _lastSyncedAt.value < maxAgeMs) return
        pullNow()
    }

    /**
     * Mirrors getMediaWatchPosition(maxAgeMs, timeoutMs): refresh from cloud before resume when the
     * cache is older than [maxAgeMs], but never block longer than [timeoutMs].
     */
    suspend fun refreshHistoryIfStale(maxAgeMs: Long = 30_000L, timeoutMs: Long = 2_500L) {
        if (!account.isSignedIn) return
        if (System.currentTimeMillis() - _lastSyncedAt.value <= maxAgeMs) return
        kotlinx.coroutines.withTimeoutOrNull(timeoutMs) { pullAll() }
    }

    /** "Sync now" button: flush pending writes, then pull. Suspends until done. */
    suspend fun syncNow() {
        if (!account.isSignedIn) return
        pullAll()
    }

    /** Mirrors forceCloudSync: pullAll() = writeQueue.flush() + syncWatchHistoryFromCloud + syncWatchlistFromCloud. */
    private suspend fun pullAll() = pullMutex.withLock {
        _isSyncing.value = true
        try {
            flushQueue()
            val pid = profileManager.activeProfileId.value
            val view = runCatching { if (finishHistoryClear(pid)) pullHistory(pid) else null }
                .onFailure { Log.w(TAG, "history pull failed", it) }
            val b = runCatching { pullWatchlist(pid) }.onFailure { Log.w(TAG, "watchlist pull failed", it) }.isSuccess
            view.getOrNull()?.takeIf { b }?.let { loaded ->
                runCatching { uploadLocalData(loaded, pid) }.onFailure { Log.w(TAG, "upload of saved data failed", it) }
            }
            if (view.isSuccess || b) {
                val now = System.currentTimeMillis()
                prefs.edit().putLong(K_LAST_SYNC, now).apply()
                _lastSyncedAt.value = now
            }
        } finally {
            _isSyncing.value = false
        }
    }

    // ---- Doc ids (mirror buildDocId in both website services) ----

    /** Mirrors continue-watching-service buildDocId: season/episode suffix only when truthy (non-zero). */
    private fun historyDocId(uid: String, mediaType: String, mediaId: String, season: Int?, episode: Int?) =
        "${uid}_${mediaType}_${mediaId}" +
            (if (season != null && season != 0) "_s$season" else "") +
            (if (episode != null && episode != 0) "_e$episode" else "")

    /** Mirrors watchlist-service buildDocId. */
    private fun watchlistDocId(uid: String, movieType: String, mediaId: String) = "${uid}_${movieType}_$mediaId"

    // ---- Pull: mirrors syncWatchHistoryFromCloud ----

    private suspend fun pullHistory(pid: Int): HistoryView? {
        val uid = account.session.value?.uid ?: return null
        val (rows, complete) = loadHistoryRows(uid, pid)
        val pendingIds = pendingDocIds("/api/watch-history", uid)
        migrateTmdbEntries(pid)
        // Every episode, not only the latest one per show: a missing entry reads as "new from the cloud".
        val local = watchProgressPreferences.getAllRawEntries(pid).values
            .associateBy { progressKey(it.contentId, it.season, it.episode) }
        // Finished episodes also get a watched mark of their own, which no later sync takes away.
        val ticks = mutableListOf<WatchedItem>()
        val newSynced = HashSet<String>()
        val allCloud = HashSet<String>()
        val owners = HashMap<String, String>()
        val savedAt = HashMap<String, Long>()
        for (o in rows) {
            // History was cleared here while these rows were loading.
            if (clearPending(pid)) return null
            val idStr = o.opt("id")?.toString()?.takeIf { it.isNotBlank() && it != "null" } ?: continue
            val mediaType = o.optString("media_type", "movie")
            val isAnime = mediaType == "anime"
            val isSeries = mediaType == "tv" || isAnime
            val season = if (isSeries && o.has("season") && !o.isNull("season")) o.optInt("season") else null
            val episode = if (isSeries && o.has("episode") && !o.isNull("episode")) o.optInt("episode") else null
            val docId = o.optString("docId").takeIf { it.isNotBlank() }
                ?: historyDocId(uid, mediaType, idStr, season, episode)
            val owner = CinemaOsProfileMarker.parse(o.optString("description")).profileId
            allCloud += docId
            owners[docId] = owner
            savedAt[docId] = toMs(o.opt("watchedAt"))
            if (owner != pid.toString()) continue // another profile's row
            newSynced += docId
            if (docId in pendingIds) continue // a queued local write wins over the cloud snapshot
            val durationMs = (o.optDouble("duration", 0.0) * 1000).toLong()
            val positionMs = (o.optDouble("progress", 0.0) * 1000).toLong()
            if (durationMs <= 0L || positionMs <= 0L) continue
            val watchedAt = toMs(o.opt("watchedAt"))
            val tmdbNum = idStr.toIntOrNull()
            var animeArt: Art? = null
            val contentId = when {
                isAnime -> {
                    // Website anime ids are AniList ids; open them through the Kitsu id the anime scrapers use.
                    animeArt = enrich("anime:$idStr", null, true, true, o.optString("name"))
                    val kitsu = animeArt?.kitsuId
                    if (kitsu != null) {
                        prefs.edit().putString("k2a_$kitsu", idStr).apply()
                        "kitsu:$kitsu"
                    } else "anime:$idStr"
                }
                else -> resolveContentId(tmdbNum ?: continue, if (isSeries) "tv" else "movie", o.optString("name"))
            }
            // Anime rows carry no season; the app files their episodes under season 1.
            val localSeason = season ?: if (isAnime && episode != null) 1 else null
            if (isAnime && contentId.startsWith("kitsu:")) {
                // Drop the stale pre-mapping entry stored under the raw AniList id.
                local[progressKey("anime:$idStr", localSeason, episode)]?.let {
                    watchProgressPreferences.removeProgress(it.contentId, it.season, it.episode, pid)
                }
            }
            val existing = local[progressKey(contentId, localSeason, episode)]
            val fresh = existing == null || existing.lastWatched < watchedAt
            val needsArt = existing != null && (existing.logo.isNullOrBlank() || existing.backdrop.isNullOrBlank())
            if (!fresh && !needsArt) continue
            val art = if (isAnime) animeArt else enrich(contentId, tmdbNum, isSeries, isAnime, o.optString("name"))
            val cloudBackdrop = backdropUrl(o.optString("backdrop_path"))
            if (!fresh && existing != null) {
                // Newer local entry wins; only top up missing artwork.
                val topped = existing.copy(
                    backdrop = existing.backdrop?.takeIf { it.isNotBlank() } ?: art?.backdrop ?: cloudBackdrop,
                    poster = existing.poster?.takeIf { it.isNotBlank() } ?: art?.poster,
                    logo = existing.logo?.takeIf { it.isNotBlank() } ?: art?.logo
                )
                if (topped != existing) watchProgressPreferences.saveProgress(topped, pid)
                continue
            }
            val videoId = if (season != null && episode != null) "$contentId:$season:$episode"
            else if (isAnime && episode != null) (if (contentId.startsWith("kitsu:")) "$contentId:$episode" else "$contentId:1:$episode") else contentId
            existing?.takeIf { it.isCompleted() }?.let { ticks += it.asWatchedItem() }
            val pulled = WatchProgress(
                contentId = contentId,
                contentType = if (isAnime && contentId.startsWith("kitsu:")) "anime" else if (isSeries) "series" else "movie",
                name = o.optString("name").ifBlank { art?.title.orEmpty() },
                poster = art?.poster,
                backdrop = art?.backdrop ?: cloudBackdrop,
                logo = art?.logo,
                videoId = videoId,
                season = localSeason,
                episode = episode,
                episodeTitle = null,
                position = positionMs,
                duration = durationMs,
                lastWatched = maxOf(watchedAt, existing?.lastWatched ?: 0L),
                source = WatchProgress.SOURCE_LOCAL
            )
            if (pulled.isCompleted()) ticks += pulled.asWatchedItem()
            watchProgressPreferences.saveProgress(pulled, pid)
            // Drop a stale duplicate stored under the TMDB id for the same content.
            if (tmdbNum != null && !contentId.startsWith("tmdb:")) {
                val dupKey = progressKey("tmdb:$tmdbNum", season, episode)
                local[dupKey]?.let { watchProgressPreferences.removeProgress(it.contentId, it.season, it.episode, pid) }
            }
        }
        if (clearPending(pid)) return null
        // Rows previously pulled that are gone from the cloud (and have no pending write) were
        // deleted on another device, so they leave Continue Watching here too. Only trust a full view.
        // A row now owned by another profile was not deleted, so it is kept locally.
        val previous = syncedSet(K_SYNCED_HISTORY, pid)
        if (complete) {
            for (docId in previous - allCloud - pendingIds) {
                val k = historyKeyFromDocId(uid, docId) ?: continue
                val (contentKey, season, episode) = k
                val contentId = resolveDocContentId(contentKey) ?: continue
                // Without an episode the call below would clear the whole show.
                val isShow = !contentKey.startsWith("movie_")
                if (isShow && episode == null) continue
                val localSeason = season ?: if (isShow) 1 else null
                // Leaving Continue Watching is not the same as "not watched": keep the tick.
                local[progressKey(contentId, localSeason, episode)]
                    ?.takeIf { it.isCompleted() }?.let { ticks += it.asWatchedItem() }
                watchProgressPreferences.removeProgress(contentId, localSeason, episode, pid)
            }
            prefs.edit().putLong(syncedKey(K_FULL_HISTORY_AT, pid), System.currentTimeMillis()).apply()
        }
        // Adds marks this device does not have yet and leaves the ones it has alone.
        if (ticks.isNotEmpty()) watchedItemsPreferences.mergeRemoteItems(ticks, pid)
        prefs.edit().putStringSet(
            syncedKey(K_SYNCED_HISTORY, pid),
            if (complete) newSynced else previous + newSynced
        ).apply()
        saveOwners(K_HISTORY_OWNERS, if (complete) owners else loadOwners(K_HISTORY_OWNERS) + owners)
        return HistoryView(savedAt, if (complete) 0L else savedAt.values.minOrNull() ?: 0L)
    }

    // ---- Clearing the whole history ----

    private fun clearPending(pid: Int): Boolean = prefs.getLong(syncedKey(K_CLEAR_HISTORY_AT, pid), 0L) != 0L

    /** The profile's whole history was cleared on this device: clear it on the account too. */
    fun onHistoryCleared(pid: Int) {
        val uid = account.session.value?.uid ?: return
        pendingPush.clear()
        synchronized(queueLock) {
            saveQueue(loadQueue().filterNot {
                it.uid == uid && it.path == "/api/watch-history" && it.method == "POST" &&
                    runCatching { JSONObject(it.body).getJSONObject("item").optString("profile_id") }
                        .getOrNull() == pid.toString()
            })
            // Kept until the account is cleared too, so closing the app or being offline only delays it.
            prefs.edit().putLong(syncedKey(K_CLEAR_HISTORY_AT, pid), System.currentTimeMillis()).apply()
        }
        scope.launch { pullAll() }
    }

    /**
     * Deletes the rows this profile had when its history was cleared. The website returns the newest
     * rows first and has no "delete all", so this repeats until none are left. False when some are.
     */
    private suspend fun finishHistoryClear(pid: Int): Boolean {
        val uid = account.session.value?.uid ?: return true
        val key = syncedKey(K_CLEAR_HISTORY_AT, pid)
        val clearedAt = prefs.getLong(key, 0L)
        if (clearedAt == 0L) return true
        // Right after the click everything goes; on a later retry keep what was watched since.
        val cutoff = if (System.currentTimeMillis() - clearedAt < CLEAR_NOW_MS) Long.MAX_VALUE else clearedAt + CLEAR_NOW_MS
        repeat(CLEAR_MAX_ROUNDS) {
            val (rows, _) = getJsonArray("/api/watch-history") ?: return false
            val docIds = (0 until rows.length()).mapNotNull { rows.optJSONObject(it) }.filter { o ->
                CinemaOsProfileMarker.parse(o.optString("description")).profileId == pid.toString() &&
                    toMs(o.opt("watchedAt")) <= cutoff
            }.mapNotNull { o -> o.optString("docId").takeIf { it.startsWith("${uid}_") } }
            if (docIds.isEmpty()) {
                synchronized(queueLock) {
                    // Cleared again meanwhile: that one still has to run.
                    if (prefs.getLong(key, 0L) != clearedAt) return false
                    prefs.edit().remove(key).remove(syncedKey(K_SYNCED_HISTORY, pid)).apply()
                }
                return true
            }
            for (batch in docIds.chunked(CLEAR_PARALLEL)) {
                val codes = coroutineScope {
                    batch.map { docId ->
                        async { request("DELETE", "/api/watch-history?id=${URLEncoder.encode(docId, "UTF-8")}", null) }
                    }.awaitAll()
                }
                if (codes.any { it !in 200..299 }) return false
            }
        }
        return false
    }

    // ---- What was saved here while signed out ----

    /** The account's history as just loaded: when each row was saved, and the oldest one if there are more. */
    private class HistoryView(val savedAt: Map<String, Long>, val oldestMs: Long)

    /** Once per sign-in and profile: adds what was watched or saved on this device without an account. */
    private suspend fun uploadLocalData(view: HistoryView, pid: Int) {
        val uid = account.session.value?.uid ?: return
        val key = syncedKey(K_LOCAL_UPLOADED, pid)
        if (prefs.getString(key, null) == uid) return
        val since = prefs.getLong(K_SIGNED_OUT_AT, 0L)
        // The website stamps rows as they arrive, so the oldest goes first to keep the order.
        val history = watchProgressPreferences.getAllRawEntries(pid).values
            .filter { it.duration > 0L && it.position >= 5_000L && it.lastWatched > maxOf(since, view.oldestMs) }
            .distinctBy { progressKey(it.contentId, it.season, it.episode) }
            .sortedByDescending { it.lastWatched }
            .take(UPLOAD_LIMIT)
            .reversed()
        for (p in history) {
            val ref = cloudRef(p.contentId, isSeriesProgress(p)) ?: continue
            if ((view.savedAt[historyDocId(uid, ref, p.season, p.episode)] ?: 0L) >= p.lastWatched) continue
            queueProgress(uid, p, ref, pid)
        }
        val known = loadOwners(K_WATCHLIST_OWNERS)
        val items = libraryPreferences.getAllItems(pid).filter { it.addedAt > since }.sortedBy { it.addedAt }
        for (item in items.takeLast(UPLOAD_LIMIT)) {
            val ref = cloudRef(item.id, !item.type.equals("movie", true)) ?: continue
            if (watchlistDocId(uid, ref.first, ref.second) in known) continue
            queueWatchlistAdd(uid, ref, item.name, item.background, item.description.orEmpty(), pid)
        }
        if (account.session.value?.uid != uid) return
        prefs.edit().putString(key, uid).apply()
        flushQueue()
    }

    /**
     * History rows, newest first, and whether that is all of them. The first page holds everything
     * that changed lately; the older pages are read once a day, and only when the server offers them.
     */
    private suspend fun loadHistoryRows(uid: String, pid: Int): Pair<List<JSONObject>, Boolean> {
        val (first, firstNext) = getJsonArray("/api/watch-history") ?: throw IOException("history not loaded")
        val rows = ArrayList<JSONObject>()
        fun add(page: JSONArray) { for (i in 0 until page.length()) page.optJSONObject(i)?.let { rows += it } }
        add(first)
        var next = firstNext ?: return rows to (first.length() < HISTORY_PAGE_LIMIT)
        // Another account's last full read says nothing about this one.
        val lastFull = if (syncedSet(K_SYNCED_HISTORY, pid).any { it.startsWith("${uid}_") }) {
            prefs.getLong(syncedKey(K_FULL_HISTORY_AT, pid), 0L)
        } else 0L
        if (System.currentTimeMillis() - lastFull < FULL_HISTORY_INTERVAL_MS) return rows to false
        repeat(HISTORY_MAX_PAGES) {
            // A page that fails to load makes the view incomplete, never "the rest was deleted".
            val (page, following) = getJsonArray("/api/watch-history?offset=$next") ?: return rows to false
            add(page)
            if (following == null) return rows to true
            if (following <= next) return rows to false
            next = following
        }
        return rows to false
    }

    private fun WatchProgress.asWatchedItem() = WatchedItem(
        contentId = contentId,
        contentType = contentType,
        title = name,
        season = season,
        episode = episode,
        watchedAt = lastWatched
    )

    private fun loadOwners(key: String): Map<String, String> {
        val o = runCatching { JSONObject(prefs.getString(key, "{}") ?: "{}") }.getOrNull() ?: return emptyMap()
        return o.keys().asSequence().associateWith { o.optString(it) }
    }

    /** Splits "<uid>_<type>_<id>[_s<n>][_e<n>]" into ("<type>_<id>", season, episode). */
    private fun historyKeyFromDocId(uid: String, docId: String): Triple<String, Int?, Int?>? {
        var rest = docId.removePrefix("${uid}_")
        if (rest == docId) return null
        var episode: Int? = null
        var season: Int? = null
        Regex("_e(\\d+)$").find(rest)?.let { episode = it.groupValues[1].toInt(); rest = rest.removeSuffix(it.value) }
        Regex("_s(\\d+)$").find(rest)?.let { season = it.groupValues[1].toInt(); rest = rest.removeSuffix(it.value) }
        return Triple(rest, season, episode)
    }

    private suspend fun resolveDocContentId(typeAndId: String): String? {
        val type = typeAndId.substringBefore('_')
        val id = typeAndId.substringAfter('_', "")
        if (id.isBlank()) return null
        if (type == "anime") return "anime:$id"
        val n = id.toIntOrNull() ?: return null
        return resolveContentId(n, if (type == "tv") "tv" else "movie")
    }

    // ---- Pull: mirrors syncWatchlistFromCloud ----

    private suspend fun pullWatchlist(pid: Int) {
        val uid = account.session.value?.uid ?: return
        val pendingIds = pendingDocIds("/api/watchlist", uid)
        val rows = mutableListOf<JSONObject>()
        var offset = 0
        var guard = 0
        while (guard++ < 40) {
            val (arr, next) = getJsonArray("/api/watchlist?offset=$offset") ?: throw IOException("watchlist not loaded")
            for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { rows += it }
            if (next == null || next <= offset) break
            offset = next
        }
        val newSynced = HashSet<String>()
        val allCloud = HashSet<String>()
        val owners = HashMap<String, String>()
        for (o in rows) {
            val idStr = o.opt("id")?.toString()?.takeIf { it.isNotBlank() && it != "null" } ?: continue
            val movieType = o.optString("movie_type", "movie")
            val docId = watchlistDocId(uid, movieType, idStr)
            val marker = CinemaOsProfileMarker.parse(o.optString("description"))
            allCloud += docId
            owners[docId] = marker.profileId
            if (marker.profileId != pid.toString()) continue // another profile's row
            newSynced += docId
            if (docId in pendingIds) continue
            val isAnime = movieType == "anime"
            val isSeries = movieType != "movie"
            val type = if (isSeries) "series" else "movie"
            val id = if (isAnime) {
                val kitsu = enrich("anime:$idStr", null, true, true, o.optString("name"))?.kitsuId
                if (kitsu != null) { prefs.edit().putString("k2a_$kitsu", idStr).apply(); "kitsu:$kitsu" } else "anime:$idStr"
            } else resolveContentId(idStr.toIntOrNull() ?: continue, if (isSeries) "tv" else "movie")
            if (libraryPreferences.containsItem(id, type, pid)) continue
            val images = if (id.startsWith("tt")) {
                runCatching { tmdbService.fetchImdbImages(id, if (isSeries) "tv" else "movie") }.getOrNull()
            } else null
            libraryPreferences.addItem(
                SavedLibraryItem(
                    id = id,
                    type = type,
                    name = o.optString("name"),
                    poster = images?.posterUrl
                        ?: if (id.startsWith("tt")) "https://images.metahub.space/poster/medium/$id/img" else null,
                    posterShape = PosterShape.POSTER,
                    background = backdropUrl(o.optString("backdrop_path")) ?: images?.backdropUrl,
                    description = marker.description.takeIf { it.isNotBlank() },
                    releaseInfo = null,
                    imdbRating = null,
                    genres = emptyList(),
                    addonBaseUrl = null,
                    addedAt = toMs(o.opt("addedAt")).takeIf { it > 0 } ?: System.currentTimeMillis()
                ),
                pid
            )
        }
        // Rows synced before but missing now (no pending write) were removed on another device.
        val previous = syncedSet(K_SYNCED_WATCHLIST, pid)
        for (docId in previous - allCloud - pendingIds) {
            val rest = docId.removePrefix("${uid}_")
            val movieType = rest.substringBefore('_')
            val idStr = rest.substringAfter('_', "")
            val contentId = resolveDocContentId("${movieType}_$idStr") ?: continue
            libraryPreferences.removeItem(contentId, if (movieType == "movie") "movie" else "series", pid)
        }
        prefs.edit().putStringSet(syncedKey(K_SYNCED_WATCHLIST, pid), newSynced).apply()
        saveOwners(K_WATCHLIST_OWNERS, owners)
    }

    // ---- Profile ownership helpers ----

    /** Per-profile key; profile 1 keeps reading the pre-profiles key so existing state carries over. */
    private fun syncedKey(base: String, pid: Int) = if (pid == 1) base else "${base}_p$pid"

    private fun syncedSet(base: String, pid: Int): Set<String> =
        prefs.getStringSet(syncedKey(base, pid), emptySet()).orEmpty()

    private fun saveOwners(key: String, owners: Map<String, String>) {
        val o = JSONObject()
        owners.forEach { (doc, owner) -> o.put(doc, owner) }
        prefs.edit().putString(key, o.toString()).apply()
    }

    /** Profile id that owned [docId] at the last pull, or null when unknown (not seen yet). */
    private fun ownerOf(key: String, docId: String): String? =
        runCatching { JSONObject(prefs.getString(key, "{}") ?: "{}").optString(docId) }
            .getOrNull()?.takeIf { it.isNotBlank() }

    /**
     * The server never rewrites a row's description on conflict, so the first profile to write a
     * doc owns it. A write from another profile would change the owner's row while it stays
     * tagged to them, so such writes stay local-only.
     */
    private fun ownedByOtherProfile(ownersKey: String, docId: String, pid: Int): Boolean {
        val owner = ownerOf(ownersKey, docId) ?: return false
        return owner != pid.toString()
    }

    private fun profileName(pid: Int): String =
        profileManager.profiles.value.firstOrNull { it.id == pid }?.name.orEmpty()

    // ---- Push: mirrors addToWatchHistory / removeFromWatchHistory / saveProgressBeacon ----

    /**
     * Called from the progress save point. Throttled to ~60 s per item (the website saves
     * periodically every 60 s); a trailing push is scheduled. Completed marks push immediately.
     */
    fun onProgressSaved(progress: WatchProgress) {
        if (!account.isSignedIn || progress.duration <= 0L || progress.position < 5_000L) return
        val key = progressKey(progress.contentId, progress.season, progress.episode)
        val now = System.currentTimeMillis()
        val last = lastPushAt[key] ?: 0L
        val pid = profileManager.activeProfileId.value
        if (now - last >= PUSH_INTERVAL_MS || progress.isCompleted()) {
            lastPushAt[key] = now
            pendingPush.remove(key)
            scope.launch { pushProgress(progress, pid) }
        } else if (pendingPush.put(key, progress) == null) {
            scope.launch {
                delay(PUSH_INTERVAL_MS - (now - last))
                pendingPush.remove(key)?.let {
                    lastPushAt[key] = System.currentTimeMillis()
                    pushProgress(it, pid)
                }
            }
        }
    }

    /** Mirrors saveProgressBeacon: push the latest position immediately (player stop/exit). */
    fun flushProgress(progress: WatchProgress) {
        if (!account.isSignedIn || progress.duration <= 0L || progress.position < 5_000L) return
        val key = progressKey(progress.contentId, progress.season, progress.episode)
        pendingPush.remove(key)
        lastPushAt[key] = System.currentTimeMillis()
        val pid = profileManager.activeProfileId.value
        scope.launch { pushProgress(progress, pid) }
    }

    /** Watched/completed marks: push with progress == duration. */
    fun onMarkedCompleted(progress: WatchProgress) {
        if (!account.isSignedIn) return
        val d = progress.duration.coerceAtLeast(1_000L)
        flushProgress(progress.copy(position = d, duration = d))
    }

    /** Website (AniList) id for an anime content id stored as "anime:<id>", "anilist:<id>" or "kitsu:<id>". */
    private suspend fun anilistFor(contentId: String): String? {
        val id = contentId.substringAfter(':', "").substringBefore(':')
        if (id.toIntOrNull() == null) return null
        if (!contentId.startsWith("kitsu:")) return id
        prefs.getString("k2a_$id", null)?.takeIf { it.isNotBlank() }?.let { return it }
        // Started from the anime catalog here, so the website has not told us its id yet.
        val text = withContext(Dispatchers.IO) { httpGet("https://arm.haglund.dev/api/v2/ids?source=kitsu&id=$id") } ?: return null
        val anilist = runCatching { JSONObject(text) }.getOrNull()
            ?.opt("anilist")?.toString()?.takeIf { it.toIntOrNull() != null } ?: return null
        prefs.edit().putString("k2a_$id", anilist).apply()
        return anilist
    }

    /** Website type ("movie", "tv" or "anime") and id of a title here, or null when the website cannot hold it. */
    private suspend fun cloudRef(contentId: String, isSeries: Boolean, tmdbId: Int? = null): Pair<String, String>? {
        if (contentId.substringBefore(':', "") in ANIME_ID_PREFIXES) return anilistFor(contentId)?.let { "anime" to it }
        val type = if (isSeries) "tv" else "movie"
        return (tmdbId ?: resolveTmdbId(contentId, type))?.let { type to it.toString() }
    }

    private fun isSeriesProgress(p: WatchProgress): Boolean =
        p.contentType.lowercase() in SERIES_TYPES || p.season != null

    /** Anime rows carry no season. */
    private fun historyDocId(uid: String, ref: Pair<String, String>, season: Int?, episode: Int?): String =
        historyDocId(uid, ref.first, ref.second, season.takeIf { ref.first != "anime" }, episode)

    /**
     * Mirrors removeFromWatchHistory: DELETE /api/watch-history?id=docId. Without an episode the whole
     * title goes; the website keeps one row per episode, so [localEpisodes] says which ones were here.
     */
    fun onProgressRemoved(
        contentId: String,
        season: Int?,
        episode: Int?,
        localEpisodes: List<Pair<Int?, Int?>> = emptyList()
    ) {
        val uid = account.session.value?.uid ?: return
        val pid = profileManager.activeProfileId.value
        scope.launch {
            runCatching {
                val wholeTitle = season == null && episode == null
                val isSeries = !wholeTitle || localEpisodes.any { it.first != null || it.second != null }
                val ref = cloudRef(contentId, isSeries) ?: return@launch
                val docIds = if (wholeTitle) {
                    val title = historyDocId(uid, ref, null, null)
                    localEpisodes.map { (s, e) -> historyDocId(uid, ref, s, e) } + title +
                        loadOwners(K_HISTORY_OWNERS).keys.filter { it.startsWith("${title}_s") || it.startsWith("${title}_e") }
                } else {
                    listOf(historyDocId(uid, ref, season, episode))
                }
                docIds.distinct()
                    .filterNot { ownedByOtherProfile(K_HISTORY_OWNERS, it, pid) }
                    .forEach { enqueue(uid, "/api/watch-history", "DELETE", it, "") }
                flushQueue()
            }.onFailure { Log.w(TAG, "history delete failed", it) }
        }
    }

    private suspend fun pushProgress(p: WatchProgress, pid: Int) {
        runCatching {
            val uid = account.session.value?.uid ?: return
            val ref = cloudRef(p.contentId, isSeriesProgress(p)) ?: return
            queueProgress(uid, p, ref, pid)
            flushQueue()
        }.onFailure { Log.w(TAG, "progress push failed", it) }
    }

    private fun queueProgress(uid: String, p: WatchProgress, ref: Pair<String, String>, pid: Int) {
        val (mediaType, mediaId) = ref
        val docId = historyDocId(uid, ref, p.season, p.episode)
        if (ownedByOtherProfile(K_HISTORY_OWNERS, docId, pid)) return
        val season = p.season.takeIf { mediaType != "anime" }
        val item = JSONObject()
            .put("id", mediaId)
            .put("name", p.name.ifBlank { "Unknown" })
            .put("media_type", mediaType)
            .put("progress", p.position / 1000)
            .put("duration", p.duration / 1000)
            .put("backdrop_path", toBackdropPath(p.backdrop))
        CinemaOsProfileMarker.mark(item, pid.toString(), profileName(pid), "")
        if (mediaType != "movie" && p.episode != null) {
            if (season != null) item.put("season", season)
            item.put("episode", p.episode)
            // Same string the website's TV player sends.
            if (season != null) item.put("lastPosition", "Season $season, Episode ${p.episode}")
        }
        enqueue(uid, "/api/watch-history", "POST", docId, JSONObject().put("userId", uid).put("item", item).toString())
    }

    // ---- Library push: mirrors addToWatchlist / removeFromWatchlist ----

    fun onLibraryChanged(item: LibraryEntryInput, added: Boolean) {
        val uid = account.session.value?.uid ?: return
        val pid = profileManager.activeProfileId.value
        scope.launch {
            runCatching {
                val ref = cloudRef(item.itemId, !item.itemType.equals("movie", true), item.tmdbId) ?: return@launch
                if (added) {
                    queueWatchlistAdd(uid, ref, item.title, item.background, item.description.orEmpty(), pid)
                } else {
                    val docId = watchlistDocId(uid, ref.first, ref.second)
                    if (ownedByOtherProfile(K_WATCHLIST_OWNERS, docId, pid)) return@launch
                    enqueue(uid, "/api/watchlist", "DELETE", docId, "")
                }
                flushQueue()
            }.onFailure { Log.w(TAG, "watchlist push failed", it) }
        }
    }

    private fun queueWatchlistAdd(
        uid: String,
        ref: Pair<String, String>,
        name: String,
        background: String?,
        description: String,
        pid: Int
    ) {
        val (type, mediaId) = ref
        val docId = watchlistDocId(uid, type, mediaId)
        if (ownedByOtherProfile(K_WATCHLIST_OWNERS, docId, pid)) return
        val row = JSONObject().put("id", mediaId).put("name", name.ifBlank { "Unknown" })
            .put("movie_type", type)
            .put("backdrop_path", toBackdropPath(background))
        CinemaOsProfileMarker.mark(row, pid.toString(), profileName(pid), description)
        enqueue(uid, "/api/watchlist", "POST", docId, JSONObject().put("userId", uid).put("item", row).toString())
    }

    // ---- Persistent write queue: mirrors lib/services/storage.ts writeQueue ----

    private data class Pending(
        val uid: String, val path: String, val method: String, val docId: String, val body: String, val addedAt: Long
    )

    private val queueLock = Any()

    private fun loadQueue(): MutableList<Pending> = synchronized(queueLock) {
        val arr = runCatching { JSONArray(prefs.getString(K_QUEUE, "[]")) }.getOrDefault(JSONArray())
        (0 until arr.length()).mapNotNull { i ->
            arr.optJSONObject(i)?.let {
                Pending(it.optString("uid"), it.optString("path"), it.optString("method"),
                    it.optString("docId"), it.optString("body"), it.optLong("addedAt"))
            }
        }.toMutableList()
    }

    private fun saveQueue(list: List<Pending>) = synchronized(queueLock) {
        val arr = JSONArray()
        list.takeLast(500).forEach {
            arr.put(JSONObject().put("uid", it.uid).put("path", it.path).put("method", it.method)
                .put("docId", it.docId).put("body", it.body).put("addedAt", it.addedAt))
        }
        prefs.edit().putString(K_QUEUE, arr.toString()).apply()
    }

    /** Latest intent replaces an earlier add/delete for the same account + path + document. */
    private fun enqueue(uid: String, path: String, method: String, docId: String, body: String) = synchronized(queueLock) {
        val q = loadQueue().filterNot { it.uid == uid && it.path == path && it.docId == docId }.toMutableList()
        q += Pending(uid, path, method, docId, body, System.currentTimeMillis())
        saveQueue(q)
    }

    private fun pendingDocIds(path: String, uid: String): Set<String> =
        loadQueue().filter { it.uid == uid && it.path == path }.map { it.docId }.toSet()

    /** Mirrors writeQueue.flush: sequential; drop on success/4xx, keep on 401/403/429/5xx/network error. */
    private suspend fun flushQueue(): Unit = flushMutex.withLock {
        val uid = account.session.value?.uid ?: return
        val attempted = HashSet<String>()
        while (true) {
            val write = loadQueue().firstOrNull { it.uid == uid && "${it.path}|${it.docId}|${it.addedAt}" !in attempted }
                ?: return
            attempted += "${write.path}|${write.docId}|${write.addedAt}"
            val url = if (write.method == "DELETE") "${write.path}?id=${URLEncoder.encode(write.docId, "UTF-8")}" else write.path
            val code = runCatching {
                request(write.method, url, if (write.method == "DELETE") null else write.body)
            }.getOrElse { Log.w(TAG, "flush ${write.method} ${write.path} failed", it); return }
            if (code in 200..299 || code == 204 || (code in 400..499 && code != 401 && code != 403 && code != 429)) {
                synchronized(queueLock) {
                    saveQueue(loadQueue().filterNot {
                        it.uid == write.uid && it.path == write.path && it.docId == write.docId && it.addedAt == write.addedAt
                    })
                }
            } else return
        }
    }

    // ---- HTTP (mirrors authenticatedFetch; adds a one-time token refresh + retry on 401) ----

    private suspend fun <T> withAuth(block: suspend (token: String) -> Response, read: (Response) -> T): T? =
        withContext(Dispatchers.IO) {
            var token = account.getIdToken() ?: return@withContext null
            var resp = block(token)
            if (resp.code == 401) {
                resp.close()
                token = account.getIdToken(forceRefresh = true) ?: return@withContext null
                resp = block(token)
            }
            resp.use { read(it) }
        }

    private suspend fun request(method: String, path: String, body: String?): Int =
        withAuth({ token ->
            val req = Request.Builder().url(CinemaOsConfig.SITE_BASE_URL + path)
                .header("Authorization", "Bearer $token")
                .method(method, if (method == "DELETE" && body == null) null else (body ?: "").toRequestBody(json))
                .build()
            httpClient.newCall(req).execute()
        }, { r ->
            if (!r.isSuccessful) Log.w(TAG, "$method $path -> ${r.code}")
            r.code
        }) ?: 401

    /** Returns the array plus the next offset from X-Next-Offset (null when no more pages). */
    private suspend fun getJsonArray(path: String): Pair<JSONArray, Int?>? =
        withAuth({ token ->
            httpClient.newCall(
                Request.Builder().url(CinemaOsConfig.SITE_BASE_URL + path)
                    .header("Authorization", "Bearer $token").get().build()
            ).execute()
        }, { r ->
            if (!r.isSuccessful) {
                Log.w(TAG, "GET $path -> ${r.code}")
                null
            } else JSONArray(r.body?.string().orEmpty()) to r.header("X-Next-Offset")?.toIntOrNull()
        })

    // ---- Helpers ----

    private suspend fun resolveContentId(tmdbId: Int, type: String, name: String? = null): String =
        (runCatching { tmdbService.tmdbToImdb(tmdbId, type) }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: cinemetaImdbByTmdb(tmdbId, type, name))
            ?: "tmdb:$tmdbId"

    /** Cinemeta fallback: search by title and match on moviedb_id. */
    private suspend fun cinemetaImdbByTmdb(tmdbId: Int, type: String, name: String?): String? {
        if (name.isNullOrBlank()) return null
        return withContext(Dispatchers.IO) {
            runCatching {
                val kind = if (type == "tv" || type == "series") "series" else "movie"
                val q = URLEncoder.encode(name, "UTF-8").replace("+", "%20")
                val text = httpGet("https://v3-cinemeta.strem.io/catalog/$kind/top/search=$q.json") ?: return@runCatching null
                val metas = JSONObject(text).optJSONArray("metas") ?: return@runCatching null
                for (i in 0 until metas.length()) {
                    val m = metas.optJSONObject(i) ?: continue
                    if (m.optInt("moviedb_id", 0) == tmdbId) return@runCatching m.optString("imdb_id").ifBlank { m.optString("id") }
                        .takeIf { it.startsWith("tt") }
                }
                null
            }.getOrNull()
        }
    }

    private fun httpGet(url: String): String? =
        httpClient.newCall(Request.Builder().url(url).get().build()).execute().use { r ->
            if (r.isSuccessful) r.body?.string() else null
        }

    private data class Art(val title: String?, val backdrop: String?, val poster: String?, val logo: String?, val kitsuId: String? = null)

    private val artCache = ConcurrentHashMap<String, Art>()

    /** Landscape backdrop, poster and logo for a pulled item (TMDB; anime resolves through arm.haglund.dev, Kitsu fallback). */
    private suspend fun enrich(contentId: String, tmdbIdIn: Int?, isSeries: Boolean, isAnime: Boolean, name: String?): Art? {
        artCache[contentId]?.let { return it }
        return withContext(Dispatchers.IO) {
            runCatching {
                var tmdbId = tmdbIdIn
                var kitsuId: String? = null
                var type = if (isSeries) "tv" else "movie"
                if (isAnime) {
                    type = "tv"
                    tmdbId = null
                    val text = httpGet("https://arm.haglund.dev/api/v2/ids?source=anilist&id=${contentId.removePrefix("anime:")}")
                    if (text != null) {
                        val j = JSONObject(text)
                        tmdbId = j.opt("themoviedb")?.toString()?.toIntOrNull()
                        kitsuId = j.opt("kitsu")?.toString()?.takeIf { it != "null" && it.isNotBlank() }
                        if (tmdbId == null) {
                            val imdb = j.optString("imdb").takeIf { it.startsWith("tt") }
                            if (imdb != null) tmdbId = runCatching { tmdbService.imdbToTmdb(imdb, "tv") }.getOrNull()
                        }
                    }
                } else if (tmdbId == null && contentId.startsWith("tt")) {
                    tmdbId = runCatching { tmdbService.imdbToTmdb(contentId, type) }.getOrNull()
                }
                val key = tmdbService.apiKey()
                var art: Art? = null
                if (tmdbId != null && key.isNotBlank()) {
                    val text = httpGet(
                        "https://api.themoviedb.org/3/$type/$tmdbId?api_key=$key&append_to_response=images&include_image_language=en,null"
                    )
                    if (text != null) {
                        val j = JSONObject(text)
                        val logos = j.optJSONObject("images")?.optJSONArray("logos")
                        var logoPath: String? = null
                        if (logos != null) {
                            for (lang in listOf("en", null)) {
                                for (i in 0 until logos.length()) {
                                    val l = logos.optJSONObject(i) ?: continue
                                    val iso = if (l.isNull("iso_639_1")) null else l.optString("iso_639_1")
                                    if (iso == lang) { logoPath = l.optString("file_path"); break }
                                }
                                if (logoPath != null) break
                            }
                            if (logoPath == null) logoPath = logos.optJSONObject(0)?.optString("file_path")
                        }
                        fun img(path: String?, size: String) =
                            path?.takeIf { it.isNotBlank() && it != "null" }?.let { "https://image.tmdb.org/t/p/$size$it" }
                        art = Art(
                            title = j.optString("title").ifBlank { j.optString("name") }.takeIf { it.isNotBlank() },
                            backdrop = img(j.optString("backdrop_path"), "w1280"),
                            poster = img(j.optString("poster_path"), "w500"),
                            logo = img(logoPath, "w500")
                        )
                    }
                }
                if (isAnime && (art?.backdrop == null || art?.logo == null) && kitsuId != null) {
                    val text = httpGet("https://kitsu.io/api/edge/anime/$kitsuId")
                    val attrs = text?.let { JSONObject(it).optJSONObject("data")?.optJSONObject("attributes") }
                    if (attrs != null) {
                        val cover = attrs.optJSONObject("coverImage")?.optString("large")?.takeIf { it.startsWith("http") }
                        val poster = attrs.optJSONObject("posterImage")?.optString("large")?.takeIf { it.startsWith("http") }
                        art = Art(
                            title = art?.title ?: attrs.optString("canonicalTitle").takeIf { it.isNotBlank() },
                            backdrop = art?.backdrop ?: cover ?: poster,
                            poster = art?.poster ?: poster,
                            logo = art?.logo
                        )
                    }
                }
                if (art == null && contentId.startsWith("tt")) {
                    val kind = if (isSeries) "series" else "movie"
                    val text = httpGet("https://v3-cinemeta.strem.io/meta/$kind/$contentId.json")
                    val m = text?.let { JSONObject(it).optJSONObject("meta") }
                    if (m != null) art = Art(
                        title = m.optString("name").takeIf { it.isNotBlank() },
                        backdrop = m.optString("background").takeIf { it.startsWith("http") },
                        poster = m.optString("poster").takeIf { it.startsWith("http") },
                        logo = m.optString("logo").takeIf { it.startsWith("http") }
                    )
                }
                if (isAnime && kitsuId != null) {
                    art = (art ?: Art(null, null, null, null)).copy(kitsuId = kitsuId)
                }
                art?.also { artCache[contentId] = it }
            }.onFailure { Log.w(TAG, "enrich failed for $contentId", it) }.getOrNull()
        }
    }

    /** Moves entries stored under "tmdb:<id>" to the IMDb id when a mapping exists, merging by newest. */
    private suspend fun migrateTmdbEntries(pid: Int) {
        val all = watchProgressPreferences.getAllRawEntries(pid).values.toList()
        val byKey = all.associateBy { progressKey(it.contentId, it.season, it.episode) }
        for (e in all) {
            if (!e.contentId.startsWith("tmdb:")) continue
            val n = e.contentId.removePrefix("tmdb:").substringBefore(':').toIntOrNull() ?: continue
            val isSeries = e.contentType.equals("series", true) || e.season != null
            val imdb = resolveContentId(n, if (isSeries) "tv" else "movie", e.name)
            if (imdb.startsWith("tmdb:")) continue
            val target = byKey[progressKey(imdb, e.season, e.episode)]
            if (e.isCompleted()) {
                watchedItemsPreferences.mergeRemoteItems(listOf(e.copy(contentId = imdb).asWatchedItem()), pid)
            }
            watchProgressPreferences.removeProgress(e.contentId, e.season, e.episode, pid)
            if (target != null && target.lastWatched >= e.lastWatched) continue
            val videoId = if (e.season != null && e.episode != null) "$imdb:${e.season}:${e.episode}" else imdb
            watchProgressPreferences.saveProgress(
                e.copy(
                    contentId = imdb,
                    videoId = videoId,
                    poster = e.poster ?: target?.poster,
                    backdrop = e.backdrop ?: target?.backdrop,
                    logo = e.logo ?: target?.logo
                ),
                pid
            )
        }
    }

    private suspend fun resolveTmdbId(contentId: String, type: String): Int? {
        if (contentId.startsWith("tmdb:")) return contentId.removePrefix("tmdb:").substringBefore(':').toIntOrNull()
        val id = contentId.substringBefore(':')
        if (!id.startsWith("tt")) return null
        return runCatching { tmdbService.imdbToTmdb(id, type) }.getOrNull()
    }

    private fun progressKey(contentId: String, season: Int?, episode: Int?) =
        if (season != null && episode != null) "${contentId}_s${season}e$episode" else contentId

    /** The website stores TMDB-relative backdrop paths ("/abc.jpg"); the app keeps full URLs. */
    private fun toBackdropPath(url: String?): String {
        if (url.isNullOrBlank()) return ""
        val m = Regex("^https://image\\.tmdb\\.org/t/p/[^/]+(/.+)$").find(url)
        return m?.groupValues?.get(1) ?: url
    }

    private fun backdropUrl(raw: String): String? = when {
        raw.isBlank() || raw == "null" -> null
        raw.startsWith("http") -> raw
        else -> "https://image.tmdb.org/t/p/w780" + (if (raw.startsWith("/")) raw else "/$raw")
    }

    /** Mirrors toMs in continue-watching-service: number, ISO string, else 0. */
    private fun toMs(v: Any?): Long = when (v) {
        is Number -> v.toLong().let { if (it in 1..99_999_999_999L) it * 1000 else it }
        is String -> v.toLongOrNull()
            ?: runCatching { java.time.Instant.parse(v).toEpochMilli() }.getOrNull()
            ?: 0L
        else -> 0L
    }

    private companion object {
        const val TAG = "CinemaOsSync"
        const val PUSH_INTERVAL_MS = 60_000L
        const val PERIODIC_SYNC_MS = 10 * 60_000L
        const val RESUME_SYNC_MAX_AGE_MS = 60_000L
        const val HISTORY_PAGE_LIMIT = 100
        const val HISTORY_MAX_PAGES = 50
        const val FULL_HISTORY_INTERVAL_MS = 24 * 60 * 60_000L
        const val CLEAR_NOW_MS = 2 * 60_000L
        const val CLEAR_MAX_ROUNDS = 40
        const val CLEAR_PARALLEL = 5
        const val UPLOAD_LIMIT = 200
        val ANIME_ID_PREFIXES = setOf("kitsu", "anilist", "anime")
        val SERIES_TYPES = setOf("series", "tv", "show", "tvshow", "anime")
        const val K_CLEAR_HISTORY_AT = "clear_history_at"
        const val K_LOCAL_UPLOADED = "local_data_uploaded"
        const val K_SIGNED_OUT_AT = "signed_out_at"
        const val K_LAST_UID = "last_uid"
        const val K_FULL_HISTORY_AT = "full_history_at"
        const val K_LAST_SYNC = "last_sync_at"
        const val K_QUEUE = "pending_writes"
        const val K_SYNCED_HISTORY = "synced_history_docs"
        const val K_SYNCED_WATCHLIST = "synced_watchlist_docs"
        const val K_HISTORY_OWNERS = "history_doc_owners"
        const val K_WATCHLIST_OWNERS = "watchlist_doc_owners"
    }
}

/**
 * Client-side profile marker for rows on the CinemaOS account (shared with the phone app).
 *
 * The site API strips unknown JSON keys and stores only fixed columns, so the marker lives in
 * the stored `description`: line 1 is `{"profile_id":"<id>","profile_name":"<name>"}`, then
 * a newline and the real description. `profile_id`/`profile_name` are also sent as top-level item
 * fields in case the server starts storing them. No marker (or unparsable) means profile "1".
 */
object CinemaOsProfileMarker {
    const val PRIMARY_PROFILE_ID = "1"

    data class Parsed(val profileId: String, val profileName: String?, val description: String)

    fun mark(item: JSONObject, profileId: String, profileName: String, description: String): JSONObject {
        val line = JSONObject().put("profile_id", profileId).put("profile_name", profileName).toString()
        return item
            .put("profile_id", profileId)
            .put("profile_name", profileName)
            .put("description", line + "\n" + description)
    }

    fun parse(raw: String?): Parsed {
        val text = raw.orEmpty()
        val first = text.substringBefore('\n').trim()
        if (first.startsWith("{")) {
            val o = runCatching { JSONObject(first) }.getOrNull()
            val id = o?.optString("profile_id")?.trim().orEmpty()
            if (id.isNotEmpty()) {
                return Parsed(
                    profileId = id,
                    profileName = o?.optString("profile_name")?.takeIf { it.isNotBlank() },
                    description = text.substringAfter('\n', "")
                )
            }
        }
        return Parsed(PRIMARY_PROFILE_ID, null, text)
    }
}
