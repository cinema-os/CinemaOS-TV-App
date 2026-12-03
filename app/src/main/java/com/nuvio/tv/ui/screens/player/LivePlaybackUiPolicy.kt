package com.nuvio.tv.ui.screens.player

/**
 * Live TV and VOD both commonly use HLS (.m3u8). The URL is not a reliable
 * discriminator. Use the player's live-window signal (ExoPlayer
 * [androidx.media3.common.Player.isCurrentMediaItemLive], or MPV unseekable)
 * plus the Stremio catalog type `channel`.
 *
 * Do not treat `tv` as live: in this app it is the series synonym.
 */
object LivePlaybackUiPolicy {
    fun isLiveContentType(contentType: String?): Boolean {
        return contentType.equals("channel", ignoreCase = true)
    }

    fun nextLiveLatch(playerReportsLive: Boolean, previouslyLatched: Boolean): Boolean {
        return previouslyLatched || playerReportsLive
    }

    /** First duration seen for [mediaKey] (0 = none yet) and whether it has grown since. */
    data class DurationGrowth(
        val mediaKey: String? = null,
        val firstDurationMs: Long = 0L,
        val grew: Boolean = false
    )

    /**
     * MPV can seek a live HLS stream inside its cache, so it reports it seekable; its duration,
     * though, is what it has loaded so far and keeps growing, while a VOD's stays put. Readings
     * taken before MPV reports the requested media are skipped: they can still be the previous
     * file's.
     */
    fun nextDurationGrowth(
        previous: DurationGrowth,
        mediaKey: String?,
        durationMs: Long,
        fromRequestedMedia: Boolean
    ): DurationGrowth {
        val current = if (previous.mediaKey == mediaKey) previous else DurationGrowth(mediaKey)
        if (!fromRequestedMedia || durationMs <= 0L || current.grew) return current
        if (current.firstDurationMs == 0L) return current.copy(firstDurationMs = durationMs)
        return if (durationMs > current.firstDurationMs + LIVE_DURATION_GROWTH_MS) current.copy(grew = true) else current
    }

    /** Growth past the first reading that marks a live stream (a VOD's duration only settles by a little). */
    const val LIVE_DURATION_GROWTH_MS = 10_000L

    /**
     * The single live/VOD decision the player UI and key handling consume (via
     * `PlayerUiState.isLive` / `PlaybackTimelineState.isLive`).
     *
     * [knownLiveItem]: a Sports addon event or 24/7 channel listed by a live, upcoming, per-sport
     * or channels catalog (never a replay, which is VOD), known before the stream reports anything.
     */
    fun isLivePlayback(
        playerReportsLive: Boolean,
        contentType: String?,
        latchedLive: Boolean = false,
        knownLiveItem: Boolean = false
    ): Boolean {
        return knownLiveItem ||
            latchedLive ||
            playerReportsLive ||
            isLiveContentType(contentType)
    }

    /**
     * ExoPlayer's live signal: a live window, or a prepared stream with no duration that cannot
     * be seeked (e.g. an MPEG-TS channel over plain HTTP, which Media3 does not flag as live).
     */
    fun exoReportsLive(
        isCurrentMediaItemLive: Boolean,
        playbackState: Int,
        durationMs: Long,
        isCurrentMediaItemSeekable: Boolean,
        vodContent: Boolean = false
    ): Boolean {
        if (isCurrentMediaItemLive) return true
        // A movie/episode file whose length is unknown (no Content-Length, extractor without a seek
        // map) is still a file, not a live channel. Treating it as live latches the player into
        // live mode and every seek (+10 s, scrubbing) is dropped, so only a real live window counts.
        if (vodContent) return false
        return playbackState == androidx.media3.common.Player.STATE_READY &&
            durationMs == androidx.media3.common.C.TIME_UNSET &&
            !isCurrentMediaItemSeekable
    }
}

/** Accumulates wall-clock time spent actually playing a live stream. */
class LivePlaybackWatchClock {
    private var accumulatedMs = 0L
    private var segmentStartedAtElapsedMs: Long? = null

    fun reset() {
        accumulatedMs = 0L
        segmentStartedAtElapsedMs = null
    }

    fun watchedDurationMs(
        isLive: Boolean,
        isPlaying: Boolean,
        nowElapsedMs: Long
    ): Long {
        if (!isLive) {
            if (accumulatedMs != 0L || segmentStartedAtElapsedMs != null) {
                reset()
            }
            return 0L
        }
        if (isPlaying) {
            if (segmentStartedAtElapsedMs == null) {
                segmentStartedAtElapsedMs = nowElapsedMs
            }
        } else {
            val started = segmentStartedAtElapsedMs
            if (started != null) {
                accumulatedMs += (nowElapsedMs - started).coerceAtLeast(0L)
                segmentStartedAtElapsedMs = null
            }
        }
        val running = segmentStartedAtElapsedMs
            ?.let { (nowElapsedMs - it).coerceAtLeast(0L) }
            ?: 0L
        return accumulatedMs + running
    }
}
