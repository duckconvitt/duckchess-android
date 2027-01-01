package com.duckchess.live.vip

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Dual-Host Dark-Moss VietQR Paywall Modal supporting two independent Zero-Login VIP tiers:
 * - `ApkVipTier.VIDEO_10K` (`10.000đ / 30 ngày`): Clean 60fps Video Recording VIP
 * - `ApkVipTier.LIVESTREAM_50K` (`50.000đ / 30 ngày`): Single-Phone Clean Livestream VIP (Android 14+ notice/warning)
 *
 * Mounts cleanly inside:
 * - `InAppChessActivity` (`workspaceContainer.addView(modal)` — zero WebView pause / WebSocket drop)
 * - `LiveAnalyzerService` (`windowManager.addView(modal, createOverlayLayoutParams())` — zero `BadTokenException`)
 * - `LiveMainActivity` (`FrameLayout` root overlay)
 */
class VipPaywallModalView(
    context: Context,
    private val vipManager: ApkVipManager,
    val tier: ApkVipTier = ApkVipTier.VIDEO_10K,
    private val onSaveQrBitmap: ((Bitmap, String) -> Unit)? = null,
    private val onVipActivated: () -> Unit,
    private val onDismissRequest: () -> Unit
) : FrameLayout(context) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val filterObscuredTouches: Boolean = isHostedInActivity(context)
    private val sampleRecoveryCode: String = when (tier) {
        ApkVipTier.VIDEO_10K -> ApkVipContract.RECOVERY_CODE_EXAMPLE_VIDEO
        ApkVipTier.LIVESTREAM_50K -> ApkVipContract.RECOVERY_CODE_EXAMPLE_LIVE
    }

    private val titleText: TextView
    private val priceBadge: TextView

    private val qrImageView: ImageView
    private val qrLoadingContainer: LinearLayout
    private val qrLoadingSpinner: ProgressBar
    private val qrLoadingText: TextView
    private val qrRetryBtn: TextView

    private val bankNameValue: TextView
    private val accountNoValue: TextView
    private val accountOwnerValue: TextView
    private val amountValue: TextView
    private val transferContentValue: TextView

    private val copyStkBtn: TextView
    private val copyContentBtn: TextView
    private val saveQrBtn: TextView

    private val pollingCard: LinearLayout
    private val pollingStatusText: TextView
    private val checkNowBtn: TextView

    private val backupCodeValueText: TextView
    private val copyBackupCodeBtn: TextView

    private val restoreToggleHeader: TextView
    private val restoreExpandContainer: LinearLayout
    private val recoveryInput: EditText
    private val recoverSubmitBtn: Button
    private val recoverFeedbackText: TextView

    private var isRestoreExpanded = false
    private var isPollingAttached = false
    private var isPollRequestInFlight = false
    private var isManualCheckInFlight = false
    private var isRecoverInFlight = false
    private var isSavingQrInFlight = false
    private var activationDispatched = false

    private var decodedQrPayCode: String = ""
    private var decodedQrByteSize: Int = -1
    private var currentQrBitmap: Bitmap? = null

    private val vipStateListener: (ApkVipState) -> Unit = { state ->
        bindState(state)
    }

    private val autoPollRunnable = object : Runnable {
        override fun run() {
            if (!shouldAutoPoll()) return
            if (!isPollRequestInFlight && !isManualCheckInFlight && !isRecoverInFlight) {
                isPollRequestInFlight = true
                val needQr = currentQrBitmap == null
                vipManager.refreshAsync(includeQr = needQr, qrTier = tier) { result ->
                    isPollRequestInFlight = false
                    if (!isAttachedToWindow) return@refreshAsync
                    result.onSuccess { state ->
                        bindState(state)
                    }.onFailure { err ->
                        onBackgroundPollError(err)
                    }
                    scheduleNextAutoPoll(AUTO_POLL_INTERVAL_MS)
                }
            } else {
                scheduleNextAutoPoll(AUTO_POLL_INTERVAL_MS)
            }
        }
    }

    init {
        setBackgroundColor(Color.parseColor("#D6080C07"))
        isClickable = true
        isFocusable = true
        isFocusableInTouchMode = true
        setPadding(dp(12), dp(14), dp(12), dp(14))

        setOnClickListener {
            requestModalDismiss()
        }

        val dm = resources.displayMetrics
        val cardWidthPx = min(dp(340), (dm.widthPixels - dp(24)).coerceAtLeast(dp(268)))
        val maxCardHeightPx = (dm.heightPixels - dp(28)).coerceAtLeast(dp(320))

        val cardScroll = CappedHeightScrollView(context, maxCardHeightPx).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#121912"))
                cornerRadius = dpF(16f)
                setStroke(strokePx(1.5f), Color.parseColor("#84B834"))
            }
            isClickable = true
        }

        val cardBody = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(13), dp(14), dp(14))
        }

        val initialPriceText = formatVnd(tier.priceVnd)

        // 1. Header (Tier Title + Close `✕` + Price Badge + Optional Android 14+ Livestream Card + Subtitle)
        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleText = TextView(context).apply {
            text = buildTierTitleText(initialPriceText)
            setTextColor(Color.parseColor("#F5F8EE"))
            textSize = 14.5f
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
            setOnClickListener { requestModalDismiss() }
        }
        headerRow.addView(
            titleText,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
        )
        headerRow.addView(closeBtn, LinearLayout.LayoutParams(dp(30), dp(30)))
        cardBody.addView(headerRow)

        priceBadge = TextView(context).apply {
            text = "$initialPriceText / 30 ngày · Không cần đăng nhập"
            setTextColor(Color.parseColor("#D9FF61"))
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(9), dp(4), dp(9), dp(4))
            background = roundedBg("#1D2A15", "#6B962B", 8f)
        }
        cardBody.addView(
            priceBadge,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(7)
            }
        )

        if (tier == ApkVipTier.LIVESTREAM_50K) {
            val isAndroid14Plus = ApkVipContract.isDeviceAndroid14OrAbove()
            val androidRelease = Build.VERSION.RELEASE ?: "${Build.VERSION.SDK_INT}"
            val android14NoticeCard = TextView(context).apply {
                text = if (isAndroid14Plus) {
                    "✓ Máy bạn chạy Android $androidRelease (Đạt chuẩn Android 14+). Khi phát Live nhớ chọn chế độ 'Một ứng dụng' → 'Chess Web'."
                } else {
                    "⚠ CẢNH BÁO: Máy bạn đang chạy Android $androidRelease (dưới Android 14). Tính năng Livestream ẩn giao diện yêu cầu Android 14 trở lên — nếu vẫn mua và sử dụng trên máy dưới Android 14, chúng tôi hoàn toàn không chịu trách nhiệm!"
                }
                setTextColor(
                    Color.parseColor(if (isAndroid14Plus) "#C8F7C5" else "#FFD180")
                )
                textSize = 11.3f
                setTypeface(null, Typeface.BOLD)
                setLineSpacing(0f, 1.15f)
                setPadding(dp(10), dp(8), dp(10), dp(8))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor(if (isAndroid14Plus) "#132818" else "#2E1510"))
                    cornerRadius = dpF(10f)
                    setStroke(
                        strokePx(1.5f),
                        Color.parseColor(if (isAndroid14Plus) "#4CAF50" else "#FF5722")
                    )
                }
            }
            cardBody.addView(
                android14NoticeCard,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = dp(8)
                }
            )
        }

        val valuePropText = TextView(context).apply {
            text = when (tier) {
                ApkVipTier.VIDEO_10K ->
                    "Quay video ván cờ 60fps sạch 100% không dính mũi tên, thanh Eval hay tên ứng dụng. Không cần đăng nhập."
                ApkVipTier.LIVESTREAM_50K ->
                    "Phát trực tiếp TikTok Live / Discord ngay trên 1 điện thoại: mắt bạn vẫn thấy đầy đủ mũi tên & HUD, người xem chỉ thấy bàn cờ sạch."
            }
            setTextColor(Color.parseColor("#B9C4AF"))
            textSize = 11.5f
            setLineSpacing(0f, 1.15f)
        }
        cardBody.addView(
            valuePropText,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(7)
                bottomMargin = dp(10)
            }
        )

        // 2. VietQR Box (`188dp × 188dp` white card + Bank Details + Copy/Save Buttons)
        val qrOuterWrap = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = roundedBg("#172016", "#2A3826", 12f)
            setPadding(dp(11), dp(11), dp(11), dp(11))
        }

        val qrWhiteBox = FrameLayout(context).apply {
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#FFFFFF"))
                cornerRadius = dpF(11f)
            }
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }

        qrImageView = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = "Mã thanh toán VietQR $initialPriceText"
            visibility = View.GONE
        }
        qrWhiteBox.addView(
            qrImageView,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT, Gravity.CENTER)
        )

        qrLoadingContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        qrLoadingSpinner = ProgressBar(context).apply {
            isIndeterminate = true
            indeterminateTintList = ColorStateList.valueOf(Color.parseColor("#4D7C1F"))
        }
        qrLoadingText = TextView(context).apply {
            text = "Đang tạo mã QR $initialPriceText..."
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#253021"))
            textSize = 11.5f
            setTypeface(null, Typeface.BOLD)
            setPadding(0, dp(8), 0, 0)
        }
        qrRetryBtn = TextView(context).apply {
            text = "↻ Tải lại mã QR"
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#FFFFFF"))
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(10), dp(5), dp(10), dp(5))
            background = solidBg("#4D7C1F", 7f)
            visibility = View.GONE
            filterTouchesWhenObscured = filterObscuredTouches
            setOnClickListener { triggerManualCheck(forceQr = true) }
        }
        qrLoadingContainer.addView(qrLoadingSpinner, LinearLayout.LayoutParams(dp(28), dp(28)))
        qrLoadingContainer.addView(qrLoadingText)
        qrLoadingContainer.addView(
            qrRetryBtn,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        )
        qrWhiteBox.addView(
            qrLoadingContainer,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT, Gravity.CENTER)
        )

        qrOuterWrap.addView(
            qrWhiteBox,
            LinearLayout.LayoutParams(dp(188), dp(188)).apply {
                bottomMargin = dp(10)
            }
        )

        // Bank Details Rows
        val bankDetailsBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg("#111710", "#253122", 9f)
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        bankNameValue = makeBankDetailRow(bankDetailsBox, "Ngân hàng", "Đang tải...")
        accountNoValue = makeBankDetailRow(bankDetailsBox, "Số tài khoản", "Đang tải...", boldValue = true)
        accountOwnerValue = makeBankDetailRow(bankDetailsBox, "Chủ TK", "Đang tải...")
        amountValue = makeBankDetailRow(
            bankDetailsBox,
            "Số tiền",
            initialPriceText,
            valueColor = "#D9FF61",
            boldValue = true
        )
        transferContentValue = makeBankDetailRow(
            bankDetailsBox,
            "Nội dung CK",
            "Đang cấp mã...",
            valueColor = "#D9FF61",
            boldValue = true,
            highlightPill = true,
            isLast = true
        )

        qrOuterWrap.addView(
            bankDetailsBox,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        )

        // Action Buttons Row: `📋 Chép STK` · `📋 Chép Nội dung` · `💾 Lưu ảnh QR`
        val actionBtnRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        copyStkBtn = makeCompactActionPill("📋 Chép STK") {
            val state = vipManager.currentState
            val stk = (state.bankInfoFor(tier)?.accountNo ?: state.bankInfo?.accountNo)?.trim().orEmpty()
            if (stk.isEmpty()) {
                showToast("Đang tải thông tin số tài khoản...")
            } else {
                copyToClipboard("DuckChess STK", stk, "Đã sao chép Số tài khoản: $stk")
            }
        }
        copyContentBtn = makeCompactActionPill("📋 Chép Nội dung", accentBorder = true) {
            val state = vipManager.currentState
            val tierPayCode = state.payCodeFor(tier)
            val memo = state.bankInfoFor(tier)?.transferContent?.ifBlank { tierPayCode } ?: tierPayCode
            if (memo.isBlank()) {
                showToast("Đang tạo mã nội dung chuyển khoản...")
            } else {
                copyToClipboard("DuckChess Memo", memo, "Đã sao chép Nội dung CK: $memo")
            }
        }
        saveQrBtn = makeCompactActionPill("💾 Lưu ảnh QR") {
            handleSaveQrClicked()
        }

        actionBtnRow.addView(
            copyStkBtn,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(5)
            }
        )
        actionBtnRow.addView(
            copyContentBtn,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.18f).apply {
                marginEnd = dp(5)
            }
        )
        actionBtnRow.addView(
            saveQrBtn,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.05f)
        )
        qrOuterWrap.addView(
            actionBtnRow,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        cardBody.addView(
            qrOuterWrap,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(9) }
        )

        // 3. Live Auto-Polling Bar (`3500ms` auto-unlock + `Kiểm tra ngay`)
        pollingCard = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedBg("#182315", "#395226", 10f)
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        pollingStatusText = TextView(context).apply {
            text = "⏳ Tự động mở khoá ngay sau khi chuyển khoản (2–5 giây)..."
            setTextColor(Color.parseColor("#DCE8C8"))
            textSize = 11.2f
            setLineSpacing(0f, 1.12f)
        }
        checkNowBtn = TextView(context).apply {
            text = "Kiểm tra ngay"
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#12170D"))
            textSize = 11.2f
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(10), dp(7), dp(10), dp(7))
            background = solidBg("#D9FF61", 8f)
            filterTouchesWhenObscured = filterObscuredTouches
            setOnClickListener { triggerManualCheck(forceQr = currentQrBitmap == null) }
        }
        pollingCard.addView(
            pollingStatusText,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
        )
        pollingCard.addView(
            checkNowBtn,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )
        cardBody.addView(
            pollingCard,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(9) }
        )

        // 4. Zero-Login Backup & Restore Section
        val backupCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg("#151C14", "#283424", 10f)
            setPadding(dp(10), dp(9), dp(10), dp(9))
        }

        val backupCodeRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        backupCodeValueText = TextView(context).apply {
            text = "🔑 Mã khôi phục VIP của máy này: Đang cấp..."
            setTextColor(Color.parseColor("#E5ECD9"))
            textSize = 11.2f
            setTypeface(null, Typeface.BOLD)
        }
        copyBackupCodeBtn = TextView(context).apply {
            text = "Sao chép"
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#D9FF61"))
            textSize = 10.8f
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(8), dp(4), dp(8), dp(4))
            background = roundedBg("#212D19", "#557428", 7f)
            filterTouchesWhenObscured = filterObscuredTouches
            setOnClickListener {
                val code = vipManager.currentState.recoveryCodeFor(tier).trim()
                if (code.isEmpty()) {
                    showToast("Đang đồng bộ mã khôi phục của thiết bị...")
                } else {
                    copyToClipboard("DuckChess VIP Backup", code, "Đã sao chép mã khôi phục: $code")
                }
            }
        }
        backupCodeRow.addView(
            backupCodeValueText,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            }
        )
        backupCodeRow.addView(
            copyBackupCodeBtn,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )
        backupCard.addView(backupCodeRow)

        val backupExplainText = TextView(context).apply {
            text = "Cài lại app trên cùng máy sẽ tự nhận VIP. Lưu mã này nếu bạn đổi sang điện thoại khác."
            setTextColor(Color.parseColor("#94A18B"))
            textSize = 10.5f
            setLineSpacing(0f, 1.12f)
            setPadding(0, dp(4), 0, dp(7))
        }
        backupCard.addView(backupExplainText)

        val divider = View(context).apply {
            setBackgroundColor(Color.parseColor("#253022"))
        }
        backupCard.addView(
            divider,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)).apply {
                bottomMargin = dp(7)
            }
        )

        restoreToggleHeader = TextView(context).apply {
            text = "Đã mua VIP trên máy khác? Nhập mã khôi phục ▾"
            setTextColor(Color.parseColor("#B8D867"))
            textSize = 11.3f
            setTypeface(null, Typeface.BOLD)
            setPadding(0, dp(2), 0, dp(2))
            filterTouchesWhenObscured = filterObscuredTouches
            setOnClickListener { toggleRestoreSection() }
        }
        backupCard.addView(restoreToggleHeader)

        restoreExpandContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(0, dp(7), 0, 0)
        }

        val inputRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        recoveryInput = EditText(context).apply {
            hint = "VD: $sampleRecoveryCode"
            setHintTextColor(Color.parseColor("#6E7B67"))
            setTextColor(Color.parseColor("#F3F7EC"))
            textSize = 12f
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_ACTION_DONE
            filters = arrayOf(InputFilter.LengthFilter(RECOVERY_INPUT_MAX_LENGTH))
            setPadding(dp(10), dp(7), dp(10), dp(7))
            background = roundedBg("#0D120C", "#3A4B31", 8f)
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_DONE) {
                    submitRecoveryCode()
                    true
                } else {
                    false
                }
            }
            setOnKeyListener { _, keyCode, event ->
                if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                    requestModalDismiss()
                    true
                } else {
                    false
                }
            }
        }
        recoverSubmitBtn = Button(context).apply {
            text = "Khôi phục"
            isAllCaps = false
            setTextColor(Color.parseColor("#12170D"))
            textSize = 11.8f
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(12), 0, dp(12), 0)
            background = solidBg("#A9CA42", 8f)
            filterTouchesWhenObscured = filterObscuredTouches
            setOnClickListener { submitRecoveryCode() }
        }
        inputRow.addView(
            recoveryInput,
            LinearLayout.LayoutParams(0, dp(38), 1f).apply { marginEnd = dp(6) }
        )
        inputRow.addView(
            recoverSubmitBtn,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(38))
        )
        restoreExpandContainer.addView(inputRow)

        recoverFeedbackText = TextView(context).apply {
            text = ""
            setTextColor(Color.parseColor("#FF8A80"))
            textSize = 10.8f
            visibility = View.GONE
            setPadding(dp(2), dp(5), dp(2), 0)
        }
        restoreExpandContainer.addView(recoverFeedbackText)

        backupCard.addView(restoreExpandContainer)
        cardBody.addView(backupCard)

        cardScroll.addView(cardBody)
        addView(
            cardScroll,
            LayoutParams(cardWidthPx, LayoutParams.WRAP_CONTENT, Gravity.CENTER)
        )

        bindState(vipManager.currentState)
    }

    private fun buildTierTitleText(priceFormatted: String): String {
        return when (tier) {
            ApkVipTier.VIDEO_10K -> "👑 VIP Quay Video Ẩn Tool — $priceFormatted / 30 ngày"
            ApkVipTier.LIVESTREAM_50K -> "📡 VIP Livestream Ẩn Tool — $priceFormatted / 30 ngày"
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        isPollingAttached = true
        vipManager.addListener(vipStateListener)
        post { requestFocus() }

        if (!vipManager.currentState.isTierActive(tier)) {
            triggerInitialLoadAndStartPolling()
        }
    }

    override fun onDetachedFromWindow() {
        isPollingAttached = false
        stopAutoPolling()
        vipManager.removeListener(vipStateListener)
        hideKeyboard()
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility == View.VISIBLE && isAttachedToWindow) {
            if (!vipManager.currentState.isTierActive(tier)) {
                scheduleNextAutoPoll(400L)
            }
        } else {
            stopAutoPolling()
        }
    }

    override fun dispatchKeyEventPreIme(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK) {
            if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) {
                requestModalDismiss()
            }
            return true
        }
        return super.dispatchKeyEventPreIme(event)
    }

    override fun onKeyPreIme(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) {
                requestModalDismiss()
            }
            return true
        }
        return super.onKeyPreIme(keyCode, event)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK) {
            if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) {
                requestModalDismiss()
            }
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun requestModalDismiss() {
        stopAutoPolling()
        hideKeyboard()
        onDismissRequest()
    }

    private fun currentPriceFormatted(): String {
        return formatVnd(vipManager.currentState.priceFor(tier))
    }

    private fun triggerInitialLoadAndStartPolling() {
        stopAutoPolling()
        isPollRequestInFlight = true
        val needQr = currentQrBitmap == null
        if (needQr) {
            showQrLoadingState("Đang tạo mã QR ${currentPriceFormatted()}...", showRetry = false)
        }
        vipManager.refreshAsync(includeQr = needQr, qrTier = tier) { result ->
            isPollRequestInFlight = false
            if (!isAttachedToWindow) return@refreshAsync
            result.onSuccess { state ->
                bindState(state)
            }.onFailure { err ->
                onBackgroundPollError(err)
            }
            scheduleNextAutoPoll(AUTO_POLL_INTERVAL_MS)
        }
    }

    private fun triggerManualCheck(forceQr: Boolean) {
        if (isManualCheckInFlight) return
        isManualCheckInFlight = true
        checkNowBtn.isEnabled = false
        checkNowBtn.text = "Đang kiểm tra..."
        checkNowBtn.background = solidBg("#8CA839", 8f)

        if (forceQr && currentQrBitmap == null) {
            showQrLoadingState("Đang tạo mã QR ${currentPriceFormatted()}...", showRetry = false)
        }

        vipManager.refreshAsync(includeQr = forceQr || currentQrBitmap == null, qrTier = tier) { result ->
            isManualCheckInFlight = false
            if (!isAttachedToWindow) return@refreshAsync
            checkNowBtn.isEnabled = true
            checkNowBtn.text = "Kiểm tra ngay"
            checkNowBtn.background = solidBg("#D9FF61", 8f)

            result.onSuccess { state ->
                bindState(state)
                if (!state.isTierActive(tier)) {
                    pollingStatusText.text =
                        "⏳ Chưa ghi nhận giao dịch mới — hệ thống vẫn đang tự động chờ (2–5 giây)..."
                    pollingStatusText.setTextColor(Color.parseColor("#DCE8C8"))
                }
            }.onFailure { err ->
                onBackgroundPollError(err)
                showToast(err.message ?: "Không kiểm tra được trạng thái VIP. Vui lòng kiểm tra mạng.")
            }
            scheduleNextAutoPoll(AUTO_POLL_INTERVAL_MS)
        }
    }

    private fun submitRecoveryCode() {
        if (isRecoverInFlight) return
        val rawInput = recoveryInput.text?.toString()?.trim().orEmpty()
        if (rawInput.isEmpty()) {
            showRecoverFeedback("Vui lòng nhập mã khôi phục VIP (VD: $sampleRecoveryCode).", isError = true)
            return
        }
        val normalizedCode = ApkVipManager.normalizeRecoveryCode(rawInput)
        if (normalizedCode == null) {
            showRecoverFeedback(
                "Vui lòng nhập đúng mã khôi phục 8 ký tự hậu tố (VD: $sampleRecoveryCode).",
                isError = true
            )
            return
        }

        hideKeyboard()
        isRecoverInFlight = true
        recoverSubmitBtn.isEnabled = false
        recoverSubmitBtn.text = "Đang xử lý..."
        showRecoverFeedback("Đang xác thực mã khôi phục với máy chủ...", isError = false)

        vipManager.recoverAsync(normalizedCode) { result ->
            isRecoverInFlight = false
            if (!isAttachedToWindow) return@recoverAsync
            recoverSubmitBtn.isEnabled = true
            recoverSubmitBtn.text = "Khôi phục"

            result.onSuccess { state ->
                bindState(state)
                when {
                    state.isTierActive(tier) -> {
                        showRecoverFeedback(
                            "✓ Đã khôi phục gói VIP thành công trên thiết bị này!",
                            isError = false
                        )
                    }
                    tier == ApkVipTier.LIVESTREAM_50K && state.isVip -> {
                        showRecoverFeedback(
                            "Mã vừa nhập thuộc gói VIP Quay Video 10.000đ (đã kích hoạt), chưa bao gồm gói Livestream 50.000đ.",
                            isError = true
                        )
                    }
                    tier == ApkVipTier.VIDEO_10K && state.isLiveVip -> {
                        showRecoverFeedback(
                            "Mã vừa nhập thuộc gói VIP Livestream 50.000đ (đã kích hoạt), chưa bao gồm gói Quay Video 10.000đ.",
                            isError = true
                        )
                    }
                    else -> {
                        showRecoverFeedback(
                            "Mã hợp lệ nhưng gói VIP của mã này hiện đã hết hạn.",
                            isError = true
                        )
                    }
                }
            }.onFailure { err ->
                showRecoverFeedback(
                    err.message ?: "Không thể khôi phục mã VIP. Vui lòng kiểm tra lại.",
                    isError = true
                )
            }
        }
    }

    private fun bindState(state: ApkVipState) {
        val tierPrice = state.priceFor(tier)
        val formattedPrice = formatVnd(tierPrice)
        titleText.text = buildTierTitleText(formattedPrice)
        priceBadge.text = "$formattedPrice / 30 ngày · Không cần đăng nhập"
        amountValue.text = formattedPrice
        qrImageView.contentDescription = "Mã thanh toán VietQR $formattedPrice"

        val tierPayCode = state.payCodeFor(tier)
        val bank = state.bankInfoFor(tier) ?: state.bankInfo
        if (bank != null) {
            bankNameValue.text = bank.bankName.ifBlank { bank.bankId }.ifBlank { "VietQR" }
            accountNoValue.text = bank.accountNo.ifBlank { "—" }
            accountOwnerValue.text = bank.accountName.ifBlank { "—" }
            val tierSpecificMemo = state.bankInfoFor(tier)?.transferContent.orEmpty()
            val memo = tierSpecificMemo.ifBlank { tierPayCode }
            transferContentValue.text = memo.ifBlank { "Đang cấp mã..." }
        } else if (tierPayCode.isNotBlank()) {
            transferContentValue.text = tierPayCode
        }

        val tierRecoveryCode = state.recoveryCodeFor(tier)
        if (tierRecoveryCode.isNotBlank()) {
            backupCodeValueText.text = "🔑 Mã khôi phục VIP của máy này: $tierRecoveryCode"
            copyBackupCodeBtn.isEnabled = true
            copyBackupCodeBtn.alpha = 1f
        } else {
            backupCodeValueText.text = "🔑 Mã khôi phục VIP của máy này: Đang cấp..."
            copyBackupCodeBtn.isEnabled = false
            copyBackupCodeBtn.alpha = 0.6f
        }

        val pngBytes = state.qrPngBytesFor(tier)
        if (pngBytes != null && pngBytes.isNotEmpty()) {
            if (currentQrBitmap == null ||
                decodedQrPayCode != tierPayCode ||
                decodedQrByteSize != pngBytes.size
            ) {
                val decoded = decodeBoundedQrBitmap(pngBytes)
                if (decoded != null) {
                    currentQrBitmap = decoded
                    decodedQrPayCode = tierPayCode
                    decodedQrByteSize = pngBytes.size
                }
            }
        }

        val bmp = currentQrBitmap
        if (bmp != null) {
            qrImageView.setImageBitmap(bmp)
            qrImageView.visibility = View.VISIBLE
            qrLoadingContainer.visibility = View.GONE
        } else if (!isPollRequestInFlight && !isManualCheckInFlight && tierPayCode.isEmpty()) {
            showQrLoadingState("Đang tạo mã QR $formattedPrice...", showRetry = false)
        }

        if (state.isTierActive(tier)) {
            handleVipActivatedTransition()
        }
    }

    private fun handleVipActivatedTransition() {
        stopAutoPolling()
        val remaining = vipManager.remainingDaysText(tier)
        pollingCard.background = roundedBg("#1B3318", "#84B834", 10f)
        pollingStatusText.text = "✓ Đã kích hoạt VIP thành công! ($remaining)"
        pollingStatusText.setTextColor(Color.parseColor("#D9FF61"))
        pollingStatusText.setTypeface(null, Typeface.BOLD)
        checkNowBtn.visibility = View.GONE

        if (!activationDispatched) {
            activationDispatched = true
            showToast("✓ Đã kích hoạt VIP thành công! ($remaining)")
            onVipActivated()
        }
    }

    private fun onBackgroundPollError(err: Throwable) {
        if (vipManager.currentState.isTierActive(tier)) return
        if (currentQrBitmap == null) {
            showQrLoadingState(
                "Chưa tải được mã QR.\nKiểm tra mạng và thử lại.",
                showRetry = true
            )
        }
        val msg = err.message?.takeIf { it.isNotBlank() }
            ?: "Đang chờ kết nối mạng để tự động kiểm tra giao dịch..."
        pollingStatusText.text = "⚠ $msg"
        pollingStatusText.setTextColor(Color.parseColor("#FFCC80"))
    }

    private fun showQrLoadingState(message: String, showRetry: Boolean) {
        qrImageView.visibility = View.GONE
        qrLoadingContainer.visibility = View.VISIBLE
        qrLoadingSpinner.visibility = if (showRetry) View.GONE else View.VISIBLE
        qrLoadingText.text = message
        qrRetryBtn.visibility = if (showRetry) View.VISIBLE else View.GONE
    }

    private fun toggleRestoreSection() {
        isRestoreExpanded = !isRestoreExpanded
        restoreToggleHeader.text = if (isRestoreExpanded) {
            "Đã mua VIP trên máy khác? Nhập mã khôi phục ▴"
        } else {
            "Đã mua VIP trên máy khác? Nhập mã khôi phục ▾"
        }
        restoreExpandContainer.visibility = if (isRestoreExpanded) View.VISIBLE else View.GONE
        if (isRestoreExpanded) {
            recoveryInput.requestFocus()
        } else {
            hideKeyboard()
        }
    }

    private fun showRecoverFeedback(message: String, isError: Boolean) {
        recoverFeedbackText.text = message
        recoverFeedbackText.setTextColor(
            Color.parseColor(if (isError) "#FF8A80" else "#D9FF61")
        )
        recoverFeedbackText.visibility = View.VISIBLE
    }

    private fun handleSaveQrClicked() {
        val bmp = currentQrBitmap
        val state = vipManager.currentState
        val tierPayCode = state.payCodeFor(tier)
        val fallbackTag = if (tier == ApkVipTier.LIVESTREAM_50K) "VIPLIVE50K" else "VIP10K"
        val code = (state.bankInfoFor(tier)?.transferContent?.ifBlank { tierPayCode } ?: tierPayCode)
            .ifBlank { fallbackTag }
        if (bmp == null) {
            showToast("Mã QR đang được tải, vui lòng đợi giây lát...")
            return
        }
        val customHandler = onSaveQrBitmap
        if (customHandler != null) {
            customHandler(bmp, code)
            return
        }
        if (isSavingQrInFlight) return
        isSavingQrInFlight = true
        saveQrBtn.alpha = 0.6f
        Thread({
            val res = saveQrBitmapToGallery(context.applicationContext, bmp, code)
            mainHandler.post {
                isSavingQrInFlight = false
                saveQrBtn.alpha = 1f
                res.onSuccess { msg -> showToast(msg) }
                    .onFailure { e -> showToast(e.message ?: "Không lưu được ảnh mã QR.") }
            }
        }, "duckchess-save-qr").apply {
            isDaemon = true
            start()
        }
    }

    private fun shouldAutoPoll(): Boolean {
        return isPollingAttached &&
            isAttachedToWindow &&
            visibility == View.VISIBLE &&
            !activationDispatched &&
            !vipManager.currentState.isTierActive(tier)
    }

    private fun scheduleNextAutoPoll(delayMs: Long) {
        mainHandler.removeCallbacks(autoPollRunnable)
        if (shouldAutoPoll()) {
            mainHandler.postDelayed(autoPollRunnable, delayMs)
        }
    }

    private fun stopAutoPolling() {
        mainHandler.removeCallbacks(autoPollRunnable)
    }

    private fun copyToClipboard(label: String, value: String, toastMessage: String) {
        try {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(ClipData.newPlainText(label, value))
            showToast(toastMessage)
        } catch (_: Throwable) {
            showToast("Không truy cập được bộ nhớ tạm trên thiết bị này.")
        }
    }

    private fun hideKeyboard() {
        try {
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(windowToken, 0)
            recoveryInput.clearFocus()
        } catch (_: Throwable) {
        }
    }

    private fun showToast(message: String) {
        try {
            Toast.makeText(context.applicationContext, message, Toast.LENGTH_SHORT).show()
        } catch (_: Throwable) {
        }
    }

    private fun makeBankDetailRow(
        parent: LinearLayout,
        label: String,
        initialValue: String,
        valueColor: String = "#F0F4E8",
        boldValue: Boolean = false,
        highlightPill: Boolean = false,
        isLast: Boolean = false
    ): TextView {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                if (!isLast) bottomMargin = dp(4)
            }
        }
        val labelTv = TextView(context).apply {
            text = label
            setTextColor(Color.parseColor("#92A089"))
            textSize = 11.2f
        }
        val valueTv = TextView(context).apply {
            text = initialValue
            gravity = Gravity.END
            setTextColor(Color.parseColor(valueColor))
            textSize = if (highlightPill) 12.2f else 11.6f
            if (boldValue) setTypeface(null, Typeface.BOLD)
            if (highlightPill) {
                setPadding(dp(8), dp(2), dp(8), dp(2))
                background = roundedBg("#243318", "#658C29", 6f)
            }
        }
        row.addView(labelTv, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.9f))
        if (highlightPill) {
            row.addView(
                valueTv,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            )
        } else {
            row.addView(valueTv, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.4f))
        }
        parent.addView(row)
        return valueTv
    }

    private fun makeCompactActionPill(
        label: String,
        accentBorder: Boolean = false,
        onClick: () -> Unit
    ): TextView {
        return TextView(context).apply {
            text = label
            gravity = Gravity.CENTER
            maxLines = 1
            setTextColor(Color.parseColor(if (accentBorder) "#D9FF61" else "#E6ECDD"))
            textSize = 10.8f
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(6), dp(8), dp(6), dp(8))
            background = roundedBg(
                fillHex = if (accentBorder) "#223019" else "#1E271B",
                strokeHex = if (accentBorder) "#6A942B" else "#364530",
                radiusDp = 8f
            )
            filterTouchesWhenObscured = filterObscuredTouches
            setOnClickListener { onClick() }
        }
    }

    private fun roundedBg(fillHex: String, strokeHex: String, radiusDp: Float): GradientDrawable {
        return GradientDrawable().apply {
            setColor(Color.parseColor(fillHex))
            cornerRadius = dpF(radiusDp)
            setStroke(strokePx(1f), Color.parseColor(strokeHex))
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
        internal const val AUTO_POLL_INTERVAL_MS = 3500L
        internal const val RECOVERY_INPUT_MAX_LENGTH = 36
        internal const val MAX_QR_BITMAP_DIMENSION_PX = 2048

        internal fun decodeBoundedQrBitmap(bytes: ByteArray): Bitmap? {
            if (bytes.isEmpty()) return null
            return try {
                val boundsOpts = BitmapFactory.Options().apply {
                    inJustDecodeBounds = true
                }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, boundsOpts)
                if (boundsOpts.outWidth <= 0 ||
                    boundsOpts.outHeight <= 0 ||
                    boundsOpts.outWidth > MAX_QR_BITMAP_DIMENSION_PX ||
                    boundsOpts.outHeight > MAX_QR_BITMAP_DIMENSION_PX
                ) {
                    return null
                }
                val decodeOpts = BitmapFactory.Options().apply {
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts)
            } catch (_: Throwable) {
                null
            }
        }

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
         * Ready-to-use `WindowManager.LayoutParams` for mounting `VipPaywallModalView`
         * inside `LiveAnalyzerService` without `BadTokenException`, while keeping Back key
         * and soft-keyboard (`EditText`) focus fully functional.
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
                softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            }
        }

        internal fun formatVnd(amount: Int): String {
            val safe = if (amount > 0) amount else ApkVipContract.VIP_PRICE_VND
            val digits = safe.toString()
            val sb = StringBuilder(digits.length + 4)
            for (i in digits.indices) {
                if (i > 0 && (digits.length - i) % 3 == 0) {
                    sb.append('.')
                }
                sb.append(digits[i])
            }
            sb.append('đ')
            return sb.toString()
        }

        /**
         * Built-in MediaStore PNG exporter (zero storage permission required on Android 10+,
         * graceful fallback on API 24..28) so user can pick QR from Gallery inside banking app
         * even when `FLAG_SECURE` blocks screenshots.
         */
        fun saveQrBitmapToGallery(
            context: Context,
            bitmap: Bitmap,
            payCode: String
        ): Result<String> {
            return runCatching {
                val safeCode = payCode.uppercase(Locale.US)
                    .replace(Regex("[^A-Z0-9_-]"), "")
                    .ifEmpty { "VIP10K" }
                val fileName = "VietQR_${safeCode}_${System.currentTimeMillis()}.png"
                val resolver = context.contentResolver

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val values = ContentValues().apply {
                        put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                        put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                        put(
                            MediaStore.Images.Media.RELATIVE_PATH,
                            Environment.DIRECTORY_PICTURES
                        )
                        put(MediaStore.Images.Media.IS_PENDING, 1)
                    }
                    val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                        ?: throw IllegalStateException("Không tạo được tệp ảnh trong Thư viện.")
                    try {
                        resolver.openOutputStream(uri)?.use { out ->
                            if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                                throw IllegalStateException("Không ghi được dữ liệu ảnh QR.")
                            }
                        } ?: throw IllegalStateException("Không mở được luồng lưu ảnh.")
                        val done = ContentValues().apply {
                            put(MediaStore.Images.Media.IS_PENDING, 0)
                        }
                        resolver.update(uri, done, null, null)
                    } catch (t: Throwable) {
                        try {
                            resolver.delete(uri, null, null)
                        } catch (_: Throwable) {
                        }
                        throw t
                    }
                    "Đã lưu ảnh mã QR vào Thư viện ảnh"
                } else {
                    val values = ContentValues().apply {
                        put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                        put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                    }
                    val insertedUri = try {
                        resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                    } catch (_: Throwable) {
                        null
                    }
                    if (insertedUri != null) {
                        try {
                            resolver.openOutputStream(insertedUri)?.use { out ->
                                if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                                    throw IllegalStateException("Không ghi được dữ liệu ảnh QR.")
                                }
                            } ?: throw IllegalStateException("Không mở được luồng lưu ảnh.")
                        } catch (t: Throwable) {
                            try {
                                resolver.delete(insertedUri, null, null)
                            } catch (_: Throwable) {
                            }
                            throw t
                        }
                        "Đã lưu ảnh mã QR vào Thư viện ảnh"
                    } else {
                        val fallbackDir =
                            context.getExternalFilesDir(Environment.DIRECTORY_PICTURES) ?: context.filesDir
                        if (!fallbackDir.exists()) fallbackDir.mkdirs()
                        val file = File(fallbackDir, fileName)
                        try {
                            FileOutputStream(file).use { out ->
                                if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                                    throw IllegalStateException("Không ghi được dữ liệu ảnh QR.")
                                }
                            }
                        } catch (t: Throwable) {
                            try {
                                file.delete()
                            } catch (_: Throwable) {
                            }
                            throw t
                        }
                        "Đã lưu ảnh mã QR: ${file.name}"
                    }
                }
            }
        }
    }
}
