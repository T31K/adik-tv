package com.arflix.tv.data.repository

import com.arflix.tv.data.api.TmdbApi
import com.arflix.tv.data.api.TmdbEpisode
import com.arflix.tv.data.api.TmdbSeasonDetails
import com.arflix.tv.megaflix.MegaflixLibraryBuilder
import com.google.common.truth.Truth.assertThat
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Test

/** TMDB lists every episode ever made; Details must only offer the ones this TV can play. */
class PlayableEpisodesTest {
    private val api = mockk<TmdbApi>()
    private val library = mockk<MegaflixLibraryBuilder>()
    private val repository = MediaRepository(mockk(relaxed = true), api, library, mockk(relaxed = true))

    init {
        coEvery { api.getTvSeason(7, any(), any(), any()) } answers {
            val season = secondArg<Int>()
            TmdbSeasonDetails(episodes = (1..4).map { TmdbEpisode(id = season * 10 + it, seasonNumber = season, episodeNumber = it) })
        }
    }

    @Test
    fun onlyUploadedEpisodesAreListedAlsoFromTheCache() = runTest {
        every { library.playableEpisodes(7) } returns setOf(1 to 1, 1 to 3)

        assertThat(repository.getSeasonEpisodes(7, 1).map { it.episodeNumber }).containsExactly(1, 3).inOrder()
        assertThat(repository.peekCachedSeasonEpisodes(7, 1)!!.map { it.episodeNumber }).containsExactly(1, 3).inOrder()

        // An upload while the season is cached shows up without waiting for the cache to expire.
        every { library.playableEpisodes(7) } returns setOf(1 to 1, 1 to 2, 1 to 3)
        assertThat(repository.getSeasonEpisodes(7, 1).map { it.episodeNumber }).containsExactly(1, 2, 3).inOrder()
    }

    @Test
    fun seasonPillsStopAtTheLastSeasonWithEpisodes() {
        every { library.playableEpisodes(7) } returns setOf(2 to 1, 3 to 5)
        assertThat(repository.playableSeasonCount(7, tmdbCount = 9)).isEqualTo(3)
        assertThat(repository.firstPlayableSeason(7)).isEqualTo(2)
    }

    @Test
    fun aShowOutsideTheLibraryKeepsWhatTmdbSays() = runTest {
        every { library.playableEpisodes(7) } returns emptySet()
        assertThat(repository.getSeasonEpisodes(7, 1)).hasSize(4)
        assertThat(repository.playableSeasonCount(7, tmdbCount = 9)).isEqualTo(9)
        assertThat(repository.firstPlayableSeason(7)).isEqualTo(1)
    }
}
