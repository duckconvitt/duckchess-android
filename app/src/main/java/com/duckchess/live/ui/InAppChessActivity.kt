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
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.duckchess.live.R
import com.duckchess.live.chess.GameStateTracker
import com.duckchess.live.config.SettingsListener
import com.duckchess.live.config.SettingsStore
import com.duckchess.live.engine.StockfishUciEngine
import com.duckchess.live.model.EvalScore
import com.duckchess.live.model.LiveSettings
import com.duckchess.live.model.LiveStateRepository
import com.duckchess.live.model.LiveStatusSnapshot
import com.duckchess.live.model.MoveSuggestion
import com.duckchess.live.model.NormalizedRect
import com.duckchess.live.overlay.BoardOverlayView
import com.duckchess.live.overlay.FloatingHudView
import com.duckchess.live.service.LiveAnalyzerService
import com.duckchess.live.service.LiveChessSession
import com.duckchess.live.vision.BoardDetector
import com.duckchess.live.vision.DuckVisionEngine
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * In-App Live Chess Workspace (Chess.com / Lichess / Custom URL):
 * - Captures chessWebView directly in-process with ZERO MediaProjection permission
 *   and ZERO FLAG_SECURE black-out on Android 7.0 – 15+.
 * - Uses shared LiveChessSession for Multi-PV, Blunder Alerts, Move History & Opening Book.
 */
class InAppChessActivity : AppCompatActivity(), SettingsListener {
    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var settingsStore: SettingsStore
    private lateinit var stockfish: StockfishUciEngine
    private lateinit var vision: DuckVisionEngine
    private val gameTracker = GameStateTracker()
    private lateinit var session: LiveChessSession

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

    private val captureTickRunnable = object : Runnable {
        override fun run() {
            if (!activityResumed) return
            var nextDelay = 90L
            try {
                val idle = session.hasValidBoardSync &&
                    !pendingSync &&
                    !pendingScrollRelocate &&
                    !session.needsFollowUpCheck &&
                    (System.currentTimeMillis() - session.staticSinceMs) > 2000L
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

        if (LiveAnalyzerService.isRunning()) {
            startService(Intent(this, LiveAnalyzerService::class.java).apply {
                action = LiveAnalyzerService.ACTION_STOP
            })
        }

        stockfish = StockfishUciEngine(this)
        vision = DuckVisionEngine(File(filesDir, "theme_bank_v1.json"))
        session = LiveChessSession(
            settingsStore = settingsStore,
            stockfish = stockfish,
            vision = vision,
            gameTracker = gameTracker,
            callbacks = object : LiveChessSession.HostCallbacks {
                override fun onBoardRectChanged(norm: NormalizedRect?) {
                    boardOverlayView.setBoardNormRect(norm)
                    if (norm != null) {
                        boardOverlayView.setArrowsSuppressed(false)
                    }
                }

                override fun onDisplayUpdated(
                    suggestions: List<MoveSuggestion>,
                    evaluation: EvalScore?,
                    orientation: String
                ) {
                    val cfg = settingsStore.settings
                    boardOverlayView.updateDisplay(
                        suggestions = suggestions,
                        evaluation = evaluation,
                        orientation = orientation,
                        showArrows = cfg.showOverlayArrows,
                        showEvalBar = cfg.showOverlayEvalBar,
                        arrowOpacityPercent = cfg.arrowOpacityPercent,
                        showReplyArrow = cfg.showReplyArrow
                    )
                }

                override fun onRenderHud(snapshot: LiveStatusSnapshot) {
                    floatingHudView.render(snapshot)
                }

                override fun onAvoidBoardOverlap(norm: NormalizedRect) {
                    floatingHudView.avoidBoardOverlap(norm, workspaceContainer.height)
                }

                override fun onTriggerDelayedSync(delayMs: Long) {
                    pendingSync = true
                }
            }
        )

        val thread = HandlerThread("duckchess-inapp-vision").apply { start() }
        visionThread = thread
        visionHandler = Handler(thread.looper)

        val rootView = buildRootLayout()
        ViewCompat.setOnApplyWindowInsetsListener(rootView) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        setContentView(rootView)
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
                statusMessage = if (session.hasValidBoardSync) it.statusMessage else "Đang tự tìm bàn cờ trên trang web…"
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
                suggestions = session.currentSuggestions,
                evaluation = snap.analysis?.evaluation,
                orientation = snap.orientation,
                showArrows = settings.showOverlayArrows,
                showEvalBar = settings.showOverlayEvalBar,
                arrowOpacityPercent = settings.arrowOpacityPercent,
                showReplyArrow = settings.showReplyArrow
            )
            floatingHudView.render(snap)
            refreshTopSitePills(settings.inAppChessUrl)
        }
        if (session.hasValidBoardSync && gameTracker.position.toFen() == LiveStateRepository.current.fen) {
            session.runEngineForCurrentPosition()
        }
    }

