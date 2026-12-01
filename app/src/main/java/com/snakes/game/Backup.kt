package com.snakes.game

import android.content.Context
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.SecureRandom
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import javax.crypto.AEADBadTagException
import javax.crypto.SecretKey

class WrongBackupPasswordException : IOException("Wrong backup password (or the file is damaged)")

/**
 * Backup file (.snk):
 *   "SNKB" | version (1 byte) | salt (16) | PBKDF2 iterations (4, big-endian) |
 *   encrypted stream (same chunked AES-256-GCM as the vault) containing a ZIP:
 *     index.json       – folders + items
 *     media/<id>       – original photo/video bytes
 *     thumb/<id>       – thumbnail
 *
 * The key comes only from the backup password, NOT from this phone, so it can be
 * restored on a new phone or after reinstalling.
 */
object Backup {
    private val MAGIC = "SNKB".toByteArray(Charsets.US_ASCII)
    private const val VERSION = 1
    private const val ITERATIONS = 200_000
    const val MIN_PASSWORD = 8

    fun write(
        ctx: Context,
        vaultKey: SecretKey,
        password: CharArray,
        out: OutputStream,
        progress: (done: Int, total: Int) -> Unit,
    ) {
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val backupKey = KeyManager.deriveKey(password, salt, ITERATIONS)
        out.write(MAGIC)
        out.write(VERSION)
        out.write(salt)
        out.write(intBytes(ITERATIONS))

        val data = VaultStore.load(ctx, vaultKey)
        ZipOutputStream(EncryptingOutputStream(backupKey, out)).use { zip ->
            zip.setLevel(Deflater.NO_COMPRESSION) // photos/videos are already compressed
            zip.putNextEntry(ZipEntry("index.json"))
            zip.write(VaultStore.serialize(data).toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            data.items.forEachIndexed { i, item ->
                progress(i + 1, data.items.size)
                zip.putNextEntry(ZipEntry("media/${item.id}"))
                VaultStore.decryptMediaTo(ctx, vaultKey, item.id, zip)
                zip.closeEntry()
                if (VaultStore.hasThumb(ctx, item.id)) {
                    zip.putNextEntry(ZipEntry("thumb/${item.id}"))
                    VaultStore.decryptThumbTo(ctx, vaultKey, item.id, zip)
                    zip.closeEntry()
                }
            }
        }
    }

    /**
     * Adds everything from the backup to the current vault (items already in it are skipped).
     * Returns how many items were restored.
     */
    fun restore(
        ctx: Context,
        vaultKey: SecretKey,
        password: CharArray,
        input: InputStream,
        progress: (restored: Int) -> Unit,
    ): Int {
        val header = ByteArray(4 + 1 + 16 + 4)
        if (FileCrypto.readFully(input, header) != header.size ||
            !header.copyOfRange(0, 4).contentEquals(MAGIC)
        ) throw IOException("That isn't a Snakes backup file")
        if (header[4].toInt() != VERSION) throw IOException("This backup was made by a newer version of the app")
        val salt = header.copyOfRange(5, 21)
        val iterations = bytesInt(header, 21)
        if (iterations !in 10_000..5_000_000) throw IOException("Backup file is damaged")
        val backupKey = KeyManager.deriveKey(password, salt, iterations)

        val existing = VaultStore.load(ctx, vaultKey).items.map { it.id }.toSet()
        val restored = HashSet<String>()
        var index: VaultData? = null
        try {
            ZipInputStream(DecryptingInputStream(backupKey, input)).use { zip ->
                var e = zip.nextEntry
                while (e != null) {
                    val name = e.name
                    when {
                        name == "index.json" -> index = VaultStore.parse(String(zip.readBytes(), Charsets.UTF_8))
                        name.startsWith("media/") -> {
                            val id = name.removePrefix("media/")
                            if (VaultStore.isSafeId(id) && id !in existing) {
                                VaultStore.storeMedia(ctx, vaultKey, id, zip, thumb = false)
                                restored.add(id)
                                progress(restored.size)
                            }
                        }
                        name.startsWith("thumb/") -> {
                            val id = name.removePrefix("thumb/")
                            if (VaultStore.isSafeId(id) && id !in existing) {
                                VaultStore.storeMedia(ctx, vaultKey, id, zip, thumb = true)
                            }
                        }
                    }
                    zip.closeEntry()
                    e = zip.nextEntry
                }
            }
        } catch (ex: Exception) {
            if (ex is AEADBadTagException || ex.cause is AEADBadTagException) {
                if (index == null) throw WrongBackupPasswordException()
            }
            // Keep whatever came through before the problem, then report it.
            index?.let { if (restored.isNotEmpty()) VaultStore.mergeRestored(ctx, vaultKey, it, restored) }
            throw ex
        }
        val idx = index ?: throw IOException("Backup file is damaged (no index)")
        VaultStore.mergeRestored(ctx, vaultKey, idx, restored)
        return restored.size
    }

    private fun intBytes(v: Int) = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())

    private fun bytesInt(b: ByteArray, o: Int): Int =
        ((b[o].toInt() and 0xff) shl 24) or ((b[o + 1].toInt() and 0xff) shl 16) or
            ((b[o + 2].toInt() and 0xff) shl 8) or (b[o + 3].toInt() and 0xff)
}
