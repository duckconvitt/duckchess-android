package com.duckchess.live.overlay

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.text.Editable
import android.text.InputType
import android.text.SpannableString
import android.text.Spanned
import android.text.TextUtils
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import com.duckchess.live.R
import com.duckchess.live.chess.OpeningBook
import com.duckchess.live.chess.OpeningEntry
import com.duckchess.live.config.SettingsStore
import com.duckchess.live.model.EngineSpeedPreset
import com.duckchess.live.model.EvalScore
import com.duckchess.live.model.EvalType
import com.duckchess.live.model.LiveSettings
import com.duckchess.live.model.LiveStateRepository
import com.duckchess.live.model.LiveStatusSnapshot
import com.duckchess.live.model.MoveCategory
import com.duckchess.live.model.NormalizedRect
import java.text.Normalizer
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Modern Dark-Moss Pro-Max draggable floating HUD (supports BOTH system WindowManager overlay
 * over external apps AND in-process FrameLayout container inside InAppChessActivity):
 * - Sleek Dark-Moss Glass Card (#0F1510 alpha 248, 14dp radius, 1.2dp #6F8F38 moss-lime border)
 * - Pro-Max Header Pill: 28dp Duck badge | Eval Pill + Move Summary & 1-tap Speed Pill + Status | 6 pure Canvas vector buttons (Camera, Clean Video/REC, Livestream/LIVE, Gear, Minimize, Close)
 * - Pro-Max Quick Settings Panel (~268dp): Speed 3-segment & ELO slider | Opening Book with Search + 1-tap Chips | 3 Toggle Pills | Dual-VIP Rows (10k Video & 50k Livestream)
 * - Collapsed Bubble: 48dp DuckChess crowned mascot badge, tap to expand, drag anywhere smoothly
 */
class FloatingHudView(
    context: Context,
    private val windowManager: WindowManager?,
    private val windowLayoutParams: WindowManager.LayoutParams?,
    private val settingsStore: SettingsStore,
    private val callbacks: Callbacks
) : LinearLayout(context) {

    interface Callbacks {
        fun onSyncClicked() {} // kept with default empty body so existing callers compile cleanly
        fun onCleanScreenshotClicked() {}
        fun onCleanVideoClicked() {}
        fun onOpenVipModalClicked() {}
        fun onLivestreamClicked() {}
        fun onOpenLiveVipModalClicked() {}
        fun onStopClicked() {}
        fun onOpenInAppWebClicked() {}
    }

    internal enum class IconKind {
        CAMERA,
        VIDEO,
        LIVESTREAM,
        GEAR,
        MINUS,
        CLOSE
    }

    internal inner class HudIconButtonView(
        context: Context,
        val kind: IconKind,
        contentDesc: String
    ) : View(context) {
        var fillColor: Int = Color.parseColor("#1C271D")
        var pressedFillColor: Int = Color.parseColor("#2A3B28")
        var borderColor: Int = Color.parseColor("#394D2B")
        var iconColor: Int = Color.parseColor("#DCE9D4")
        var borderWidthDp: Float = 1f

        private var flashBorderColor: Int? = null
        private var isVipUnlocked: Boolean = false
        private var isRecording: Boolean = false
        private var recordingTimerLabel: String = "00:00"
        private var isLiveVipUnlocked: Boolean = false
        private var isLiveStreaming: Boolean = false

        private val bgRect = RectF()
        private val tmpRect = RectF()
        private val iconPath = Path()

        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeJoin = Paint.Join.ROUND
            strokeCap = Paint.Cap.ROUND
        }
        private val timerTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#FF8A80")
            textSize = spF(10.5f)
            isFakeBoldText = true
            fontFeatureSettings = "tnum"
        }
        private val liveBadgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#FF8A80")
            textSize = spF(10.0f)
            isFakeBoldText = true
        }

        private val clearFlashRunnable = Runnable {
            flashBorderColor = null
            invalidate()
        }

        init {
            contentDescription = contentDesc
            isClickable = true
            isFocusable = true
        }

        fun triggerBorderFlash(color: Int, durationMs: Long = 180L) {
            flashBorderColor = color
            removeCallbacks(clearFlashRunnable)
            invalidate()
            postDelayed(clearFlashRunnable, durationMs)
        }

        fun updateVideoState(vipUnlocked: Boolean, recording: Boolean, timerLabel: String) {
            val prevDesiredW = computeDesiredWidthPx()
            val changed = isVipUnlocked != vipUnlocked ||
                isRecording != recording ||
                recordingTimerLabel != timerLabel
            if (!changed) return
            val modeChanged = isRecording != recording
            isVipUnlocked = vipUnlocked
            isRecording = recording
            recordingTimerLabel = timerLabel
            val nextDesiredW = computeDesiredWidthPx()
            if (modeChanged || prevDesiredW != nextDesiredW) {
                requestLayout()
            }
            invalidate()
        }

        fun updateLivestreamState(liveVipUnlocked: Boolean, liveStreaming: Boolean) {
            val prevDesiredW = computeDesiredWidthPx()
            val changed = isLiveVipUnlocked != liveVipUnlocked ||
                isLiveStreaming != liveStreaming
            if (!changed) return
            val modeChanged = isLiveStreaming != liveStreaming
            isLiveVipUnlocked = liveVipUnlocked
            isLiveStreaming = liveStreaming
            val nextDesiredW = computeDesiredWidthPx()
            if (modeChanged || prevDesiredW != nextDesiredW) {
                requestLayout()
            }
            invalidate()
        }

        private fun computeDesiredWidthPx(): Int {
            if (kind == IconKind.VIDEO && isRecording) {
                val dotDiameter = dpF(5.8f)
                val dotGap = dpF(4.0f)
                val textW = timerTextPaint.measureText(recordingTimerLabel)
                val horizPad = dpF(11.4f)
                val needed = ceil((dotDiameter + dotGap + textW + horizPad).toDouble()).toInt()
                return max(dp(61), needed)
            }
            if (kind == IconKind.LIVESTREAM && isLiveStreaming) {
                val dotDiameter = dpF(5.6f)
                val dotGap = dpF(3.6f)
                val textW = liveBadgeTextPaint.measureText("LIVE")
                val horizPad = dpF(10.8f)
                val needed = ceil((dotDiameter + dotGap + textW + horizPad).toDouble()).toInt()
                return max(dp(46), needed)
            }
            return dp(25)
        }

        override fun setPressed(pressed: Boolean) {
            val changed = isPressed != pressed
            super.setPressed(pressed)
            if (changed) invalidate()
        }

        override fun onDetachedFromWindow() {
            removeCallbacks(clearFlashRunnable)
            super.onDetachedFromWindow()
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val desiredW = computeDesiredWidthPx()
            val desiredH = dp(26)
            setMeasuredDimension(
                resolveSize(desiredW, widthMeasureSpec),
                resolveSize(desiredH, heightMeasureSpec)
            )
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return

            val recMode = kind == IconKind.VIDEO && isRecording
            val liveMode = kind == IconKind.LIVESTREAM && isLiveStreaming
            val activeFill = when {
                recMode && isPressed -> Color.parseColor("#4B1B1E")
                recMode -> Color.parseColor("#381416")
                liveMode && isPressed -> Color.parseColor("#421C22")
                liveMode -> Color.parseColor("#2E1418")
                isPressed -> pressedFillColor
                else -> fillColor
            }
            val activeBorderColor = when {
                flashBorderColor != null -> flashBorderColor!!
                recMode || liveMode -> Color.parseColor("#FF5252")
                else -> borderColor
            }
            val borderW = when {
                flashBorderColor != null -> max(1f, dpF(1.4f))
                recMode || liveMode -> max(1f, dpF(1.2f))
                else -> max(1f, dpF(borderWidthDp))
            }

            val halfBorder = borderW * 0.5f
            bgRect.set(halfBorder, halfBorder, w - halfBorder, h - halfBorder)
            val radius = dpF(6.5f)

            fillPaint.color = activeFill
            canvas.drawRoundRect(bgRect, radius, radius, fillPaint)

            strokePaint.color = activeBorderColor
            strokePaint.strokeWidth = borderW
            canvas.drawRoundRect(bgRect, radius, radius, strokePaint)

            val cx = w * 0.5f
            val cy = h * 0.5f

            when (kind) {
                IconKind.CAMERA -> drawCameraIcon(canvas, cx, cy)
                IconKind.VIDEO -> {
                    if (recMode) {
                        drawRecordingPillContent(canvas, w, cy)
                    } else {
                        drawVideoCamcorderIcon(canvas, w, cx, cy)
                    }
                }
                IconKind.LIVESTREAM -> {
                    if (liveMode) {
                        drawLivePillContent(canvas, w, cy)
                    } else {
                        drawLivestreamIcon(canvas, w, cx, cy)
                    }
                }
                IconKind.GEAR -> drawGearIcon(canvas, cx, cy)
                IconKind.MINUS -> drawMinusIcon(canvas, cx, cy)
                IconKind.CLOSE -> drawCloseIcon(canvas, cx, cy)
            }
        }

        private fun drawVipCrownBadge(canvas: Canvas, w: Float) {
            val bx0 = w - dpF(7.6f)
            val bx1 = w - dpF(2.8f)
            val bMidX = (bx0 + bx1) * 0.5f
            val byBase = dpF(6.6f)
            val byValley = dpF(4.9f)
            val bySideTip = dpF(3.5f)
            val byCenterTip = dpF(2.7f)
            iconPath.reset()
            iconPath.moveTo(bx0, byBase)
            iconPath.lineTo(bx0 - dpF(0.32f), bySideTip)
            iconPath.lineTo(bx0 + dpF(1.25f), byValley)
            iconPath.lineTo(bMidX, byCenterTip)
            iconPath.lineTo(bx1 - dpF(1.25f), byValley)
            iconPath.lineTo(bx1 + dpF(0.32f), bySideTip)
            iconPath.lineTo(bx1, byBase)
            iconPath.close()
            fillPaint.color = Color.parseColor("#FFD54F")
            canvas.drawPath(iconPath, fillPaint)
        }

        private fun drawCameraIcon(canvas: Canvas, cx: Float, cy: Float) {
            val col = if (flashBorderColor != null) Color.parseColor("#D9FF48") else iconColor
            strokePaint.color = col
            strokePaint.strokeWidth = dpF(1.55f)

            val topY = cy - dpF(3.5f)
            val botY = cy + dpF(5.7f)
            tmpRect.set(cx - dpF(6.8f), topY, cx + dpF(6.8f), botY)
            canvas.drawRoundRect(tmpRect, dpF(2.1f), dpF(2.1f), strokePaint)

            iconPath.reset()
            iconPath.moveTo(cx - dpF(3.2f), topY)
            iconPath.lineTo(cx - dpF(1.95f), topY - dpF(2.15f))
            iconPath.lineTo(cx + dpF(1.95f), topY - dpF(2.15f))
            iconPath.lineTo(cx + dpF(3.2f), topY)
            canvas.drawPath(iconPath, strokePaint)

            strokePaint.strokeWidth = dpF(1.4f)
            canvas.drawCircle(cx, cy + dpF(1.1f), dpF(2.4f), strokePaint)

            fillPaint.color = col
            canvas.drawCircle(cx + dpF(4.3f), topY + dpF(2.1f), dpF(0.8f), fillPaint)
        }

        private fun drawVideoCamcorderIcon(canvas: Canvas, w: Float, cx: Float, cy: Float) {
            val camColor = if (isVipUnlocked) Color.parseColor("#D9FF61") else Color.parseColor("#DCE9D4")
            strokePaint.color = camColor
            strokePaint.strokeWidth = dpF(1.5f)

            tmpRect.set(cx - dpF(6.6f), cy - dpF(3.9f), cx + dpF(1.9f), cy + dpF(4.2f))
            canvas.drawRoundRect(tmpRect, dpF(1.9f), dpF(1.9f), strokePaint)

            iconPath.reset()
            iconPath.moveTo(cx + dpF(1.9f), cy - dpF(1.6f))
            iconPath.lineTo(cx + dpF(6.2f), cy - dpF(3.5f))
            iconPath.lineTo(cx + dpF(6.2f), cy + dpF(3.8f))
            iconPath.lineTo(cx + dpF(1.9f), cy + dpF(1.9f))
            canvas.drawPath(iconPath, strokePaint)

            if (!isVipUnlocked) {
                drawVipCrownBadge(canvas, w)
            }
        }

        private fun drawLivestreamIcon(canvas: Canvas, w: Float, cx: Float, cy: Float) {
            val sigColor = when {
                flashBorderColor != null -> Color.parseColor("#D9FF48")
                isLiveVipUnlocked -> Color.parseColor("#D9FF61")
                else -> iconColor
            }
            val txCy = cy - dpF(1.0f)

            // Central transmitter dot
            fillPaint.color = sigColor
            canvas.drawCircle(cx, txCy, dpF(1.65f), fillPaint)

            // Tiny broadcast mast & base stem
            strokePaint.color = sigColor
            strokePaint.strokeWidth = dpF(1.5f)
            canvas.drawLine(cx, txCy + dpF(1.7f), cx, cy + dpF(5.6f), strokePaint)
            canvas.drawLine(cx - dpF(2.1f), cy + dpF(5.6f), cx + dpF(2.1f), cy + dpF(5.6f), strokePaint)

            // Symmetric inner & outer radiating signal arcs
            strokePaint.strokeWidth = dpF(1.45f)
            val rInner = dpF(4.0f)
            tmpRect.set(cx - rInner, txCy - rInner, cx + rInner, txCy + rInner)
            canvas.drawArc(tmpRect, -42f, 84f, false, strokePaint)
            canvas.drawArc(tmpRect, 138f, 84f, false, strokePaint)

            val rOuter = dpF(6.6f)
            tmpRect.set(cx - rOuter, txCy - rOuter, cx + rOuter, txCy + rOuter)
            canvas.drawArc(tmpRect, -46f, 92f, false, strokePaint)
            canvas.drawArc(tmpRect, 134f, 92f, false, strokePaint)

            if (!isLiveVipUnlocked) {
                drawVipCrownBadge(canvas, w)
            }
        }

        private fun drawLivePillContent(canvas: Canvas, w: Float, cy: Float) {
            val label = "LIVE"
            val textW = liveBadgeTextPaint.measureText(label)
            val dotR = dpF(2.8f)
            val dotGap = dpF(3.6f)
            val totalW = dotR * 2f + dotGap + textW
            val startX = (w - totalW) * 0.5f
            val dotCx = startX + dotR

            fillPaint.color = Color.argb(76, 0xFF, 0x52, 0x52)
            canvas.drawCircle(dotCx, cy, dotR + dpF(1.3f), fillPaint)

            fillPaint.color = Color.parseColor("#FF5252")
            canvas.drawCircle(dotCx, cy, dotR, fillPaint)

            val textX = startX + dotR * 2f + dotGap
            val textY = cy - (liveBadgeTextPaint.descent() + liveBadgeTextPaint.ascent()) * 0.5f
            canvas.drawText(label, textX, textY, liveBadgeTextPaint)
        }

        private fun drawRecordingPillContent(canvas: Canvas, w: Float, cy: Float) {
            val textW = timerTextPaint.measureText(recordingTimerLabel)
            val dotR = dpF(2.9f)
            val dotGap = dpF(4.0f)
            val totalW = dotR * 2f + dotGap + textW
            val startX = (w - totalW) * 0.5f
            val dotCx = startX + dotR

            fillPaint.color = Color.argb(68, 0xFF, 0x52, 0x52)
            canvas.drawCircle(dotCx, cy, dotR + dpF(1.25f), fillPaint)

            fillPaint.color = Color.parseColor("#FF5252")
            canvas.drawCircle(dotCx, cy, dotR, fillPaint)

            val textX = startX + dotR * 2f + dotGap
            val textY = cy - (timerTextPaint.descent() + timerTextPaint.ascent()) * 0.5f
            canvas.drawText(recordingTimerLabel, textX, textY, timerTextPaint)
        }

        private fun drawGearIcon(canvas: Canvas, cx: Float, cy: Float) {
            strokePaint.color = iconColor
            strokePaint.strokeWidth = dpF(1.5f)
            canvas.drawCircle(cx, cy, dpF(4.35f), strokePaint)

            strokePaint.strokeWidth = dpF(1.3f)
            canvas.drawCircle(cx, cy, dpF(1.9f), strokePaint)

            strokePaint.strokeWidth = dpF(1.7f)
            val rIn = dpF(4.5f)
            val rOut = dpF(6.4f)
            for (i in 0 until 8) {
                val rad = i * (Math.PI / 4.0)
                val cosA = cos(rad).toFloat()
                val sinA = sin(rad).toFloat()
                canvas.drawLine(
                    cx + cosA * rIn,
                    cy + sinA * rIn,
                    cx + cosA * rOut,
                    cy + sinA * rOut,
                    strokePaint
                )
            }
        }

        private fun drawMinusIcon(canvas: Canvas, cx: Float, cy: Float) {
            strokePaint.color = iconColor
            strokePaint.strokeWidth = dpF(1.9f)
            canvas.drawLine(cx - dpF(4.7f), cy, cx + dpF(4.7f), cy, strokePaint)
        }

        private fun drawCloseIcon(canvas: Canvas, cx: Float, cy: Float) {
            strokePaint.color = iconColor
            strokePaint.strokeWidth = dpF(1.8f)
            val d = dpF(4.1f)
            canvas.drawLine(cx - d, cy - d, cx + d, cy + d, strokePaint)
            canvas.drawLine(cx + d, cy - d, cx - d, cy + d, strokePaint)
        }
    }

    private class MaxHeightScrollView(
        context: Context,
        var maxHeightPx: Int
    ) : ScrollView(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val cappedSpec = if (maxHeightPx > 0) {
                val mode = MeasureSpec.getMode(heightMeasureSpec)
                val size = MeasureSpec.getSize(heightMeasureSpec)
                when (mode) {
                    MeasureSpec.AT_MOST -> MeasureSpec.makeMeasureSpec(min(size, maxHeightPx), MeasureSpec.AT_MOST)
                    MeasureSpec.UNSPECIFIED -> MeasureSpec.makeMeasureSpec(maxHeightPx, MeasureSpec.AT_MOST)
                    MeasureSpec.EXACTLY -> MeasureSpec.makeMeasureSpec(min(size, maxHeightPx), MeasureSpec.EXACTLY)
                    else -> heightMeasureSpec
                }
            } else {
                heightMeasureSpec
            }
            super.onMeasure(widthMeasureSpec, cappedSpec)
        }
    }

    private val pillRoot: LinearLayout
    private val blackScreenBanner: TextView
    private val bubbleRoot: LinearLayout
    private lateinit var quickPanel: LinearLayout

    private val evalPillText: TextView
    private val summaryText: TextView
    private val headerSpeedPill: TextView
    private val statusText: TextView

    private lateinit var cameraBtn: HudIconButtonView
    private val videoBtn: HudIconButtonView
    private val liveBtn: HudIconButtonView
    private val gearBtn: HudIconButtonView
    private val minBtn: HudIconButtonView
    private val closeBtn: HudIconButtonView

    private val speedHintText: TextView
    private val speedSegmentButtons = LinkedHashMap<EngineSpeedPreset, TextView>(3)
    private val eloLabel: TextView
    private val eloSeek: SeekBar

    private val openingSearchBox: LinearLayout
    private val openingSearchInput: EditText
    private val openingSearchClearBtn: TextView
    private val whiteOpeningBtn: TextView
    private val blackOpeningBtn: TextView
    private lateinit var openingDropdownScroll: ScrollView
    private val openingDropdownList: LinearLayout

    private val arrowsTogglePill: TextView
    private val evalBarTogglePill: TextView
    private val premoveTogglePill: TextView

    private var isCollapsed = false
    private var isQuickOpen = false
    private var activeOpeningPickerSide: String? = null // "white", "black", or null
    private var openingSearchQuery: String = ""
    private var isProgrammaticSearchUpdate = false
    private var isOverlaySearchFocusable = false
    private var isTrackingEloSeek = false
    private var lastRenderedRecording: Boolean? = null
    private var lastRenderedLivestreamActive: Boolean? = null

    private val touchSlop: Int = ViewConfiguration.get(context).scaledTouchSlop
    private val tmpScreenLoc = IntArray(2)
    private var dragInitX = 0
    private var dragInitY = 0
    private var dragDownRawX = 0f
    private var dragDownRawY = 0f
    private var isDraggingHud = false
    private var touchStartedOnInteractiveChild = false

    private val expandedBg = GradientDrawable().apply {
        setColor(Color.argb(248, 0x0F, 0x15, 0x10))
        cornerRadius = dpF(14f)
        setStroke(strokePx(1.2f), Color.parseColor("#6F8F38"))
    }

    init {
        orientation = VERTICAL
        background = expandedBg
        setPadding(dp(7), dp(6), dp(7), dp(6))

        val initSettings = settingsStore.settings

        // 1. Pro-Max Header Pill Row
        pillRoot = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val logoBadge = FrameLayout(context).apply {
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#18251B"))
                cornerRadius = dpF(8f)
                setStroke(strokePx(1f), Color.parseColor("#55722C"))
            }
            setPadding(dp(3), dp(3), dp(3), dp(3))
            val logo = ImageView(context).apply {
                setImageResource(R.drawable.duckchess_logo)
                scaleType = ImageView.ScaleType.FIT_CENTER
            }
            addView(logo, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        }
        pillRoot.addView(logoBadge, LayoutParams(dp(28), dp(28)).apply { marginEnd = dp(6) })

        val infoCol = LinearLayout(context).apply {
            orientation = VERTICAL
        }
        val initSnap = LiveStateRepository.current
        val initMaxInfoWidth = computeMaxInfoColWidthPx(
            isRecordingCleanVideo = initSnap.isRecordingCleanVideo,
            isLivestreamStealthActive = initSnap.isLivestreamStealthActive
        )

        val infoRow1 = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        evalPillText = TextView(context).apply {
            text = "+0.0"
            textSize = 10f
            paint.isFakeBoldText = true
            maxLines = 1
            includeFontPadding = false
            setPadding(dp(5), dp(2), dp(5), dp(2))
        }
        applyEvalPillStyle(null)
        infoRow1.addView(
            evalPillText,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(5)
            }
        )

        summaryText = TextView(context).apply {
            text = "-"
            setTextColor(Color.parseColor("#ECFCCB"))
            textSize = 12f
            paint.isFakeBoldText = true
            maxLines = 1
            includeFontPadding = false
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = computeSummaryMaxWidthPx(initMaxInfoWidth, evalVisible = true)
        }
        infoRow1.addView(summaryText, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))

        val infoRow2 = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        headerSpeedPill = TextView(context).apply {
            textSize = 8.8f
            paint.isFakeBoldText = true
            maxLines = 1
            includeFontPadding = false
            setPadding(dp(4), dp(1), dp(4), dp(1))
            setOnClickListener {
                releaseOverlayFocus()
                val curPreset = EngineSpeedPreset.fromMovetime(settingsStore.settings.movetimeMs)
                val nextPreset = nextSpeedPreset(curPreset)
                val updated = settingsStore.update { it.copy(movetimeMs = nextPreset.movetimeMs) }
                syncSettingsUi(updated)
            }
        }
        infoRow2.addView(
            headerSpeedPill,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(4)
            }
        )

        statusText = TextView(context).apply {
            text = "Đang tự tìm bàn cờ…"
            setTextColor(Color.parseColor("#9BB090"))
            textSize = 9.3f
            maxLines = 1
            includeFontPadding = false
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = computeStatusMaxWidthPx(initMaxInfoWidth)
        }
        infoRow2.addView(statusText, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))

        infoCol.addView(infoRow1)
        infoCol.addView(
            infoRow2,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(2)
            }
        )
        pillRoot.addView(infoCol, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = dp(5)
        })

        val btnGapPx = dp(2)
        cameraBtn = makeIconBtn(
            kind = IconKind.CAMERA,
            contentDesc = "Chụp ảnh sạch",
            iconColorHex = "#D9FF61",
            marginStartPx = 0
        ) {
            releaseOverlayFocus()
            cameraBtn.triggerBorderFlash(Color.parseColor("#D9FF48"), 180L)
            callbacks.onCleanScreenshotClicked()
        }
        videoBtn = makeIconBtn(
            kind = IconKind.VIDEO,
            contentDesc = "Quay video ẩn tool",
            iconColorHex = "#DCE9D4",
            marginStartPx = btnGapPx
        ) {
            releaseOverlayFocus()
            callbacks.onCleanVideoClicked()
        }.apply {
            setOnLongClickListener {
                releaseOverlayFocus()
                callbacks.onOpenVipModalClicked()
                true
            }
        }
        liveBtn = makeIconBtn(
            kind = IconKind.LIVESTREAM,
            contentDesc = "Livestream ẩn tool",
            iconColorHex = "#DCE9D4",
            marginStartPx = btnGapPx
        ) {
            releaseOverlayFocus()
            callbacks.onLivestreamClicked()
        }.apply {
            setOnLongClickListener {
                releaseOverlayFocus()
                callbacks.onOpenLiveVipModalClicked()
                true
            }
        }
        gearBtn = makeIconBtn(
            kind = IconKind.GEAR,
            contentDesc = "Cài đặt nhanh",
            iconColorHex = "#DCE9D4",
            marginStartPx = btnGapPx
        ) {
            releaseOverlayFocus()
            isQuickOpen = !isQuickOpen
            if (!isQuickOpen) {
                activeOpeningPickerSide = null
                openingDropdownScroll.visibility = View.GONE
            }
            quickPanel.visibility = if (isQuickOpen) View.VISIBLE else View.GONE
            updateGearBtnStyle()
            refreshLayoutSafe()
        }
        minBtn = makeIconBtn(
            kind = IconKind.MINUS,
            contentDesc = "Thu gọn",
            iconColorHex = "#DCE9D4",
            marginStartPx = btnGapPx
        ) {
            releaseOverlayFocus()
            setCollapsed(true)
        }
        closeBtn = makeIconBtn(
            kind = IconKind.CLOSE,
            contentDesc = "Đóng",
            iconColorHex = "#FF7A70",
            marginStartPx = btnGapPx
        ) {
            releaseOverlayFocus()
            callbacks.onStopClicked()
        }

        pillRoot.addView(cameraBtn)
        pillRoot.addView(videoBtn)
        pillRoot.addView(liveBtn)
        pillRoot.addView(gearBtn)
        pillRoot.addView(minBtn)
        pillRoot.addView(closeBtn)
        addView(pillRoot)

        // 1b. Rescue banner when external chess app blocks screen capture via FLAG_SECURE
        blackScreenBanner = TextView(context).apply {
            text = "⚠ App cờ chặn quay màn hình · Bấm 🌐 Mở Web Cờ"
            setTextColor(Color.parseColor("#FFE082"))
            textSize = 10.5f
            paint.isFakeBoldText = true
            visibility = View.GONE
            setPadding(dp(8), dp(6), dp(8), dp(6))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#2B1D12"))
                cornerRadius = dpF(8f)
                setStroke(strokePx(1f), Color.parseColor("#FFB74D"))
            }
            setOnClickListener {
                releaseOverlayFocus()
                callbacks.onOpenInAppWebClicked()
            }
        }
        addView(
            blackScreenBanner,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(5)
            }
        )

        // 2. Pro-Max Quick Settings Panel (~268dp, 3 organized groups with 1dp #243020 dividers)
        quickPanel = LinearLayout(context).apply {
            orientation = VERTICAL
            visibility = View.GONE
            setPadding(dp(2), dp(6), dp(2), dp(2))
        }
        quickPanel.addView(
            View(context).apply { setBackgroundColor(Color.parseColor("#243020")) },
            LayoutParams(LayoutParams.MATCH_PARENT, max(1, dp(1))).apply { bottomMargin = dp(7) }
        )

        // --- Group 1: Speed & Engine Strength (ELO) ---
        val speedTitle = TextView(context).apply {
            text = "Tốc độ đi cờ"
            setTextColor(Color.parseColor("#E4EFE0"))
            textSize = 10.8f
            paint.isFakeBoldText = true
        }
        quickPanel.addView(speedTitle)

        speedHintText = TextView(context).apply {
            text = EngineSpeedPreset.fromMovetime(initSettings.movetimeMs).hintVi
            setTextColor(Color.parseColor("#A6BC96"))
            textSize = 9.3f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        quickPanel.addView(
            speedHintText,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(1) }
        )

        val speedSegmentTrack = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(2), dp(2), dp(2))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#151D15"))
                cornerRadius = dpF(8f)
                setStroke(strokePx(1f), Color.parseColor("#2A3825"))
            }
        }
        val segmentDefinitions = listOf(
            EngineSpeedPreset.FAST to "⚡ Nhanh",
            EngineSpeedPreset.NORMAL to "Bình thường",
            EngineSpeedPreset.SLOW to "Chậm"
        )
        segmentDefinitions.forEachIndexed { idx, (preset, segLabel) ->
            val segBtn = TextView(context).apply {
                text = segLabel
                gravity = Gravity.CENTER
                textSize = 10f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(dp(4), 0, dp(4), 0)
                setOnClickListener {
                    releaseOverlayFocus()
                    val updated = if (EngineSpeedPreset.fromMovetime(settingsStore.settings.movetimeMs) != preset) {
                        settingsStore.update { it.copy(movetimeMs = preset.movetimeMs) }
                    } else {
                        settingsStore.settings
                    }
                    syncSettingsUi(updated)
                }
            }
            speedSegmentButtons[preset] = segBtn
            speedSegmentTrack.addView(
                segBtn,
                LayoutParams(0, dp(26), 1f).apply {
                    if (idx > 0) marginStart = dp(2)
                }
            )
        }
        quickPanel.addView(
            speedSegmentTrack,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(5) }
        )

        val eloHeaderRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val eloTitle = TextView(context).apply {
            text = "Sức mạnh Engine (ELO)"
            setTextColor(Color.parseColor("#DCE9D4"))
            textSize = 10.5f
            paint.isFakeBoldText = true
        }
        eloLabel = TextView(context).apply {
            text = formatEloLabel(initSettings.elo)
            setTextColor(Color.parseColor("#D9FF61"))
            textSize = 10.5f
            paint.isFakeBoldText = true
        }
        eloHeaderRow.addView(eloTitle, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        eloHeaderRow.addView(eloLabel, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        quickPanel.addView(
            eloHeaderRow,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) }
        )

        val eloMaxSteps = ((3200 - 1320) + 49) / 50 // 38 steps -> step 38 reaches 3200 (Max)
        eloSeek = SeekBar(context).apply {
            max = eloMaxSteps
            progress = eloToProgress(initSettings.elo, eloMaxSteps)
            progressTintList = ColorStateList.valueOf(Color.parseColor("#A3E635"))
            thumbTintList = ColorStateList.valueOf(Color.parseColor("#D9FF48"))
            progressBackgroundTintList = ColorStateList.valueOf(Color.parseColor("#263222"))
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    val nextElo = progressToElo(p, eloMaxSteps)
                    eloLabel.text = formatEloLabel(nextElo)
                }

                override fun onStartTrackingTouch(sb: SeekBar?) {
                    releaseOverlayFocus()
                    isTrackingEloSeek = true
                }

                override fun onStopTrackingTouch(sb: SeekBar?) {
                    isTrackingEloSeek = false
                    val p = sb?.progress ?: return
                    val nextElo = progressToElo(p, eloMaxSteps)
                    eloLabel.text = formatEloLabel(nextElo)
                    if (settingsStore.settings.elo != nextElo) {
                        settingsStore.update { it.copy(elo = nextElo) }
                    }
                }
            })
        }
        quickPanel.addView(
            eloSeek,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(2) }
        )

        quickPanel.addView(makeGroupDivider())

        // --- Group 2: Opening Book with Quick Search Filter & 1-Tap Chips ---
        val openingGroupTitle = TextView(context).apply {
            text = "Tủ sách Khai cuộc"
            setTextColor(Color.parseColor("#E4EFE0"))
            textSize = 10.8f
            paint.isFakeBoldText = true
        }
        quickPanel.addView(openingGroupTitle)

        openingSearchBox = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(7), 0, dp(6), 0)
            background = makeSearchBoxBg(focused = false)
        }
        val searchIcon = TextView(context).apply {
            text = "⌕"
            setTextColor(Color.parseColor("#8BA17F"))
            textSize = 12f
            includeFontPadding = false
        }
        openingSearchBox.addView(
            searchIcon,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(5) }
        )

        openingSearchClearBtn = TextView(context).apply {
            text = "✕"
            setTextColor(Color.parseColor("#9BB090"))
            textSize = 10.5f
            visibility = View.GONE
            setPadding(dp(5), dp(2), dp(2), dp(2))
            setOnClickListener {
                applySearchFilterQuery("", triggeredByChip = true)
                releaseOverlayFocus()
            }
        }

        openingSearchInput = EditText(context).apply {
            hint = "Tìm khai cuộc: London, Alien, Sicilian..."
            setHintTextColor(Color.parseColor("#6B7D63"))
            setTextColor(Color.parseColor("#ECFCCB"))
            textSize = 10.1f
            background = null
            setPadding(0, 0, 0, 0)
            isSingleLine = true
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            setOnTouchListener { v, ev ->
                v.parent?.requestDisallowInterceptTouchEvent(true)
                if (ev.actionMasked == MotionEvent.ACTION_UP && windowManager != null) {
                    acquireOverlayFocusForSearch()
                }
                false
            }
            setOnClickListener {
                if (windowManager != null) {
                    acquireOverlayFocusForSearch()
                }
            }
            setOnFocusChangeListener { _, hasFocus ->
                openingSearchBox.background = makeSearchBoxBg(focused = hasFocus)
                if (!hasFocus) {
                    releaseOverlayFocus()
                }
            }
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_DONE) {
                    releaseOverlayFocus()
                    true
                } else {
                    false
                }
            }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    if (isProgrammaticSearchUpdate) return
                    onSearchQueryUpdated(s?.toString().orEmpty(), preferAutoOpenSide = null)
                }
            })
        }
        openingSearchBox.addView(openingSearchInput, LayoutParams(0, dp(27), 1f))
        openingSearchBox.addView(openingSearchClearBtn, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        openingSearchBox.setOnClickListener {
            if (windowManager != null) {
                acquireOverlayFocusForSearch()
            } else {
                openingSearchInput.requestFocus()
                val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.showSoftInput(openingSearchInput, InputMethodManager.SHOW_IMPLICIT)
            }
        }
        quickPanel.addView(
            openingSearchBox,
            LayoutParams(LayoutParams.MATCH_PARENT, dp(28)).apply { topMargin = dp(5) }
        )

        whiteOpeningBtn = makeOpeningSelectorButton()
        blackOpeningBtn = makeOpeningSelectorButton()

        quickPanel.addView(
            makeOpeningRow(isWhiteSide = true, valueBtn = whiteOpeningBtn) {
                releaseOverlayFocus()
                toggleOpeningDropdown("white")
            }
        )
        quickPanel.addView(
            makeOpeningRow(isWhiteSide = false, valueBtn = blackOpeningBtn) {
                releaseOverlayFocus()
                toggleOpeningDropdown("black")
            }
        )

        openingDropdownList = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(dp(3), dp(3), dp(3), dp(3))
        }
        openingDropdownScroll = MaxHeightScrollView(context, maxHeightPx = dp(142)).apply {
            visibility = View.GONE
            isVerticalScrollBarEnabled = true
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#11170F"))
                cornerRadius = dpF(8f)
                setStroke(strokePx(1f), Color.parseColor("#475A35"))
            }
            setOnTouchListener { v, _ ->
                v.parent?.requestDisallowInterceptTouchEvent(true)
                false
            }
            addView(openingDropdownList)
        }
        quickPanel.addView(
            openingDropdownScroll,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(5) }
        )

        quickPanel.addView(makeGroupDivider())

        // --- Group 3: Board Display Toggles (3 Toggle Pills with Status Indicator Dots) ---
        val displayTitle = TextView(context).apply {
            text = "Hiển thị trên bàn cờ"
            setTextColor(Color.parseColor("#E4EFE0"))
            textSize = 10.5f
            paint.isFakeBoldText = true
        }
        quickPanel.addView(displayTitle)

        val togglesRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        arrowsTogglePill = makeTogglePillButton("Mũi tên") {
            releaseOverlayFocus()
            val updated = settingsStore.update { it.copy(showOverlayArrows = !it.showOverlayArrows) }
            syncSettingsUi(updated)
        }
        evalBarTogglePill = makeTogglePillButton("Thanh Eval") {
            releaseOverlayFocus()
            val updated = settingsStore.update { it.copy(showOverlayEvalBar = !it.showOverlayEvalBar) }
            syncSettingsUi(updated)
        }
        premoveTogglePill = makeTogglePillButton("Premove") {
            releaseOverlayFocus()
            val updated = settingsStore.update { it.copy(showOverlayPremove = !it.showOverlayPremove) }
            syncSettingsUi(updated)
        }
        togglesRow.addView(arrowsTogglePill, LayoutParams(0, dp(28), 1f))
        togglesRow.addView(evalBarTogglePill, LayoutParams(0, dp(28), 1f).apply { marginStart = dp(4) })
        togglesRow.addView(premoveTogglePill, LayoutParams(0, dp(28), 1f).apply { marginStart = dp(4) })
        quickPanel.addView(
            togglesRow,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(5) }
        )

        if (windowManager != null) {
            val openInAppBtn = TextView(context).apply {
                text = "Mở Chess.com / Lichess trong app"
                gravity = Gravity.CENTER
                setTextColor(Color.parseColor("#D9FF61"))
                textSize = 10.5f
                paint.isFakeBoldText = true
                setPadding(dp(8), dp(6), dp(8), dp(6))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#1B2615"))
                    cornerRadius = dpF(7.5f)
                    setStroke(strokePx(1f), Color.parseColor("#5F7A2B"))
                }
                setOnClickListener {
                    releaseOverlayFocus()
                    callbacks.onOpenInAppWebClicked()
                }
            }
            quickPanel.addView(
                openInAppBtn,
                LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) }
            )
        }

        addView(quickPanel, LayoutParams(computeQuickPanelMinWidthPx(), LayoutParams.WRAP_CONTENT))

        // 3. Collapsed Bubble -> Pure DuckChess Golden-Bordered Badge Logo (48dp)
        bubbleRoot = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        val bubbleLogo = ImageView(context).apply {
            setImageResource(R.drawable.duckchess_logo)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        bubbleRoot.addView(bubbleLogo, LayoutParams(dp(48), dp(48)))
        addView(bubbleRoot)

        syncSettingsUi(initSettings)
        updateGearBtnStyle()
        syncVipAndRecordingUi(
            isVipActive = initSnap.isVipActive,
            isRecording = initSnap.isRecordingCleanVideo,
            elapsedSec = initSnap.recordingElapsedSec,
            isLiveVipActive = initSnap.isLiveVipActive,
            isLivestreamStealthActive = initSnap.isLivestreamStealthActive
        )
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        if (!isCollapsed && isQuickOpen && quickPanel.visibility == View.VISIBLE) {
            val basePanelW = computeQuickPanelMinWidthPx()
            pillRoot.minimumWidth = basePanelW
            quickPanel.layoutParams?.let { lp ->
                if (lp.width != basePanelW) lp.width = basePanelW
            }
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            val alignedW = max(basePanelW, pillRoot.measuredWidth)
            if (quickPanel.measuredWidth != alignedW) {
                quickPanel.layoutParams?.width = alignedW
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            }
        } else {
            if (pillRoot.minimumWidth != 0) pillRoot.minimumWidth = 0
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        }
    }

    override fun onDetachedFromWindow() {
        releaseOverlayFocus()
        super.onDetachedFromWindow()
    }

    override fun dispatchKeyEventPreIme(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK &&
            event.action == KeyEvent.ACTION_UP &&
            (isOverlaySearchFocusable || openingSearchInput.hasFocus())
        ) {
            releaseOverlayFocus()
            return true
        }
        return super.dispatchKeyEventPreIme(event)
    }

    fun render(snapshot: LiveStatusSnapshot) {
        val evalObj = snapshot.analysis?.evaluation
        val evalTxt = evalObj?.formatText() ?: "+0.0"
        val bestSuggestion = snapshot.analysis?.suggestions?.firstOrNull()
        val promoVi = bestSuggestion?.promotionVietnameseLabel()
        val rawBestTxt = snapshot.analysis?.bestSan ?: bestSuggestion?.san ?: snapshot.analysis?.bestMove ?: "-"
        val bestTxt = if (promoVi != null) {
            val cleanMove = if (!rawBestTxt.contains('=') && bestSuggestion.promotionBadgeLabel() != null) {
                "$rawBestTxt${bestSuggestion.promotionBadgeLabel()}"
            } else {
                rawBestTxt
            }
            "$cleanMove ($promoVi)"
        } else {
            rawBestTxt
        }

        val recordingModeChanged = lastRenderedRecording != snapshot.isRecordingCleanVideo
        val livestreamModeChanged = lastRenderedLivestreamActive != snapshot.isLivestreamStealthActive
        syncVipAndRecordingUi(
            isVipActive = snapshot.isVipActive,
            isRecording = snapshot.isRecordingCleanVideo,
            elapsedSec = snapshot.recordingElapsedSec,
            isLiveVipActive = snapshot.isLiveVipActive,
            isLivestreamStealthActive = snapshot.isLivestreamStealthActive
        )

        val isProtectedBlack = snapshot.isProtectedBlackFrame && windowManager != null
        val isExpandedHeaderPill = snapshot.isRecordingCleanVideo || snapshot.isLivestreamStealthActive
        val effectiveMaxInfoW = computeMaxInfoColWidthPx(
            isRecordingCleanVideo = snapshot.isRecordingCleanVideo,
            isLivestreamStealthActive = snapshot.isLivestreamStealthActive
        )
        val summaryMaxW = computeSummaryMaxWidthPx(
            effectiveMaxInfoW,
            evalVisible = !isProtectedBlack,
            isCompactHeader = isExpandedHeaderPill
        )
        val statusMaxW = computeStatusMaxWidthPx(
            effectiveMaxInfoW,
            isCompactHeader = isExpandedHeaderPill
        )
        if (summaryText.maxWidth != summaryMaxW) summaryText.maxWidth = summaryMaxW
        if (statusText.maxWidth != statusMaxW) statusText.maxWidth = statusMaxW

        val prevStatusLen = statusText.text?.length ?: 0
        if (isProtectedBlack) {
            evalPillText.visibility = View.GONE
            summaryText.text = "⚠ Màn hình đen"
            summaryText.setTextColor(Color.parseColor("#FFE082"))
        } else {
            evalPillText.visibility = View.VISIBLE
            evalPillText.text = evalTxt
            applyEvalPillStyle(evalObj)

            val cat = bestSuggestion?.category
            val isPremove = snapshot.analysis?.isPremove == true || cat == MoveCategory.PREMOVE
            when {
                bestTxt == "-" -> {
                    summaryText.text = "-"
                    summaryText.setTextColor(Color.parseColor("#DCE9D4"))
                }
                isPremove -> {
                    summaryText.text = "Premove · $bestTxt"
                    summaryText.setTextColor(Color.parseColor("#FCA5A5"))
                }
                cat == MoveCategory.BRILLIANT -> {
                    summaryText.text = "!! $bestTxt"
                    summaryText.setTextColor(Color.parseColor("#5EEAD4"))
                }
                cat == MoveCategory.GOOD -> {
                    summaryText.text = "✓ $bestTxt"
                    summaryText.setTextColor(Color.parseColor("#86EFAC"))
                }
                else -> {
                    summaryText.text = "★ $bestTxt"
                    summaryText.setTextColor(Color.parseColor("#ECFCCB"))
                }
            }
        }

        statusText.text = snapshot.statusMessage
        if (!isCollapsed && (recordingModeChanged || livestreamModeChanged || snapshot.statusMessage.length > prevStatusLen)) {
            refreshLayoutSafe()
        }

        val shouldShowBanner = !isCollapsed && isProtectedBlack
        val targetVis = if (shouldShowBanner) View.VISIBLE else View.GONE
        if (blackScreenBanner.visibility != targetVis) {
            blackScreenBanner.visibility = targetVis
            refreshLayoutSafe()
        }

        syncSettingsUi(settingsStore.settings)
    }

    fun avoidBoardOverlap(boardNorm: NormalizedRect, screenH: Int) {
        if (isCollapsed || screenH <= 0) return
        val boardTopPx = (boardNorm.top * screenH).toInt()
        val boardBotPx = (boardNorm.bottom * screenH).toInt()
        val hudY = getHudY()
        val hudH = if (height > 0) height else dp(56)
        val overlaps = !(hudY + hudH <= boardTopPx || hudY >= boardBotPx)
        if (!overlaps) return

        val minTop = if (windowManager != null) dp(24) else dp(6)
        val newY = if (boardTopPx >= hudH + minTop + dp(8)) {
            (boardTopPx - hudH - dp(12)).coerceAtLeast(minTop)
        } else {
            (boardBotPx + dp(10)).coerceAtMost((screenH - hudH - dp(12)).coerceAtLeast(0))
        }
        setHudPosition(getHudX(), newY)
    }

    private fun syncSettingsUi(cfg: LiveSettings) {
        val activePreset = EngineSpeedPreset.fromMovetime(cfg.movetimeMs)
        applyHeaderSpeedPillStyle(activePreset)
        speedHintText.text = activePreset.hintVi
        for ((preset, btn) in speedSegmentButtons) {
            val active = preset == activePreset
            btn.setTextColor(Color.parseColor(if (active) "#D9FF61" else "#94A88A"))
            btn.paint.isFakeBoldText = active
            btn.background = if (active) {
                GradientDrawable().apply {
                    setColor(Color.parseColor("#25361A"))
                    cornerRadius = dpF(6.5f)
                    setStroke(strokePx(1f), Color.parseColor("#84B834"))
                }
            } else {
                null
            }
        }

        if (!isTrackingEloSeek) {
            eloLabel.text = formatEloLabel(cfg.elo)
            val targetProg = eloToProgress(cfg.elo, eloSeek.max)
            if (eloSeek.progress != targetProg) eloSeek.progress = targetProg
        }

        applyTogglePillState(arrowsTogglePill, "Mũi tên", cfg.showOverlayArrows)
        applyTogglePillState(evalBarTogglePill, "Thanh Eval", cfg.showOverlayEvalBar)
        applyTogglePillState(premoveTogglePill, "Premove", cfg.showOverlayPremove)

        refreshOpeningSelectorLabels(cfg)
    }

    private fun applyEvalPillStyle(eval: EvalScore?) {
        val (textHex, bgHex, borderHex) = when {
            eval?.type == EvalType.MATE -> Triple("#5EEAD4", "#14302B", "#265950")
            (eval?.value ?: 0) < 0 -> Triple("#FCA5A5", "#331B1B", "#5B2E2E")
            else -> Triple("#D9FF61", "#233018", "#48632B")
        }
        evalPillText.setTextColor(Color.parseColor(textHex))
        evalPillText.background = GradientDrawable().apply {
            setColor(Color.parseColor(bgHex))
            cornerRadius = dpF(5f)
            setStroke(strokePx(1f), Color.parseColor(borderHex))
        }
    }

    private fun applyHeaderSpeedPillStyle(preset: EngineSpeedPreset) {
        headerSpeedPill.text = preset.pillLabelVi
        val (textHex, bgHex, borderHex) = when (preset) {
            EngineSpeedPreset.FAST -> Triple("#D9FF61", "#223017", "#4E6B29")
            EngineSpeedPreset.NORMAL -> Triple("#C7DFB6", "#1A2419", "#384C32")
            EngineSpeedPreset.SLOW -> Triple("#7DD3FC", "#14262C", "#2B525E")
        }
        headerSpeedPill.setTextColor(Color.parseColor(textHex))
        headerSpeedPill.background = GradientDrawable().apply {
            setColor(Color.parseColor(bgHex))
            cornerRadius = dpF(4.5f)
            setStroke(strokePx(1f), Color.parseColor(borderHex))
        }
    }

    private fun syncVipAndRecordingUi(
        isVipActive: Boolean,
        isRecording: Boolean,
        elapsedSec: Int,
        isLiveVipActive: Boolean,
        isLivestreamStealthActive: Boolean
    ) {
        val timerLabel = Companion.formatRecordingTimer(elapsedSec)
        videoBtn.updateVideoState(
            vipUnlocked = isVipActive,
            recording = isRecording,
            timerLabel = timerLabel
        )
        liveBtn.updateLivestreamState(
            liveVipUnlocked = isLiveVipActive,
            liveStreaming = isLivestreamStealthActive
        )
        lastRenderedRecording = isRecording
        lastRenderedLivestreamActive = isLivestreamStealthActive
    }

    private fun updateGearBtnStyle() {
        gearBtn.fillColor = Color.parseColor(if (isQuickOpen) "#23321C" else "#1C271D")
        gearBtn.borderColor = Color.parseColor(if (isQuickOpen) "#D9FF61" else "#394D2B")
        gearBtn.iconColor = Color.parseColor(if (isQuickOpen) "#D9FF61" else "#DCE9D4")
        gearBtn.invalidate()
    }

    private fun makeTogglePillButton(label: String, onClick: () -> Unit): TextView {
        return TextView(context).apply {
            contentDescription = label
            gravity = Gravity.CENTER
            textSize = 9.7f
            maxLines = 1
            includeFontPadding = false
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(4), 0, dp(4), 0)
            setOnClickListener { onClick() }
        }
    }

    private fun applyTogglePillState(pill: TextView, label: String, enabled: Boolean) {
        if (enabled) {
            val raw = "● $label"
            val span = SpannableString(raw).apply {
                setSpan(
                    ForegroundColorSpan(Color.parseColor("#D9FF48")),
                    0,
                    1,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
            pill.setTextColor(Color.parseColor("#ECFCCB"))
            pill.paint.isFakeBoldText = true
            pill.text = span
            pill.background = GradientDrawable().apply {
                setColor(Color.parseColor("#233219"))
                cornerRadius = dpF(7.5f)
                setStroke(strokePx(1f), Color.parseColor("#84B834"))
            }
        } else {
            pill.setTextColor(Color.parseColor("#75856D"))
            pill.paint.isFakeBoldText = false
            pill.text = "○ $label"
            pill.background = GradientDrawable().apply {
                setColor(Color.parseColor("#161D15"))
                cornerRadius = dpF(7.5f)
                setStroke(strokePx(1f), Color.parseColor("#2B3628"))
            }
        }
    }

    private fun makeGroupDivider(): View = View(context).apply {
        setBackgroundColor(Color.parseColor("#243020"))
        layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, max(1, dp(1))).apply {
            topMargin = dp(8)
            bottomMargin = dp(7)
        }
    }

    private fun makeSearchBoxBg(focused: Boolean): GradientDrawable = GradientDrawable().apply {
        setColor(Color.parseColor(if (focused) "#172216" else "#141C14"))
        cornerRadius = dpF(7f)
        setStroke(strokePx(1f), Color.parseColor(if (focused) "#84B834" else "#33442A"))
    }

    private fun acquireOverlayFocusForSearch() {
        val wm = windowManager
        val wlp = windowLayoutParams
        if (wm != null && wlp != null) {
            val hadNotFocusable = (wlp.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) != 0
            if (hadNotFocusable || !isOverlaySearchFocusable) {
                wlp.flags = (wlp.flags and
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv() and
                    WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM.inv()) or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
                wlp.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
                isOverlaySearchFocusable = true
                try {
                    wm.updateViewLayout(this, wlp)
                } catch (_: Exception) {
                }
            }
        }
        openingSearchInput.post {
            if (!isQuickOpen || isCollapsed) return@post
            openingSearchInput.isFocusable = true
            openingSearchInput.isFocusableInTouchMode = true
            openingSearchInput.requestFocus()
            openingSearchBox.background = makeSearchBoxBg(focused = true)
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.showSoftInput(openingSearchInput, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private fun releaseOverlayFocus() {
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        if (openingSearchInput.windowToken != null) {
            imm?.hideSoftInputFromWindow(openingSearchInput.windowToken, 0)
        }
        if (openingSearchInput.hasFocus()) {
            openingSearchInput.clearFocus()
        }
        openingSearchBox.background = makeSearchBoxBg(focused = false)

        val wm = windowManager
        val wlp = windowLayoutParams
        if (wm != null && wlp != null) {
            val missingNotFocusable = (wlp.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) == 0
            if (missingNotFocusable || isOverlaySearchFocusable) {
                wlp.flags = (wlp.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) and
                    WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM.inv() and
                    WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH.inv()
                isOverlaySearchFocusable = false
                try {
                    wm.updateViewLayout(this, wlp)
                } catch (_: Exception) {
                }
            }
        } else {
            isOverlaySearchFocusable = false
        }
    }

    private fun applySearchFilterQuery(newQuery: String, triggeredByChip: Boolean) {
        isProgrammaticSearchUpdate = true
        openingSearchInput.setText(newQuery)
        openingSearchInput.setSelection(newQuery.length)
        isProgrammaticSearchUpdate = false
        val preferredSide = if (triggeredByChip && newQuery.equals("Sicilian", ignoreCase = true)) {
            "black"
        } else {
            null
        }
        onSearchQueryUpdated(newQuery, preferAutoOpenSide = preferredSide)
    }

    private fun onSearchQueryUpdated(rawQuery: String, preferAutoOpenSide: String?) {
        openingSearchQuery = rawQuery.trim()
        openingSearchClearBtn.visibility = if (openingSearchQuery.isEmpty()) View.GONE else View.VISIBLE

        if (openingSearchQuery.isNotEmpty() && activeOpeningPickerSide == null) {
            val autoSide = when {
                preferAutoOpenSide != null -> preferAutoOpenSide
                filterOpenings(OpeningBook.WHITE_OPENINGS, openingSearchQuery, "white").isEmpty() &&
                    filterOpenings(OpeningBook.BLACK_OPENINGS, openingSearchQuery, "black").isNotEmpty() -> "black"
                else -> "white"
            }
            activeOpeningPickerSide = autoSide
        } else if (preferAutoOpenSide != null && activeOpeningPickerSide != preferAutoOpenSide) {
            activeOpeningPickerSide = preferAutoOpenSide
        }

        val activeSide = activeOpeningPickerSide
        if (activeSide != null) {
            populateOpeningDropdown(activeSide, autoScrollToSelected = openingSearchQuery.isEmpty())
        } else {
            refreshOpeningSelectorLabels()
            refreshLayoutSafe()
        }
    }

    private fun setCollapsed(collapsed: Boolean) {
        isCollapsed = collapsed
        if (collapsed) {
            releaseOverlayFocus()
            isQuickOpen = false
            activeOpeningPickerSide = null
            openingDropdownScroll.visibility = View.GONE
            quickPanel.visibility = View.GONE
            blackScreenBanner.visibility = View.GONE
            pillRoot.visibility = View.GONE
            bubbleRoot.visibility = View.VISIBLE
            background = null
            setPadding(0, 0, 0, 0)
            updateGearBtnStyle()
        } else {
            bubbleRoot.visibility = View.GONE
            pillRoot.visibility = View.VISIBLE
            background = expandedBg
            setPadding(dp(7), dp(6), dp(7), dp(6))
        }
        refreshLayoutSafe()
    }

    private fun makeOpeningRow(isWhiteSide: Boolean, valueBtn: TextView, onClick: () -> Unit): LinearLayout {
        return LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(5)
            }

            val sideBadge = TextView(context).apply {
                text = if (isWhiteSide) "♔ Trắng" else "♚ Đen"
                gravity = Gravity.CENTER
                textSize = 10f
                paint.isFakeBoldText = true
                maxLines = 1
                includeFontPadding = false
                setTextColor(Color.parseColor(if (isWhiteSide) "#F8FAFC" else "#B8C8AE"))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor(if (isWhiteSide) "#243222" else "#141A14"))
                    cornerRadius = dpF(6.5f)
                    setStroke(strokePx(1f), Color.parseColor(if (isWhiteSide) "#7E9E6C" else "#506447"))
                }
                setOnClickListener { onClick() }
            }
            addView(
                sideBadge,
                LayoutParams(dp(64), dp(28)).apply { marginEnd = dp(6) }
            )

            valueBtn.setOnClickListener { onClick() }
            addView(valueBtn, LayoutParams(0, dp(28), 1f))
        }
    }

    private fun makeOpeningSelectorButton(): TextView {
        return TextView(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            textSize = 10.4f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(8), dp(2), dp(8), dp(2))
            background = selectorBtnBg(active = false)
        }
    }

    private fun selectorBtnBg(active: Boolean): GradientDrawable {
        return GradientDrawable().apply {
            setColor(Color.parseColor(if (active) "#24311B" else "#182116"))
            cornerRadius = dpF(7f)
            setStroke(strokePx(1f), Color.parseColor(if (active) "#D9FF61" else "#36462C"))
        }
    }

    private fun compactOpeningName(entry: OpeningEntry): String {
        if (entry.key.isEmpty()) return "Mặc định (Tự do)"
        val idx = entry.label.indexOf(" (")
        return if (idx > 0) entry.label.substring(0, idx) else entry.label
    }

    private fun refreshOpeningSelectorLabels(cfg: LiveSettings = settingsStore.settings) {
        val wEntry = OpeningBook.WHITE_OPENINGS.firstOrNull { it.key == cfg.whiteOpeningKey }
            ?: OpeningBook.WHITE_OPENINGS.first()
        val bEntry = OpeningBook.BLACK_OPENINGS.firstOrNull { it.key == cfg.blackOpeningKey }
            ?: OpeningBook.BLACK_OPENINGS.first()

        val wWarn = wEntry.key in OpeningBook.WARNING_OPENING_KEYS
        val bWarn = bEntry.key in OpeningBook.WARNING_OPENING_KEYS
        val wActive = activeOpeningPickerSide == "white"
        val bActive = activeOpeningPickerSide == "black"

        whiteOpeningBtn.text = "${compactOpeningName(wEntry)} ${if (wActive) "▴" else "▾"}"
        whiteOpeningBtn.setTextColor(
            Color.parseColor(
                when {
                    wWarn -> "#FF6B6B"
                    wEntry.key.isNotEmpty() -> "#D9FF61"
                    else -> "#E8EBE2"
                }
            )
        )
        whiteOpeningBtn.background = selectorBtnBg(wActive)

        blackOpeningBtn.text = "${compactOpeningName(bEntry)} ${if (bActive) "▴" else "▾"}"
        blackOpeningBtn.setTextColor(
            Color.parseColor(
                when {
                    bWarn -> "#FF6B6B"
                    bEntry.key.isNotEmpty() -> "#D9FF61"
                    else -> "#E8EBE2"
                }
            )
        )
        blackOpeningBtn.background = selectorBtnBg(bActive)
    }

    private fun toggleOpeningDropdown(side: String) {
        if (activeOpeningPickerSide == side) {
            activeOpeningPickerSide = null
            openingDropdownScroll.visibility = View.GONE
            refreshOpeningSelectorLabels()
            refreshLayoutSafe()
            return
        }
        activeOpeningPickerSide = side
        populateOpeningDropdown(side, autoScrollToSelected = openingSearchQuery.isEmpty())
    }

    private fun populateOpeningDropdown(side: String, autoScrollToSelected: Boolean) {
        val allEntries = if (side == "white") OpeningBook.WHITE_OPENINGS else OpeningBook.BLACK_OPENINGS
        val filteredEntries = filterOpenings(allEntries, openingSearchQuery, side)
        val selectedKey = if (side == "white") {
            settingsStore.settings.whiteOpeningKey
        } else {
            settingsStore.settings.blackOpeningKey
        }

        openingDropdownList.removeAllViews()
        var selectedRowView: View? = null

        if (filteredEntries.isEmpty()) {
            val emptyRow = TextView(context).apply {
                text = "Không tìm thấy khai cuộc phù hợp"
                textSize = 10.2f
                setTextColor(Color.parseColor("#8A9C80"))
                setPadding(dp(8), dp(8), dp(8), dp(8))
            }
            openingDropdownList.addView(
                emptyRow,
                LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
            )
        } else {
            for (entry in filteredEntries) {
                val isSelected = entry.key == selectedKey
                val isWarn = entry.key in OpeningBook.WARNING_OPENING_KEYS
                val row = TextView(context).apply {
                    text = if (isSelected) "✓ ${entry.label}" else entry.label
                    textSize = 10.5f
                    setTypeface(null, if (isSelected || isWarn) Typeface.BOLD else Typeface.NORMAL)
                    setTextColor(
                        Color.parseColor(
                            when {
                                isWarn -> "#FF6B6B"
                                isSelected -> "#D9FF61"
                                else -> "#E4ECDE"
                            }
                        )
                    )
                    setPadding(dp(8), dp(7), dp(8), dp(7))
                    if (isSelected) {
                        background = GradientDrawable().apply {
                            setColor(Color.parseColor("#222F19"))
                            cornerRadius = dpF(6f)
                        }
                    }
                    setOnClickListener {
                        releaseOverlayFocus()
                        if (side == "white") {
                            settingsStore.update { it.copy(whiteOpeningKey = entry.key) }
                        } else {
                            settingsStore.update { it.copy(blackOpeningKey = entry.key) }
                        }
                        activeOpeningPickerSide = null
                        openingDropdownScroll.visibility = View.GONE
                        refreshOpeningSelectorLabels()
                        refreshLayoutSafe()
                    }
                }
                if (isSelected) selectedRowView = row
                openingDropdownList.addView(
                    row,
                    LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
                )
            }
        }

        openingDropdownScroll.visibility = View.VISIBLE
        refreshOpeningSelectorLabels()
        refreshLayoutSafe()
        if (autoScrollToSelected && selectedRowView != null) {
            val target = selectedRowView
            openingDropdownScroll.post {
                openingDropdownScroll.scrollTo(0, (target.top - dp(24)).coerceAtLeast(0))
            }
        } else {
            openingDropdownScroll.post {
                openingDropdownScroll.scrollTo(0, 0)
            }
        }
    }

    private fun getHudX(): Int {
        if (windowLayoutParams != null) return windowLayoutParams.x
        return (layoutParams as? MarginLayoutParams)?.leftMargin ?: 0
    }

    private fun getHudY(): Int {
        if (windowLayoutParams != null) return windowLayoutParams.y
        return (layoutParams as? MarginLayoutParams)?.topMargin ?: 0
    }

    internal fun computeMaxInfoColWidthPx(
        availableWidthPx: Int = resolveAvailableScreenWidthPx(),
        isRecordingCleanVideo: Boolean = false,
        isLivestreamStealthActive: Boolean = false
    ): Int {
        return Companion.computeMaxInfoColWidthPx(
            availableWidthPx = availableWidthPx,
            density = resources.displayMetrics.density,
            isRecordingCleanVideo = isRecordingCleanVideo,
            isLivestreamStealthActive = isLivestreamStealthActive
        )
    }

    private fun computeSummaryMaxWidthPx(
        maxInfoColWidthPx: Int,
        evalVisible: Boolean,
        isCompactHeader: Boolean = false
    ): Int {
        return if (evalVisible) {
            val floorPx = if (isCompactHeader) dp(28) else dp(50)
            (maxInfoColWidthPx - dp(44)).coerceAtLeast(floorPx)
        } else {
            maxInfoColWidthPx
        }
    }

    private fun computeStatusMaxWidthPx(maxInfoColWidthPx: Int, isCompactHeader: Boolean = false): Int {
        val floorPx = if (isCompactHeader) dp(22) else dp(46)
        return (maxInfoColWidthPx - dp(52)).coerceAtLeast(floorPx)
    }

    private fun computeQuickPanelMinWidthPx(): Int {
        val maxAllowed = (resolveAvailableScreenWidthPx() - dp(24)).coerceAtLeast(dp(236))
        return min(dp(268), maxAllowed)
    }

    private fun resolveAvailableScreenWidthPx(): Int {
        val pView = parent as? View
        if (pView != null && pView.width > dp(200)) {
            return pView.width
        }
        val wm = windowManager
        if (wm != null) {
            return queryScreenBounds(wm).first
        }
        val dmW = resources.displayMetrics.widthPixels
        return if (dmW > 0) dmW else dp(360)
    }

    private fun queryScreenBounds(wm: WindowManager): Pair<Int, Int> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                val b = wm.currentWindowMetrics.bounds
                if (b.width() > 0 && b.height() > 0) {
                    return b.width() to b.height()
                }
            } catch (_: Throwable) {
            }
        }
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay?.getRealMetrics(dm)
        val sw = if (dm.widthPixels > 0) dm.widthPixels else resources.displayMetrics.widthPixels
        val sh = if (dm.heightPixels > 0) dm.heightPixels else resources.displayMetrics.heightPixels
        return max(320, sw) to max(320, sh)
    }

    private fun setHudPosition(newX: Int, newY: Int) {
        val wm = windowManager
        val wlp = windowLayoutParams
        val effW = if (width > 0) width else dp(48)
        val effH = if (height > 0) height else dp(48)
        if (wm != null && wlp != null) {
            val (screenW, screenH) = queryScreenBounds(wm)
            val maxX = max(0, screenW - min(effW, screenW))
            val maxY = max(0, screenH - min(effH, screenH))
            wlp.x = newX.coerceIn(0, maxX)
            wlp.y = newY.coerceIn(0, maxY)
            try {
                wm.updateViewLayout(this, wlp)
            } catch (_: Exception) {
            }
        } else {
            val mlp = layoutParams as? MarginLayoutParams ?: return
            val pView = parent as? View
            val maxX = if (pView != null && pView.width > dp(48)) {
                (pView.width - min(effW, pView.width)).coerceAtLeast(0)
            } else Int.MAX_VALUE
            val maxY = if (pView != null && pView.height > dp(48)) {
                (pView.height - min(effH, pView.height)).coerceAtLeast(0)
            } else Int.MAX_VALUE
            mlp.leftMargin = newX.coerceIn(0, maxX)
            mlp.topMargin = newY.coerceIn(0, maxY)
            requestLayout()
        }
    }

    private fun refreshLayoutSafe() {
        val wm = windowManager
        val wlp = windowLayoutParams
        if (wm != null && wlp != null) {
            try {
                wm.updateViewLayout(this, wlp)
            } catch (_: Exception) {
            }
            post {
                setHudPosition(wlp.x, wlp.y)
            }
        } else {
            requestLayout()
            invalidate()
        }
    }

    private fun makeIconBtn(
        kind: IconKind,
        contentDesc: String,
        iconColorHex: String,
        marginStartPx: Int,
        onClick: () -> Unit
    ): HudIconButtonView {
        return HudIconButtonView(context, kind, contentDesc).apply {
            iconColor = Color.parseColor(iconColorHex)
            layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, dp(26)).apply {
                if (marginStartPx > 0) marginStart = marginStartPx
            }
            setOnClickListener { onClick() }
        }
    }

    private fun isTouchOnView(rawX: Float, rawY: Float, target: View): Boolean {
        if (!target.isShown || target.width <= 0 || target.height <= 0) return false
        target.getLocationOnScreen(tmpScreenLoc)
        val pad = dp(5)
        return rawX >= tmpScreenLoc[0] - pad &&
            rawX <= tmpScreenLoc[0] + target.width + pad &&
            rawY >= tmpScreenLoc[1] - pad &&
            rawY <= tmpScreenLoc[1] + target.height + pad
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_OUTSIDE) {
            releaseOverlayFocus()
            return false
        }
        if (ev.actionMasked == MotionEvent.ACTION_DOWN &&
            (isOverlaySearchFocusable || openingSearchInput.hasFocus())
        ) {
            val keepsSearchAlive = isTouchOnView(ev.rawX, ev.rawY, openingSearchBox) ||
                isTouchOnView(ev.rawX, ev.rawY, openingDropdownScroll)
            if (!keepsSearchAlive) {
                releaseOverlayFocus()
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                dragInitX = getHudX()
                dragInitY = getHudY()
                dragDownRawX = ev.rawX
                dragDownRawY = ev.rawY
                isDraggingHud = false
                touchStartedOnInteractiveChild = isQuickOpen && (
                    isTouchOnView(ev.rawX, ev.rawY, eloSeek) ||
                        isTouchOnView(ev.rawX, ev.rawY, openingDropdownScroll) ||
                        isTouchOnView(ev.rawX, ev.rawY, openingSearchBox)
                    )
                return false
            }
            MotionEvent.ACTION_MOVE -> {
                if (touchStartedOnInteractiveChild) return false
                if (isDraggingHud) return true
                val dx = ev.rawX - dragDownRawX
                val dy = ev.rawY - dragDownRawY
                if (hypot(dx.toDouble(), dy.toDouble()) > touchSlop) {
                    releaseOverlayFocus()
                    isDraggingHud = true
                    return true
                }
                return false
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                isDraggingHud = false
                touchStartedOnInteractiveChild = false
                return false
            }
        }
        return super.onInterceptTouchEvent(ev)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_OUTSIDE -> {
                releaseOverlayFocus()
                return false
            }
            MotionEvent.ACTION_DOWN -> {
                dragInitX = getHudX()
                dragInitY = getHudY()
                dragDownRawX = event.rawX
                dragDownRawY = event.rawY
                isDraggingHud = false
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = event.rawX - dragDownRawX
                val dy = event.rawY - dragDownRawY
                if (!isDraggingHud && hypot(dx.toDouble(), dy.toDouble()) > touchSlop) {
                    releaseOverlayFocus()
                    isDraggingHud = true
                }
                if (isDraggingHud) {
                    setHudPosition(dragInitX + dx.toInt(), dragInitY + dy.toInt())
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                val wasDragging = isDraggingHud
                isDraggingHud = false
                touchStartedOnInteractiveChild = false
                if (!wasDragging && isCollapsed) {
                    setCollapsed(false)
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                isDraggingHud = false
                touchStartedOnInteractiveChild = false
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun dpF(v: Float): Float = v * resources.displayMetrics.density

    private fun spF(v: Float): Float = v * resources.displayMetrics.scaledDensity

    private fun strokePx(dpVal: Float): Int = max(1, (dpVal * resources.displayMetrics.density).roundToInt())

    companion object {
        internal fun formatRecordingTimer(elapsedSec: Int): String {
            val safeSec = elapsedSec.coerceAtLeast(0)
            val mins = safeSec / 60
            val secs = safeSec % 60
            return String.format(Locale.US, "%02d:%02d", mins, secs)
        }

        internal fun computeMaxInfoColWidthPx(
            availableWidthPx: Int,
            density: Float,
            isRecordingCleanVideo: Boolean = false,
            isLivestreamStealthActive: Boolean = false
        ): Int {
            fun dpPx(v: Int): Int = (v * density).toInt()
            // Reserve horizontal space for outer screen margin (14dp), HUD padding (14dp),
            // 28dp logo badge + 6dp margin (34dp), infoCol marginEnd (5dp),
            // and 6 compact 25dp vector buttons (6 * 25 + 5 * 2 = 160dp) => ~227dp
            val baseMax = (availableWidthPx - dpPx(227)).coerceIn(dpPx(88), dpPx(228))
            val extraReservePx =
                (if (isRecordingCleanVideo) dpPx(36) else 0) +
                    (if (isLivestreamStealthActive) dpPx(22) else 0)
            return if (extraReservePx > 0) {
                (baseMax - extraReservePx).coerceAtLeast(dpPx(48))
            } else {
                baseMax
            }
        }

        internal fun nextSpeedPreset(current: EngineSpeedPreset): EngineSpeedPreset = when (current) {
            EngineSpeedPreset.FAST -> EngineSpeedPreset.NORMAL
            EngineSpeedPreset.NORMAL -> EngineSpeedPreset.SLOW
            EngineSpeedPreset.SLOW -> EngineSpeedPreset.FAST
        }

        internal fun formatEloLabel(elo: Int?): String {
            return if (elo == null || elo >= 3200) "3200 - Tối đa" else "$elo"
        }

        internal fun eloToProgress(elo: Int?, maxSteps: Int): Int {
            if (elo == null || elo >= 3200) return maxSteps
            return ((elo.coerceIn(1320, 3190) - 1320) / 50).coerceIn(0, (maxSteps - 1).coerceAtLeast(0))
        }

        internal fun progressToElo(progress: Int, maxSteps: Int): Int? {
            if (progress >= maxSteps) return null
            val v = 1320 + progress * 50
            return if (v >= 3200) null else v.coerceIn(1320, 3190)
        }

        internal fun filterOpenings(
            entries: List<OpeningEntry>,
            rawQuery: String,
            side: String = ""
        ): List<OpeningEntry> {
            val trimmed = rawQuery.trim()
            if (trimmed.isEmpty()) return entries

            val qLower = trimmed.lowercase(Locale.ROOT)
            val qNorm = normalizeSearchText(trimmed)
            val bookLines = when (side) {
                "white" -> OpeningBook.allWhiteLines()
                "black" -> OpeningBook.allBlackLines()
                else -> null
            }
            val matchFirstMoveUci = when (qNorm) {
                "e4", "1.e4" -> "e2e4"
                "d4", "1.d4" -> "d2d4"
                else -> null
            }

            return entries.filter { entry ->
                if (entry.key.isEmpty()) return@filter false
                val labelLower = entry.label.lowercase(Locale.ROOT)
                val keyLower = entry.key.lowercase(Locale.ROOT)
                if (labelLower.contains(qLower) || keyLower.contains(qLower)) {
                    return@filter true
                }
                if (normalizeSearchText(entry.label).contains(qNorm) ||
                    normalizeSearchText(entry.key).contains(qNorm)
                ) {
                    return@filter true
                }
                if (matchFirstMoveUci != null && bookLines != null) {
                    val lines = bookLines[entry.key]
                    if (lines != null && lines.any { it.firstOrNull() == matchFirstMoveUci }) {
                        return@filter true
                    }
                }
                false
            }
        }

        private fun normalizeSearchText(raw: String): String {
            val replaced = raw.replace('đ', 'd').replace('Đ', 'D')
            val decomposed = Normalizer.normalize(replaced, Normalizer.Form.NFD)
            return buildString(decomposed.length) {
                for (ch in decomposed) {
                    if (Character.getType(ch) != Character.NON_SPACING_MARK.toInt()) {
                        append(ch.lowercaseChar())
                    }
                }
            }
        }
    }
}
