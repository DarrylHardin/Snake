package com.snakes.game

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.BadPaddingException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import kotlin.math.max
import kotlin.math.min

/** The real vault and the optional decoy vault each have their own PIN, key and storage. */
enum class Profile(val prefsName: String, val dirName: String) {
    MAIN("mm_keys", "vault"),
    DECOY("mm_keys_decoy", "vault_decoy"),
}

/**
 * How the keys fit together:
 *
 *  - A random 256-bit "data key" encrypts every photo, video, thumbnail and the index.
 *  - The data key is encrypted with a key derived from your PIN (PBKDF2-SHA256, 150k rounds).
 *  - That result is encrypted again with a key that lives inside the phone's secure
 *    hardware (Android Keystore) and can never be copied off the device.
 *  - Optional fingerprint unlock keeps another copy of the data key, encrypted with a
 *    Keystore key that only works right after a successful fingerprint scan.
 */
object KeyManager {
    private const val DEVICE_ALIAS = "mm_device_wrap"
    private const val BIO_ALIAS = "mm_bio_wrap"
    private const val ITERATIONS = 150_000
    const val MIN_PIN = 6
    private val rng = SecureRandom()

    private fun prefs(ctx: Context, p: Profile = Profile.MAIN) =
        ctx.getSharedPreferences(p.prefsName, Context.MODE_PRIVATE)

    fun isSetUp(ctx: Context, p: Profile = Profile.MAIN): Boolean = prefs(ctx, p).contains("blob")

    fun create(ctx: Context, pin: CharArray, p: Profile = Profile.MAIN): SecretKey {
        val dataKey = ByteArray(32).also { rng.nextBytes(it) }
        store(ctx, pin, dataKey, p)
        return SecretKeySpec(dataKey, "AES")
    }

    /** Returns the data key, or null if the PIN is wrong for this profile. */
    fun unlock(ctx: Context, pin: CharArray, p: Profile = Profile.MAIN): SecretKey? {
        val sp = prefs(ctx, p)
        val salt = unb64(sp.getString("salt", null) ?: return null)
        val iterations = sp.getInt("iter", ITERATIONS)
        val outer = unb64(sp.getString("blob", null) ?: return null)
        val inner = deviceDecrypt(outer)
        val kek = deriveKey(pin, salt, iterations)
        return try {
            SecretKeySpec(gcmDecrypt(kek, inner), "AES")
        } catch (e: BadPaddingException) { // AEADBadTagException = wrong PIN
            null
        }
    }

    /**
     * Tries the PIN against the real vault and (if set) the decoy. Both are always checked so
     * the time taken doesn't hint at which one matched.
     */
    fun unlockAny(ctx: Context, pin: CharArray): Pair<Profile, SecretKey>? {
        val main = unlock(ctx, pin.copyOf(), Profile.MAIN)
        val decoy = if (isSetUp(ctx, Profile.DECOY)) unlock(ctx, pin.copyOf(), Profile.DECOY) else null
        return when {
            main != null -> Profile.MAIN to main
            decoy != null -> Profile.DECOY to decoy
            else -> null
        }
    }

    fun changePin(ctx: Context, oldPin: CharArray, newPin: CharArray, p: Profile = Profile.MAIN): Boolean {
        val key = unlock(ctx, oldPin, p) ?: return false
        store(ctx, newPin, key.encoded, p)
        return true
    }

    fun removeDecoy(ctx: Context) {
        prefs(ctx, Profile.DECOY).edit().clear().commit()
    }

    // ---- brute-force protection (shared by both PINs) ----
    fun lockoutRemainingMs(ctx: Context): Long =
        max(0L, prefs(ctx).getLong("lockUntil", 0L) - System.currentTimeMillis())

    fun recordFailure(ctx: Context) {
        val sp = prefs(ctx)
        val fails = sp.getInt("fails", 0) + 1
        val e = sp.edit().putInt("fails", fails)
        if (fails >= 5) {
            val wait = 30_000L * (1L shl min(fails - 5, 7)) // 30s, 1m, 2m ... up to ~1h
            e.putLong("lockUntil", System.currentTimeMillis() + wait)
        }
        e.commit()
    }

    fun recordSuccess(ctx: Context) {
        prefs(ctx).edit().putInt("fails", 0).putLong("lockUntil", 0L).commit()
    }

    // ---- fingerprint unlock (real vault only) ----
    fun bioEnabled(ctx: Context): Boolean = prefs(ctx).contains("bio_blob")

