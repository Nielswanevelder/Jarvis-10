package com.niel.jarvis

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.MotionEvent
import android.view.View

class ChessView(ctx: Context, private val game: ChessGame, private val onMove: (Move) -> Unit) : View(ctx) {

    var selected = -1
    var targets: List<Move> = emptyList()
    var hint: Move? = null
    var flipped = false

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG)
    private val square = Paint()
    private val glyphs = "\u265F\uFE0E\u265E\u265D\u265C\u265B\u265A"
    private val letters = "PNBRQK"
    private val useGlyphs: Boolean

    init {
        fill.textAlign = Paint.Align.CENTER
        stroke.textAlign = Paint.Align.CENTER
        stroke.style = Paint.Style.STROKE
        useGlyphs = fill.hasGlyph("\u265E")
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val s = MeasureSpec.getSize(widthMeasureSpec)
        setMeasuredDimension(s, s)
    }

    private fun pieceText(t: Int): String {
        if (!useGlyphs) return letters[t - 1].toString()
        return when (t) {
            1 -> "\u265F\uFE0E"
            2 -> "\u265E"
            3 -> "\u265D"
            4 -> "\u265C"
            5 -> "\u265B"
            else -> "\u265A"
        }
    }

    override fun onDraw(canvas: Canvas) {
        val cell = width / 8f
        val lm = game.lastMove
        val h = hint
        val checkSq = if (game.inCheck(game.white)) {
            val k = if (game.white) 6 else -6
            var found = -1
            for (i in 0 until 64) if (game.b[i] == k) found = i
            found
        } else -1
        fill.textSize = cell * 0.78f
        stroke.textSize = cell * 0.78f
        stroke.strokeWidth = cell * 0.04f
        val metrics = fill.fontMetrics
        val baseOffset = -(metrics.ascent + metrics.descent) / 2f
        for (r in 0..7) {
            for (f in 0..7) {
                val dx = if (flipped) 7 - f else f
                val dy = if (flipped) r else 7 - r
                val x = dx * cell
                val y = dy * cell
                val sq = r * 8 + f
                square.color = if ((r + f) % 2 == 0) 0xFF769656.toInt() else 0xFFEEEED2.toInt()
                canvas.drawRect(x, y, x + cell, y + cell, square)
                if (lm != null && (sq == lm.from || sq == lm.to)) {
                    square.color = 0x88F6F669.toInt()
                    canvas.drawRect(x, y, x + cell, y + cell, square)
                }
                if (h != null && (sq == h.from || sq == h.to)) {
                    square.color = 0x8800AAFF.toInt()
                    canvas.drawRect(x, y, x + cell, y + cell, square)
                }
                if (sq == selected) {
                    square.color = 0x88FFAA00.toInt()
                    canvas.drawRect(x, y, x + cell, y + cell, square)
                }
                if (sq == checkSq) {
                    square.color = 0x99FF0000.toInt()
                    canvas.drawRect(x, y, x + cell, y + cell, square)
                }
                val p = game.b[sq]
                if (p != 0) {
                    val t = Math.abs(p)
                    val text = pieceText(t)
                    val cx = x + cell / 2f
                    val cy = y + cell / 2f + baseOffset
                    if (p > 0) {
                        stroke.color = 0xFF000000.toInt()
                        fill.color = 0xFFFFFFFF.toInt()
                    } else {
                        stroke.color = 0xFFFFFFFF.toInt()
                        fill.color = 0xFF111111.toInt()
                    }
                    canvas.drawText(text, cx, cy, stroke)
                    canvas.drawText(text, cx, cy, fill)
                }
            }
        }
        square.color = 0x66000000
        for (m in targets) {
            val r = m.to / 8
            val f = m.to % 8
            val dx = if (flipped) 7 - f else f
            val dy = if (flipped) r else 7 - r
            canvas.drawCircle(dx * cell + cell / 2f, dy * cell + cell / 2f, cell * 0.14f, square)
        }
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (e.action != MotionEvent.ACTION_UP) return true
        val cell = width / 8f
        val dx = (e.x / cell).toInt().coerceIn(0, 7)
        val dy = (e.y / cell).toInt().coerceIn(0, 7)
        val f = if (flipped) 7 - dx else dx
        val r = if (flipped) dy else 7 - dy
        tap(r * 8 + f)
        return true
    }

    private fun canControl(): Boolean = !game.vsComputer || game.white == game.humanWhite

    private fun tap(sq: Int) {
        hint = null
        if (game.isOver() || !canControl()) {
            invalidate()
            return
        }
        if (selected >= 0) {
            val mv = targets.firstOrNull { it.to == sq && (it.promo == 0 || it.promo == 5) }
            if (mv != null) {
                selected = -1
                targets = emptyList()
                invalidate()
                onMove(mv)
                return
            }
        }
        val p = game.b[sq]
        if (p != 0 && (p > 0) == game.white) {
            selected = sq
            targets = game.legalMoves().filter { it.from == sq }
        } else {
            selected = -1
            targets = emptyList()
        }
        invalidate()
    }
}
