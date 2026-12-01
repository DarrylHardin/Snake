package com.snakes.game

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

/**
 * The app's front door: a normal Snake game.
 *
 * Secret: eat exactly N apples (7 unless changed in vault settings), then die by running into your own body
 * (not a wall). That opens the PIN screen for the hidden vault.
 */
class SnakeActivity : AppCompatActivity(), SnakeView.Listener {
    private lateinit var game: SnakeView
    private lateinit var scoreText: TextView
    private lateinit var bestText: TextView
    private var best = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_snake)
        game = findViewById(R.id.game)
        scoreText = findViewById(R.id.score)
        bestText = findViewById(R.id.best)
        best = getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt("best", 0)
        bestText.text = "Best $best"
        game.listener = this
    }

    override fun onPause() {
        super.onPause()
        game.pause()
    }

    override fun onScore(score: Int) {
        scoreText.text = "Score $score"
    }

    override fun onGameOver(score: Int, hitSelf: Boolean) {
        if (score == Prefs.secretApples(this) && hitSelf) {
            game.reset() // no trace of the special run when you come back
            startActivity(Intent(this, LockActivity::class.java))
            return
        }
        if (score > best) {
            best = score
            getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt("best", best).apply()
            bestText.text = "Best $best"
        }
    }

    companion object {
        private const val PREFS = "snake_game"
    }
}
