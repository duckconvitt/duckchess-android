package com.duckchess.live.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.View
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * UI/UX Pro-Max Pure-Canvas Vector Icon Component (Zero OS Emojis).
 *
 * Guarantees crisp geometric rendering, uniform stroke discipline (~1.75dp),
 * dynamic color token tinting, and deterministic appearance across Samsung, Xiaomi,
 * OPPO, Vivo, and Pixel devices without system emoji font substitution.
 */
class AppVectorIconView(
    context: Context,
    kind: Kind,
    tintColor: Int = Color.parseColor("#DCE8D2"),
    decorative: Boolean = true
) : View(context) {

    enum class Kind {
        VOLUME_ON,
        VOLUME_OFF,
        SETTINGS,
        TAB_LIVE,
        TAB_PHOTO,
        TAB_LEARN,
        PLAY_GLOBE,
        ARROW_RIGHT,
        FLOATING_WINDOW,
        BROADCAST,
        BOLT,
        KING_WHITE,
        KING_BLACK,
        CHEVRON_DOWN,
        SEARCH,
        CHECK,
        CLOSE
    }

    var iconKind: Kind = kind
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    var iconTint: Int = tintColor
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val path = Path()
    private val rect = RectF()

    init {
        if (decorative) {
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
    }

    private fun dpF(v: Float): Float = v * resources.displayMetrics.density

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 2f || h <= 2f) return
        val s = min(w, h)
        val cx = w * 0.5f
        val cy = h * 0.5f
        val sw = (s * 0.095f).coerceIn(dpF(1.35f), dpF(2.05f))

        strokePaint.color = iconTint
        strokePaint.strokeWidth = sw
        fillPaint.color = iconTint

        when (iconKind) {
            Kind.VOLUME_ON -> drawSpeaker(canvas, cx, cy, s, muted = false)
            Kind.VOLUME_OFF -> drawSpeaker(canvas, cx, cy, s, muted = true)
            Kind.SETTINGS -> drawSettingsGear(canvas, cx, cy, s, sw)
            Kind.TAB_LIVE -> drawTabLiveRadar(canvas, cx, cy, s)
            Kind.TAB_PHOTO -> drawTabPhotoScan(canvas, cx, cy, s)
            Kind.TAB_LEARN -> drawTabBook(canvas, cx, cy, s)
            Kind.PLAY_GLOBE -> drawPlayGlobe(canvas, cx, cy, s)
            Kind.ARROW_RIGHT -> drawArrowRight(canvas, cx, cy, s)
            Kind.FLOATING_WINDOW -> drawFloatingWindow(canvas, cx, cy, s)
            Kind.BROADCAST -> drawBroadcast(canvas, cx, cy, s)
            Kind.BOLT -> drawBolt(canvas, cx, cy, s)
            Kind.KING_WHITE -> drawCrown(canvas, cx, cy, s, isWhiteSide = true)
            Kind.KING_BLACK -> drawCrown(canvas, cx, cy, s, isWhiteSide = false)
            Kind.CHEVRON_DOWN -> drawChevronDown(canvas, cx, cy, s)
            Kind.SEARCH -> drawSearch(canvas, cx, cy, s)
            Kind.CHECK -> drawCheck(canvas, cx, cy, s)
            Kind.CLOSE -> drawClose(canvas, cx, cy, s)
        }
    }

    private fun drawSpeaker(canvas: Canvas, cx: Float, cy: Float, s: Float, muted: Boolean) {
        val u = s * 0.5f
        path.reset()
        path.moveTo(cx - u * 0.68f, cy - u * 0.24f)
        path.lineTo(cx - u * 0.36f, cy - u * 0.24f)
        path.lineTo(cx + u * 0.04f, cy - u * 0.58f)
        path.lineTo(cx + u * 0.04f, cy + u * 0.58f)
        path.lineTo(cx - u * 0.36f, cy + u * 0.24f)
        path.lineTo(cx - u * 0.68f, cy + u * 0.24f)
        path.close()
        canvas.drawPath(path, strokePaint)

        if (!muted) {
            val r1 = u * 0.36f
            rect.set(cx - r1 + u * 0.08f, cy - r1, cx + r1 + u * 0.08f, cy + r1)
            canvas.drawArc(rect, -42f, 84f, false, strokePaint)
            val r2 = u * 0.62f
            rect.set(cx - r2 + u * 0.08f, cy - r2, cx + r2 + u * 0.08f, cy + r2)
            canvas.drawArc(rect, -45f, 90f, false, strokePaint)
        } else {
            val x0 = cx + u * 0.26f
            val x1 = cx + u * 0.66f
            val y0 = cy - u * 0.22f
            val y1 = cy + u * 0.22f
            canvas.drawLine(x0, y0, x1, y1, strokePaint)
            canvas.drawLine(x1, y0, x0, y1, strokePaint)
        }
    }

    private fun drawSettingsGear(canvas: Canvas, cx: Float, cy: Float, s: Float, sw: Float) {
        val u = s * 0.5f
        canvas.drawCircle(cx, cy, u * 0.44f, strokePaint)
        strokePaint.strokeWidth = sw * 0.88f
        canvas.drawCircle(cx, cy, u * 0.19f, strokePaint)
        strokePaint.strokeWidth = sw * 1.1f
        val rIn = u * 0.46f
        val rOut = u * 0.69f
        for (i in 0 until 8) {
            val a = i * (Math.PI / 4.0)
            val c = cos(a).toFloat()
            val sn = sin(a).toFloat()
            canvas.drawLine(cx + c * rIn, cy + sn * rIn, cx + c * rOut, cy + sn * rOut, strokePaint)
        }
    }

    private fun drawTabLiveRadar(canvas: Canvas, cx: Float, cy: Float, s: Float) {
        val u = s * 0.5f
        canvas.drawCircle(cx, cy, u * 0.24f, fillPaint)
        canvas.drawCircle(cx, cy, u * 0.62f, strokePaint)
    }

    private fun drawTabPhotoScan(canvas: Canvas, cx: Float, cy: Float, s: Float) {
        val u = s * 0.5f
        val d = u * 0.64f
        val arm = u * 0.30f
        // 4 viewfinder corners
        path.reset()
        path.moveTo(cx - d, cy - d + arm); path.lineTo(cx - d, cy - d); path.lineTo(cx - d + arm, cy - d)
        path.moveTo(cx + d - arm, cy - d); path.lineTo(cx + d, cy - d); path.lineTo(cx + d, cy - d + arm)
        path.moveTo(cx - d, cy + d - arm); path.lineTo(cx - d, cy + d); path.lineTo(cx - d + arm, cy + d)
        path.moveTo(cx + d - arm, cy + d); path.lineTo(cx + d, cy + d); path.lineTo(cx + d, cy + d - arm)
        canvas.drawPath(path, strokePaint)
        // Center chess grid/lens
        canvas.drawCircle(cx, cy, u * 0.25f, strokePaint)
    }

    private fun drawTabBook(canvas: Canvas, cx: Float, cy: Float, s: Float) {
        val u = s * 0.5f
        val top = cy - u * 0.52f
        val bot = cy + u * 0.54f
        val left = cx - u * 0.68f
        val right = cx + u * 0.68f
        path.reset()
        path.moveTo(cx, top + u * 0.12f)
        path.quadTo(cx - u * 0.34f, top - u * 0.06f, left, top + u * 0.08f)
        path.lineTo(left, bot - u * 0.06f)
        path.quadTo(cx - u * 0.34f, bot - u * 0.18f, cx, bot)
        path.quadTo(cx + u * 0.34f, bot - u * 0.18f, right, bot - u * 0.06f)
        path.lineTo(right, top + u * 0.08f)
        path.quadTo(cx + u * 0.34f, top - u * 0.06f, cx, top + u * 0.12f)
        canvas.drawPath(path, strokePaint)
        canvas.drawLine(cx, top + u * 0.12f, cx, bot, strokePaint)
    }

    private fun drawPlayGlobe(canvas: Canvas, cx: Float, cy: Float, s: Float) {
        val r = s * 0.34f
        canvas.drawCircle(cx, cy, r, strokePaint)
        canvas.drawLine(cx - r, cy, cx + r, cy, strokePaint)
        rect.set(cx - r * 0.52f, cy - r, cx + r * 0.52f, cy + r)
        canvas.drawOval(rect, strokePaint)
    }

    private fun drawArrowRight(canvas: Canvas, cx: Float, cy: Float, s: Float) {
        val u = s * 0.5f
        canvas.drawLine(cx - u * 0.54f, cy, cx + u * 0.50f, cy, strokePaint)
        path.reset()
        path.moveTo(cx + u * 0.12f, cy - u * 0.38f)
        path.lineTo(cx + u * 0.52f, cy)
        path.lineTo(cx + u * 0.12f, cy + u * 0.38f)
        canvas.drawPath(path, strokePaint)
    }

    private fun drawFloatingWindow(canvas: Canvas, cx: Float, cy: Float, s: Float) {
        val u = s * 0.5f
        val rOuter = s * 0.09f
        rect.set(cx - u * 0.68f, cy - u * 0.54f, cx + u * 0.68f, cy + u * 0.54f)
        canvas.drawRoundRect(rect, rOuter, rOuter, strokePaint)
        // Floating PiP inner tile at bottom-right
        rect.set(cx + u * 0.02f, cy - u * 0.04f, cx + u * 0.52f, cy + u * 0.38f)
        canvas.drawRoundRect(rect, rOuter * 0.6f, rOuter * 0.6f, fillPaint)
    }

    private fun drawBroadcast(canvas: Canvas, cx: Float, cy: Float, s: Float) {
        val u = s * 0.5f
        val nodeY = cy - u * 0.06f
        canvas.drawCircle(cx, nodeY, u * 0.16f, fillPaint)
        canvas.drawLine(cx, nodeY + u * 0.16f, cx, cy + u * 0.62f, strokePaint)

        val r1 = u * 0.40f
        rect.set(cx - r1, nodeY - r1, cx + r1, nodeY + r1)
        canvas.drawArc(rect, -42f, 84f, false, strokePaint)
        canvas.drawArc(rect, 138f, 84f, false, strokePaint)

        val r2 = u * 0.66f
        rect.set(cx - r2, nodeY - r2, cx + r2, nodeY + r2)
        canvas.drawArc(rect, -44f, 88f, false, strokePaint)
        canvas.drawArc(rect, 136f, 88f, false, strokePaint)
    }

    private fun drawBolt(canvas: Canvas, cx: Float, cy: Float, s: Float) {
        val u = s * 0.5f
        path.reset()
        path.moveTo(cx + u * 0.10f, cy - u * 0.66f)
        path.lineTo(cx - u * 0.44f, cy + u * 0.06f)
        path.lineTo(cx - u * 0.02f, cy + u * 0.06f)
        path.lineTo(cx - u * 0.12f, cy + u * 0.66f)
        path.lineTo(cx + u * 0.44f, cy - u * 0.06f)
        path.lineTo(cx + u * 0.02f, cy - u * 0.06f)
        path.close()
        canvas.drawPath(path, fillPaint)
    }

    private fun drawCrown(canvas: Canvas, cx: Float, cy: Float, s: Float, isWhiteSide: Boolean) {
        val u = s * 0.5f
        val left = cx - u * 0.64f
        val right = cx + u * 0.64f
        val base = cy + u * 0.52f
        val valley = cy + u * 0.04f
        val sideTip = cy - u * 0.34f
        val midTip = cy - u * 0.56f

        path.reset()
        path.moveTo(left + u * 0.08f, base)
        path.lineTo(left - u * 0.04f, sideTip)
        path.lineTo(cx - u * 0.30f, valley)
        path.lineTo(cx, midTip)
        path.lineTo(cx + u * 0.30f, valley)
        path.lineTo(right + u * 0.04f, sideTip)
        path.lineTo(right - u * 0.08f, base)
        path.close()

        if (isWhiteSide) {
            fillPaint.color = Color.parseColor("#F8FAFC")
            canvas.drawPath(path, fillPaint)
            strokePaint.color = Color.parseColor("#94A889")
            strokePaint.strokeWidth = dpF(1.0f)
            canvas.drawPath(path, strokePaint)
        } else {
            fillPaint.color = Color.parseColor("#182018")
            canvas.drawPath(path, fillPaint)
            strokePaint.color = Color.parseColor("#C7D6BC")
            strokePaint.strokeWidth = dpF(1.35f)
            canvas.drawPath(path, strokePaint)
        }
    }

    private fun drawChevronDown(canvas: Canvas, cx: Float, cy: Float, s: Float) {
        val u = s * 0.5f
        path.reset()
        path.moveTo(cx - u * 0.44f, cy - u * 0.18f)
        path.lineTo(cx, cy + u * 0.26f)
        path.lineTo(cx + u * 0.44f, cy - u * 0.18f)
        canvas.drawPath(path, strokePaint)
    }

    private fun drawSearch(canvas: Canvas, cx: Float, cy: Float, s: Float) {
        val u = s * 0.5f
        val r = u * 0.42f
        val ox = cx - u * 0.10f
        val oy = cy - u * 0.10f
        canvas.drawCircle(ox, oy, r, strokePaint)
        canvas.drawLine(ox + r * 0.72f, oy + r * 0.72f, cx + u * 0.58f, cy + u * 0.58f, strokePaint)
    }

    private fun drawCheck(canvas: Canvas, cx: Float, cy: Float, s: Float) {
        val u = s * 0.5f
        path.reset()
        path.moveTo(cx - u * 0.48f, cy + u * 0.02f)
        path.lineTo(cx - u * 0.12f, cy + u * 0.38f)
        path.lineTo(cx + u * 0.52f, cy - u * 0.34f)
        canvas.drawPath(path, strokePaint)
    }

    private fun drawClose(canvas: Canvas, cx: Float, cy: Float, s: Float) {
        val d = s * 0.24f
        canvas.drawLine(cx - d, cy - d, cx + d, cy + d, strokePaint)
        canvas.drawLine(cx + d, cy - d, cx - d, cy + d, strokePaint)
    }
}
