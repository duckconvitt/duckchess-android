package com.duckchess.live.ui

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.duckchess.live.R
import com.duckchess.live.chess.ChessPosition
import com.duckchess.live.chess.GameStateTracker
import com.duckchess.live.chess.OpeningBook
import com.duckchess.live.config.SettingsListener
import com.duckchess.live.config.SettingsStore
import com.duckchess.live.engine.MoveQualityClassifier
import com.duckchess.live.engine.StockfishUciEngine
import com.duckchess.live.model.AnalysisSnapshot
import com.duckchess.live.model.LiveSettings
import com.duckchess.live.model.LiveStateRepository
import com.duckchess.live.model.MoveCategory
import com.duckchess.live.model.MoveSuggestion
import com.duckchess.live.model.NormalizedRect
import com.duckchess.live.overlay.BoardOverlayView
import com.duckchess.live.overlay.FloatingHudView
import com.duckchess.live.service.LiveAnalyzerService
import com.duckchess.live.vision.BoardDetector
import com.duckchess.live.vision.DuckVisionEngine
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * In-App Live Chess Workspace (Chess.com / Lichess / Custom URL):
 * - Captures chessWebView directly in-process with ZERO MediaProjection permission
 *   and ZERO FLAG_SECURE black-out on Android 7.0 – 15+.
 * - Renders BoardOverlayView (click-through arrows + Adaptive Eval Bar) & draggable
 *   FloatingHudView directly over the live web board without polluting vision frames.
 */
class InAppChessActivity : AppCompatActivity(), SettingsListener {
    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var settingsStore: SettingsStore
    private lateinit var stockfish: StockfishUciEngine
    private lateinit var vision: DuckVisionEngine
    private val gameTracker = GameStateTracker()

    private lateinit var workspaceContainer: FrameLayout
    private lateinit var chessWebView: WebView
    private lateinit var boardOverlayView: BoardOverlayView
    private lateinit var floatingHudView: FloatingHudView
    private lateinit var loadProgressBar: ProgressBar
    private lateinit var errorBanner: LinearLayout
    private lateinit var errorLabel: TextView
    private lateinit var chessComPill: TextView
    private lateinit var lichessPill: TextView
    private lateinit var customUrlPill: TextView

    private var visionThread: HandlerThread? = null
    private var visionHandler: Handler? = null
    private val visionBusy = AtomicBoolean(false)

    private var uiCaptureBitmap: Bitmap? = null
    private var uiCaptureCanvas: Canvas? = null
    private var transferPixels: IntArray = IntArray(0)
    private var capW = 0
    private var capH = 0

    @Volatile
    private var activityResumed = false

    @Volatile
    private var pendingSync = true

    @Volatile
    private var pendingManualSync = false

    @Volatile
    private var pendingScrollRelocate = false

    @Volatile
    private var hasValidBoardSync = false

    @Volatile
    private var detectedNormRect: NormalizedRect? = null

    @Volatile
    private var currentSuggestions: List<MoveSuggestion> = emptyList()

    private var prevFrameThumb: IntArray? = null
    private var lastEvaluatedThumb: IntArray? = null
    private var pendingConfirmFen: String? = null
    private var needsFollowUpCheck = false
    private var consecutiveRejectedFrames = 0
    private var staticSinceMs = 0L
    private var lastAutoProbeMs = 0L
    private var lastHeartbeatMs = 0L

    private val captureTickRunnable = object : Runnable {
        override fun run() {
            if (!activityResumed) return
            var nextDelay = 90L
            try {
                val idle = hasValidBoardSync &&
                    !pendingSync &&
                    !pendingScrollRelocate &&
                    !needsFollowUpCheck &&
                    (System.currentTimeMillis() - staticSinceMs) > 2000L
                if (idle) nextDelay = 165L
                captureAndDispatchFrame()
            } catch (_: Throwable) {
            } finally {
                if (activityResumed) {
                    mainHandler.postDelayed(this, nextDelay)
                }
            }
        }
    }

    private val scrollSettledRunnable = Runnable {
        pendingScrollRelocate = true
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settingsStore = SettingsStore.get(this)

        // Stop external overlay service if active so two HUDs/engines never overlap
        if (LiveAnalyzerService.isRunning()) {
            startService(Intent(this, LiveAnalyzerService::class.java).apply {
                action = LiveAnalyzerService.ACTION_STOP
            })
        }

        stockfish = StockfishUciEngine(this)
        vision = DuckVisionEngine(File(filesDir, "theme_bank_v1.json"))

        val thread = HandlerThread("duckchess-inapp-vision").apply { start() }
        visionThread = thread
        visionHandler = Handler(thread.looper)

        setContentView(buildRootLayout())
        settingsStore.addListener(this)

        val initialUrl = intent?.getStringExtra(EXTRA_INITIAL_URL)
            ?.takeIf { it.isNotBlank() }
            ?: settingsStore.settings.inAppChessUrl
        loadChessUrl(initialUrl)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val nextUrl = intent.getStringExtra(EXTRA_INITIAL_URL)?.takeIf { it.isNotBlank() }
        if (nextUrl != null) {
            loadChessUrl(nextUrl)
        }
    }