    /** A fresh fingerprint-protected key; the returned cipher must be unlocked by BiometricPrompt. */
    fun bioEncryptCipher(): Cipher {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (ks.containsAlias(BIO_ALIAS)) ks.deleteEntry(BIO_ALIAS)
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(BIO_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setUserAuthenticationRequired(true)
                .setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG)
                .setInvalidatedByBiometricEnrollment(true)
                .build()
        )
        val key = gen.generateKey()
        return Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key) }
    }

    fun bioSave(ctx: Context, unlockedCipher: Cipher, dataKey: SecretKey) {
        val blob = unlockedCipher.iv + unlockedCipher.doFinal(dataKey.encoded)
        prefs(ctx).edit().putString("bio_blob", b64(blob)).commit()
    }

    /** Throws KeyPermanentlyInvalidatedException if fingerprints changed since it was set up. */
    fun bioDecryptCipher(ctx: Context): Cipher {
        val blob = unb64(prefs(ctx).getString("bio_blob", null) ?: throw IOException("Fingerprint unlock is off"))
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val key = ks.getKey(BIO_ALIAS, null) as? SecretKey ?: throw IOException("Fingerprint key missing")
        return Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, blob, 0, 12))
        }
    }

    fun bioOpen(ctx: Context, unlockedCipher: Cipher): SecretKey {
        val blob = unb64(prefs(ctx).getString("bio_blob", null) ?: throw IOException("Fingerprint unlock is off"))
        return SecretKeySpec(unlockedCipher.doFinal(blob, 12, blob.size - 12), "AES")
    }

    fun bioDisable(ctx: Context) {
        prefs(ctx).edit().remove("bio_blob").commit()
        runCatching {
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            if (ks.containsAlias(BIO_ALIAS)) ks.deleteEntry(BIO_ALIAS)
        }
    }

    // ---- shared helpers ----
    fun deriveKey(secret: CharArray, salt: ByteArray, iterations: Int): SecretKey {
        val spec = PBEKeySpec(secret, salt, iterations, 256)
        try {
            val bytes = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
            return SecretKeySpec(bytes, "AES")
        } finally {
            spec.clearPassword()
        }
    }

    private fun store(ctx: Context, pin: CharArray, dataKey: ByteArray, p: Profile) {
        val salt = ByteArray(16).also { rng.nextBytes(it) }
        val kek = deriveKey(pin, salt, ITERATIONS)
        val outer = deviceEncrypt(gcmEncrypt(kek, dataKey))
        prefs(ctx, p).edit()
            .putString("salt", b64(salt))
            .putInt("iter", ITERATIONS)
            .putString("blob", b64(outer))
            .commit()
    }

    private fun gcmEncrypt(key: SecretKey, plain: ByteArray): ByteArray {
        val iv = ByteArray(12).also { rng.nextBytes(it) }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
        return iv + c.doFinal(plain)
    }

    private fun gcmDecrypt(key: SecretKey, blob: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, blob, 0, 12))
        return c.doFinal(blob, 12, blob.size - 12)
    }

    private fun deviceKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(DEVICE_ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(
                DEVICE_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    private fun deviceEncrypt(plain: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, deviceKey()) // Keystore picks a fresh random IV
        return c.iv + c.doFinal(plain)
    }

    private fun deviceDecrypt(blob: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, deviceKey(), GCMParameterSpec(128, blob, 0, 12))
        return c.doFinal(blob, 12, blob.size - 12)
    }

    private fun b64(b: ByteArray) = Base64.encodeToString(b, Base64.NO_WRAP)
    private fun unb64(s: String) = Base64.decode(s, Base64.NO_WRAP)
}

/**
 * Streaming file encryption: AES-256-GCM in 64 KB chunks, so even large videos
 * never need to fit in memory. Each chunk has its own nonce (random prefix + counter)
 * and authentication tag; the final chunk is marked so truncation is detected.
 *
 * Format: "MMV1" | 8-byte nonce prefix | chunk ciphertexts (each up to 64 KB + 16-byte tag)
 */
object FileCrypto {
    internal const val CHUNK = 64 * 1024
    internal const val TAG = 16
    internal val MAGIC = byteArrayOf('M'.code.toByte(), 'M'.code.toByte(), 'V'.code.toByte(), '1'.code.toByte())
    internal val rng = SecureRandom()

