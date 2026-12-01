package com.snakes.game

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.Settings
import android.util.LruCache
import android.util.Size
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.ImageView
import android.widget.Spinner
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import java.util.concurrent.Executors

/**
 * Our own photo/video chooser. Unlike the system picker, it works with the real
 * gallery entries, which is what lets us delete the originals after they're hidden.
 */
class MediaPickerActivity : SecureActivity() {
    companion object {
        const val EXTRA_URIS = "uris"
        private const val ALL = "All photos & videos"
    }

    data class Media(val uri: Uri, val isVideo: Boolean, val album: String)

    private val all = mutableListOf<Media>()
    private val shown = mutableListOf<Media>()
    private val selected = LinkedHashSet<Uri>()
    private var albums = listOf(ALL)
    private var album = ALL

    private lateinit var adapter: PickAdapter
    private lateinit var hideButton: MaterialButton
    private lateinit var albumSpinner: Spinner
    private lateinit var status: TextView
    private val worker = Executors.newSingleThreadExecutor()
    private var askedOnce = false

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            Session.suppressLock = false
            load()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (redirectIfLocked()) return
        setContentView(R.layout.activity_picker)

        val toolbar = findViewById<MaterialToolbar>(R.id.toolbar)
        toolbar.setNavigationOnClickListener { finish() }
        toolbar.inflateMenu(R.menu.picker)
        toolbar.setOnMenuItemClickListener {
            val allSelected = shown.isNotEmpty() && shown.all { m -> m.uri in selected }
            if (allSelected) shown.forEach { m -> selected.remove(m.uri) } else shown.forEach { m -> selected.add(m.uri) }
            adapter.notifyDataSetChanged()
            updateButton()
            true
        }

        status = findViewById(R.id.status)
        hideButton = findViewById(R.id.hide)
        hideButton.setOnClickListener {
            val data = Intent().putParcelableArrayListExtra(EXTRA_URIS, ArrayList(selected))
            setResult(RESULT_OK, data)
            finish()
        }

