package jp.espresso3389.methings.backup

import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.PushbackInputStream
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.text.Normalizer
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Passphrase-encrypted container: PBKDF2-HMAC-SHA256 and AES-256-GCM.
 *
 * Header: magic (8), version (1), iterations (4), salt (16), nonce prefix (7). Then chunks of up to
 * [CHUNK] plain bytes, each followed by its tag. A chunk's nonce holds its number and whether it is the
 * last one, so reordered, missing or cut-off chunks fail. The header is authenticated with every chunk.
 */
object BackupFile {
    class UnreadableException(val firstChunk: Boolean) :
        IOException(if (firstChunk) "Wrong passphrase, or the file is damaged" else "The file is damaged or incomplete")

    class NotABackupException : IOException("Not a me.things backup, or made by a newer version")

    const val MIN_PASSPHRASE = 10
    private val MAGIC = "MTBACKUP".toByteArray(Charsets.US_ASCII)
    private const val VERSION: Byte = 1
    private const val ITERATIONS = 600_000
    private const val CHUNK = 256 * 1024
    private const val TAG = 16
    private const val HEADER = 8 + 1 + 4 + 16 + 7

    fun encrypt(out: OutputStream, passphrase: String): OutputStream {
        val random = ByteArray(16 + 7).also { SecureRandom().nextBytes(it) }
        val header = ByteBuffer.allocate(HEADER).put(MAGIC).put(VERSION).putInt(ITERATIONS).put(random).array()
        val key = key(passphrase, random.copyOf(16), ITERATIONS)
        out.write(header)
        return Encrypting(out, key, header)
    }

    fun decrypt(input: InputStream, passphrase: String): InputStream {
        val header = ByteArray(HEADER)
        try { DataInputStream(input).readFully(header) } catch (_: IOException) { throw NotABackupException() }
        val b = ByteBuffer.wrap(header)
        val magic = ByteArray(8).also { b.get(it) }
        if (!magic.contentEquals(MAGIC) || b.get() != VERSION) throw NotABackupException()
        val iterations = b.getInt()
        if (iterations !in 100_000..10_000_000) throw NotABackupException()
        val salt = ByteArray(16).also { b.get(it) }
        return Decrypting(PushbackInputStream(input.buffered(), 1), key(passphrase, salt, iterations), header)
    }

    private fun key(passphrase: String, salt: ByteArray, iterations: Int): SecretKeySpec {
        // The same text typed on another keyboard may use different code points.
        val spec = PBEKeySpec(Normalizer.normalize(passphrase, Normalizer.Form.NFKC).toCharArray(), salt, iterations, 256)
        try {
            return SecretKeySpec(SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded, "AES")
        } finally {
            spec.clearPassword()
        }
    }

    private fun Cipher.start(mode: Int, key: SecretKeySpec, header: ByteArray, number: Int, last: Boolean) {
        val nonce = ByteBuffer.allocate(12).put(header, HEADER - 7, 7).putInt(number).put(if (last) 1 else 0).array()
        init(mode, key, GCMParameterSpec(TAG * 8, nonce))
        updateAAD(header)
    }

    private class Encrypting(private val out: OutputStream, private val key: SecretKeySpec, private val header: ByteArray) : OutputStream() {
        private val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        private val buf = ByteArray(CHUNK)
        private var used = 0
        private var number = 0
        private var closed = false

        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

        override fun write(b: ByteArray, off: Int, len: Int) {
            var at = off
            var left = len
            while (left > 0) {
                if (used == CHUNK) emit(last = false)
                val n = minOf(left, CHUNK - used)
                System.arraycopy(b, at, buf, used, n)
                used += n; at += n; left -= n
            }
        }

        private fun emit(last: Boolean) {
            cipher.start(Cipher.ENCRYPT_MODE, key, header, number++, last)
            out.write(cipher.doFinal(buf, 0, used))
            used = 0
        }

        /** Without this the file has no last chunk and will be refused. */
        override fun close() {
            if (closed) return
            closed = true
            out.use { emit(last = true); it.flush() }
        }
    }

    private class Decrypting(private val input: PushbackInputStream, private val key: SecretKeySpec, private val header: ByteArray) : InputStream() {
        private val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        private val buf = ByteArray(CHUNK + TAG)
        private var plain = ByteArray(0)
        private var at = 0
        private var number = 0
        private var finished = false

        /** False at the verified end of the file. */
        private fun fill(): Boolean {
            while (at == plain.size) {
                if (finished) return false
                var n = 0
                while (n < buf.size) { val r = input.read(buf, n, buf.size - n); if (r < 0) break; n += r }
                val next = input.read()
                if (next >= 0) input.unread(next)
                cipher.start(Cipher.DECRYPT_MODE, key, header, number, last = next < 0)
                plain = try { cipher.doFinal(buf, 0, n) } catch (_: GeneralSecurityException) { throw UnreadableException(number == 0) }
                at = 0; number++; finished = next < 0
            }
            return true
        }

        override fun read(): Int = if (fill()) plain[at++].toInt() and 0xff else -1

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (!fill()) return -1
            val n = minOf(len, plain.size - at)
            System.arraycopy(plain, at, b, off, n)
            at += n
            return n
        }

        override fun close() = input.close()
    }
}