    override fun onResume() {
        super.onResume()
        activityResumed = true
        chessWebView.onResume()
        LiveStateRepository.update {
            it.copy(
                inAppModeActive = true,
                isProtectedBlackFrame = false,
                learnedThemeCount = vision.learnedThemeCount,
                statusMessage = if (hasValidBoardSync) it.statusMessage else "Đang tự tìm bàn cờ trên trang web…"
            )
        }
        floatingHudView.render(LiveStateRepository.current)
        mainHandler.removeCallbacks(captureTickRunnable)
        mainHandler.postDelayed(captureTickRunnable, 120L)
    }

    override fun onPause() {
        activityResumed = false
        mainHandler.removeCallbacks(captureTickRunnable)
        try {
            CookieManager.getInstance().flush()
        } catch (_: Throwable) {
        }
        chessWebView.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        activityResumed = false
        mainHandler.removeCallbacksAndMessages(null)
        settingsStore.removeListener(this)
        visionThread?.quitSafely()
        visionThread = null
        visionHandler = null
        stockfish.shutdown()
        uiCaptureBitmap?.let { if (!it.isRecycled) it.recycle() }
        uiCaptureBitmap = null
        uiCaptureCanvas = null
        try {
            workspaceContainer.removeView(chessWebView)
            chessWebView.stopLoading()
            chessWebView.destroy()
        } catch (_: Throwable) {
        }
        LiveStateRepository.update {
            it.copy(
                inAppModeActive = false,
                statusMessage = "Đã đóng chế độ Web Cờ trong app"
            )
        }
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (this::chessWebView.isInitialized && chessWebView.canGoBack()) {
            chessWebView.goBack()
        } else {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }

    override fun onSettingsChanged(settings: LiveSettings) {
        mainHandler.post {
            val snap = LiveStateRepository.current
            boardOverlayView.updateDisplay(
                suggestions = currentSuggestions,
                evaluation = snap.analysis?.evaluation,
                orientation = snap.orientation,
                showArrows = settings.showOverlayArrows,
                showEvalBar = settings.showOverlayEvalBar,
                arrowOpacityPercent = settings.arrowOpacityPercent
            )
            floatingHudView.render(snap)
            refreshTopSitePills(settings.inAppChessUrl)
        }
        if (hasValidBoardSync && gameTracker.position.toFen() == LiveStateRepository.current.fen) {
            runEngineForCurrentPosition()
        }
    }

    private fun buildRootLayout(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0F120D"))
        }

        // 1. Compact Top Navigation Bar
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#141911"))
            setPadding(dp(8), dp(5), dp(8), dp(5))
        }

