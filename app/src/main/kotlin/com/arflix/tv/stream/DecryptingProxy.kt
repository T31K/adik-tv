package com.arflix.tv.stream

import android.util.Log
import java.io.BufferedInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import javax.crypto.AEADBadTagException

/** Ranged read of ciphertext bytes from R2 (or a test blob). Throws [UrlExpired] when the presigned URL died. */
fun interface CipherSource {
    fun read(offset: Long, length: Int): ByteArray
}

class UrlExpired : IOException("presigned URL expired")

/**
 * A tiny HTTP server on 127.0.0.1 that libVLC reads like a normal seekable MKV.
 * It maps each byte range to ADIKENC1 chunks, fetches their ciphertext, verifies and
 * decrypts each one (AES-GCM), and serves plaintext. Plaintext lives only in a small
 * in-memory LRU (16 chunks); nothing is written to disk. Requests without the random
 * per-session secret in the path get 403. A chunk that fails verification twice cuts
 * the connection, so unverified bytes never reach the player.
 */
class DecryptingProxy(
    ck: ByteArray,
    private val header: EncHeader,
    source: CipherSource,
    private val onExpired: () -> CipherSource
) {
    private val ck = ck.copyOf()
    @Volatile private var source = source
    private val secret = ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
    private val cache = object : LinkedHashMap<Int, ByteArray>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, ByteArray>?) = size > CACHE_CHUNKS
    }
    private val prefetcher: ExecutorService = Executors.newSingleThreadExecutor { r -> Thread(r, "adik-prefetch").apply { isDaemon = true } }
    private var server: ServerSocket? = null
    @Volatile private var stopped = false

    /**
     * True once a chunk could not be delivered (failed verification, network down, URL refresh failed).
     * The player checks this so a cut stream shows an error instead of looking like the end of the movie.
     */
    @Volatile var failed = false
        private set

    fun start(): String {
        val s = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        server = s
        Thread({
            while (!stopped) {
                val sock = runCatching { s.accept() }.getOrNull() ?: break
                Thread({ handle(sock) }, "adik-proxy-conn").apply { isDaemon = true }.start()
            }
        }, "adik-proxy").apply { isDaemon = true }.start()
        return "http://127.0.0.1:${s.localPort}/$secret/movie"
    }

    fun stop() {
        stopped = true
        runCatching { server?.close() }
        prefetcher.shutdownNow()
        synchronized(cache) { cache.values.forEach { it.fill(0) }; cache.clear() }
        ck.fill(0)
    }

    private fun handle(sock: Socket) {
        sock.use { s ->
            try {
                s.soTimeout = 30_000
                val input = BufferedInputStream(s.getInputStream())
                val requestLine = readLine(input) ?: return
                var range: String? = null
                while (true) {
                    val line = readLine(input) ?: break
                    if (line.isEmpty()) break
                    if (line.startsWith("range:", ignoreCase = true)) range = line.substringAfter(':').trim()
                }
                val parts = requestLine.split(' ')
                val method = parts.getOrNull(0).orEmpty()
                val out = s.getOutputStream()
                if (parts.getOrNull(1) != "/$secret/movie") return writeHead(out, "403 Forbidden", emptyMap())
                if (method != "GET" && method != "HEAD") return writeHead(out, "405 Method Not Allowed", emptyMap())
                serve(out, method == "HEAD", range)
            } catch (e: StreamBroken) {
                failed = true
                warn("stream broken: ${e.message}")
            } catch (e: IOException) {
                // client closed (VLC seeks by dropping connections) — nothing to do
            } catch (e: Exception) {
                // never let a proxy thread take the app down
                failed = true
                warn("proxy error: ${e.javaClass.simpleName}: ${e.message}")
            }
        }
    }

    private fun serve(out: OutputStream, headOnly: Boolean, range: String?) {
        val total = header.plaintextSize
        var start = 0L
        var end = total - 1
        var partial = false
        if (range != null && range.startsWith("bytes=")) {
            val spec = range.removePrefix("bytes=").substringBefore(',')
            val a = spec.substringBefore('-')
            val b = spec.substringAfter('-', "")
            if (a.isEmpty()) {
                val suffix = b.toLongOrNull() ?: 0L
                start = (total - suffix).coerceAtLeast(0)
            } else {
                start = a.toLongOrNull() ?: 0L
                if (b.isNotEmpty()) end = minOf(b.toLongOrNull() ?: end, total - 1)
            }
            partial = true
        }
        if (start >= total || start > end) {
            return writeHead(out, "416 Range Not Satisfiable", mapOf("Content-Range" to "bytes */$total"))
        }
        val headers = linkedMapOf(
            "Content-Type" to "video/x-matroska",
            "Accept-Ranges" to "bytes",
            "Content-Length" to (end - start + 1).toString()
        )
        if (partial) headers["Content-Range"] = "bytes $start-$end/$total"
        writeHead(out, if (partial) "206 Partial Content" else "200 OK", headers)
        if (headOnly) return

        val range = AdikEncFormat.chunksFor(header, start, end)
        noteRequestStart(range.first)
        for (i in range) {
            val plain = plainChunk(i) ?: throw StreamBroken("chunk $i failed verification twice")
            val chunkStart = i.toLong() * header.chunkSize
            val from = (maxOf(start, chunkStart) - chunkStart).toInt()
            val to = (minOf(end, chunkStart + plain.size - 1) - chunkStart).toInt()
            out.write(plain, from, to - from + 1)
            lastServed = i
            prefetch(i + 1)
        }
        out.flush()
    }

    // ---- read plan -------------------------------------------------------------------------
    // One R2 request fetches a batch of consecutive chunks. Batches start at 1 chunk and double
    // (1, 2, 4 … MAX_BATCH) while playback runs straight through; a seek resets to 1 so the
    // picture comes back after a single small read, and bumps `generation` so queued prefetches
    // for the old position are skipped. Each chunk is fetched once (in-flight de-duplication).

    @Volatile private var lastServed = -1
    @Volatile private var batch = 1
    @Volatile private var generation = 0
    private val inflight = HashMap<Int, java.util.concurrent.CountDownLatch>()

    private fun noteRequestStart(first: Int) {
        val sequential = lastServed >= 0 && (first == lastServed || first == lastServed + 1)
        if (!sequential && lastServed >= 0) {
            batch = 1
            generation++
        }
    }

    /** Decrypted chunk i: from cache, from a fetch already in flight, or by fetching a batch starting at i. */
    private fun plainChunk(i: Int): ByteArray? {
        repeat(2) { attempt ->
            val wait: java.util.concurrent.CountDownLatch?
            val claimed: IntRange?
            synchronized(cache) {
                cache[i]?.let { return it }
                wait = inflight[i]
                claimed = if (wait == null) claimBatch(i) else null
            }
            if (wait != null) {
                wait.await()
                synchronized(cache) { cache[i] }?.let { return it }
                return@repeat // the other fetch failed — try ourselves
            }
            try {
                fetchBatch(claimed!!)
            } catch (e: AEADBadTagException) {
                warn("chunk batch ${claimed!!.first}..${claimed.last} failed verification (attempt ${attempt + 1})")
                batch = 1
            }
            synchronized(cache) { cache[i] }?.let { return it }
        }
        return null
    }

    /** Under the cache lock: reserve i and the following uncached, unclaimed chunks (up to `batch`). */
    private fun claimBatch(i: Int): IntRange {
        var last = i
        while (last + 1 < header.chunkCount && last + 1 - i < batch &&
            !cache.containsKey(last + 1) && !inflight.containsKey(last + 1)) last++
        for (c in i..last) inflight[c] = java.util.concurrent.CountDownLatch(1)
        return i..last
    }

    /** One ranged read for `chunks`, verify + decrypt each, cache them, release waiters. */
    private fun fetchBatch(chunks: IntRange) {
        try {
            val off = AdikEncFormat.chunkOffset(header, chunks.first)
            val len = (chunks.sumOf { AdikEncFormat.chunkCipherLen(header, it).toLong() }).toInt()
            val blob = fetch(off, len)
            var pos = 0
            val plains = ArrayList<Pair<Int, ByteArray>>(chunks.count())
            for (c in chunks) {
                val n = AdikEncFormat.chunkCipherLen(header, c)
                plains += c to AdikEncFormat.decryptChunk(ck, header, c, blob.copyOfRange(pos, pos + n))
                pos += n
            }
            synchronized(cache) { plains.forEach { (c, p) -> cache[c] = p } }
            batch = minOf(batch * 2, MAX_BATCH)
        } finally {
            synchronized(cache) { chunks.forEach { c -> inflight.remove(c)?.countDown() } }
        }
    }

    /**
     * `len` ciphertext bytes at `off`. Transient network errors are retried (3 tries, short backoff);
     * an expired URL is refreshed once. Anything that still fails becomes [StreamBroken].
     */
    private fun fetch(off: Long, len: Int): ByteArray {
        var refreshed = false
        var lastError: Exception? = null
        for (attempt in 0 until FETCH_TRIES) {
            try {
                return source.read(off, len)
            } catch (e: UrlExpired) {
                if (refreshed) throw StreamBroken("URL still expired after refresh")
                refreshed = true
                try {
                    synchronized(this) { source = onExpired() }
                } catch (r: Exception) {
                    throw StreamBroken("URL refresh failed: ${r.javaClass.simpleName}")
                }
            } catch (e: IOException) {
                lastError = e
                if (stopped) break
                Thread.sleep(BACKOFF_MS * (attempt + 1))
            }
        }
        throw StreamBroken("bytes at $off unreachable: ${lastError?.javaClass?.simpleName}")
    }

    @Volatile private var prefetchQueued = false

    /** Keep READ_AHEAD chunks ahead of the player warm, one batch at a time, on a single background thread. */
    private fun prefetch(from: Int) {
        if (stopped || prefetchQueued) return
        prefetchQueued = true
        val gen = generation
        runCatching {
            prefetcher.execute {
                prefetchQueued = false
                var i = from
                val end = minOf(from + READ_AHEAD, header.chunkCount)
                while (!stopped && gen == generation && i < end) {
                    val busy = synchronized(cache) { cache.containsKey(i) || inflight.containsKey(i) }
                    if (!busy && runCatching { plainChunk(i) }.getOrNull() == null) return@execute
                    i++
                }
            }
        }.onFailure { prefetchQueued = false }
    }

    /** Logging must never throw from a proxy thread (e.g. android.util.Log is absent on the JVM). */
    private fun warn(msg: String) {
        runCatching { Log.w(TAG, msg) }
    }

    private fun writeHead(out: OutputStream, status: String, headers: Map<String, String>) {
        val sb = StringBuilder("HTTP/1.1 $status\r\n")
        headers.forEach { (k, v) -> sb.append(k).append(": ").append(v).append("\r\n") }
        if (!headers.containsKey("Content-Length")) sb.append("Content-Length: 0\r\n")
        sb.append("Connection: close\r\n\r\n")
        out.write(sb.toString().toByteArray(Charsets.US_ASCII))
        out.flush()
    }

    private fun readLine(input: BufferedInputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val c = input.read()
            if (c < 0) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) return sb.toString().trimEnd('\r')
            if (sb.length > 8192) throw IOException("header too long")
            sb.append(c.toChar())
        }
    }

    private companion object {
        const val TAG = "AdikStream"
        // 1 MiB chunks: ≤ 48 MB plaintext in RAM, ~32 MB (~2 min at 2 Mbps) kept ahead,
        // the rest stays behind the play head for instant small rewinds.
        const val CACHE_CHUNKS = 48
        const val READ_AHEAD = 32
        const val MAX_BATCH = 16
        const val FETCH_TRIES = 3
        const val BACKOFF_MS = 300L
    }
}

/** A chunk could not be delivered; the connection is cut and [DecryptingProxy.failed] is set. */
class StreamBroken(message: String) : IOException(message)
