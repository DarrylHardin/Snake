package com.snakes.game

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Size
import android.webkit.MimeTypeMap
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.util.UUID
import javax.crypto.SecretKey
import kotlin.math.max

data class VaultItem(
    val id: String,
    val isVideo: Boolean,
    val name: String,
    val mime: String,
    val added: Long,
    val size: Long,
    val folder: String = "", // "" = main vault (no folder)
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("video", isVideo).put("name", name)
        .put("mime", mime).put("added", added).put("size", size)
        .put("folder", folder)

    companion object {
        fun fromJson(o: JSONObject) = VaultItem(
            id = o.getString("id"),
            isVideo = o.optBoolean("video"),
            name = o.optString("name", "item"),
            mime = o.optString("mime", "application/octet-stream"),
            added = o.optLong("added"),
            size = o.optLong("size"),
            folder = o.optString("folder", ""),
        )
    }
}

data class VaultFolder(val id: String, val name: String)

class VaultData(val folders: MutableList<VaultFolder>, val items: MutableList<VaultItem>)

/**
 * Everything lives in the app's private storage under files/vault/, named by random IDs
 * so even file names reveal nothing. The list of items (names, types) is itself encrypted.
 */
object VaultStore {
    private val lock = Any()
    private const val EXPORT_FOLDER = "Snakes"

    // The real vault and the decoy vault live in separate folders.
    private fun dir(ctx: Context) = File(ctx.filesDir, Session.profile.dirName).apply { mkdirs() }

    fun wipeDecoy(ctx: Context) {
        File(ctx.filesDir, Profile.DECOY.dirName).deleteRecursively()
    }
    private fun indexFile(ctx: Context) = File(dir(ctx), "index.bin")
    private fun mediaFile(ctx: Context, id: String) = File(dir(ctx), "$id.bin")
    private fun thumbFile(ctx: Context, id: String) = File(dir(ctx), "$id.thumb")
    private fun tempDir(ctx: Context) = File(ctx.cacheDir, "play")

    /** Loads folders + items. Also reads the older format (a plain list of items). */
    fun load(ctx: Context, key: SecretKey): VaultData = synchronized(lock) {
        val f = indexFile(ctx)
        if (!f.exists()) return VaultData(mutableListOf(), mutableListOf())
        parse(String(decryptBytes(key, f), Charsets.UTF_8))
    }

    fun parse(text: String): VaultData {
        val json = text.trim()
        if (json.startsWith("[")) {
            val arr = JSONArray(json)
            return VaultData(mutableListOf(), MutableList(arr.length()) { VaultItem.fromJson(arr.getJSONObject(it)) })
        }
        val o = JSONObject(json)
        val fa = o.optJSONArray("folders") ?: JSONArray()
        val ia = o.optJSONArray("items") ?: JSONArray()
        return VaultData(
            MutableList(fa.length()) {
                val x = fa.getJSONObject(it)
                VaultFolder(x.getString("id"), x.optString("name", "Folder"))
            },
            MutableList(ia.length()) { VaultItem.fromJson(ia.getJSONObject(it)) },
        )
    }

    fun serialize(d: VaultData): String {
        val folders = JSONArray()
        d.folders.forEach { folders.put(JSONObject().put("id", it.id).put("name", it.name)) }
        val items = JSONArray()
        d.items.forEach { items.put(it.toJson()) }
        return JSONObject().put("v", 2).put("folders", folders).put("items", items).toString()
    }

    fun loadIndex(ctx: Context, key: SecretKey): MutableList<VaultItem> = load(ctx, key).items

    /** Load, change, save, all under one lock so nothing gets lost. */
    private fun <T> update(ctx: Context, key: SecretKey, change: (VaultData) -> T): T = synchronized(lock) {
        val d = load(ctx, key)
        val result = change(d)
        write(ctx, key, d)
        result
    }

    private fun write(ctx: Context, key: SecretKey, d: VaultData) {
        val root = serialize(d)
        val tmp = File(dir(ctx), "index.tmp")
        FileOutputStream(tmp).use { out ->
            FileCrypto.encrypt(key, ByteArrayInputStream(root.toByteArray(Charsets.UTF_8)), out)
            out.fd.sync()
        }
        if (!tmp.renameTo(indexFile(ctx))) throw IOException("Could not save vault index")
    }

    // ---- folders ----
    fun createFolder(ctx: Context, key: SecretKey, name: String): VaultFolder = update(ctx, key) { d ->
        val f = VaultFolder(UUID.randomUUID().toString(), name)
        d.folders.add(f)
        f
    }

    fun renameFolder(ctx: Context, key: SecretKey, id: String, name: String) {
        update(ctx, key) { d ->
            val i = d.folders.indexOfFirst { it.id == id }
            if (i >= 0) d.folders[i] = VaultFolder(id, name)
            Unit
        }
    }

