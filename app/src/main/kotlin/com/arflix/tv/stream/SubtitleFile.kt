package com.arflix.tv.stream

import java.io.ByteArrayInputStream
import java.util.zip.GZIPInputStream
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** One subtitle line (or two): shown from [startMs] until [endMs]. [text] may contain `<i>` tags. */
data class SubtitleCue(val startMs: Long, val endMs: Long, val text: String)

/**
 * ADIKSUB1, the encrypted subtitle file of a stream movie (written by adik-curator/adiksub.py):
 * "ADIKSUB1" | nonce(12) | AES-256-GCM(gzip(SRT)), key = HMAC-SHA256(movie key, "adik-subtitle-v1"),
 * aad = "ADIKSUB1" + movie uuid.
 */
object SubtitleFile {
    private val MAGIC = "ADIKSUB1".toByteArray(Charsets.US_ASCII)
    private const val NONCE = 12
    private val STAMP =
        Regex("""(\d+):(\d\d):(\d\d)[,.](\d{3})\s*-->\s*(\d+):(\d\d):(\d\d)[,.](\d{3})""")

    /** The subtitle key derived from the movie key, so the movie key itself needn't be kept around. */
    fun keyFrom(movieKey: ByteArray): ByteArray = Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(movieKey, "HmacSHA256"))
        doFinal("adik-subtitle-v1".toByteArray(Charsets.US_ASCII))
    }

    /** Decrypts and parses; throws if the file is damaged or belongs to another movie. */
    fun open(blob: ByteArray, subtitleKey: ByteArray, movieUuid: ByteArray): List<SubtitleCue> {
        val body = MAGIC.size + NONCE
        require(blob.size > body && blob.copyOf(MAGIC.size).contentEquals(MAGIC)) { "not a subtitle file" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE, SecretKeySpec(subtitleKey, "AES"),
            GCMParameterSpec(128, blob.copyOfRange(MAGIC.size, body))
        )
        cipher.updateAAD(MAGIC + movieUuid)
        val zipped = cipher.doFinal(blob, body, blob.size - body)
        return parse(GZIPInputStream(ByteArrayInputStream(zipped)).readBytes().toString(Charsets.UTF_8))
    }

    fun parse(srt: String): List<SubtitleCue> =
        srt.replace("\r\n", "\n").trim().split(Regex("\n\\s*\n")).mapNotNull { block ->
            val lines = block.lines()
            val at = lines.indexOfFirst { STAMP.containsMatchIn(it) }
            if (at < 0) return@mapNotNull null
            val n = STAMP.find(lines[at])!!.groupValues.drop(1).map { it.toLong() }
            val text = lines.drop(at + 1).joinToString("\n").trim()
            val start = ((n[0] * 60 + n[1]) * 60 + n[2]) * 1000 + n[3]
            val end = ((n[4] * 60 + n[5]) * 60 + n[6]) * 1000 + n[7]
            if (text.isEmpty() || end <= start) null else SubtitleCue(start, end, text)
        }.sortedBy { it.startMs }
}

/** Looks up what to show at a moment. Cues must be sorted by start. */
class SubtitleTimeline(private val cues: List<SubtitleCue>) {
    /** The text at [ms], or null. Lines that overlap are stacked, earliest on top. */
    fun textAt(ms: Long): String? {
        var lo = 0
        var hi = cues.size // first cue starting after ms
        while (lo < hi) {
            val mid = (lo + hi) / 2
            if (cues[mid].startMs <= ms) lo = mid + 1 else hi = mid
        }
        return cues.subList((lo - OVERLAP_LOOKBACK).coerceAtLeast(0), lo)
            .filter { ms < it.endMs }
            .joinToString("\n") { it.text }
            .ifEmpty { null }
    }

    private companion object {
        const val OVERLAP_LOOKBACK = 6
    }
}

/**
 * VLC reports its position only a few times per second. This fills the gaps with the wall
 * clock so a subtitle appears on time, and never runs far ahead when playback stalls.
 */
class SubtitleClock {
    private var positionMs = 0L
    private var reportedAt = 0L

    @Synchronized
    fun report(positionMs: Long, nowMs: Long) {
        this.positionMs = positionMs
        reportedAt = nowMs
    }

    @Synchronized
    fun at(nowMs: Long, playing: Boolean): Long =
        if (playing) positionMs + (nowMs - reportedAt).coerceIn(0L, MAX_AHEAD_MS) else positionMs

    private companion object {
        const val MAX_AHEAD_MS = 600L
    }
}