        val backBtn = TextView(this).apply {
            text = "←"
            textSize = 16f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#E8EBE2"))
            gravity = Gravity.CENTER
            background = pillBg(active = false)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            setOnClickListener { finish() }
        }
        topBar.addView(backBtn, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            dp(30)
        ).apply { marginEnd = dp(6) })

        val logo = ImageView(this).apply {
            setImageResource(R.drawable.duckchess_logo)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        topBar.addView(logo, LinearLayout.LayoutParams(dp(26), dp(26)).apply { marginEnd = dp(6) })

        val title = TextView(this).apply {
            text = "Web Cờ"
            setTextColor(Color.parseColor("#D9FF61"))
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
        }
        topBar.addView(title, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        chessComPill = makeSitePill("Chess.com") {
            loadChessUrl(URL_CHESS_COM)
        }
        lichessPill = makeSitePill("Lichess") {
            loadChessUrl(URL_LICHESS)
        }
        customUrlPill = makeSitePill("🔗 URL") {
            openCustomUrlDialog()
        }

        topBar.addView(chessComPill, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, dp(30)
        ).apply { marginEnd = dp(5) })
        topBar.addView(lichessPill, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, dp(30)
        ).apply { marginEnd = dp(5) })
        topBar.addView(customUrlPill, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, dp(30)
        ))
        root.addView(topBar, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            dp(42)
        ))

        // 2. Thin Loading Progress Bar (Loading State)
        loadProgressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            visibility = View.GONE
        }
        root.addView(loadProgressBar, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            dp(3)
        ))

        // 3. Workspace Container: WebView + Click-Through BoardOverlayView + Draggable FloatingHudView
        workspaceContainer = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#0F120D"))
        }

        chessWebView = createConfiguredWebView()
        workspaceContainer.addView(
            chessWebView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        boardOverlayView = BoardOverlayView(this).apply {
            useLocalContainerBounds = true
            isClickable = false
            isFocusable = false
            isLongClickable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        workspaceContainer.addView(
            boardOverlayView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        // Error State Banner (Recoverable Network Error UX)
        errorBanner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#2A1717"))
                cornerRadius = dp(10).toFloat()
                setStroke(dp(1), Color.parseColor("#FF6B6B"))
            }
        }
        errorLabel = TextView(this).apply {
            text = "Không tải được trang cờ — kiểm tra kết nối mạng"
            setTextColor(Color.parseColor("#FFD2CE"))
            textSize = 11.5f
        }
        val retryBtn = Button(this).apply {
            text = "Thử lại"
            textSize = 11f
            setTextColor(Color.parseColor("#0F120D"))
            setTypeface(null, Typeface.BOLD)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#D9FF61"))
                cornerRadius = dp(7).toFloat()
            }
            setPadding(dp(10), 0, dp(10), 0)
            setOnClickListener {
                errorBanner.visibility = View.GONE
                chessWebView.reload()
            }
        }
        errorBanner.addView(errorLabel, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = dp(8)
        })
        errorBanner.addView(retryBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(30)))
        workspaceContainer.addView(
            errorBanner,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            ).apply {
                setMargins(dp(12), dp(12), dp(12), dp(14))
            }
        )

        floatingHudView = FloatingHudView(
            context = this,
            windowManager = null,
            windowLayoutParams = null,
            settingsStore = settingsStore,
            callbacks = object : FloatingHudView.Callbacks {
                override fun onSyncClicked() {
                    requestManualSync()
                }

                override fun onStopClicked() {
                    finish()
                }
            }
        )
        workspaceContainer.addView(
            floatingHudView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.START
            ).apply {
                leftMargin = dp(10)
                topMargin = dp(8)
            }
        )

        root.addView(workspaceContainer, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            0,
            1f
        ))
        return root
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createConfiguredWebView(): WebView {
        val wv = WebView(this)
        val cookieMgr = CookieManager.getInstance()
        cookieMgr.setAcceptCookie(true)
        cookieMgr.setAcceptThirdPartyCookies(wv, true)

        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            loadsImagesAutomatically = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            useWideViewPort = true
            loadWithOverviewMode = true
            setSupportMultipleWindows(false)
            // Strip "; wv" token so Chess.com / Lichess / OAuth serve standard mobile Chrome UX
            val rawUa = userAgentString ?: ""
            if (rawUa.contains("; wv")) {
                userAgentString = rawUa.replace("; wv", "")
            }
        }

        wv.setOnScrollChangeListener { _, _, _, _, _ ->
            if (hasValidBoardSync && currentSuggestions.isNotEmpty()) {
                boardOverlayView.setArrowsSuppressed(true)
            }
            mainHandler.removeCallbacks(scrollSettledRunnable)
            mainHandler.postDelayed(scrollSettledRunnable, 110L)
        }

        wv.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                loadProgressBar.progress = newProgress
                loadProgressBar.visibility = if (newProgress in 1..99) View.VISIBLE else View.GONE
            }
        }

        wv.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val uri = request?.url ?: return false
                val scheme = uri.scheme?.lowercase() ?: return false
                if (scheme == "http" || scheme == "https") {
                    return false
                }
                // Ignore market:// or chesscom:// app-redirect deep links so user stays inside Web Cờ!
                return true
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                errorBanner.visibility = View.GONE
                if (!url.isNullOrBlank() && (url.startsWith("http://") || url.startsWith("https://"))) {
                    refreshTopSitePills(url)
                }
                pendingSync = true
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                super.onReceivedError(view, request, error)
                if (request?.isForMainFrame == true) {
                    errorBanner.visibility = View.VISIBLE
                }
            }

            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    // Prevent app crash on low-memory renderer eviction; reload cleanly
                    if (!isFinishing && !isDestroyed) {
                        recreate()
                    }
                    return true
                }
                return super.onRenderProcessGone(view, detail)
            }
        }
        return wv
    }

    private fun loadChessUrl(rawUrl: String) {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return
        val normalized = if (trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)
        ) {
            trimmed
        } else {
            "https://$trimmed"
        }
        val parsed = Uri.parse(normalized)
        val scheme = parsed.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") return

        errorBanner.visibility = View.GONE
        settingsStore.update { it.copy(inAppChessUrl = normalized) }
        refreshTopSitePills(normalized)

        hasValidBoardSync = false
        detectedNormRect = null
        currentSuggestions = emptyList()
        resetLiveTrackingCache()
        pendingSync = true
        boardOverlayView.setBoardNormRect(null)
        chessWebView.loadUrl(normalized)
    }

    private fun openCustomUrlDialog() {
        val input = EditText(this).apply {
            setText(settingsStore.settings.inAppChessUrl)
            setSelection(text.length)
            hint = "https://www.chess.com/play/online"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = EditorInfo.IME_ACTION_GO
            setTextColor(Color.parseColor("#F2F4EB"))
            setHintTextColor(Color.parseColor("#76826C"))
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        val wrap = FrameLayout(this).apply {
            setPadding(dp(16), dp(10), dp(16), dp(4))
            addView(input)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("🌐 Nhập địa chỉ trang cờ")
            .setView(wrap)
            .setPositiveButton("Mở") { _, _ ->
                loadChessUrl(input.text?.toString().orEmpty())
            }
            .setNegativeButton("Huỷ", null)
            .create()

        input.setOnEditorActionListener { _, actionId, event ->
            val isEnter = actionId == EditorInfo.IME_ACTION_GO ||
                actionId == EditorInfo.IME_ACTION_DONE ||
                (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
            if (isEnter) {
                loadChessUrl(input.text?.toString().orEmpty())
                dialog.dismiss()
                true
            } else {
                false
            }
        }
        dialog.show()
    }

    private fun requestManualSync() {
        pendingManualSync = true
        pendingSync = true
    }

    private fun resetLiveTrackingCache() {
        prevFrameThumb = null
        lastEvaluatedThumb = null
        pendingConfirmFen = null
        needsFollowUpCheck = false
        consecutiveRejectedFrames = 0
        mainHandler.post {
            if (this::boardOverlayView.isInitialized) {
                boardOverlayView.setArrowsSuppressed(false)
            }
        }
    }

    private fun captureAndDispatchFrame() {
        if (!activityResumed || visionBusy.get()) return
        val vw = chessWebView.width
        val vh = chessWebView.height
        if (vw < 160 || vh < 160) return

        val targetW = min(512, max(384, vw / 2))
        val targetH = ((targetW.toFloat() * vh) / vw).roundToInt().coerceAtLeast(240)

        var bmp = uiCaptureBitmap
        var canvas = uiCaptureCanvas
        if (bmp == null || bmp.isRecycled || bmp.width != targetW || bmp.height != targetH || canvas == null) {
            bmp?.let { if (!it.isRecycled) it.recycle() }
            bmp = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
            canvas = Canvas(bmp)
            uiCaptureBitmap = bmp
            uiCaptureCanvas = canvas
            transferPixels = IntArray(targetW * targetH)
            capW = targetW
            capH = targetH
        }

        canvas.drawColor(Color.BLACK)
        canvas.save()
        canvas.scale(targetW.toFloat() / vw.toFloat(), targetH.toFloat() / vh.toFloat())
        canvas.translate(-chessWebView.scrollX.toFloat(), -chessWebView.scrollY.toFloat())
        chessWebView.draw(canvas)
        canvas.restore()

        val frameW = capW
        val frameH = capH
        val buf = transferPixels
        if (buf.size < frameW * frameH) return
        bmp.getPixels(buf, 0, frameW, 0, 0, frameW, frameH)

        val workerCopy = buf.copyOf()
        if (!visionBusy.compareAndSet(false, true)) return

        visionHandler?.post {
            try {
                processCapturedPixels(workerCopy, frameW, frameH)
            } catch (_: Throwable) {
            } finally {
                visionBusy.set(false)
            }
        }
    }

    private fun processCapturedPixels(pixels: IntArray, w: Int, h: Int) {
        val now = System.currentTimeMillis()

        if (pendingScrollRelocate && hasValidBoardSync && !pendingSync) {
            pendingScrollRelocate = false
            val relocated = BoardDetector.locateBoard(pixels, w, h)
            if (relocated != null && relocated.size >= 80) {
                val norm = NormalizedRect(
                    relocated.left.toFloat() / w,
                    relocated.top.toFloat() / h,
                    (relocated.left + relocated.size).toFloat() / w,
                    (relocated.top + relocated.size).toFloat() / h
                )
                detectedNormRect = norm
                lastEvaluatedThumb = extractBoardThumb48(pixels, w, h, norm)
                mainHandler.post {
                    boardOverlayView.setBoardNormRect(norm)
                    boardOverlayView.setArrowsSuppressed(false)
                    floatingHudView.avoidBoardOverlap(norm, workspaceContainer.height)
                }
                return
            } else {
                mainHandler.post { boardOverlayView.setArrowsSuppressed(false) }
            }
        }

        if (pendingSync) {
            val isManual = pendingManualSync
            pendingSync = false
            pendingManualSync = false
            handleSyncPixels(pixels, w, h, isManualUserSync = isManual)
            staticSinceMs = now
            return
        }

        if (!hasValidBoardSync || detectedNormRect == null) {
            if (now - lastAutoProbeMs >= 650L) {
                lastAutoProbeMs = now
                val probe = BoardDetector.locateBoard(pixels, w, h)
                if (probe != null && probe.size >= 80) {
                    handleSyncPixels(pixels, w, h, isManualUserSync = false)
                    staticSinceMs = now
                }
            }
            return
        }

        val norm = detectedNormRect ?: return
        val curThumb = extractBoardThumb48(pixels, w, h, norm) ?: return
        val prevFrame = prevFrameThumb
        val frameMotion = if (prevFrame != null) maxSquareDiff48(prevFrame, curThumb) else 0f
        prevFrameThumb = curThumb

        if (frameMotion > 4.0f) {
            staticSinceMs = now
            return
        }

        val prevEval = lastEvaluatedThumb
        val deltaFromEvaluated = if (prevEval != null) maxSquareDiff48(prevEval, curThumb) else 999f
        val heartbeatDue = currentSuggestions.isEmpty() && (now - lastHeartbeatMs) >= 650L

        if (deltaFromEvaluated > 2.2f || needsFollowUpCheck || heartbeatDue) {
            handleLivePixels(pixels, w, h, norm, curThumb, now)
        }
    }

    private fun handleSyncPixels(pixels: IntArray, w: Int, h: Int, isManualUserSync: Boolean) {
        val prevBoardFen = gameTracker.position.boardFen()
        val prevWhiteToMove = gameTracker.position.whiteToMove
        val wasSynced = hasValidBoardSync

        resetLiveTrackingCache()
        val detected = BoardDetector.locateBoard(pixels, w, h)
        if (detected == null || detected.size < 80) {
            hasValidBoardSync = false
            detectedNormRect = null
            mainHandler.post {
                boardOverlayView.setBoardNormRect(null)
                LiveStateRepository.update {
                    it.copy(
                        boardNormRect = null,
                        statusMessage = "Đang tự tìm bàn cờ — hãy mở ván cờ trên trang web…"
                    )
                }
                floatingHudView.render(LiveStateRepository.current)
            }
            return
        }

        val norm = NormalizedRect(
            detected.left.toFloat() / w,
            detected.top.toFloat() / h,
            (detected.left + detected.size).toFloat() / w,
            (detected.top + detected.size).toFloat() / h
        )
        detectedNormRect = norm

        val canonical = vision.cropAndCanonicalize(pixels, w, h, detected.left, detected.top, detected.size)
        val opening = vision.inferOpeningPosition(canonical, maxPlies = 5, arrowMask = null)

        if (opening != null) {
            val pos = ChessPosition.fromFen(opening.fen) ?: ChessPosition.start()
            vision.calibrate(canonical, pos.boardFen(), opening.orientation, arrowMask = null)
            gameTracker.reset(pos, opening.movesUci.lastOrNull())
            hasValidBoardSync = true
            lastEvaluatedThumb = extractBoardThumb48(pixels, w, h, norm)
            val statusMsg = if (opening.movesUci.isEmpty()) {
                "Đã đồng bộ bàn đầu · Tự học bộ cờ"
            } else {
                "Đã đồng bộ (${opening.movesUci.size} nước đầu) · Tự học bộ cờ"
            }
            publishPositionUpdate(norm, statusMsg)
            runEngineForCurrentPosition()
            return
        }

        vision.selectBestTheme(canonical, arrowMask = null, keepOrientation = false)
        var rec = vision.recognize(canonical, arrowMask = null)
        val reconciled = gameTracker.reconcilePiecePlacement(
            observedBoardFen = rec.boardFen,
            highlightedSquares = rec.highlightedPair,
            singleHighlightSquare = rec.singleHighlightSquare,
            observedWhiteMask = rec.whiteBitboard,
            observedBlackMask = rec.blackBitboard,
            maxSquareMismatches = 1,
            maxPlies = 4,
            allowFuzzyOrMultiPlyCommit = true
        )

        val needFullResync = if (isManualUserSync) {
            reconciled.outcome != GameStateTracker.Outcome.ADVANCED
        } else {
            if (reconciled.outcome == GameStateTracker.Outcome.UNCHANGED) {
                gameTracker.correctTurnFromHighlight(rec.highlightedPair)
                false
            } else {
                reconciled.outcome != GameStateTracker.Outcome.ADVANCED
            }
        }

        if (!needFullResync) {
            gameTracker.correctTurnFromHighlight(rec.highlightedPair)
        } else {
            var inferredTurn = resolveSyncTurn(
                boardFen = rec.boardFen,
                hl = rec.highlightedPair,
                isManualUserSync = isManualUserSync,
                prevBoardFen = prevBoardFen,
                prevWhiteToMove = prevWhiteToMove,
                wasSynced = wasSynced
            )
            var lm = inferGeometricHighlightMoveUci(rec.boardFen, rec.highlightedPair)
            var synced = gameTracker.resyncPiecePlacement(rec.boardFen, inferredTurn, lm)

            if (!synced) {
                val altOri = if (vision.orientation == "white") "black" else "white"
                vision.orientation = altOri
                rec = vision.recognize(canonical, arrowMask = null)
                inferredTurn = resolveSyncTurn(
                    boardFen = rec.boardFen,
                    hl = rec.highlightedPair,
                    isManualUserSync = isManualUserSync,
                    prevBoardFen = prevBoardFen,
                    prevWhiteToMove = prevWhiteToMove,
                    wasSynced = wasSynced
                )
                lm = inferGeometricHighlightMoveUci(rec.boardFen, rec.highlightedPair)
                synced = gameTracker.resyncPiecePlacement(rec.boardFen, inferredTurn, lm)
            }

            if (!synced) {
                hasValidBoardSync = false
                mainHandler.post {
                    LiveStateRepository.update {
                        it.copy(
                            boardNormRect = norm,
                            learnedThemeCount = vision.learnedThemeCount,
                            statusMessage = "Chưa rõ thế cờ — hãy mở bàn cờ rõ nét và bấm ↻"
                        )
                    }
                    boardOverlayView.setBoardNormRect(norm)
                    floatingHudView.render(LiveStateRepository.current)
                }
                return
            }
        }

        hasValidBoardSync = true
        lastEvaluatedThumb = extractBoardThumb48(pixels, w, h, norm)
        val syncLabel = if (isManualUserSync) {
            "Đã đồng bộ lại (${if (gameTracker.position.whiteToMove) "Lượt Trắng" else "Lượt Đen"})"
        } else {
            "Đã tự đồng bộ giữa ván"
        }
        publishPositionUpdate(norm, syncLabel)
        runEngineForCurrentPosition()
    }

    private fun handleLivePixels(
        pixels: IntArray,
        w: Int,
        h: Int,
        norm: NormalizedRect,
        curThumb: IntArray,
        nowMs: Long
    ) {
        lastHeartbeatMs = nowMs
        val left = (norm.left * w).roundToInt().coerceIn(0, w - 1)
        val top = (norm.top * h).roundToInt().coerceIn(0, h - 1)
        val size = min(
            (norm.width() * w).roundToInt(),
            (norm.height() * h).roundToInt()
        ).coerceAtLeast(1)
        if (size < 64) return

        val canonical = vision.cropAndCanonicalize(pixels, w, h, left, top, size)
        // Overlays are never drawn into chessWebView's Canvas, so arrowMask is always null!
        val rec = vision.recognize(canonical, arrowMask = null)

        val obsCount = java.lang.Long.bitCount(rec.occupiedBitboard)
        val curCount = java.lang.Long.bitCount(gameTracker.position.occupiedBitboard)
        if (obsCount == 32 && curCount <= 29) {
            pendingSync = true
            return
        }

        val secondConfirmReady = (pendingConfirmFen != null && pendingConfirmFen == rec.boardFen)
        var res = gameTracker.reconcilePiecePlacement(
            observedBoardFen = rec.boardFen,
            highlightedSquares = rec.highlightedPair,
            singleHighlightSquare = rec.singleHighlightSquare,
            observedWhiteMask = rec.whiteBitboard,
            observedBlackMask = rec.blackBitboard,
            maxSquareMismatches = 1,
            maxPlies = 4,
            allowFuzzyOrMultiPlyCommit = secondConfirmReady
        )

        if (res.outcome == GameStateTracker.Outcome.HOLDING_PIECE ||
            res.outcome == GameStateTracker.Outcome.PREMOVE_QUEUED
        ) {
            pendingConfirmFen = null
            needsFollowUpCheck = false
            consecutiveRejectedFrames = 0
            lastEvaluatedThumb = curThumb
            if (res.outcome == GameStateTracker.Outcome.PREMOVE_QUEUED) {
                mainHandler.post {
                    LiveStateRepository.update {
                        it.copy(statusMessage = "Đã đặt Premove · Chờ đối thủ đi")
                    }
                    floatingHudView.render(LiveStateRepository.current)
                }
            }
            return
        }

        if (res.outcome == GameStateTracker.Outcome.REJECTED && rec.occupiedBitboard != 0L) {
            res = gameTracker.reconcileOccupancyAndColors(
                whiteMask = rec.whiteBitboard,
                blackMask = rec.blackBitboard,
                highlightedSquares = rec.highlightedPair,
                singleHighlightSquare = rec.singleHighlightSquare,
                maxPlies = 4,
                maxMismatches = 1,
                allowFuzzyOrMultiPlyCommit = secondConfirmReady
            )
            if (res.outcome == GameStateTracker.Outcome.HOLDING_PIECE ||
                res.outcome == GameStateTracker.Outcome.PREMOVE_QUEUED
            ) {
                pendingConfirmFen = null
                needsFollowUpCheck = false
                consecutiveRejectedFrames = 0
                lastEvaluatedThumb = curThumb
                return
            }
        }

        if (res.outcome == GameStateTracker.Outcome.REJECTED && obsCount >= 28) {
            val possibleNewGame = vision.inferOpeningPosition(canonical, maxPlies = 5, arrowMask = null)
            if (possibleNewGame != null &&
                (possibleNewGame.orientation != vision.orientation || possibleNewGame.boardFen != gameTracker.position.boardFen())
            ) {
                val newPos = ChessPosition.fromFen(possibleNewGame.fen)
                if (newPos != null) {
                    vision.calibrate(canonical, newPos.boardFen(), possibleNewGame.orientation, arrowMask = null)
                    gameTracker.reset(newPos, possibleNewGame.movesUci.lastOrNull())
                    pendingConfirmFen = null
                    needsFollowUpCheck = false
                    consecutiveRejectedFrames = 0
                    lastEvaluatedThumb = curThumb
                    staticSinceMs = nowMs
                    publishPositionUpdate(
                        norm,
                        "Tự nhận ván mới (${if (possibleNewGame.orientation == "white") "Quân Trắng" else "Quân Đen"})"
                    )
                    runEngineForCurrentPosition()
                    return
                }
            }
        }

        when {
            res.needsSecondConfirmation -> {
                pendingConfirmFen = rec.boardFen
                needsFollowUpCheck = true
            }
            res.outcome == GameStateTracker.Outcome.UNCHANGED -> {
                pendingConfirmFen = null
                needsFollowUpCheck = false
                consecutiveRejectedFrames = 0
                lastEvaluatedThumb = curThumb
                if (gameTracker.correctTurnFromHighlight(rec.highlightedPair)) {
                    publishPositionUpdate(norm, "Đã tự chuẩn hoá lượt đi")
                    runEngineForCurrentPosition()
                }
            }
            res.outcome == GameStateTracker.Outcome.ADVANCED -> {
                pendingConfirmFen = null
                needsFollowUpCheck = false
                consecutiveRejectedFrames = 0
                lastEvaluatedThumb = curThumb
                staticSinceMs = nowMs
                publishPositionUpdate(norm, "Đã nhận ${res.lastMoveSan ?: res.lastMoveUci ?: ""}")
                runEngineForCurrentPosition()
            }
            else -> {
                pendingConfirmFen = null
                needsFollowUpCheck = true
                consecutiveRejectedFrames++
                val obsPos = ChessPosition.fromFen("${rec.boardFen} w - - 0 1")
                val isPlausible = obsPos != null &&
                    obsPos.isPlausiblePieceCounts() &&
                    (rec.occupiedBitboard == 0L || rec.occupiedBitboard == obsPos.occupiedBitboard)

                if (gameTracker.shouldAutoResync(rec.boardFen, isPlausible, nowMs) || consecutiveRejectedFrames >= 6) {
                    consecutiveRejectedFrames = 0
                    pendingSync = true
                }
            }
        }
    }

    private fun publishPositionUpdate(norm: NormalizedRect, statusMsg: String) {
        val pos = gameTracker.position
        val checkSq = if (pos.isInCheck(pos.whiteToMove)) {
            val k = pos.kingSquare(pos.whiteToMove)
            if (k >= 0) ChessPosition.squareName(k) else null
        } else null

        currentSuggestions = emptyList()

        mainHandler.post {
            boardOverlayView.setBoardNormRect(norm)
            boardOverlayView.setArrowsSuppressed(false)
            boardOverlayView.updateDisplay(
                suggestions = emptyList(),
                evaluation = LiveStateRepository.current.analysis?.evaluation,
                orientation = vision.orientation,
                showArrows = settingsStore.settings.showOverlayArrows,
                showEvalBar = settingsStore.settings.showOverlayEvalBar,
                arrowOpacityPercent = settingsStore.settings.arrowOpacityPercent
            )
            floatingHudView.avoidBoardOverlap(norm, workspaceContainer.height)
            LiveStateRepository.update {
                it.copy(
                    inAppModeActive = true,
                    isProtectedBlackFrame = false,
                    fen = pos.toFen(),
                    boardFen = pos.boardFen(),
                    orientation = vision.orientation,
                    whiteToMove = pos.whiteToMove,
                    fullmoveNumber = pos.fullmoveNumber,
                    lastMoveUci = gameTracker.lastMoveUci,
                    checkSquare = checkSq,
                    statusMessage = statusMsg,
                    learnedThemeCount = vision.learnedThemeCount,
                    boardNormRect = norm
                )
            }
            floatingHudView.render(LiveStateRepository.current)
        }
    }

    private fun runEngineForCurrentPosition() {
        val pos = gameTracker.position
        val expectedFen = pos.toFen()
        val cfg = settingsStore.settings
        val playerIsWhite = vision.orientation == "white"
        val isPlayerTurn = pos.whiteToMove == playerIsWhite

        val openingKey = if (pos.whiteToMove) cfg.whiteOpeningKey else cfg.blackOpeningKey
        val movetime = if (isPlayerTurn) cfg.movetimeMs else min(cfg.movetimeMs, 140)
        val multipv = if (isPlayerTurn) cfg.moveCount else 1

        stockfish.analyzeAsync(pos, movetime, multipv, cfg.elo) { rawSnap ->
            if (gameTracker.position.toFen() != expectedFen) return@analyzeAsync

            val finalSnap: AnalysisSnapshot = if (isPlayerTurn) {
                val withOpening = if (openingKey.isNotEmpty()) {
                    OpeningBook.applyOpeningPreference(pos, rawSnap.suggestions, openingKey)
                } else {
                    rawSnap.suggestions
                }
                val clipped = withOpening.take(cfg.moveCount)
                rawSnap.copy(
                    bestMove = clipped.firstOrNull()?.move ?: rawSnap.bestMove,
                    bestSan = clipped.firstOrNull()?.san ?: rawSnap.bestSan,
                    suggestions = clipped
                )
            } else {
                val premove = computeSmartPremove(pos, cfg.elo)
                val premoveList = if (premove != null) {
                    listOf(
                        MoveSuggestion(
                            move = premove.first,
                            san = premove.first,
                            category = MoveCategory.PREMOVE,
                            reason = premove.second
                        )
                    )
                } else emptyList()
                rawSnap.copy(
                    bestMove = premove?.first ?: "Chờ đối thủ",
                    bestSan = premove?.first ?: "Chờ đối thủ",
                    suggestions = premoveList,
                    isPremove = premove != null
                )
            }

            currentSuggestions = finalSnap.suggestions

            mainHandler.post {
                if (gameTracker.position.toFen() != expectedFen) return@post
                boardOverlayView.updateDisplay(
                    suggestions = finalSnap.suggestions,
                    evaluation = finalSnap.evaluation,
                    orientation = vision.orientation,
                    showArrows = cfg.showOverlayArrows,
                    showEvalBar = cfg.showOverlayEvalBar,
                    arrowOpacityPercent = cfg.arrowOpacityPercent
                )
                LiveStateRepository.update {
                    val topReason = finalSnap.suggestions.firstOrNull()?.reason.orEmpty()
                    val moveTxt = finalSnap.bestSan ?: finalSnap.bestMove ?: "-"
                    it.copy(
                        analysis = finalSnap,
                        statusMessage = if (isPlayerTurn) {
                            when {
                                topReason.contains("Alien Gambit") -> "$topReason: $moveTxt"
                                topReason == "Trong sách khai cuộc" -> "Sách khai cuộc: $moveTxt"
                                else -> "Gợi ý: $moveTxt"
                            }
                        } else if (finalSnap.isPremove) {
                            finalSnap.suggestions.firstOrNull()?.reason ?: "Premove sẵn sàng"
                        } else {
                            "Lượt đối thủ · Đang theo dõi"
                        }
                    )
                }
                floatingHudView.render(LiveStateRepository.current)
            }
        }
    }

    private fun computeSmartPremove(pos: ChessPosition, elo: Int?): Pair<String, String>? {
        val replies = pos.legalMoves()
        if (replies.size == 1) {
            val only = replies[0]
            val after = pos.applyMove(only)
            if (after.isGameOver()) return null
            val res = stockfish.analyzeSync(after, movetimeMs = 150, multipv = 1, elo = elo)
            val bm = res.bestMove ?: return null
            val mv = after.parseUciMove(bm) ?: return null
            return bm to "Premove ${after.toSan(mv)} · đối thủ chỉ có ${pos.toSan(only)}"
        }
        return MoveQualityClassifier.findMatingPremove(pos)
    }

    private fun inferGeometricHighlightMove(pos: ChessPosition, hl: Pair<Int, Int>?): Pair<String, Boolean>? {
        if (hl == null) return null
        val p1 = pos.pieceAt(hl.first)
        val p2 = pos.pieceAt(hl.second)
        if ((p1 == '.') == (p2 == '.')) return null
        val src = if (p1 == '.') hl.first else hl.second
        val dst = if (p1 == '.') hl.second else hl.first
        val movedPiece = pos.pieceAt(dst)
        if (!ChessPosition.matchesMoveGeometry(movedPiece, src, dst)) return null
        val uci = "${ChessPosition.squareName(src)}${ChessPosition.squareName(dst)}"
        val nextWhiteToMove = !movedPiece.isUpperCase()
        return uci to nextWhiteToMove
    }

    private fun inferGeometricHighlightMoveUci(boardFen: String, hl: Pair<Int, Int>?): String? {
        val pos = ChessPosition.fromFen("$boardFen w - - 0 1") ?: return null
        return inferGeometricHighlightMove(pos, hl)?.first
    }

    private fun resolveSyncTurn(
        boardFen: String,
        hl: Pair<Int, Int>?,
        isManualUserSync: Boolean,
        prevBoardFen: String,
        prevWhiteToMove: Boolean,
        wasSynced: Boolean
    ): Boolean {
        val pos = ChessPosition.fromFen("$boardFen w - - 0 1") ?: return true
        if (pos.isInCheck(true)) return true
        if (pos.isInCheck(false)) return false

        val playerIsWhite = vision.orientation == "white"
        val geoHl = inferGeometricHighlightMove(pos, hl)
        if (geoHl != null) {
            val hlNextTurn = geoHl.second
            if (isManualUserSync && wasSynced && boardFen == prevBoardFen &&
                prevWhiteToMove == hlNextTurn && prevWhiteToMove != playerIsWhite
            ) {
                return playerIsWhite
            }
            return hlNextTurn
        }
        return playerIsWhite
    }

    private fun extractBoardThumb48(pixels: IntArray, w: Int, h: Int, norm: NormalizedRect): IntArray? {
        val thumbSize = 48
        val left = (norm.left * w).roundToInt().coerceIn(0, w - 1)
        val top = (norm.top * h).roundToInt().coerceIn(0, h - 1)
        val right = (norm.right * w).roundToInt().coerceIn(1, w)
        val bottom = (norm.bottom * h).roundToInt().coerceIn(1, h)
        val rw = right - left
        val rh = bottom - top
        if (rw < 32 || rh < 32) return null

        val small = IntArray(thumbSize * thumbSize)
        val stepX = rw.toFloat() / thumbSize
        val stepY = rh.toFloat() / thumbSize
        for (y in 0 until thumbSize) {
            val py = (top + (y + 0.5f) * stepY).toInt().coerceIn(0, h - 1)
            val rowOff = py * w
            for (x in 0 until thumbSize) {
                val px = (left + (x + 0.5f) * stepX).toInt().coerceIn(0, w - 1)
                small[y * thumbSize + x] = pixels[rowOff + px]
            }
        }
        return small
    }

    private fun maxSquareDiff48(a: IntArray, b: IntArray): Float {
        var maxSq = 0f
        for (sr in 0 until 8) {
            val yBase = sr * 6
            for (sc in 0 until 8) {
                val xBase = sc * 6
                var sqSum = 0
                for (dy in 1..4) {
                    val rowOff = (yBase + dy) * 48 + xBase
                    for (dx in 1..4) {
                        val c1 = a[rowOff + dx]
                        val c2 = b[rowOff + dx]
                        sqSum += abs(((c1 shr 16) and 0xFF) - ((c2 shr 16) and 0xFF)) +
                            abs(((c1 shr 8) and 0xFF) - ((c2 shr 8) and 0xFF)) +
                            abs((c1 and 0xFF) - (c2 and 0xFF))
                    }
                }
                val sqMean = sqSum / 48f
                if (sqMean > maxSq) maxSq = sqMean
            }
        }
        return maxSq
    }

    private fun makeSitePill(label: String, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            textSize = 11.5f
            gravity = Gravity.CENTER
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#E8EBE2"))
            background = pillBg(active = false)
            setPadding(dp(10), dp(3), dp(10), dp(3))
            setOnClickListener { onClick() }
        }
    }

    private fun refreshTopSitePills(url: String) {
        if (!this::chessComPill.isInitialized) return
        val lower = url.lowercase()
        val isChessCom = lower.contains("chess.com")
        val isLichess = lower.contains("lichess.org")
        val isCustom = !isChessCom && !isLichess

        chessComPill.background = pillBg(isChessCom)
        chessComPill.setTextColor(Color.parseColor(if (isChessCom) "#D9FF61" else "#E8EBE2"))

        lichessPill.background = pillBg(isLichess)
        lichessPill.setTextColor(Color.parseColor(if (isLichess) "#D9FF61" else "#E8EBE2"))

        customUrlPill.background = pillBg(isCustom)
        customUrlPill.setTextColor(Color.parseColor(if (isCustom) "#D9FF61" else "#E8EBE2"))
    }

    private fun pillBg(active: Boolean): GradientDrawable {
        return GradientDrawable().apply {
            setColor(Color.parseColor(if (active) "#242F19" else "#1D2318"))
            cornerRadius = dp(8).toFloat()
            setStroke(dp(1), Color.parseColor(if (active) "#D9FF61" else "#34402B"))
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    companion object {
        const val EXTRA_INITIAL_URL = "extra_initial_url"
        const val URL_CHESS_COM = "https://www.chess.com/play/online"
        const val URL_LICHESS = "https://lichess.org/"

        fun launch(context: Context, initialUrl: String? = null, fromService: Boolean = false) {
            val intent = Intent(context, InAppChessActivity::class.java).apply {
                if (!initialUrl.isNullOrBlank()) {
                    putExtra(EXTRA_INITIAL_URL, initialUrl)
                }
                if (fromService) {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
            }
            context.startActivity(intent)
        }
    }
}
