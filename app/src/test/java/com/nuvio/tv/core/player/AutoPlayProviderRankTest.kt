package com.nuvio.tv.core.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoPlayProviderRankTest {
    @Test
    fun everyMovieSourceHasItsOwnPlaceInTheOrder() {
        val order = listOf(
            "Movy", "HdHub", "Wing", "MovieBox HD", "Neo", "4Movies", "LMScript", "MoveNerds", "RadicalMovies", "Hindmoviez", "4KHDHub", "VegaMovies",
            "HDhub4u", "Movies4u", "MoviesDrive", "VidRock", "Punkflix", "PurStream", "NetMovie", "111477", "DesiFlix", "Vidly", "SkyMoviesHD", "MoviezWap", "StreamHub", "MovieBox", "Neo Files", "KMMovies", "ExtraFlix",
        )
        val ranks = order.map { autoPlayProviderRank("CinemaOS · $it") }
        assertEquals(ranks.sortedDescending(), ranks)
        assertEquals(order.size, ranks.toSet().size)
        assertTrue(ranks.all { it > 0 })
    }
}
