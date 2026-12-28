package com.arflix.tv.stream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class SubtitleFileTest {
    private val movieKey = ByteArray(32) { it.toByte() }
    private val uuid = ByteArray(16) { it.toByte() }

    // Written by adik-curator/adiksub.py: seal(srt, movieKey, uuid, nonce = 12 zero bytes).
    private val sealedByMac = Base64.getDecoder().decode(
        "QURJS1NVQjEAAAAAAAAAAAAAAAA/J5hBXvipBbTTXxvNVxMNuyzlSq/Jm6lAE6FTEUA/e2WY3WoL0TuvffGXRrkm/hErAV/4BIKoQSYjMogyEgfwvPJ5ZJKRItkcGGucJ1FHFg=="
    )

    @Test
    fun `opens a file made by the Mac tool`() {
        val cues = SubtitleFile.open(sealedByMac, SubtitleFile.keyFrom(movieKey), uuid)
        assertEquals(listOf(SubtitleCue(1000, 2500, "Hello, Amélie ♪")), cues)
    }

    @Test
    fun `refuses another movie's file and damaged bytes`() {
        val key = SubtitleFile.keyFrom(movieKey)
        assertTrue(runCatching { SubtitleFile.open(sealedByMac, key, ByteArray(16)) }.isFailure)
        val damaged = sealedByMac.copyOf().also { it[30] = (it[30] + 1).toByte() }
        assertTrue(runCatching { SubtitleFile.open(damaged, key, uuid) }.isFailure)
        assertTrue(runCatching { SubtitleFile.open("<Error/>".toByteArray(), key, uuid) }.isFailure)
    }

    @Test
    fun `shows the right line at each moment`() {
        val t = SubtitleTimeline(
            SubtitleFile.parse(
                "1\n00:00:01,000 --> 00:00:02,000\nOne\n\n2\n00:00:02,000 --> 00:00:04,000\n- Two\n- <i>Three</i>\n\n" +
                    "3\n00:00:03,000 --> 00:00:05,000\nFour\n"
            )
        )
        assertNull(t.textAt(999))
        assertEquals("One", t.textAt(1000))
        assertEquals("- Two\n- <i>Three</i>", t.textAt(2000))
        assertEquals("- Two\n- <i>Three</i>\nFour", t.textAt(3500))
        assertEquals("Four", t.textAt(4000))
        assertNull(t.textAt(5000))
        assertNull(SubtitleTimeline(emptyList()).textAt(0))
    }

    @Test
    fun `clock runs between reports, stops when paused, and doesn't run away in a stall`() {
        val c = SubtitleClock()
        c.report(10_000, nowMs = 500)
        assertEquals(10_200, c.at(700, playing = true))
        assertEquals(10_000, c.at(700, playing = false))
        assertEquals(10_600, c.at(9_000, playing = true))
        c.report(4_000, nowMs = 9_000) // jumped back
        assertEquals(4_000, c.at(9_000, playing = true))
    }
}
