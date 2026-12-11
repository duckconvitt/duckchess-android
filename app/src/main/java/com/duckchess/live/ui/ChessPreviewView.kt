package com.duckchess.live.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import com.duckchess.live.chess.ChessPosition
import com.duckchess.live.model.EvalScore
import com.duckchess.live.model.MoveCategory
import com.duckchess.live.model.MoveSuggestion
import com.duckchess.live.overlay.PieceVectorRenderer
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Live mirror chessboard + vertical EvalBar rendered inside LiveMainActivity.
 */
class ChessPreviewView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val lightColor = Color.parseColor("#ECEED1")
    private val darkColor = Color.parseColor("#779556")
    private val lastMoveTint = Color.argb(125, 246, 246, 105)
    private val checkColor = Color.argb(165, 235, 64, 52)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = dp(9f)
        isFakeBoldText = true
    }

    private var board: CharArray = ChessPosition.start().board
    private var orientation: String = "white"
    private var lastMoveUci: String? = null
    private var checkSquare: String? = null
    private var suggestions: List<MoveSuggestion> = emptyList()
    private var evaluation: EvalScore? = null

    fun render(
        boardFen: String,
        orientation: String,
        lastMoveUci: String?,
        checkSquare: String?,
        suggestions: List<MoveSuggestion>,
        evaluation: EvalScore?
    ) {
        val pos = ChessPosition.fromFen("$boardFen w - - 0 1")
        if (pos != null) this.board = pos.board
        this.orientation = if (orientation == "black") "black" else "white"
        this.lastMoveUci = lastMoveUci
        this.checkSquare = checkSquare
        this.suggestions = suggestions
        this.evaluation = evaluation
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val evalW = dp(20f).toInt()
        val maxPortraitSide = (resources.displayMetrics.heightPixels * 0.40f).toInt().coerceAtLeast(200)
        val boardSide = min(w - evalW - dp(8f).toInt(), maxPortraitSide).coerceAtLeast(160)
        setMeasuredDimension(w, boardSide)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val evalW = dp(18f)
        val gap = dp(6f)
        val side = min(width - evalW - gap, height.toFloat())
        if (side <= 32f) return
        val bx = evalW + gap + (width - evalW - gap - side) * 0.5f
        val by = (height - side) * 0.5f
        val cell = side / 8f

        // 1. Vertical Eval Bar
        val whiteFrac = evaluation?.whiteFraction() ?: 0.5f
        paint.color = Color.parseColor("#262421")
        canvas.drawRoundRect(RectF(0f, by, evalW, by + side), dp(4f), dp(4f), paint)
        paint.color = Color.parseColor("#F0F2EC")
        val whiteH = side * whiteFrac
        if (orientation == "white") {
            canvas.drawRoundRect(RectF(0f, by + side - whiteH, evalW, by + side), dp(3f), dp(3f), paint)
        } else {
            canvas.drawRoundRect(RectF(0f, by, evalW, by + whiteH), dp(3f), dp(3f), paint)
        }
        val evalLabel = evaluation?.formatText() ?: "0.0"
        textPaint.color = if (whiteFrac >= 0.5f) Color.parseColor("#262421") else Color.parseColor("#F0F2EC")
        textPaint.textAlign = Paint.Align.CENTER
        val ty = if ((whiteFrac >= 0.5f) == (orientation == "white")) by + side - dp(4f) else by + dp(11f)
        canvas.drawText(evalLabel, evalW * 0.5f, ty, textPaint)

        // 2. 64 Squares
        val lmFrom = lastMoveUci?.takeIf { it.length >= 4 }?.let { ChessPosition.parseSquare(it.substring(0, 2)) } ?: -1
        val lmTo = lastMoveUci?.takeIf { it.length >= 4 }?.let { ChessPosition.parseSquare(it.substring(2, 4)) } ?: -1
        val chkSq = checkSquare?.let { ChessPosition.parseSquare(it) } ?: -1

        for (row in 0 until 8) {
            for (col in 0 until 8) {
                val visIdx = row * 8 + col
                val sq = ChessPosition.visualIndexToSquare(visIdx, orientation)
                val sx = bx + col * cell
                val sy = by + row * cell
                paint.color = if (((row + col) and 1) == 0) lightColor else darkColor
                canvas.drawRect(sx, sy, sx + cell, sy + cell, paint)

                if (sq == lmFrom || sq == lmTo) {
                    paint.color = lastMoveTint
                    canvas.drawRect(sx, sy, sx + cell, sy + cell, paint)
                }
                if (sq == chkSq) {
                    paint.color = checkColor
                    canvas.drawRect(sx, sy, sx + cell, sy + cell, paint)
                }
                val ch = board[sq]
                if (ch != '.') {
                    val pad = cell * 0.05f
                    PieceVectorRenderer.drawPiece(canvas, ch, RectF(sx + pad, sy + pad, sx + cell - pad, sy + cell - pad))
                }
            }
        }

        // 3. Move Arrows
        for (idx in suggestions.indices.reversed()) {
            val s = suggestions[idx]
            if (s.move.length < 4) continue
            val fSq = ChessPosition.parseSquare(s.move.substring(0, 2))
            val tSq = ChessPosition.parseSquare(s.move.substring(2, 4))
            if (fSq < 0 || tSq < 0) continue
            val fVis = ChessPosition.squareToVisualIndex(fSq, orientation)
            val tVis = ChessPosition.squareToVisualIndex(tSq, orientation)
            val x1 = bx + ((fVis % 8) + 0.5f) * cell
            val y1 = by + ((fVis / 8) + 0.5f) * cell
            val x2 = bx + ((tVis % 8) + 0.5f) * cell
            val y2 = by + ((tVis / 8) + 0.5f) * cell
            val dx = x2 - x1; val dy = y2 - y1
            val len = hypot(dx.toDouble(), dy.toDouble()).toFloat()
            if (len < 1f) continue
            val ux = dx / len; val uy = dy / len
            val tipX = x2 - ux * (cell * 0.13f)
            val tipY = y2 - uy * (cell * 0.13f)
            val endX = tipX - ux * (cell * 0.23f)
            val endY = tipY - uy * (cell * 0.23f)

            val color = when (s.category) {
                MoveCategory.BRILLIANT -> Color.argb(230, 38, 194, 163)
                MoveCategory.BEST -> if (idx == 0) Color.argb(230, 217, 255, 72) else Color.argb(215, 91, 207, 106)
                MoveCategory.GOOD -> Color.argb(210, 91, 207, 106)
                MoveCategory.PREMOVE -> Color.argb(230, 255, 92, 85)
            }
            linePaint.color = color
            linePaint.strokeWidth = max(dp(3f), cell * 0.11f)
            canvas.drawLine(x1, y1, endX, endY, linePaint)

            val nx = -uy * (cell * 0.19f); val ny = ux * (cell * 0.19f)
            val head = Path().apply {
                moveTo(tipX, tipY)
                lineTo(endX + nx, endY + ny)
                lineTo(endX - nx, endY - ny)
                close()
            }
            paint.color = color
            canvas.drawPath(head, paint)
        }
    }

    private fun dp(v: Float): Float = v * resources.displayMetrics.density
}