    /** Deletes the folder AND everything in it. */
    fun deleteFolder(ctx: Context, key: SecretKey, id: String) {
        val gone = update(ctx, key) { d ->
            d.folders.removeAll { it.id == id }
            val inside = d.items.filter { it.folder == id }
            d.items.removeAll { it.folder == id }
            inside
        }
        gone.forEach { deleteFiles(ctx, it.id) }
    }

    /** Moves items to [folderId] ("" = main vault), or to a brand-new folder if [newFolderName] is set. */
    fun moveItems(ctx: Context, key: SecretKey, ids: Set<String>, folderId: String?, newFolderName: String?) {
        update(ctx, key) { d ->
            val target = if (newFolderName != null) {
                VaultFolder(UUID.randomUUID().toString(), newFolderName).also { d.folders.add(it) }.id
            } else {
                folderId ?: ""
            }
            for (i in d.items.indices) {
                if (d.items[i].id in ids) d.items[i] = d.items[i].copy(folder = target)
            }
            Unit
        }
    }

    fun deleteItems(ctx: Context, key: SecretKey, ids: Set<String>) {
        update(ctx, key) { d -> d.items.removeAll { it.id in ids }; Unit }
        ids.forEach { deleteFiles(ctx, it) }
    }

    fun delete(ctx: Context, key: SecretKey, id: String) = deleteItems(ctx, key, setOf(id))

    // ---- used by Backup ----
    private val SAFE_ID = Regex("^[A-Za-z0-9-]{1,64}$")

    fun isSafeId(id: String) = SAFE_ID.matches(id)

    fun hasThumb(ctx: Context, id: String) = thumbFile(ctx, id).exists()

    /** Writes the original (decrypted) bytes of a photo/video into [out]. */
    fun decryptMediaTo(ctx: Context, key: SecretKey, id: String, out: java.io.OutputStream) {
        mediaFile(ctx, id).inputStream().buffered(256 * 1024).use { FileCrypto.decrypt(key, it, out) }
    }

    fun decryptThumbTo(ctx: Context, key: SecretKey, id: String, out: java.io.OutputStream) {
        thumbFile(ctx, id).inputStream().buffered().use { FileCrypto.decrypt(key, it, out) }
    }

    /** Encrypts restored bytes into the vault (reads [input] to its end, doesn't close it). */
    fun storeMedia(ctx: Context, key: SecretKey, id: String, input: java.io.InputStream, thumb: Boolean) {
        val f = if (thumb) thumbFile(ctx, id) else mediaFile(ctx, id)
        FileOutputStream(f).use { out ->
            val b = out.buffered(256 * 1024)
            FileCrypto.encrypt(key, input, b)
            b.flush()
        }
    }

    /** Adds restored folders + items (only those whose files were restored) to the vault. */
    fun mergeRestored(ctx: Context, key: SecretKey, backup: VaultData, restoredIds: Set<String>) {
        update(ctx, key) { d ->
            val haveFolders = d.folders.map { it.id }.toMutableSet()
            backup.folders.forEach { if (haveFolders.add(it.id)) d.folders.add(it) }
            val haveItems = d.items.map { it.id }.toSet()
            backup.items.filter { it.id in restoredIds && it.id !in haveItems }.forEach { item ->
                d.items.add(if (item.folder.isEmpty() || item.folder in haveFolders) item else item.copy(folder = ""))
            }
            Unit
        }
    }

    fun deleteFilesOf(ctx: Context, id: String) = deleteFiles(ctx, id)

    private fun deleteFiles(ctx: Context, id: String) {
        mediaFile(ctx, id).delete()
        thumbFile(ctx, id).delete()
    }

