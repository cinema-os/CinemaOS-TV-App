package com.nuvio.tv.core.analytics

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import com.nuvio.tv.BuildConfig
import com.nuvio.tv.core.network.AppDns
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.random.Random

private val builtInSource = Regex("[A-Za-z0-9 .&+-]{1,40}")

/** Only built-in sources are named: an add-on or home server can carry a private name. */
internal fun analyticsSourceName(addonName: String?): String {
    val name = addonName.orEmpty().trim()
    val builtIn = name.substringAfter("CinemaOS · ", "").trim()
    return when {
        builtIn.matches(builtInSource) -> builtIn
        name == "CinemaOS Sources" -> name
        else -> "Other add-on or plugin"
    }
}

/**
 * Counts how the app is used and sends the totals to the CinemaOS website, which passes them to
 * Google Analytics: no titles, links or account details. The install id is random, and turning this off forgets it.
 */
object AppAnalytics {
    private const val ENDPOINT = "https://cinemaos.in/api/apps/analytics"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_INSTALL = "install_id"
    private const val KEY_REPORTED = "install_reported"
    private const val KEY_SESSIONS = "sessions"
    private const val KEY_MINUTES = "minutes"
    private const val KEY_WATCH = "watch_minutes"
    private const val PLAYS = "plays:"
    private const val FAILURES = "failures:"
    private const val REPORT_EVERY_MINUTES = 30
    private const val NEW_SESSION_AFTER_MS = 30 * 60_000L
    private const val PLAYING_WINDOW_MS = 70_000L
    private const val MIN_REPORT_GAP_MS = 50_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private val inFront = MutableStateFlow(false)
    private val _enabled = MutableStateFlow(true)
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    private val client by lazy {
        OkHttpClient.Builder().dns(AppDns).callTimeout(20, TimeUnit.SECONDS).build()
    }

    @Volatile private var prefs: SharedPreferences? = null
    @Volatile private var lastPlayingAt = Long.MIN_VALUE
    @Volatile private var playedKey: String? = null
    @Volatile private var failedKey: String? = null
    private var lastReportAt = Long.MIN_VALUE
    private var sessionId = newSessionId()

    fun start(app: Application, isSignedIn: () -> Boolean) {
        if (prefs != null) return
        val store = app.getSharedPreferences("cinemaos_analytics", Context.MODE_PRIVATE)
        prefs = store
        _enabled.value = store.getBoolean(KEY_ENABLED, true)
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            private var visible = 0
            override fun onActivityStarted(activity: Activity) { inFront.value = ++visible > 0 }
            override fun onActivityStopped(activity: Activity) { inFront.value = --visible > 0 }
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
        scope.launch {
            var leftAt: Long? = null
            var started = false
            inFront.collectLatest { open ->
                if (!open) {
                    if (started) {
                        leftAt = SystemClock.elapsedRealtime()
                        report(isSignedIn())
                    }
                    return@collectLatest
                }
                val away = leftAt?.let { SystemClock.elapsedRealtime() - it } ?: 0L
                if (!started || away > NEW_SESSION_AFTER_MS) {
                    sessionId = newSessionId()
                    add(KEY_SESSIONS)
                }
                started = true
                // Leave the network to the home screen first.
                delay(5_000)
                report(isSignedIn())
                var minutes = 0
                while (true) {
                    delay(60_000)
                    add(KEY_MINUTES)
                    if (isPlaying()) add(KEY_WATCH)
                    if (++minutes % REPORT_EVERY_MINUTES == 0) report(isSignedIn())
                }
            }
        }
    }

    fun setEnabled(enabled: Boolean) {
        synchronized(lock) {
            _enabled.value = enabled
            val edit = prefs?.edit() ?: return
            if (!enabled) edit.clear()
            edit.putBoolean(KEY_ENABLED, enabled).apply()
        }
    }

    /** Called with every player update while a video plays. [key] tells one link from the next and stays here. */
    fun onPlaying(key: String, addonName: String?) {
        lastPlayingAt = SystemClock.elapsedRealtime()
        if (playedKey == key) return
        playedKey = key
        failedKey = null
        add(PLAYS + analyticsSourceName(addonName))
    }

    fun onSourceFailed(key: String, addonName: String?) {
        if (failedKey == key) return
        failedKey = key
        add(FAILURES + analyticsSourceName(addonName))
    }

    private fun newSessionId(): Int = Random.nextInt(1, Int.MAX_VALUE)

    private fun isPlaying(): Boolean {
        val at = lastPlayingAt
        return at != Long.MIN_VALUE && SystemClock.elapsedRealtime() - at < PLAYING_WINDOW_MS
    }

    private fun add(key: String) {
        synchronized(lock) {
            val store = prefs ?: return
            if (!_enabled.value) return
            store.edit().putInt(key, store.getInt(key, 0) + 1).apply()
        }
    }

    private fun report(signedIn: Boolean) {
        val store = prefs ?: return
        val now = SystemClock.elapsedRealtime()
        if (lastReportAt != Long.MIN_VALUE && now - lastReportAt < MIN_REPORT_GAP_MS) return
        lastReportAt = now
        val (install, sent) = synchronized(lock) {
            if (!_enabled.value) return
            val id = store.getString(KEY_INSTALL, null)
                ?: UUID.randomUUID().toString().also { store.edit().putString(KEY_INSTALL, it).apply() }
            id to counts(store)
        }
        // No more than the website accepts at once, for a device that was offline for very long.
        val names = sent.keys.filter { it.startsWith(PLAYS) || it.startsWith(FAILURES) }
            .map { it.substringAfter(':') }.distinct().take(60)
        fun value(key: String, max: Int) = minOf(sent[key] ?: 0, max)
        val reported = HashMap<String, Int>()
        fun take(key: String, max: Int) = value(key, max).also { if (it > 0) reported[key] = it }
        val body = JSONObject()
            .put("installId", install)
            .put("sessionId", sessionId)
            .put("newInstall", !store.getBoolean(KEY_REPORTED, false))
            .put("platform", "android_tv")
            .put("version", BuildConfig.VERSION_NAME.take(30))
            .put("os", "Android")
            .put("osVersion", Build.VERSION.RELEASE.orEmpty())
            .put("device", "${Build.MANUFACTURER.orEmpty()} ${Build.MODEL.orEmpty()}".trim().take(200))
            .put("language", Locale.getDefault().language.take(12))
            .put("signedIn", signedIn)
            .put("sessions", take(KEY_SESSIONS, 1_000))
            .put("minutes", take(KEY_MINUTES, 20_000))
            .put("watchMinutes", take(KEY_WATCH, 20_000))
            .put("sources", JSONArray(names.map { name ->
                JSONObject().put("name", name)
                    .put("plays", take(PLAYS + name, 2_000))
                    .put("failures", take(FAILURES + name, 2_000))
            }))
        val accepted = try {
            val request = Request.Builder().url(ENDPOINT)
                .post(body.toString().toRequestBody("application/json".toMediaType()))
                .build()
            client.newCall(request).execute().use { it.isSuccessful }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            false // Offline or the website is down: the counts stay for the next report.
        }
        if (!accepted) return
        synchronized(lock) {
            val edit = store.edit()
            for ((key, count) in reported) {
                val left = store.getInt(key, 0) - count
                if (left > 0) edit.putInt(key, left) else edit.remove(key)
            }
            if (_enabled.value) edit.putBoolean(KEY_REPORTED, true)
            edit.apply()
        }
    }

    private fun counts(store: SharedPreferences): Map<String, Int> =
        store.all.mapNotNull { (key, value) -> (value as? Int)?.let { key to it } }.toMap()
}
