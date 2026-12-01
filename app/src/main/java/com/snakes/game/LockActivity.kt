package com.snakes.game

import android.content.Intent
import android.content.res.ColorStateList
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.view.View
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import java.util.concurrent.Executors
import javax.crypto.SecretKey

class LockActivity : AppCompatActivity() {
    private val pin = StringBuilder()
    private var firstPin: String? = null
    private var creating = false
    private var busy = false

    private lateinit var prompt: TextView
    private lateinit var dots: TextView
    private lateinit var error: TextView

    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        if (Session.isUnlocked) {
            openVault()
            return
        }
        setContentView(R.layout.activity_lock)
        prompt = findViewById(R.id.prompt)
        dots = findViewById(R.id.dots)
        error = findViewById(R.id.error)

        creating = !KeyManager.isSetUp(this)
        prompt.text = if (creating)
            "Create a vault PIN (at least ${KeyManager.MIN_PIN} digits).\nThere's no way to recover it — don't forget it!"
        else
            "Enter your PIN"
        buildKeypad(findViewById(R.id.keypad))
        updateDots()

        if (!creating && fingerprintReady()) {
            val b = findViewById<MaterialButton>(R.id.fingerprint)
            b.visibility = View.VISIBLE
            b.setOnClickListener { askFingerprint() }
            if (savedInstanceState == null) b.post { askFingerprint() }
        }
    }

    // ---------- fingerprint ----------
    private fun fingerprintReady(): Boolean =
        KeyManager.bioEnabled(this) &&
            BiometricManager.from(this).canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG) ==
            BiometricManager.BIOMETRIC_SUCCESS

    private fun askFingerprint() {
        if (busy) return
        val cipher = try {
            KeyManager.bioDecryptCipher(this)
        } catch (e: KeyPermanentlyInvalidatedException) {
            KeyManager.bioDisable(this)
            findViewById<MaterialButton>(R.id.fingerprint).visibility = View.GONE
            error.text = "Your fingerprints changed, so fingerprint unlock was turned off. Use your PIN, then turn it back on in Settings."
            return
        } catch (e: Exception) {
            error.text = "Fingerprint unavailable — use your PIN"
            return
        }
        val prompt = BiometricPrompt(this, ContextCompat.getMainExecutor(this),
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    val c = result.cryptoObject?.cipher ?: return
                    try {
                        val key = KeyManager.bioOpen(this@LockActivity, c)
                        KeyManager.recordSuccess(this@LockActivity)
                        Session.profile = Profile.MAIN
                        unlocked(key)
                    } catch (e: Exception) {
                        error.text = "Fingerprint unlock failed — use your PIN"
                    }
                }
            })
        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle("Unlock")
            .setNegativeButtonText("Use PIN")
            .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
            .build()
        prompt.authenticate(info, BiometricPrompt.CryptoObject(cipher))
    }

    override fun onDestroy() {
        super.onDestroy()
        worker.shutdown()
    }

    private fun buildKeypad(container: LinearLayout) {
        val rows = listOf(
            listOf("1", "2", "3"),
            listOf("4", "5", "6"),
            listOf("7", "8", "9"),
            listOf("⌫", "0", "OK"),
        )
        val purple = ContextCompat.getColor(this, R.color.mm_purple_light)
        val green = ContextCompat.getColor(this, R.color.mm_green)
        val bone = ContextCompat.getColor(this, R.color.mm_bone)
        val dark = ContextCompat.getColor(this, R.color.mm_purple)
        for (row in rows) {
            val line = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
            }
            for (k in row) {
                val b = MaterialButton(this).apply {
                    text = k
                    textSize = if (k == "OK") 18f else 24f
                    isAllCaps = false
                    insetTop = 0
                    insetBottom = 0
                    cornerRadius = dp(36)
                    backgroundTintList = ColorStateList.valueOf(if (k == "OK") green else purple)
                    setTextColor(if (k == "OK") dark else bone)
                    layoutParams = LinearLayout.LayoutParams(dp(78), dp(68)).apply {
                        setMargins(dp(10), dp(6), dp(10), dp(6))
                    }
                    setOnClickListener { onKey(k) }
                }
                line.addView(b)
            }
            container.addView(line)
        }
    }

    private fun onKey(k: String) {
        if (busy) return
        when (k) {
            "⌫" -> if (pin.isNotEmpty()) pin.deleteCharAt(pin.length - 1)
            "OK" -> { submit(); return }
            else -> if (pin.length < 16) pin.append(k)
        }
        error.text = ""
        updateDots()
    }

    private fun updateDots() {
        dots.text = if (pin.isEmpty()) "" else "●".repeat(pin.length)
    }

    private fun submit() {
        val entered = pin.toString()
        if (entered.length < KeyManager.MIN_PIN) {
            error.text = "PIN must be at least ${KeyManager.MIN_PIN} digits"
            return
        }
        pin.setLength(0)
        updateDots()

        if (creating) {
            val first = firstPin
            if (first == null) {
                firstPin = entered
                prompt.text = "Enter the same PIN again to confirm"
                return
            }
            if (first != entered) {
                firstPin = null
                prompt.text = "Create a PIN (at least ${KeyManager.MIN_PIN} digits)"
                error.text = "Those didn't match. Start over."
                return
            }
            runBusy("Setting up your vault…", { KeyManager.create(this, entered.toCharArray()) }) { key ->
                Session.profile = Profile.MAIN
                unlocked(key)
            }
        } else {
            val wait = KeyManager.lockoutRemainingMs(this)
            if (wait > 0) {
                error.text = "Too many wrong tries. Wait ${wait / 1000 + 1} seconds."
                return
            }
            runBusy("Checking…", { KeyManager.unlockAny(this, entered.toCharArray()) }) { match ->
                if (match == null) {
                    KeyManager.recordFailure(this)
                    error.text = "Wrong PIN"
                } else {
                    KeyManager.recordSuccess(this)
                    Session.profile = match.first // real vault or decoy
                    unlocked(match.second)
                }
            }
        }
    }

    private fun <T> runBusy(message: String, work: () -> T, done: (T) -> Unit) {
        busy = true
        error.text = message
        worker.execute {
            val result = runCatching { work() }
            main.post {
                busy = false
                if (isDestroyed) return@post
                error.text = ""
                val value = result.getOrNull()
                if (result.isSuccess) {
                    @Suppress("UNCHECKED_CAST")
                    done(value as T)
                } else {
                    error.text = "Something went wrong: ${result.exceptionOrNull()?.message}"
                }
            }
        }
    }

    private fun unlocked(key: SecretKey) {
        Session.dataKey = key
        openVault()
    }

    // Back from the PIN screen just returns to the game.

    private fun openVault() {
        startActivity(Intent(this, GalleryActivity::class.java))
        finish()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
