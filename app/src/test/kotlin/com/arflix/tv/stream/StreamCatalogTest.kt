package com.arflix.tv.stream

import android.util.Base64
import android.util.Log
import com.google.common.truth.Truth.assertThat
import com.google.gson.Gson
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test

class StreamCatalogTest {
    private val api = mockk<StreamApi>()
    private val keys = mockk<StreamKeys>(relaxed = true)
    private val catalog = StreamCatalog(api, keys)

    private val movie = """{"id":"m","tmdb_id":1,"title":"M","plaintext_size":5}"""
    private val episode = """{"id":"e","tmdb_id":7,"title":"Show","season":1,"episode":2,"plaintext_size":5}"""

    private fun answer(json: String) {
        coEvery { api.movies(any(), any(), any(), any()) } returns Gson().fromJson(json, StreamMoviesDto::class.java)
    }

    private fun status(s: String) {
        coEvery { api.pair(any(), any()) } returns PairResponseDto("S_1", "CODE", s)
    }

    @Before fun setUp() {
        mockkStatic(Base64::class, Log::class)
        every { Base64.encodeToString(any(), any()) } returns "x"
        every { Log.w(any(), any<String>()) } returns 0
        coEvery { api.challenge(any(), any()) } returns ChallengeDto("n")
        status("approved")
    }

    @After fun tearDown() = unmockkAll()

    @Test fun episodesArriveInTheirOwnListAndCountAsAChange() = runTest {
        answer("""{"items":[$movie],"episodes":[]}""")
        assertThat(catalog.refresh()).isTrue()

        answer("""{"items":[$movie],"episodes":[$episode]}""")
        assertThat(catalog.refresh()).isTrue()
        assertThat(catalog.movies.value.map { it.id }).containsExactly("m")
        assertThat(catalog.episodes.value.single()).isEqualTo(StreamEpisodeDto("e", 7, "Show", 1, 2))
        assertThat(catalog.refresh()).isFalse()
    }

    @Test fun aServerWithoutEpisodesStillGivesMovies() = runTest {
        answer("""{"items":[$movie]}""")
        assertThat(catalog.refresh()).isTrue()
        assertThat(catalog.movies.value).hasSize(1)
        assertThat(catalog.episodes.value).isEmpty()
    }

    @Test fun aRevokedTvLosesItsShowsToo() = runTest {
        answer("""{"items":[],"episodes":[$episode]}""")
        catalog.refresh()
        status("revoked")
        assertThat(catalog.refresh()).isTrue()
        assertThat(catalog.episodes.value).isEmpty()
    }
}
