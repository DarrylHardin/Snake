package com.snakes.game

import android.graphics.Bitmap
import android.os.Bundle
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.widget.MediaController
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import android.widget.VideoView
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.abs

/**
 * Shows one photo/video at a time. Swipe left/right to go through everything in the same
 * folder; pinch or double-tap photos to zoom; tap to show/hide the buttons.
 */
class ViewerActivity : SecureActivity() {
    companion object {
        const val EXTRA_ID = "id"
    }

    private var items: MutableList<VaultItem> = mutableListOf()
    private var folders: List<VaultFolder> = emptyList()
    private var index = 0
    private var generation = 0
    private var tempFile: File? = null
    private var working = false
    private val worker: ExecutorService = Executors.newSingleThreadExecutor()

    private lateinit var image: ZoomImageView
    private lateinit var video: VideoView
    private lateinit var loading: ProgressBar
    private lateinit var title: TextView
    private lateinit var actions: View
    private lateinit var controller: MediaController

    private val current: VaultItem? get() = items.getOrNull(index)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (redirectIfLocked()) return
        setContentView(R.layout.activity_viewer)

        image = findViewById(R.id.image)
        video = findViewById(R.id.video)
        loading = findViewById(R.id.loading)
        title = findViewById(R.id.title)
        actions = findViewById(R.id.actions)

        image.onTap = { toggleBars() }
        image.onSwipe = { step -> go(step) }

        controller = MediaController(this)
        controller.setAnchorView(video)
        video.setMediaController(controller)
        video.setOnPreparedListener { player ->
            player.isLooping = true // videos repeat until you leave
            video.start()
        }
        video.setOnErrorListener { _, _, _ ->
            toast("This video format can't be played here. Use \"Unhide copy\" to open it elsewhere.")
            true
        }
        // Videos: swipe to change item, tap for controls.
        val videoGestures = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                toggleBars()
                if (controller.isShowing) controller.hide() else controller.show()
                return true
            }
            override fun onFling(e1: MotionEvent?, e2: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
                if (abs(velocityX) > abs(velocityY) && abs(velocityX) > 600f) {
                    go(if (velocityX < 0) 1 else -1)
                    return true
                }
                return false
            }
        })
        video.setOnTouchListener { v, e ->
            videoGestures.onTouchEvent(e)
            if (e.actionMasked == MotionEvent.ACTION_UP) v.performClick()
            true
        }

        findViewById<MaterialButton>(R.id.export).setOnClickListener { export() }
        findViewById<MaterialButton>(R.id.delete).setOnClickListener { confirmDelete() }
        findViewById<MaterialButton>(R.id.move).setOnClickListener { move() }

        val id = intent.getStringExtra(EXTRA_ID)
        val k = key
        if (id == null || k == null) {
            finish()
            return
        }
        worker.execute {
            val r = runCatching { VaultStore.load(this, k) }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                val d = r.getOrNull()
                val start = d?.items?.firstOrNull { it.id == id }
                if (d == null || start == null) {
                    toast("Couldn't open this one")
                    finish()
                    return@runOnUiThread
                }
                folders = d.folders
                items = d.items.filter { it.folder == start.folder }.toMutableList()
                index = items.indexOfFirst { it.id == id }.coerceAtLeast(0)
                showCurrent()
            }
        }
    }

    // ---------- showing ----------
    private fun go(step: Int) {
        if (items.size < 2) return
        index = (index + step + items.size) % items.size
        showCurrent()
    }

    private fun showCurrent() {
        val item = current ?: return
        val k = key ?: return
        val gen = ++generation
        stopVideo()
        image.show(null)
        image.visibility = View.GONE
        loading.visibility = View.VISIBLE
        title.text = if (items.size > 1) "${item.name}   ·   ${index + 1} / ${items.size}" else item.name

        worker.execute {
            val r = runCatching {
                if (item.isVideo) Pair<Bitmap?, File?>(null, VaultStore.decryptToTemp(this, k, item))
                else Pair<Bitmap?, File?>(VaultStore.loadImage(this, k, item), null)
            }
            runOnUiThread {
                if (isDestroyed || gen != generation) {
                    r.getOrNull()?.second?.delete()
                    return@runOnUiThread
                }
                loading.visibility = View.GONE
                r.onSuccess { (bmp, file) ->
                    if (bmp != null) {
                        image.visibility = View.VISIBLE
                        image.show(bmp)
                    } else if (file != null) {
                        tempFile = file
                        video.visibility = View.VISIBLE
                        video.setVideoPath(file.absolutePath)
                    }
                }.onFailure { toast("Couldn't open this one: ${it.message}") }
            }
        }
    }

    private fun stopVideo() {
        if (video.visibility == View.VISIBLE || video.isPlaying) {
            video.stopPlayback()
            controller.hide()
        }
        video.visibility = View.GONE
        tempFile?.delete()
        tempFile = null
    }

    private fun toggleBars() {
        val v = if (actions.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        actions.visibility = v
        title.visibility = v
    }

    /** After a move/delete: drop the current item and show the next one (or close). */
    private fun removeCurrent() {
        if (index in items.indices) items.removeAt(index)
        if (items.isEmpty()) {
            finish()
            return
        }
        if (index >= items.size) index = 0
        showCurrent()
    }

    // ---------- actions ----------
    private fun export() {
        val cur = current ?: return
        val k = key ?: return
        if (working) return
        working = true
        toast("Saving a copy…")
        val sub = folders.firstOrNull { it.id == cur.folder }?.name ?: ""
        worker.execute {
            val r = runCatching { VaultStore.export(this, k, cur, sub) }
            runOnUiThread {
                working = false
                r.onSuccess { folder -> toast("Saved to $folder") }
                    .onFailure { e -> toast("Couldn't save: ${e.message}") }
            }
        }
    }

    private fun move() {
        val cur = current ?: return
        val k = key ?: return
        worker.execute {
            val fresh = runCatching { VaultStore.load(this, k).folders.toList() }.getOrDefault(folders)
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                folders = fresh
                Dialogs.pickFolder(this, fresh, cur.folder) { folderId, newName ->
                    worker.execute {
                        val r = runCatching { VaultStore.moveItems(this, k, setOf(cur.id), folderId, newName) }
                        runOnUiThread {
                            if (isDestroyed) return@runOnUiThread
                            r.onSuccess { toast("Moved"); removeCurrent() }
                                .onFailure { e -> toast("Couldn't move: ${e.message}") }
                        }
                    }
                }
            }
        }
    }

    private fun confirmDelete() {
        val cur = current ?: return
        MaterialAlertDialogBuilder(this)
            .setTitle("Delete forever?")
            .setMessage("\"${cur.name}\" will be permanently destroyed. This can't be undone.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Delete") { _, _ ->
                val k = key ?: return@setPositiveButton
                worker.execute {
                    val r = runCatching { VaultStore.delete(this, k, cur.id) }
                    runOnUiThread {
                        if (isDestroyed) return@runOnUiThread
                        r.onSuccess { removeCurrent() }
                            .onFailure { e -> toast("Couldn't delete: ${e.message}") }
                    }
                }
            }
            .show()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (::video.isInitialized) stopVideo()
        worker.shutdown()
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
}
