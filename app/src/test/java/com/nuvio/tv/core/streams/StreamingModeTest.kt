package com.nuvio.tv.core.streams

import com.nuvio.tv.domain.model.Addon
import com.nuvio.tv.domain.model.PluginRepository
import com.nuvio.tv.domain.model.ScraperInfo
import com.nuvio.tv.domain.model.SportsAddon
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamingModeTest {
    private val mine = addon("mine", "https://addon.example")
    private val sports = addon(SportsAddon.ADDON_ID, SportsAddon.BASE_URL)

    @Test
    fun `on keeps only the built-in addons for titles CinemaOS can look up`() {
        for (id in listOf("tt0137523", "tt0903747:1:2", "tmdb:550", "kitsu:42765:1", "550")) {
            assertEquals(listOf(sports), StreamingMode.addons(true, listOf(mine, sports), id))
        }
    }

    @Test
    fun `an addon's own channels play in both modes`() {
        assertEquals(listOf(mine), StreamingMode.addons(true, listOf(mine), "mychannels:news"))
        assertEquals(listOf(mine), StreamingMode.addons(false, listOf(mine), "mychannels:news"))
    }

    @Test
    fun `off uses every addon`() {
        assertEquals(listOf(mine, sports), StreamingMode.addons(false, listOf(mine, sports), "tt0137523"))
    }

    @Test
    fun `plugins are split by repository`() {
        val repositories = listOf(
            PluginRepository(id = "ours", name = "CinemaOS", url = StreamingMode.BUILT_IN_PLUGIN_MANIFEST),
            PluginRepository(id = "theirs", name = "Mine", url = "https://plugins.example/manifest.json")
        )
        val ours = scraper("ours")
        val theirs = scraper("theirs")
        assertEquals(listOf(ours), StreamingMode.scrapers(true, listOf(ours, theirs), repositories))
        assertEquals(listOf(theirs), StreamingMode.scrapers(false, listOf(ours, theirs), repositories))
    }

    @Test
    fun `live sports is not one of the switched sources`() {
        assertTrue(StreamingMode.isBuiltInSourceName("CinemaOS · MovieBox"))
        assertFalse(StreamingMode.isBuiltInSourceName(SportsAddon.DISPLAY_NAME))
        assertFalse(StreamingMode.isBuiltInSourceName("Torrentio"))
    }

    @Test
    fun `a remembered link of the switched off sources is not replayed`() {
        val mine = setOf("Torrentio")
        assertTrue(StreamingMode.mayReplay(true, "CinemaOS · MovieBox", "tt0137523", mine))
        assertFalse(StreamingMode.mayReplay(false, "CinemaOS · MovieBox", "tt0137523", mine))
        assertFalse(StreamingMode.mayReplay(true, "Torrentio", "tt0137523", mine))
        assertTrue(StreamingMode.mayReplay(false, "Torrentio", "tt0137523", mine))
        assertTrue(StreamingMode.mayReplay(true, "Jellyfin", "tt0137523", mine))
    }

    private fun addon(id: String, url: String) = Addon(
        id = id, name = id, version = "1", description = null, logo = null, baseUrl = url,
        catalogs = emptyList(), types = emptyList(), resources = emptyList()
    )

    private fun scraper(repository: String) = ScraperInfo(
        id = "scraper-$repository", name = repository, description = "", version = "1", filename = "s.js",
        supportedTypes = listOf("movie"), enabled = true, manifestEnabled = true, logo = null,
        contentLanguage = emptyList(), repositoryId = repository, formats = null
    )
}
