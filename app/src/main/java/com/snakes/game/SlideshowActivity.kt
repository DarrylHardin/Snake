package com.snakes.game

import android.content.Context
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.google.android.material.button.MaterialButton
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import javax.crypto.SecretKey
import kotlin.math.max

/**
 * Full-screen slideshow of the photos in one folder ("" = main vault).
 * Tap the left/right edge for previous/next, tap the middle to show or hide the controls.
 */
class SlideshowActivity : SecureActivity() {
    companion object {
        const val EXTRA_FOLDER = "folder"
        private val SPEEDS = intArrayOf(3, 5, 8, 15)
    }

    private val worker: ExecutorService = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    private var photos: List<VaultItem> = emptyList()
    private var order: MutableList<Int> = mutableListOf()
    private var pos = 0
    private var playing = true
    private var shuffle = false
    private var seconds = 5
    private var generation = 0
    private var preloaded: Pair<Int, Bitmap>? = null // photo index -> decoded bitmap
    private var maxDim = 2048
    private var dataKey: SecretKey? = null

    private lateinit var image: ImageView
    private lateinit var controls: View
    private lateinit var counter: TextView
    private lateinit var playButton: MaterialButton
    private lateinit var speedButton: MaterialButton
    private lateinit var shuffleButton: MaterialButton

    private val advance = Runnable { if (playing) show(pos + 1) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (redirectIfLocked()) return
        setContentView(R.layout.activity_slideshow)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        hideSystemBars()

        image = findViewById(R.id.slide)
        controls = findViewById(R.id.controls)
        counter = findViewById(R.id.counter)
        playButton = findViewById(R.id.play)
        speedButton = findViewById(R.id.speed)
        shuffleButton = findViewById(R.id.shuffle)

        seconds = getSharedPreferences("mm_ui", Context.MODE_PRIVATE).getInt("slide_seconds", 5)
        val dm = resources.displayMetrics
        maxDim = max(dm.widthPixels, dm.heightPixels).coerceIn(1080, 2560)

        findViewById<MaterialButton>(R.id.prev).setOnClickListener { show(pos - 1) }
        findViewById<MaterialButton>(R.id.next).setOnClickListener { show(pos + 1) }
        playButton.setOnClickListener { togglePlay() }
        speedButton.setOnClickListener { cycleSpeed() }
        shuffleButton.setOnClickListener { toggleShuffle() }
        findViewById<MaterialButton>(R.id.close).setOnClickListener { finish() }

        findViewById<View>(R.id.tapArea).setOnTouchListener { v, e ->
            if (e.action == MotionEvent.ACTION_UP) {
                val x = e.x / v.width
                when {
                    x < 0.3f -> show(pos - 1)
                    x > 0.7f -> show(pos + 1)
                    else -> controls.visibility =
                        if (controls.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                }
                v.performClick()
            }
            true
        }
        updateButtons()

        val k = key
        val folder = intent.getStringExtra(EXTRA_FOLDER) ?: ""
        if (k == null) {
            finish()
            return
        }
        dataKey = k
        worker.execute {
            val list = runCatching {
                VaultStore.load(this, k).items.filter { it.folder == folder && !it.isVideo }
            }.getOrDefault(emptyList())
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                if (list.isEmpty()) {
                    Toast.makeText(this, "No photos here to show", Toast.LENGTH_LONG).show()
                    finish()
                    return@runOnUiThread
                }
                photos = list
                order = photos.indices.toMutableList()
                show(0)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (photos.isNotEmpty()) scheduleNext()
    }

    override fun onPause() {
        super.onPause()
        main.removeCallbacks(advance)
    }

    override fun onDestroy() {
        super.onDestroy()
        main.removeCallbacksAndMessages(null)
        worker.shutdownNow()
    }

    // ---------- slides ----------
    private fun wrap(i: Int): Int {
        val n = photos.size
        return ((i % n) + n) % n
    }

    private fun show(target: Int) {
        if (photos.isEmpty()) return
        main.removeCallbacks(advance)
        if (shuffle && target >= photos.size) {
            // finished a full pass: new random order for the next one
            order = photos.indices.shuffled().toMutableList()
            pos = 0
        } else {
            pos = wrap(target)
        }
        val gen = ++generation
        counter.text = "${pos + 1} / ${photos.size}"
        val photoIndex = order[pos]
        val ready = preloaded
        if (ready != null && ready.first == photoIndex) {
            preloaded = null
            display(ready.second, gen)
        } else {
            worker.execute {
                val bmp = decode(photoIndex)
                runOnUiThread {
                    if (isDestroyed || gen != generation) return@runOnUiThread
                    if (bmp != null) display(bmp, gen) else scheduleNext()
                }
            }
        }
    }

    private fun display(bmp: Bitmap, gen: Int) {
        image.animate().alpha(0f).setDuration(180).withEndAction {
            if (gen != generation) return@withEndAction
            image.setImageBitmap(bmp)
            image.animate().alpha(1f).setDuration(320).start()
        }.start()
        scheduleNext()
        preload(pos + 1)
    }

    private fun preload(nextPos: Int) {
        if (photos.size < 2) return
        val idx = order[wrap(nextPos)]
        if (preloaded?.first == idx) return
        worker.execute {
            val b = decode(idx)
            runOnUiThread { if (b != null && !isDestroyed) preloaded = idx to b }
        }
    }

    private fun decode(photoIndex: Int): Bitmap? {
        val k = dataKey ?: return null
        return runCatching { VaultStore.loadImage(this, k, photos[photoIndex], maxDim) }.getOrNull()
    }

    private fun scheduleNext() {
        main.removeCallbacks(advance)
        if (playing && photos.size > 1) main.postDelayed(advance, seconds * 1000L)
    }

    // ---------- controls ----------
    private fun togglePlay() {
        playing = !playing
        if (playing) scheduleNext() else main.removeCallbacks(advance)
        updateButtons()
    }

    private fun cycleSpeed() {
        val i = SPEEDS.indexOf(seconds)
        seconds = SPEEDS[(i + 1) % SPEEDS.size]
        getSharedPreferences("mm_ui", Context.MODE_PRIVATE).edit().putInt("slide_seconds", seconds).apply()
        scheduleNext()
        updateButtons()
    }

    private fun toggleShuffle() {
        if (photos.isEmpty()) return
        shuffle = !shuffle
        val current = order[pos]
        if (shuffle) {
            order = (listOf(current) + photos.indices.filter { it != current }.shuffled()).toMutableList()
            pos = 0
        } else {
            order = photos.indices.toMutableList()
            pos = current
        }
        counter.text = "${pos + 1} / ${photos.size}"
        preload(pos + 1)
        updateButtons()
    }

    private fun updateButtons() {
        playButton.text = if (playing) "Pause" else "Play"
        speedButton.text = "${seconds}s"
        shuffleButton.text = if (shuffle) "Shuffle: on" else "Shuffle: off"
    }

    private fun hideSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowCompat.getInsetsController(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }
}