        albumSpinner = findViewById(R.id.album)
        albumSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                album = albums.getOrElse(pos) { ALL }
                applyFilter()
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }

        val grid = findViewById<RecyclerView>(R.id.grid)
        grid.layoutManager = GridLayoutManager(this, 4)
        adapter = PickAdapter(this, shown, selected) { m ->
            if (!selected.remove(m.uri)) selected.add(m.uri)
            adapter.notifyDataSetChanged()
            updateButton()
        }
        grid.adapter = adapter

        if (hasAccess()) load() else requestAccess()
    }

    override fun onDestroy() {
        super.onDestroy()
        worker.shutdown()
        if (::adapter.isInitialized) adapter.shutdown()
    }

    // ---- permissions ----
    private fun granted(p: String) =
        ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    private fun hasFullAccess(): Boolean =
        if (Build.VERSION.SDK_INT >= 33) granted(Manifest.permission.READ_MEDIA_IMAGES)
        else granted(Manifest.permission.READ_EXTERNAL_STORAGE)

    private fun hasPartialAccess(): Boolean =
        Build.VERSION.SDK_INT >= 34 && !hasFullAccess() &&
            granted(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)

    private fun hasAccess() = hasFullAccess() || hasPartialAccess()

    private fun requestAccess() {
        askedOnce = true
        val perms = when {
            Build.VERSION.SDK_INT >= 34 -> arrayOf(
                Manifest.permission.READ_MEDIA_IMAGES,
                Manifest.permission.READ_MEDIA_VIDEO,
                Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED,
            )
            Build.VERSION.SDK_INT >= 33 -> arrayOf(
                Manifest.permission.READ_MEDIA_IMAGES,
                Manifest.permission.READ_MEDIA_VIDEO,
            )
            else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        // Android 14's "select photos" screen briefly takes over; don't lock the vault for it.
        Session.suppressLock = true
        permissionLauncher.launch(perms)
    }

    private fun openAppSettings() {
        startActivity(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
        )
    }

    // ---- loading ----
    private fun load() {
        if (!hasAccess()) {
            status.visibility = View.VISIBLE
            status.text = "Snakes needs permission to see your photos and videos so it can move them " +
                "into the vault and delete the originals.\n\nTap here to allow it."
            status.setOnClickListener {
                if (askedOnce && !shouldShowRequestPermissionRationale(Manifest.permission.READ_MEDIA_IMAGES)) {
                    openAppSettings() // Android won't ask again; send them to Settings
                } else {
                    requestAccess()
                }
            }
            return
        }
        if (hasPartialAccess()) {
            status.visibility = View.VISIBLE
            status.text = "Only the photos you picked are shown. Tap here to choose more, or allow all."
            status.setOnClickListener { requestAccess() }
        } else {
            status.visibility = View.GONE
        }

        worker.execute {
            val found = query()
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                all.clear()
                all.addAll(found)
                selected.retainAll(all.map { it.uri }.toSet())
                albums = listOf(ALL) + all.map { it.album }.distinct().sortedBy { it.lowercase() }
                val spinnerAdapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, albums)
                spinnerAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
                albumSpinner.adapter = spinnerAdapter
                albumSpinner.setSelection(albums.indexOf(album).coerceAtLeast(0))
                applyFilter()
            }
        }
    }

    private fun query(): List<Media> {
        val out = ArrayList<Media>()
        val type = MediaStore.Files.FileColumns.MEDIA_TYPE
        val projection = arrayOf(
            MediaStore.Files.FileColumns._ID,
            type,
            MediaStore.MediaColumns.BUCKET_DISPLAY_NAME,
        )
        val selection = "$type=? OR $type=?"
        val args = arrayOf(
            MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE.toString(),
            MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO.toString(),
        )
        val sort = "${MediaStore.MediaColumns.DATE_ADDED} DESC"
        contentResolver.query(
            MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL), projection, selection, args, sort
        )?.use { c ->
            while (c.moveToNext()) {
                val id = c.getLong(0)
                val isVideo = c.getInt(1) == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO
                val albumName = c.getString(2) ?: "Other"
                val base = if (isVideo) MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                           else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                out.add(Media(ContentUris.withAppendedId(base, id), isVideo, albumName))
            }
        }
        return out
    }

    private fun applyFilter() {
        shown.clear()
        shown.addAll(if (album == ALL) all else all.filter { it.album == album })
        adapter.notifyDataSetChanged()
        updateButton()
    }

    private fun updateButton() {
        val n = selected.size
        hideButton.isEnabled = n > 0
        hideButton.text = when (n) {
            0 -> "Select photos or videos"
            1 -> "Hide 1 item"
            else -> "Hide $n items"
        }
    }
}

class PickAdapter(
    private val ctx: Context,
    private val items: List<MediaPickerActivity.Media>,
    private val selected: Set<Uri>,
    private val onTap: (MediaPickerActivity.Media) -> Unit,
) : RecyclerView.Adapter<PickAdapter.VH>() {

    private val cache = object : LruCache<Uri, Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: Uri, value: Bitmap): Int = value.byteCount
    }
    private val pool = Executors.newFixedThreadPool(4)
    private val main = Handler(Looper.getMainLooper())

    class VH(v: View) : RecyclerView.ViewHolder(v) {
        val img: ImageView = v.findViewById(R.id.thumb)
        val badge: View = v.findViewById(R.id.videoBadge)
        val check: View = v.findViewById(R.id.check)
        var bound: Uri? = null
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(LayoutInflater.from(parent.context).inflate(R.layout.item_thumb, parent, false))

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(h: VH, position: Int) {
        val m = items[position]
        h.bound = m.uri
        h.badge.visibility = if (m.isVideo) View.VISIBLE else View.GONE
        h.check.visibility = if (m.uri in selected) View.VISIBLE else View.GONE
        h.itemView.setOnClickListener { onTap(m) }

        val cached = cache.get(m.uri)
        if (cached != null) {
            h.img.setImageBitmap(cached)
            return
        }
        h.img.setImageResource(R.drawable.thumb_placeholder)
        pool.execute {
            val bmp = runCatching { ctx.contentResolver.loadThumbnail(m.uri, Size(256, 256), null) }.getOrNull()
            main.post {
                if (bmp != null) {
                    cache.put(m.uri, bmp)
                    if (h.bound == m.uri) h.img.setImageBitmap(bmp)
                }
            }
        }
    }

    fun shutdown() {
        pool.shutdownNow()
        cache.evictAll()
    }
}
