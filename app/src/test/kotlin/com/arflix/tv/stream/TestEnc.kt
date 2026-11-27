package com.arflix.tv.stream

import java.nio.ByteBuffer
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Builds an ADIKENC1 blob in tests (mirror of adik-curator/adikenc.py; cross-checked by AdikEncFormatTest). */
object TestEnc {
    class Built(val ck: ByteArray, val blob: ByteArray, val plain: ByteArray, val header: EncHeader)

    fun build(plain: ByteArray, chunkSize: Int): Built {
        val ck = ByteArray(32) { (it * 7 + 3).toByte() }
        val prefix = byteArrayOf(1, 2, 3, 4)
        val uuid = ByteArray(16) { (it + 40).toByte() }
        val count = ((plain.size + chunkSize - 1) / chunkSize)
        val head = ByteBuffer.allocate(64)
            .put("ADIKENC1".toByteArray()).putShort(1).putInt(chunkSize).putLong(plain.size.toLong())
            .putInt(count).put(prefix).put(uuid).array()
        val out = java.io.ByteArrayOutputStream().apply { write(head) }
        for (i in 0 until count) {
            val part = plain.copyOfRange(i * chunkSize, minOf(plain.size, (i + 1) * chunkSize))
            val nonce = ByteBuffer.allocate(12).put(prefix).putLong(i.toLong()).array()
            val aad = ByteBuffer.allocate(30).put("ADIK1".toByteArray()).put(uuid).putLong(i.toLong())
                .put(if (i == count - 1) 1 else 0).array()
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(ck, "AES"), GCMParameterSpec(128, nonce))
            c.updateAAD(aad)
            out.write(c.doFinal(part))
        }
        val blob = out.toByteArray()
        return Built(ck, blob, plain, AdikEncFormat.parseHeader(blob.copyOfRange(0, 64)))
    }
}
