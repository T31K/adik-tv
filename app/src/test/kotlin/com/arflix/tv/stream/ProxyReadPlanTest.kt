package com.arflix.tv.stream

import com.google.common.truth.Truth.assertThat
import org.junit.After
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Collections

/** The proxy's read plan: few R2 requests, no duplicates, fast first byte after a seek. */
class ProxyReadPlanTest {
    private val chunk = 1024
    private val built = TestEnc.build(ByteArray(64 * chunk) { (it % 239).toByte() }, chunk)
    private val reads = Collections.synchronizedList(mutableListOf<Pair<Long, Int>>())
    private val source = CipherSource { off, len ->
        reads += off to len
        built.blob.copyOfRange(off.toInt(), off.toInt() + len)
    }
    private var proxy: DecryptingProxy? = null

    @After
    fun tearDown() { proxy?.stop() }

    private fun start() = DecryptingProxy(built.ck, built.header, source) { source }.also { proxy = it }.start()

    private fun get(url: String, range: String? = null): ByteArray {
        val c = URL(url).openConnection() as HttpURLConnection
        range?.let { c.setRequestProperty("Range", it) }
        val out = ByteArrayOutputStream()
        c.inputStream.use { it.copyTo(out) }
        return out.toByteArray()
    }

    private fun chunksIn(read: Pair<Long, Int>): IntRange {
        val step = chunk + AdikEncFormat.TAG
        val first = ((read.first - AdikEncFormat.HEADER_SIZE) / step).toInt()
        return first until first + (read.second + step - 1) / step
    }

    @Test
    fun sequentialPlaybackUsesFewRequestsAndReturnsExactBytes() {
        val body = get(start())
        assertThat(body).isEqualTo(built.plain)
        Thread.sleep(200)
        // 64 chunks with doubling windows 1,2,4,8,16,16,16… → well under one request per chunk
        assertThat(reads.size).isAtMost(10)
    }

    @Test
    fun noChunkIsFetchedTwice() {
        get(start())
        Thread.sleep(200)
        val fetched = reads.flatMap { chunksIn(it).toList() }
        assertThat(fetched).containsNoDuplicates()
    }

    @Test
    fun aSeekStartsSmallSoThePictureComesBackFast() {
        val url = start()
        get(url, "bytes=0-${8 * chunk - 1}")        // play the first few seconds
        Thread.sleep(200)
        reads.clear()
        val target = 50L * chunk + 10               // jump far ahead
        val body = get(url, "bytes=$target-${target + 99}")
        assertThat(body).isEqualTo(built.plain.copyOfRange(target.toInt(), target.toInt() + 100))
        val first = reads.first()
        assertThat(chunksIn(first).first).isEqualTo(50)
        assertThat(first.second).isEqualTo(chunk + AdikEncFormat.TAG) // exactly one chunk first
    }

    @Test
    fun recentChunksStayCachedForASmallRewind() {
        val url = start()
        get(url, "bytes=0-${20 * chunk - 1}")
        Thread.sleep(200)
        reads.clear()
        get(url, "bytes=${15 * chunk}-${16 * chunk - 1}") // ⟲ a little
        Thread.sleep(100)
        assertThat(reads.flatMap { chunksIn(it).toList() }).doesNotContain(15)
    }
}