    private fun buildRootLayout(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0F120D"))
        }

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

        chessComPill = makeSitePill("Chess.com") { loadChessUrl(URL_CHESS_COM) }
        lichessPill = makeSitePill("Lichess") { loadChessUrl(URL_LICHESS) }
        customUrlPill = makeSitePill("🔗 URL") { openCustomUrlDialog() }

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

        loadProgressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            visibility = View.GONE
        }
        root.addView(loadProgressBar, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            dp(3)
        ))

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
            val rawUa = userAgentString ?: ""
            if (rawUa.contains("; wv")) {
                userAgentString = rawUa.replace("; wv", "")
            }
        }

        wv.setOnScrollChangeListener { _, _, _, _, _ ->
            if (session.hasValidBoardSync && session.currentSuggestions.isNotEmpty()) {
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
                return scheme != "http" && scheme != "https"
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

        session.hasValidBoardSync = false
        session.detectedNormRect = null
        session.currentSuggestions = emptyList()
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
        session.resetTrackingCache()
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

        if (pendingScrollRelocate && session.hasValidBoardSync && !pendingSync) {
            pendingScrollRelocate = false
            val relocated = BoardDetector.locateBoard(pixels, w, h)
            if (relocated != null && relocated.size >= 80) {
                val norm = NormalizedRect(
                    relocated.left.toFloat() / w,
                    relocated.top.toFloat() / h,
                    (relocated.left + relocated.size).toFloat() / w,
                    (relocated.top + relocated.size).toFloat() / h
                )
                session.detectedNormRect = norm
                session.lastEvaluatedThumb = session.extractBoardThumb48(pixels, w, h, norm)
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
            session.handleSyncPixels(pixels, w, h, isManualUserSync = isManual, isOverlayMode = false)
            session.staticSinceMs = now
            return
        }

        if (!session.hasValidBoardSync || session.detectedNormRect == null) {
            if (now - session.lastAutoProbeMs >= 650L) {
                session.lastAutoProbeMs = now
                val probe = BoardDetector.locateBoard(pixels, w, h)
                if (probe != null && probe.size >= 80) {
                    session.handleSyncPixels(pixels, w, h, isManualUserSync = false, isOverlayMode = false)
                    session.staticSinceMs = now
                }
            }
            return
        }

        val norm = session.detectedNormRect ?: return
        val curThumb = session.extractBoardThumb48(pixels, w, h, norm) ?: return
        val prevFrame = session.prevFrameThumb
        val frameMotion = if (prevFrame != null) session.maxSquareDiff48(prevFrame, curThumb) else 0f
        session.prevFrameThumb = curThumb

        if (frameMotion > 4.0f) {
            session.staticSinceMs = now
            return
        }

        val prevEval = session.lastEvaluatedThumb
        val deltaFromEvaluated = if (prevEval != null) session.maxSquareDiff48(prevEval, curThumb) else 999f
        val heartbeatDue = session.currentSuggestions.isEmpty() && (now - session.lastHeartbeatMs) >= 650L

        if (deltaFromEvaluated > 2.2f || session.needsFollowUpCheck || heartbeatDue) {
            session.handleLivePixels(pixels, w, h, norm, curThumb, now, isOverlayMode = false)
        }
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
