package com.duckchess.live.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.View
import com.duckchess.live.chess.ChessPosition
import com.duckchess.live.model.EvalScore
import com.duckchess.live.model.MoveCategory
import com.duckchess.live.model.MoveSuggestion
import com.duckchess.live.model.NormalizedRect
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Full-screen transparent overlay that draws:
 * - Stockfish arrows (!! glowing cyan, ★ lime, ✓ emerald, red premove)
 * - Adaptive EvalBar (vertical when margin >= 22dp, sleek horizontal when board is full-width)
 * - Optional manual region edit box (⌖)
 *
 * Compensates for notch/status-bar offset via getLocationOnScreen() on every draw & touch.
 */
class BoardOverlayView(context: Context) : View(context) {
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val badgeStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.argb(235, 255, 255, 255)
    }
    private val badgeIconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.WHITE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val evalTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = dp(9.5f)
        isFakeBoldText = true
    }
    private val nudgePaint = Paint()
    private val replyLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = Color.rgb(179, 157, 219)
        pathEffect = DashPathEffect(floatArrayOf(14f, 10f), 0f)
    }

    private var boardNormRect: NormalizedRect? = null
    private var orientation: String = "white"
    private var showArrows: Boolean = true
    private var showEvalBar: Boolean = true
    private var showReplyArrow: Boolean = true
    private var arrowAlpha: Int = 224
    private var evaluation: EvalScore? = null
    private var suggestions: List<MoveSuggestion> = emptyList()
    private var suppressArrowsTemporarily: Boolean = false
    private var nudgeToggle: Boolean = false

    private var realScreenW: Int = 1080
    private var realScreenH: Int = 2400
    private val locOnScreen = IntArray(2)
    var useLocalContainerBounds: Boolean = false
    var onViewportChanged: ((Int, Int) -> Unit)? = null

    fun setScreenMetrics(w: Int, h: Int) {
        realScreenW = max(1, w)
        realScreenH = max(1, h)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w >= 360 && h >= 360 && (w != oldw || h != oldh)) {
            onViewportChanged?.invoke(w, h)
        }
    }

    fun setBoardNormRect(rect: NormalizedRect?) {
        boardNormRect = rect
        invalidate()
    }

    fun getBoardNormRect(): NormalizedRect? = boardNormRect

    /**
     * Toggles a 1x1 near-transparent corner pixel so Android SurfaceFlinger immediately
     * pushes a fresh VirtualDisplay buffer into ImageReader even when the chess app is static.
     */
    fun nudgeCompositorFlush() {
        nudgeToggle = !nudgeToggle
        invalidate()
    }

    fun setArrowsSuppressed(suppressed: Boolean) {
        if (suppressArrowsTemporarily != suppressed) {
            suppressArrowsTemporarily = suppressed
            invalidate()
        }
    }

    fun updateDisplay(
        suggestions: List<MoveSuggestion>,
        evaluation: EvalScore?,
        orientation: String,
        showArrows: Boolean,
        showEvalBar: Boolean,
        arrowOpacityPercent: Int,
        showReplyArrow: Boolean = true
    ) {
        this.suggestions = suggestions
        this.evaluation = evaluation
        this.orientation = if (orientation == "black") "black" else "white"
        this.showArrows = showArrows
        this.showEvalBar = showEvalBar
        this.showReplyArrow = showReplyArrow
        this.arrowAlpha = ((arrowOpacityPercent.coerceIn(20, 100) / 100f) * 255f).toInt().coerceIn(40, 255)
        this.suppressArrowsTemporarily = false
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        nudgePaint.color = if (nudgeToggle) Color.argb(2, 1, 1, 1) else Color.argb(1, 1, 1, 1)
        canvas.drawPoint(0f, 0f, nudgePaint)

        val norm = boardNormRect ?: return
        val left: Float
        val top: Float
        val bw: Float
        val bh: Float
        if (useLocalContainerBounds) {
            val vw = max(1, width).toFloat()
            val vh = max(1, height).toFloat()
            left = norm.left * vw
            top = norm.top * vh
            bw = norm.width() * vw
            bh = norm.height() * vh
        } else {
            getLocationOnScreen(locOnScreen)
            left = norm.left * realScreenW - locOnScreen[0]
            top = norm.top * realScreenH - locOnScreen[1]
            bw = norm.width() * realScreenW
            bh = norm.height() * realScreenH
        }
        if (bw < 40f || bh < 40f) return

        // Adaptive Eval Bar (drawn outside the 8x8 board area)
        if (showEvalBar && evaluation != null) {
            drawAdaptiveEvalBar(canvas, left, top, bw, bh, evaluation!!)
        }

        // Arrows
        if (!showArrows || suppressArrowsTemporarily || suggestions.isEmpty()) return
        val cell = min(bw, bh) / 8f

        // Optional subtle dashed opponent reply arrow (PV[1]) beneath top suggestion
        if (showReplyArrow) {
            val topSuggestion = suggestions.firstOrNull()
            val replyUci = if (topSuggestion != null && topSuggestion.category != MoveCategory.PREMOVE) {
                topSuggestion.pvUci.getOrNull(1)
            } else null
            if (replyUci != null && replyUci.length >= 4) {
                val rp1 = squareCenter(replyUci.substring(0, 2), left, top, bw, bh)
                val rp2 = squareCenter(replyUci.substring(2, 4), left, top, bw, bh)
                if (rp1 != null && rp2 != null) {
                    val rdx = rp2[0] - rp1[0]
                    val rdy = rp2[1] - rp1[1]
                    val rlen = hypot(rdx.toDouble(), rdy.toDouble()).toFloat()
                    if (rlen >= 1f) {
                        val rux = rdx / rlen
                        val ruy = rdy / rlen
                        val rTipX = rp2[0] - rux * (cell * 0.14f)
                        val rTipY = rp2[1] - ruy * (cell * 0.14f)
                        val rEndX = rTipX - rux * (cell * 0.18f)
                        val rEndY = rTipY - ruy * (cell * 0.18f)
                        replyLinePaint.alpha = (arrowAlpha * 0.55f).toInt().coerceIn(45, 165)
                        replyLinePaint.strokeWidth = max(dp(2.5f), cell * 0.07f)
                        canvas.drawLine(rp1[0], rp1[1], rEndX, rEndY, replyLinePaint)

                        val rnx = -ruy * (cell * 0.14f)
                        val rny = rux * (cell * 0.14f)
                        val rHead = Path().apply {
                            moveTo(rTipX, rTipY)
                            lineTo(rEndX + rnx, rEndY + rny)
                            lineTo(rEndX - rnx, rEndY - rny)
                            close()
                        }
                        fillPaint.color = Color.rgb(179, 157, 219)
                        fillPaint.alpha = (arrowAlpha * 0.62f).toInt().coerceIn(55, 175)
                        canvas.drawPath(rHead, fillPaint)
                    }
                }
            }
        }

        // Draw from back to front so top suggestion renders on top
        for (idx in suggestions.indices.reversed()) {
            val s = suggestions[idx]
            if (s.move.length < 4) continue
            val p1 = squareCenter(s.move.substring(0, 2), left, top, bw, bh) ?: continue
            val p2 = squareCenter(s.move.substring(2, 4), left, top, bw, bh) ?: continue

            val (baseColor, widthScale) = when (s.category) {
                MoveCategory.BRILLIANT -> Color.rgb(38, 194, 163) to 0.125f
                MoveCategory.BEST -> if (idx == 0) Color.rgb(217, 255, 72) to 0.12f else Color.rgb(91, 207, 106) to 0.105f
                MoveCategory.GOOD -> Color.rgb(91, 207, 106) to 0.10f
                MoveCategory.PREMOVE -> Color.rgb(255, 92, 85) to 0.12f
            }

            if (s.category == MoveCategory.PREMOVE) {
                drawSquareTint(canvas, s.move.substring(0, 2), left, top, bw, bh, Color.argb(65, 246, 68, 78))
                drawSquareTint(canvas, s.move.substring(2, 4), left, top, bw, bh, Color.argb(105, 246, 68, 78))
            }

            val dx = p2[0] - p1[0]
            val dy = p2[1] - p1[1]
            val len = hypot(dx.toDouble(), dy.toDouble()).toFloat()
            if (len < 1f) continue
            val ux = dx / len
            val uy = dy / len

            val tipX = p2[0] - ux * (cell * 0.13f)
            val tipY = p2[1] - uy * (cell * 0.13f)
            val lineEndX = tipX - ux * (cell * 0.23f)
            val lineEndY = tipY - uy * (cell * 0.23f)

            if (s.category == MoveCategory.BRILLIANT) {
                glowPaint.color = baseColor
                glowPaint.alpha = (arrowAlpha * 0.28f).toInt().coerceIn(20, 90)
                glowPaint.strokeWidth = max(dp(7f), cell * widthScale * 2.1f)
                canvas.drawLine(p1[0], p1[1], lineEndX, lineEndY, glowPaint)
            }

            linePaint.color = baseColor
            linePaint.alpha = arrowAlpha
            linePaint.strokeWidth = max(dp(3.5f), cell * widthScale)
            canvas.drawLine(p1[0], p1[1], lineEndX, lineEndY, linePaint)

            val nx = -uy * (cell * 0.20f)
            val ny = ux * (cell * 0.20f)
            val head = Path().apply {
                moveTo(tipX, tipY)
                lineTo(lineEndX + nx, lineEndY + ny)
                lineTo(lineEndX - nx, lineEndY - ny)
                close()
            }
            fillPaint.color = baseColor
            fillPaint.alpha = arrowAlpha
            canvas.drawPath(head, fillPaint)

            // Marker badge
            val marker = when {
                s.category == MoveCategory.BRILLIANT -> "!!"
                s.category == MoveCategory.BEST && idx == 0 -> "★"
                s.category == MoveCategory.BEST || s.category == MoveCategory.GOOD -> "✓"
                else -> ""
            }
            if (marker.isNotEmpty()) {
                drawMarkerBadge(canvas, p2[0], p2[1], cell, marker, baseColor)
            }
        }
    }

    private fun drawMarkerBadge(canvas: Canvas, ex: Float, ey: Float, cell: Float, marker: String, fallbackColor: Int) {
        val r = max(dp(7f), cell * 0.17f)
        val cx = ex + cell * 0.21f
        val cy = ey - cell * 0.21f
        val fill = when (marker) {
            "★" -> Color.parseColor("#81B64C")
            "✓" -> Color.parseColor("#5BCF6A")
            "!!" -> Color.parseColor("#26C2A3")
            else -> fallbackColor
        }
        fillPaint.color = fill
        fillPaint.alpha = 242
        canvas.drawCircle(cx, cy, r, fillPaint)
        badgeStrokePaint.strokeWidth = max(1.5f, cell * 0.025f)
        canvas.drawCircle(cx, cy, r, badgeStrokePaint)

        when (marker) {
            "★" -> {
                val star = Path()
                for (i in 0 until 10) {
                    val angle = -Math.PI / 2.0 + i * Math.PI / 5.0
                    val pr = r * if (i % 2 == 0) 0.58f else 0.25f
                    val px = cx + (cos(angle) * pr).toFloat()
                    val py = cy + (sin(angle) * pr).toFloat()
                    if (i == 0) star.moveTo(px, py) else star.lineTo(px, py)
                }
                star.close()
                fillPaint.color = Color.WHITE
                fillPaint.alpha = 255
                canvas.drawPath(star, fillPaint)
            }
            "✓" -> {
                badgeIconPaint.strokeWidth = max(dp(1.5f), r * 0.22f)
                val p = Path().apply {
                    moveTo(cx - r * 0.40f, cy + r * 0.05f)
                    lineTo(cx - r * 0.08f, cy + r * 0.38f)
                    lineTo(cx + r * 0.44f, cy - r * 0.32f)
                }
                canvas.drawPath(p, badgeIconPaint)
            }
            "!!" -> {
                badgeIconPaint.strokeWidth = max(dp(1.4f), r * 0.18f)
                fillPaint.color = Color.WHITE
                fillPaint.alpha = 255
                for (off in floatArrayOf(-r * 0.25f, r * 0.25f)) {
                    val x = cx + off
                    canvas.drawLine(x, cy - r * 0.42f, x, cy + r * 0.12f, badgeIconPaint)
                    canvas.drawCircle(x, cy + r * 0.38f, r * 0.08f, fillPaint)
                }
            }
        }
    }

    private fun drawAdaptiveEvalBar(
        canvas: Canvas,
        left: Float,
        top: Float,
        bw: Float,
        bh: Float,
        eval: EvalScore
    ) {
        val whiteFrac = eval.whiteFraction()
        val label = eval.formatText()
        val barThickness = dp(14f)
        val gap = dp(3f)

        if (left >= barThickness + gap) {
            // Vertical bar on left of board
            val bx = left - gap - barThickness
            val rect = RectF(bx, top, bx + barThickness, top + bh)
            fillPaint.color = Color.parseColor("#262421")
            fillPaint.alpha = 235
            canvas.drawRoundRect(rect, dp(4f), dp(4f), fillPaint)

            val whiteH = bh * whiteFrac
            fillPaint.color = Color.parseColor("#F0F2EC")
            if (orientation == "white") {
                canvas.drawRoundRect(RectF(bx, top + bh - whiteH, bx + barThickness, top + bh), dp(3f), dp(3f), fillPaint)
            } else {
                canvas.drawRoundRect(RectF(bx, top, bx + barThickness, top + whiteH), dp(3f), dp(3f), fillPaint)
            }
            evalTextPaint.color = if (whiteFrac >= 0.5f) Color.parseColor("#262421") else Color.parseColor("#F0F2EC")
            val textY = if ((whiteFrac >= 0.5f) == (orientation == "white")) top + bh - dp(4f) else top + dp(11f)
            evalTextPaint.textAlign = Paint.Align.CENTER
            canvas.drawText(label, bx + barThickness * 0.5f, textY, evalTextPaint)
        } else {
            // Full-width mobile board: sleek horizontal bar flush above (or below) the board
            val barH = dp(12f)
            val by = if (top >= barH + gap + dp(4f)) top - barH - gap else top + bh + gap
            val rect = RectF(left + dp(2f), by, left + bw - dp(2f), by + barH)
            fillPaint.color = Color.parseColor("#262421")
            fillPaint.alpha = 235
            canvas.drawRoundRect(rect, dp(4f), dp(4f), fillPaint)

            val whiteW = rect.width() * whiteFrac
            fillPaint.color = Color.parseColor("#F0F2EC")
            canvas.drawRoundRect(RectF(rect.left, rect.top, rect.left + whiteW, rect.bottom), dp(4f), dp(4f), fillPaint)

            evalTextPaint.color = Color.parseColor("#D9FF61")
            evalTextPaint.textAlign = Paint.Align.RIGHT
            canvas.drawText(label, rect.right - dp(4f), rect.bottom - dp(2f), evalTextPaint)
        }
    }

    private fun drawSquareTint(
        canvas: Canvas,
        sqName: String,
        left: Float,
        top: Float,
        bw: Float,
        bh: Float,
        color: Int
    ) {
        val sq = ChessPosition.parseSquare(sqName)
        if (sq < 0) return
        val vis = ChessPosition.squareToVisualIndex(sq, orientation)
        val col = vis % 8
        val row = vis / 8
        val cw = bw / 8f
        val ch = bh / 8f
        fillPaint.color = color
        canvas.drawRect(left + col * cw, top + row * ch, left + (col + 1) * cw, top + (row + 1) * ch, fillPaint)
    }

    private fun squareCenter(sqName: String, left: Float, top: Float, bw: Float, bh: Float): FloatArray? {
        val sq = ChessPosition.parseSquare(sqName)
        if (sq < 0) return null
        val vis = ChessPosition.squareToVisualIndex(sq, orientation)
        val col = vis % 8
        val row = vis / 8
        return floatArrayOf(left + (col + 0.5f) * (bw / 8f), top + (row + 0.5f) * (bh / 8f))
    }

    private fun dp(v: Float): Float = v * resources.displayMetrics.density
}
