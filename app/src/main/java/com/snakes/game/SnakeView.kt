package com.snakes.game

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.max
import kotlin.random.Random

/** Classic Snake: swipe to steer, eat apples to grow, don't hit the walls or yourself. */
class SnakeView(ctx: Context, attrs: AttributeSet?) : View(ctx, attrs) {

    interface Listener {
        fun onScore(score: Int)
        fun onGameOver(score: Int, hitSelf: Boolean)
    }

    private data class Cell(val x: Int, val y: Int)

    enum class State { READY, RUNNING, OVER }

    var listener: Listener? = null
    var state = State.READY
        private set
    var score = 0
        private set

    private val cols = 16
    private var rows = 0
    private var cell = 0f
    private var offY = 0f

    private val snake = ArrayDeque<Cell>() // head first
    private var dir = Cell(1, 0)
    private val pending = ArrayDeque<Cell>()
    private var food: Cell? = null
    private var delay = START_DELAY

    private val ticker = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            if (state != State.RUNNING) return
            step()
            invalidate()
            if (state == State.RUNNING) ticker.postDelayed(this, delay)
        }
    }

    // ---- paints ----
    private val dark = Paint().apply { color = Color.parseColor("#14301A") }
    private val light = Paint().apply { color = Color.parseColor("#173722") }
    private val body = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#5FBF3F") }
    private val headPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#7ED957") }
    private val eye = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val pupil = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#0D1F14") }
    private val apple = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#FF4D4D") }
    private val leaf = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#7ED957") }
    private val shade = Paint().apply { color = Color.parseColor("#99000000") }
    private val bigText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; textAlign = Paint.Align.CENTER; isFakeBoldText = true
    }
    private val smallText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#E9F5D0"); textAlign = Paint.Align.CENTER
    }
    private val rect = RectF()

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        cell = w.toFloat() / cols
        rows = max(8, (h / cell).toInt())
        offY = (h - rows * cell) / 2f
        bigText.textSize = cell * 1.3f
        smallText.textSize = cell * 0.65f
        reset()
    }

    fun reset() {
        ticker.removeCallbacks(tick)
        snake.clear()
        val mid = rows / 2
        snake.addLast(Cell(4, mid)); snake.addLast(Cell(3, mid)); snake.addLast(Cell(2, mid))
        dir = Cell(1, 0)
        pending.clear()
        score = 0
        delay = START_DELAY
        placeFood()
        state = State.READY
        listener?.onScore(0)
        invalidate()
    }

    fun pause() {
        if (state == State.RUNNING) {
            state = State.READY
            ticker.removeCallbacks(tick)
            invalidate()
        }
    }

    private fun start() {
        if (state == State.OVER) reset()
        if (rows == 0) return
        state = State.RUNNING
        ticker.removeCallbacks(tick)
        ticker.postDelayed(tick, delay)
        invalidate()
    }

    private fun turn(d: Cell) {
        if (state == State.OVER) return
        val last = pending.lastOrNull() ?: dir
        if (d == last || (d.x == -last.x && d.y == -last.y)) {
            if (state == State.READY) start()
            return
        }
        if (pending.size < 3) pending.addLast(d)
        if (state == State.READY) start()
    }

    private fun step() {
        if (pending.isNotEmpty()) dir = pending.removeFirst()
        val head = snake.first()
        val next = Cell(head.x + dir.x, head.y + dir.y)

        if (next.x !in 0 until cols || next.y !in 0 until rows) {
            die(hitSelf = false)
            return
        }
        val eating = next == food
        // The tail moves out of the way this turn unless we're growing.
        val solid = if (eating) snake.size else snake.size - 1
        for (i in 0 until solid) {
            if (snake[i] == next) {
                die(hitSelf = true)
                return
            }
        }
        snake.addFirst(next)
        if (eating) {
            score++
            delay = max(MIN_DELAY, delay - 6)
            listener?.onScore(score)
            placeFood()
        } else {
            snake.removeLast()
        }
    }

    private fun die(hitSelf: Boolean) {
        state = State.OVER
        ticker.removeCallbacks(tick)
        invalidate()
        listener?.onGameOver(score, hitSelf)
    }

    private fun placeFood() {
        val taken = snake.toHashSet()
        val free = ArrayList<Cell>()
        for (y in 0 until rows) for (x in 0 until cols) {
            val c = Cell(x, y)
            if (c !in taken) free.add(c)
        }
        food = if (free.isEmpty()) null else free[Random.nextInt(free.size)]
    }

    // ---- input: swipe to steer, tap to start / play again ----
    private var downX = 0f
    private var downY = 0f
    private var swiped = false

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.x; downY = e.y; swiped = false
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = e.x - downX
                val dy = e.y - downY
                val threshold = cell * 0.9f
                if (abs(dx) > threshold || abs(dy) > threshold) {
                    if (abs(dx) > abs(dy)) turn(Cell(if (dx > 0) 1 else -1, 0))
                    else turn(Cell(0, if (dy > 0) 1 else -1))
                    downX = e.x; downY = e.y; swiped = true
                }
            }
            MotionEvent.ACTION_UP -> {
                if (!swiped) {
                    performClick()
                    if (state != State.RUNNING) start()
                }
            }
        }
        return true
    }

    override fun performClick(): Boolean = super.performClick()

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        ticker.removeCallbacks(tick)
    }

    // ---- drawing ----
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (rows == 0) return
        for (y in 0 until rows) for (x in 0 until cols) {
            cellRect(x, y, 0f)
            canvas.drawRect(rect, if ((x + y) % 2 == 0) dark else light)
        }

        food?.let { f ->
            val cx = f.x * cell + cell / 2
            val cy = offY + f.y * cell + cell / 2
            canvas.drawCircle(cx, cy + cell * 0.05f, cell * 0.38f, apple)
            canvas.drawOval(cx, cy - cell * 0.45f, cx + cell * 0.25f, cy - cell * 0.25f, leaf)
        }

        val pad = cell * 0.08f
        val r = cell * 0.3f
        snake.forEachIndexed { i, c ->
            cellRect(c.x, c.y, pad)
            canvas.drawRoundRect(rect, r, r, if (i == 0) headPaint else body)
        }
        snake.firstOrNull()?.let { h -> drawEyes(canvas, h) }

        when (state) {
            State.READY -> overlay(canvas, if (score == 0) "SNAKES" else "PAUSED", "Swipe or tap to play")
            State.OVER -> overlay(canvas, "GAME OVER", "Score $score  ·  Tap to play again")
            State.RUNNING -> {}
        }
    }

    private fun drawEyes(canvas: Canvas, h: Cell) {
        val cx = h.x * cell + cell / 2
        val cy = offY + h.y * cell + cell / 2
        val fwd = cell * 0.15f
        val side = cell * 0.2f
        val ex = cx + dir.x * fwd
        val ey = cy + dir.y * fwd
        val px = -dir.y * side
        val py = dir.x * side
        for (s in listOf(1f, -1f)) {
            canvas.drawCircle(ex + px * s, ey + py * s, cell * 0.12f, eye)
            canvas.drawCircle(ex + px * s + dir.x * cell * 0.04f, ey + py * s + dir.y * cell * 0.04f, cell * 0.06f, pupil)
        }
    }

    private fun overlay(canvas: Canvas, title: String, sub: String) {
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), shade)
        val cy = height / 2f
        canvas.drawText(title, width / 2f, cy, bigText)
        canvas.drawText(sub, width / 2f, cy + cell * 1.4f, smallText)
    }

    private fun cellRect(x: Int, y: Int, inset: Float) {
        rect.set(
            x * cell + inset, offY + y * cell + inset,
            (x + 1) * cell - inset, offY + (y + 1) * cell - inset
        )
    }

    companion object {
        private const val START_DELAY = 170L
        private const val MIN_DELAY = 75L
    }
}
