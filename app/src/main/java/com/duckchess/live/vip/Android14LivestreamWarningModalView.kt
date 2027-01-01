package com.duckchess.live.vip

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Overlay-safe Dark-Moss Livestream Requirement, Disclaimer & Pre-Live Setup Guide Modal.
 *
 * Zero `AlertDialog` usage — mounts cleanly inside both:
 * - Activity root `FrameLayout` (`InAppChessActivity`, `LiveMainActivity`)
 * - `LiveAnalyzerService` `WindowManager` (`TYPE_APPLICATION_OVERLAY` via [createOverlayLayoutParams])
 */
class Android14LivestreamWarningModalView(
    context: Context,
    val mode: Mode = if (ApkVipContract.isDeviceAndroid14OrAbove()) {
        Mode.PRE_LIVE_SETUP_GUIDE
    } else {
        Mode.ANDROID_BELOW_14_DISCLAIMER
    },
    private val onConfirm: () -> Unit,
    private val onCancel: () -> Unit
) : FrameLayout(context) {

    enum class Mode {
        ANDROID_BELOW_14_DISCLAIMER,
        PRE_LIVE_SETUP_GUIDE
    }

    private val filterObscuredTouches: Boolean = isHostedInActivity(context)
    private var actionDispatched: Boolean = false

    init {
        setBackgroundColor(Color.parseColor("#D6080C07"))
        isClickable = true
        isFocusable = true
        isFocusableInTouchMode = true
        setPadding(dp(14), dp(16), dp(14), dp(16))

        setOnClickListener {
            dispatchCancel()
        }

        val dm = resources.displayMetrics
        val cardWidthPx = min(dp(344), (dm.widthPixels - dp(28)).coerceAtLeast(dp(268)))
        val maxCardHeightPx = (dm.heightPixels - dp(32)).coerceAtLeast(dp(300))

        val isDisclaimer = mode == Mode.ANDROID_BELOW_14_DISCLAIMER
        val cardBorderHex = if (isDisclaimer) "#FF7043" else "#84B834"

        val cardScroll = CappedHeightScrollView(context, maxCardHeightPx).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#121912"))
                cornerRadius = dpF(16f)
                setStroke(strokePx(1.5f), Color.parseColor(cardBorderHex))
            }
            isClickable = true
        }

        val cardBody = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(15), dp(14), dp(15), dp(15))
        }

        // Header Row (Title + Close `✕`)
        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleView = TextView(context).apply {
            text = when (mode) {
                Mode.ANDROID_BELOW_14_DISCLAIMER -> "⚠ Yêu cầu Android 14 trở lên"
                Mode.PRE_LIVE_SETUP_GUIDE -> "📡 Hướng dẫn bật Livestream sạch 100%"
            }
            setTextColor(Color.parseColor(if (isDisclaimer) "#FFB74D" else "#F5F8EE"))
            textSize = 15.5f
            setTypeface(null, Typeface.BOLD)
            setLineSpacing(0f, 1.12f)
        }
        val closeBtn = TextView(context).apply {
            text = "✕"
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#D7E0CC"))
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            background = roundedBg("#20291D", "#3B4A32", 9f)
            filterTouchesWhenObscured = filterObscuredTouches
            setOnClickListener { dispatchCancel() }
        }
        headerRow.addView(
            titleView,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
        )
        headerRow.addView(closeBtn, LinearLayout.LayoutParams(dp(30), dp(30)))
        cardBody.addView(headerRow)

        when (mode) {
            Mode.ANDROID_BELOW_14_DISCLAIMER -> buildBelowAndroid14DisclaimerBody(cardBody)
            Mode.PRE_LIVE_SETUP_GUIDE -> buildPreLiveSetupGuideBody(cardBody)
        }

        cardScroll.addView(cardBody)
        addView(
            cardScroll,
            LayoutParams(cardWidthPx, LayoutParams.WRAP_CONTENT, Gravity.CENTER)
        )
    }

    private fun buildBelowAndroid14DisclaimerBody(parent: LinearLayout) {
        val androidRelease = Build.VERSION.RELEASE ?: "${Build.VERSION.SDK_INT}"
        val bodyBox = TextView(context).apply {
            text = "Thiết bị hiện tại chạy Android $androidRelease (thấp hơn Android 14).\n\n" +
                "Chế độ Livestream ẩn hoàn toàn giao diện trên 1 điện thoại sử dụng cơ chế 'Chia sẻ 1 ứng dụng (Single app)' chỉ có từ Android 14 trở lên.\n\n" +
                "Nếu bạn vẫn cố sử dụng trên Android dưới 14, mũi tên và bảng điều khiển có thể xuất hiện trên sóng Live — chúng tôi hoàn toàn không chịu trách nhiệm."
            setTextColor(Color.parseColor("#F4E4DF"))
            textSize = 12f
            setLineSpacing(0f, 1.18f)
            setPadding(dp(11), dp(10), dp(11), dp(10))
            background = roundedBg("#231512", "#6E3526", 10f)
        }
        parent.addView(
            bodyBox,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(11)
                bottomMargin = dp(13)
            }
        )

        val closePrimaryBtn = makeActionButton(
            label = "Đóng",
            textHex = "#F5F8EE",
            fillHex = "#222E1D",
            strokeHex = "#84B834",
            onClick = ::dispatchCancel
        )
        parent.addView(
            closePrimaryBtn,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(8)
            }
        )

        val acceptRiskBtn = makeActionButton(
            label = "Tôi tự chịu trách nhiệm & Tiếp tục",
            textHex = "#FFD180",
            fillHex = "#341913",
            strokeHex = "#FF7043",
            onClick = ::dispatchConfirm
        )
        parent.addView(
            acceptRiskBtn,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )
    }

    private fun buildPreLiveSetupGuideBody(parent: LinearLayout) {
        val bullets = listOf(
            "1. Ngay sau khi bấm Bắt đầu, cửa sổ này sẽ chuyển thành trang 'Chess Web' sạch không logo.",
            "2. Qua TikTok bấm Phát LIVE (Trò chơi di động) → Khi Android hỏi quyền ghi màn hình, BẮT BUỘC chọn 'Một ứng dụng (Single app)' → chọn 'Chess Web' (không chọn Toàn màn hình).",
            "3. Phím khẩn cấp: Bấm nút Giảm Âm Lượng vật lý để Ẩn / Hiện tức thì toàn bộ mũi tên & HUD (0ms, không hiện thanh âm lượng)."
        )

        val listWrap = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        for ((index, stepText) in bullets.withIndex()) {
            val stepView = TextView(context).apply {
                text = stepText
                setTextColor(Color.parseColor("#E6F0DA"))
                textSize = 11.8f
                setLineSpacing(0f, 1.16f)
                setPadding(dp(11), dp(9), dp(11), dp(9))
                background = roundedBg(
                    fillHex = if (index == 1) "#1B2917" else "#162015",
                    strokeHex = if (index == 1) "#5D8729" else "#2B3B26",
                    radiusDp = 10f
                )
            }
            listWrap.addView(
                stepView,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    if (index < bullets.lastIndex) bottomMargin = dp(8)
                }
            )
        }

        parent.addView(
            listWrap,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(11)
                bottomMargin = dp(13)
            }
        )

        val startLiveBtn = makeActionButton(
            label = "🚀 Bật Chế độ Livestream",
            textHex = "#12170D",
            fillHex = "#D9FF61",
            strokeHex = null,
            onClick = ::dispatchConfirm
        )
        parent.addView(
            startLiveBtn,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(8)
            }
        )

        val cancelBtn = makeActionButton(
            label = "Huỷ",
            textHex = "#D7E0CC",
            fillHex = "#1E271B",
            strokeHex = "#3A4B33",
            onClick = ::dispatchCancel
        )
        parent.addView(
            cancelBtn,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )
    }

    private fun makeActionButton(
        label: String,
        textHex: String,
        fillHex: String,
        strokeHex: String?,
        onClick: () -> Unit
    ): TextView {
        return TextView(context).apply {
            text = label
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor(textHex))
            textSize = 12.2f
            setTypeface(null, Typeface.BOLD)
            minHeight = dp(42)
            setPadding(dp(12), dp(11), dp(12), dp(11))
            background = if (strokeHex != null) {
                roundedBg(fillHex, strokeHex, 10f)
            } else {
                solidBg(fillHex, 10f)
            }
            filterTouchesWhenObscured = filterObscuredTouches
            setOnClickListener { onClick() }
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        post { requestFocus() }
    }

    override fun dispatchKeyEventPreIme(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK) {
            if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) {
                dispatchCancel()
            }
            return true
        }
        return super.dispatchKeyEventPreIme(event)
    }

    override fun onKeyPreIme(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) {
                dispatchCancel()
            }
            return true
        }
        return super.onKeyPreIme(keyCode, event)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK) {
            if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) {
                dispatchCancel()
            }
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun dispatchConfirm() {
        if (actionDispatched) return
        actionDispatched = true
        onConfirm()
    }

    private fun dispatchCancel() {
        if (actionDispatched) return
        actionDispatched = true
        onCancel()
    }

    private fun roundedBg(fillHex: String, strokeHex: String, radiusDp: Float): GradientDrawable {
        return GradientDrawable().apply {
            setColor(Color.parseColor(fillHex))
            cornerRadius = dpF(radiusDp)
            setStroke(strokePx(1.2f), Color.parseColor(strokeHex))
        }
    }

    private fun solidBg(fillHex: String, radiusDp: Float): GradientDrawable {
        return GradientDrawable().apply {
            setColor(Color.parseColor(fillHex))
            cornerRadius = dpF(radiusDp)
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    private fun dpF(value: Float): Float = value * resources.displayMetrics.density

    private fun strokePx(dpVal: Float): Int = maxOf(1, (dpVal * resources.displayMetrics.density).roundToInt())

    private class CappedHeightScrollView(
        context: Context,
        private val maxHeightPx: Int
    ) : ScrollView(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val cappedHeightSpec = if (maxHeightPx > 0) {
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
            super.onMeasure(widthMeasureSpec, cappedHeightSpec)
        }
    }

    companion object {
        private fun isHostedInActivity(ctx: Context?): Boolean {
            var cur = ctx
            var depth = 0
            while (cur != null && depth < 12) {
                if (cur is Activity) return true
                cur = (cur as? ContextWrapper)?.baseContext
                depth++
            }
            return false
        }

        /**
         * Ready-to-use `WindowManager.LayoutParams` for mounting inside `LiveAnalyzerService`
         * (`TYPE_APPLICATION_OVERLAY`) with Back-key support and zero `AlertDialog` dependency.
         */
        fun createOverlayLayoutParams(): WindowManager.LayoutParams {
            @Suppress("DEPRECATION")
            val windowType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                WindowManager.LayoutParams.TYPE_PHONE
            }
            return WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                windowType,
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.CENTER
            }
        }
    }
}