    fun encrypt(key: SecretKey, input: InputStream, out: OutputStream) {
        val prefix = ByteArray(8).also { rng.nextBytes(it) }
        out.write(MAGIC)
        out.write(prefix)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        var buf = ByteArray(CHUNK)
        var next = ByteArray(CHUNK)
        var n = readFully(input, buf)
        var counter = 0
        while (true) {
            val m = if (n == CHUNK) readFully(input, next) else 0
            val last = m == 0
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, nonce(prefix, counter)))
            cipher.updateAAD(byteArrayOf(if (last) 1.toByte() else 0.toByte()))
            out.write(cipher.doFinal(buf, 0, n))
            if (last) break
            val t = buf; buf = next; next = t
            n = m
            counter++
        }
        out.flush()
    }

    fun decrypt(key: SecretKey, input: InputStream, out: OutputStream) {
        DecryptingInputStream(key, input).let { src ->
            val buf = ByteArray(CHUNK)
            while (true) {
                val r = src.read(buf, 0, buf.size)
                if (r < 0) break
                out.write(buf, 0, r)
            }
        }
        out.flush()
    }

    internal fun nonce(prefix: ByteArray, counter: Int): ByteArray {
        val iv = ByteArray(12)
        System.arraycopy(prefix, 0, iv, 0, 8)
        iv[8] = (counter ushr 24).toByte()
        iv[9] = (counter ushr 16).toByte()
        iv[10] = (counter ushr 8).toByte()
        iv[11] = counter.toByte()
        return iv
    }

    /** Reads until the buffer is full or the stream ends. Returns bytes read (0 at EOF). */
    internal fun readFully(input: InputStream, buf: ByteArray): Int {
        var total = 0
        while (total < buf.size) {
            val r = input.read(buf, total, buf.size - total)
            if (r < 0) break
            total += r
        }
        return total
    }
}

/** Same format as FileCrypto.encrypt, but as a stream you write into (used for backups). */
class EncryptingOutputStream(private val key: SecretKey, private val out: OutputStream) : OutputStream() {
    private val prefix = ByteArray(8).also { FileCrypto.rng.nextBytes(it) }
    private val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    private val buf = ByteArray(FileCrypto.CHUNK)
    private var n = 0
    private var counter = 0
    private var closed = false

    init {
        out.write(FileCrypto.MAGIC)
        out.write(prefix)
    }

    override fun write(b: Int) {
        write(byteArrayOf(b.toByte()), 0, 1)
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        var o = off
        var l = len
        while (l > 0) {
            // A full chunk is only sealed once we know more data follows, so the
            // final chunk can always be marked as last when the stream is closed.
            if (n == buf.size) emit(last = false)
            val c = min(l, buf.size - n)
            System.arraycopy(b, o, buf, n, c)
            n += c; o += c; l -= c
        }
    }

    private fun emit(last: Boolean) {
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, FileCrypto.nonce(prefix, counter)))
        cipher.updateAAD(byteArrayOf(if (last) 1.toByte() else 0.toByte()))
        out.write(cipher.doFinal(buf, 0, n))
        n = 0
        counter++
    }

    override fun flush() = out.flush()

    override fun close() {
        if (closed) return
        closed = true
        emit(last = true)
        out.flush()
        out.close()
    }
}

/** Reads back anything written by FileCrypto.encrypt / EncryptingOutputStream. */
class DecryptingInputStream(private val key: SecretKey, private val input: InputStream) : InputStream() {
    private val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    private val prefix: ByteArray
    private var cbuf = ByteArray(FileCrypto.CHUNK + FileCrypto.TAG)
    private var next = ByteArray(FileCrypto.CHUNK + FileCrypto.TAG)
    private var cn: Int
    private var counter = 0
    private var plain = ByteArray(0)
    private var p = 0
    private var done = false

    init {
        val header = ByteArray(12)
        if (FileCrypto.readFully(input, header) != 12 ||
            !header.copyOfRange(0, 4).contentEquals(FileCrypto.MAGIC)
        ) throw IOException("Not a vault file")
        prefix = header.copyOfRange(4, 12)
        cn = FileCrypto.readFully(input, cbuf)
    }

    private fun refill(): Boolean {
        if (done) return false
        if (cn < FileCrypto.TAG) throw IOException("File is damaged")
        val m = if (cn == cbuf.size) FileCrypto.readFully(input, next) else 0
        val last = m == 0
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, FileCrypto.nonce(prefix, counter)))
        cipher.updateAAD(byteArrayOf(if (last) 1.toByte() else 0.toByte()))
        plain = cipher.doFinal(cbuf, 0, cn)
        p = 0
        if (last) {
            done = true
        } else {
            val t = cbuf; cbuf = next; next = t
            cn = m
            counter++
        }
        return true
    }

    override fun read(): Int {
        val one = ByteArray(1)
        val r = read(one, 0, 1)
        return if (r <= 0) -1 else one[0].toInt() and 0xff
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        while (p >= plain.size) {
            if (!refill()) return -1
        }
        val c = min(len, plain.size - p)
        System.arraycopy(plain, p, b, off, c)
        p += c
        return c
    }

    override fun close() = input.close()
}