    fun importUri(ctx: Context, key: SecretKey, uri: Uri, folder: String = ""): VaultItem {
        val cr = ctx.contentResolver
        val mime = cr.getType(uri) ?: "application/octet-stream"
        val isVideo = mime.startsWith("video/")
        var name = if (isVideo) "video" else "photo"
        try {
            cr.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0)?.let { name = it }
            }
        } catch (_: Exception) { }

        val id = UUID.randomUUID().toString()
        val media = mediaFile(ctx, id)
        val thumb = thumbFile(ctx, id)
        try {
            val input = cr.openInputStream(uri) ?: throw IOException("Can't read $name")
            input.use { src ->
                FileOutputStream(media).use { out ->
                    val buffered = out.buffered(256 * 1024)
                    FileCrypto.encrypt(key, src, buffered)
                    buffered.flush()
                }
            }
            makeThumb(ctx, uri, isVideo)?.let { bmp ->
                val bos = ByteArrayOutputStream()
                bmp.compress(Bitmap.CompressFormat.JPEG, 85, bos)
                FileOutputStream(thumb).use { out ->
                    FileCrypto.encrypt(key, ByteArrayInputStream(bos.toByteArray()), out)
                }
            }
            val item = VaultItem(id, isVideo, name, mime, System.currentTimeMillis(), media.length(), folder)
            update(ctx, key) { d -> d.items.add(0, item) }
            return item
        } catch (e: Exception) {
            media.delete()
            thumb.delete()
            throw e
        }
    }

    fun loadThumb(ctx: Context, key: SecretKey, item: VaultItem): Bitmap? {
        val f = thumbFile(ctx, item.id)
        if (!f.exists()) return null
        val bytes = decryptBytes(key, f)
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    }

    /** Decrypts a photo straight into memory (never touches disk). Handles rotation and HEIC. */
    fun loadImage(ctx: Context, key: SecretKey, item: VaultItem, maxDim: Int = 2560): Bitmap {
        val bytes = decryptBytes(key, mediaFile(ctx, item.id))
        val source = ImageDecoder.createSource(ByteBuffer.wrap(bytes))
        return ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            decoder.setTargetSampleSize(sampleFor(info.size.width, info.size.height, maxDim))
        }
    }

    /**
     * Videos have to be decrypted to a temporary file in private app cache for the
     * player. That file is deleted when you close the video or the app locks.
     */
    fun decryptToTemp(ctx: Context, key: SecretKey, item: VaultItem): File {
        val d = tempDir(ctx).apply { mkdirs() }
        val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(item.mime) ?: "mp4"
        val out = File(d, "${item.id}.$ext")
        mediaFile(ctx, item.id).inputStream().buffered(256 * 1024).use { src ->
            FileOutputStream(out).use { dst -> FileCrypto.decrypt(key, src, dst.buffered(256 * 1024)) }
        }
        return out
    }

    fun clearTemp(ctx: Context) {
        tempDir(ctx).deleteRecursively()
    }

    /** Saves a normal, unencrypted copy back to Pictures/ or Movies/ "Snakes". */
    /** [subfolder] (e.g. a vault folder's name) puts it in Pictures/Snakes/<subfolder>. */
    fun export(ctx: Context, key: SecretKey, item: VaultItem, subfolder: String = ""): String {
        val cr = ctx.contentResolver
        val collection = if (item.isVideo)
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        else
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val cleanSub = subfolder.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim().take(50)
        val folder = (if (item.isVideo) Environment.DIRECTORY_MOVIES else Environment.DIRECTORY_PICTURES) +
                "/" + EXPORT_FOLDER + (if (cleanSub.isNotEmpty()) "/$cleanSub" else "")
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, item.name)
            put(MediaStore.MediaColumns.MIME_TYPE, item.mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, folder)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = cr.insert(collection, values) ?: throw IOException("Couldn't create the file")
        try {
            val out = cr.openOutputStream(uri) ?: throw IOException("Couldn't write the file")
            out.use { dst ->
                mediaFile(ctx, item.id).inputStream().buffered(256 * 1024).use { src ->
                    FileCrypto.decrypt(key, src, dst)
                }
            }
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            cr.update(uri, values, null, null)
        } catch (e: Exception) {
            cr.delete(uri, null, null)
            throw e
        }
        return folder
    }

    // ---- helpers ----
    private fun decryptBytes(key: SecretKey, f: File): ByteArray {
        val bos = ByteArrayOutputStream(max(1024, f.length().toInt()))
        f.inputStream().buffered().use { FileCrypto.decrypt(key, it, bos) }
        return bos.toByteArray()
    }

    private fun sampleFor(w: Int, h: Int, maxDim: Int): Int {
        var s = 1
        while (max(w, h) / s > maxDim) s *= 2
        return s
    }

    private fun makeThumb(ctx: Context, uri: Uri, isVideo: Boolean): Bitmap? {
        try {
            return ctx.contentResolver.loadThumbnail(uri, Size(400, 400), null)
        } catch (_: Exception) { }
        try {
            if (isVideo) {
                val r = MediaMetadataRetriever()
                try {
                    r.setDataSource(ctx, uri)
                    return r.getFrameAtTime(0)?.let { scaleDown(it, 400) }
                } finally {
                    r.release()
                }
            } else {
                val src = ImageDecoder.createSource(ctx.contentResolver, uri)
                return ImageDecoder.decodeBitmap(src) { decoder, info, _ ->
                    decoder.setTargetSampleSize(sampleFor(info.size.width, info.size.height, 400))
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                }
            }
        } catch (_: Exception) { }
        return null
    }

    private fun scaleDown(b: Bitmap, maxDim: Int): Bitmap {
        val big = max(b.width, b.height)
        if (big <= maxDim) return b
        val f = maxDim.toFloat() / big
        return Bitmap.createScaledBitmap(b, (b.width * f).toInt().coerceAtLeast(1), (b.height * f).toInt().coerceAtLeast(1), true)
    }
}
