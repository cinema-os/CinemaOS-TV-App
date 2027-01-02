package com.nuvio.tv.core.player

import com.nuvio.tv.data.local.StreamAutoPlayMode
import com.nuvio.tv.domain.model.Stream
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class PreferredLanguageTest {
    @After
    fun reset() {
        autoPlayPreferredAudioHint = "English"
    }

    private fun stream(title: String, addon: String = "CinemaOS · MovieBox HD") = Stream(
        name = "MovieBox HD · 1080p", title = title, description = null, url = "https://v.example/1", ytId = null,
        infoHash = null, fileIdx = null, externalUrl = null, behaviorHints = null, addonName = addon, addonLogo = null
    )

    @Test
    fun theSettingNamesTheSourceLanguage() {
        assertEquals("Hindi", sourceLanguageFor("hi"))
        assertEquals("Portuguese", sourceLanguageFor("pt-BR"))
        assertEquals("Original", sourceLanguageFor("original"))
        assertEquals("English", sourceLanguageFor("default"))
        assertEquals("Tamil", sourceLanguageFor("device", Locale.forLanguageTag("ta-IN")))
    }

    @Test
    fun theFirstSourceOnlyStartsEarlyInTheChosenLanguage() {
        autoPlayPreferredAudioHint = "Hindi"
        val first = StreamAutoPlayMode.FIRST_STREAM
        assertTrue(StreamAutoPlaySelector.mayStartEarly(stream("MovieBox · 1080p · Hindi"), first, false))
        assertFalse(StreamAutoPlaySelector.mayStartEarly(stream("MovieBox · 1080p · English"), first, false))
        assertFalse(StreamAutoPlaySelector.mayStartEarly(stream("1080p", "CinemaOS · Movy"), first, false))
        assertTrue(StreamAutoPlaySelector.mayStartEarly(stream("1080p · English"), StreamAutoPlayMode.REGEX_MATCH, false))
        autoPlayPreferredAudioHint = "English"
        assertTrue(StreamAutoPlaySelector.mayStartEarly(stream("1080p", "CinemaOS · Movy"), first, false))
    }
}
