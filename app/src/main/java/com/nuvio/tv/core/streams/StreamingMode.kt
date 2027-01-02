package com.nuvio.tv.core.streams

import com.nuvio.tv.core.build.AppFeaturePolicy
import com.nuvio.tv.core.plugin.PluginManager
import com.nuvio.tv.data.local.PlayerSettings
import com.nuvio.tv.domain.model.Addon
import com.nuvio.tv.domain.model.PluginRepository
import com.nuvio.tv.domain.model.ScraperInfo
import com.nuvio.tv.domain.model.SportsAddon
import kotlinx.coroutines.flow.first

/**
 * Streaming mode decides where videos come from. On (the default): CinemaOS's own sources. Off: the addons and plugins
 * the user installed. Installing them is always possible, and catalogs, metadata, subtitles, media servers and the
 * built-in live sports work the same either way.
 */
internal object StreamingMode {
    const val BUILT_IN_PLUGIN_MANIFEST =
        "https://raw.githubusercontent.com/cinema-os/CinemaOS-TV-App/cinemaos/plugins/cinemaos/manifest.json"

    /** Builds without plugin support have no sources of their own, so they always use the user's addons. */
    fun isOn(settings: PlayerSettings): Boolean = settings.streamingMode && AppFeaturePolicy.pluginsEnabled

    fun isBuiltInRepository(repository: PluginRepository): Boolean =
        repositoryKey(repository.url) == repositoryKey(BUILT_IN_PLUGIN_MANIFEST)

    /** True for the names CinemaOS's own movie, series and anime sources carry ("CinemaOS · MovieBox"). */
    fun isBuiltInSourceName(name: String?): Boolean =
        name != null && name.startsWith("CinemaOS") && name != SportsAddon.DISPLAY_NAME

    /** Ids CinemaOS's sources can look up. Anything else (an addon's own channel, say) only its addon can play. */
    fun canLookUp(videoId: String): Boolean = KNOWN_ID.containsMatchIn(videoId.trim())

    fun addons(streamingMode: Boolean, addons: List<Addon>, videoId: String): List<Addon> =
        if (!streamingMode || !canLookUp(videoId)) addons else addons.filter { SportsAddon.isSportsAddon(it) }

    /** False for a remembered link of the sources that are switched off now. */
    fun mayReplay(streamingMode: Boolean, sourceName: String?, videoId: String, userSourceNames: Set<String>): Boolean =
        if (streamingMode) !canLookUp(videoId) || sourceName !in userSourceNames else !isBuiltInSourceName(sourceName)

    fun scrapers(
        streamingMode: Boolean,
        scrapers: List<ScraperInfo>,
        repositories: List<PluginRepository>
    ): List<ScraperInfo> {
        val builtIn = repositories.filter(::isBuiltInRepository).mapTo(HashSet()) { it.id }
        return scrapers.filter { (it.repositoryId in builtIn) == streamingMode }
    }

    private fun repositoryKey(url: String): String =
        url.trim().substringBefore('?').trimEnd('/').removeSuffix("/manifest.json").lowercase()

    private val KNOWN_ID = Regex(
        "^(tt\\d+|\\d+(:|$)|(tmdb|imdb|tvdb|kitsu|anilist|mal|myanimelist|anidb|anime)[:/])",
        RegexOption.IGNORE_CASE
    )
}

/** The plugin providers playback may ask. The plugin switch covers the user's own plugins, not the built-in ones. */
internal suspend fun PluginManager.playbackScrapers(streamingMode: Boolean): List<ScraperInfo> {
    val available = if (streamingMode) scrapers.first().filter { it.enabled } else enabledScrapers.first()
    return if (available.isEmpty()) available else StreamingMode.scrapers(streamingMode, available, repositories.first())
}

/** Names the streams of the user's own addons, plugins and plugin repositories carry. */
internal suspend fun PluginManager.userSourceNames(addons: List<Addon>): Set<String> {
    val repositories = this.repositories.first()
    return buildSet {
        addons.filterNot { SportsAddon.isSportsAddon(it) }.mapTo(this) { it.displayName }
        StreamingMode.scrapers(false, scrapers.first(), repositories).mapTo(this) { it.name }
        repositories.filterNot(StreamingMode::isBuiltInRepository).mapTo(this) { it.name }
    }
}
