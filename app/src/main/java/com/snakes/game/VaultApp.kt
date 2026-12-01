package com.snakes.game

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Bundle
import android.os.SystemClock
import android.util.AttributeSet
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.appcompat.app.AppCompatActivity
import javax.crypto.SecretKey

/** The unlocked data key lives only here, in memory. Locking throws it away. */
object Session {
    @Volatile var dataKey: SecretKey? = null
    /** Set while the system photo picker is open so leaving the app briefly doesn't lock it. */
    @Volatile var suppressLock = false

    /** Which vault is open. Set at every unlock (and deliberately not reset on lock). */
    @Volatile var profile: Profile = Profile.MAIN

    val isUnlocked: Boolean get() = dataKey != null

    /** Vault screens currently alive (everything except the game). */
    internal val vaultScreens = mutableSetOf<Activity>()

    fun lock(ctx: Context) {
        dataKey = null
        suppressLock = false
        VaultStore.clearTemp(ctx)
        // Close every vault screen so only the game is left behind.
        vaultScreens.toList().forEach { it.finish() }
        vaultScreens.clear()
    }
}

/** Small settings that aren't secret. */
object Prefs {
    private fun ui(ctx: Context) = ctx.getSharedPreferences("mm_ui", Context.MODE_PRIVATE)
    private fun game(ctx: Context) = ctx.getSharedPreferences("snake_game", Context.MODE_PRIVATE)

    fun faceDownLock(ctx: Context) = ui(ctx).getBoolean("facedown", true)
    fun setFaceDownLock(ctx: Context, on: Boolean) = ui(ctx).edit().putBoolean("facedown", on).apply()

    const val DEFAULT_SECRET = 7
    fun secretApples(ctx: Context) = game(ctx).getInt("secret", DEFAULT_SECRET)
    fun setSecretApples(ctx: Context, n: Int) = game(ctx).edit().putInt("secret", n).apply()
}

class VaultApp : Application() {
    override fun onCreate() {
        super.onCreate()
        VaultStore.clearTemp(this) // leftovers from a crash
        registerActivityLifecycleCallbacks(AutoLock(this))
    }
}

/**
 * - Blocks screenshots, screen recording and the recent-apps preview on vault screens.
 * - Locks the vault the moment the app is no longer on screen (home button, app switch,
 *   screen off).
 */
private class AutoLock(private val app: Application) : Application.ActivityLifecycleCallbacks {
    private var started = 0

    override fun onActivityCreated(a: Activity, b: Bundle?) {
        if (a is SnakeActivity) return // the game looks and behaves like a normal game
        a.window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        Session.vaultScreens.add(a)
    }

    override fun onActivityStarted(a: Activity) { started++ }

    override fun onActivityStopped(a: Activity) {
        started--
        if (started <= 0 && !a.isChangingConfigurations && !Session.suppressLock) {
            started = 0
            Session.lock(app)
        }
    }

    override fun onActivityResumed(a: Activity) {}
    override fun onActivityPaused(a: Activity) {}
    override fun onActivitySaveInstanceState(a: Activity, b: Bundle) {}
    override fun onActivityDestroyed(a: Activity) { Session.vaultScreens.remove(a) }
}

/** Any screen that shows vault content. Bounces to the lock screen if the vault is locked. */
abstract class SecureActivity : AppCompatActivity(), SensorEventListener {
    protected val key: SecretKey? get() = Session.dataKey

    // ---- lock when the phone is put face-down ----
    private var sensors: SensorManager? = null
    private var faceDownSince = 0L

    override fun onResume() {
        super.onResume()
        startFaceDownWatch()
    }

    override fun onPause() {
        super.onPause()
        stopFaceDownWatch()
    }

    /** Call after the face-down setting changes. */
    protected fun restartFaceDownWatch() {
        stopFaceDownWatch()
        startFaceDownWatch()
    }

    private fun startFaceDownWatch() {
        if (Prefs.faceDownLock(this)) {
            val sm = getSystemService(SensorManager::class.java)
            val accel = sm?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
            if (sm != null && accel != null) {
                sm.registerListener(this, accel, SensorManager.SENSOR_DELAY_NORMAL)
                sensors = sm
            }
        }
    }

    private fun stopFaceDownWatch() {
        sensors?.unregisterListener(this)
        sensors = null
        faceDownSince = 0L
    }

    override fun onSensorChanged(event: SensorEvent) {
        val z = event.values[2]
        if (z < -8.5f) { // screen facing the table
            val now = SystemClock.elapsedRealtime()
            if (faceDownSince == 0L) {
                faceDownSince = now
            } else if (now - faceDownSince > 600 && Session.isUnlocked) {
                faceDownSince = 0L
                Session.lock(applicationContext)
            }
        } else {
            faceDownSince = 0L
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    /** Call right after super.onCreate(); returns true if we're sending the user back to the game. */
    protected fun redirectIfLocked(): Boolean {
        if (Session.isUnlocked) return false
        startActivity(
            Intent(this, SnakeActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        )
        finish()
        return true
    }

    override fun onStart() {
        super.onStart()
        if (!isFinishing) redirectIfLocked()
    }

    protected fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}

/** Keeps grid cells square. */
class SquareFrame(ctx: Context, attrs: AttributeSet?) : FrameLayout(ctx, attrs) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, widthMeasureSpec)
    }
}
