package com.duckchess.live.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.app.ActivityManager
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.input.InputManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Message
import android.os.SystemClock
import android.provider.Settings
import android.text.InputType
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.HttpAuthHandler
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.SafeBrowsingResponse
import android.webkit.SslErrorHandler
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.net.http.SslError
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.browser.customtabs.CustomTabsIntent
import com.duckchess.live.R
import com.duckchess.live.audio.MoveSoundPlayer
import com.duckchess.live.chess.ChessPosition
import com.duckchess.live.chess.GameStateTracker
import com.duckchess.live.chess.OpeningBook
import com.duckchess.live.config.SettingsListener
import com.duckchess.live.config.SettingsStore
import com.duckchess.live.engine.MoveQualityClassifier
import com.duckchess.live.engine.StockfishUciEngine
import com.duckchess.live.media.CleanMediaExporter
import com.duckchess.live.media.GhostWebViewVideoRecorder
import com.duckchess.live.model.AnalysisSnapshot
import com.duckchess.live.model.EvalScore
import com.duckchess.live.model.EvalType
import com.duckchess.live.model.LiveSettings
import com.duckchess.live.model.LiveStateRepository
import com.duckchess.live.model.LiveStatusSnapshot
import com.duckchess.live.model.MoveCategory
import com.duckchess.live.model.MoveSuggestion
import com.duckchess.live.model.NormalizedRect
import com.duckchess.live.overlay.BoardOverlayView
import com.duckchess.live.overlay.FloatingHudView
import com.duckchess.live.security.UrlSecurityValidator
import com.duckchess.live.security.WebSessionCleaner
import com.duckchess.live.service.LiveAnalyzerService
import com.duckchess.live.vip.Android14LivestreamWarningModalView
import com.duckchess.live.vip.ApkVipContract
import com.duckchess.live.vip.ApkVipManager
import com.duckchess.live.vip.ApkVipState
import com.duckchess.live.vip.ApkVipTier
import com.duckchess.live.vip.VipPaywallModalView
import com.duckchess.live.vision.BoardDetector
import com.duckchess.live.vision.DuckVisionEngine
import java.io.ByteArrayInputStream
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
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

    private lateinit var rootLayout: LinearLayout
    private lateinit var topBarView: LinearLayout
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

    private lateinit var vipManager: ApkVipManager
    private lateinit var ghostVideoRecorder: GhostWebViewVideoRecorder
    private var activeVipModal: VipPaywallModalView? = null
    private var activeLiveWarningModal: Android14LivestreamWarningModalView? = null
    private var acceptedBelowAndroid14InSession: Boolean = false
    private var activeOAuthPopupContainer: LinearLayout? = null

    @Volatile
    private var activeOAuthPopupWebView: WebView? = null
    private var activeOAuthPopupHostLabel: TextView? = null
    private var popupAboutBlankTimeoutRunnable: Runnable? = null
    private var pendingOAuthPurgeRunnable: Runnable? = null
    private val observedOAuthHosts = LinkedHashSet<String>()
    private var lastVipEntitlementCheckElapsedMs: Long = 0L
    private var exitAfterVideoSaveInProgress: Boolean = false
    private var pendingAutoStartCleanVideo: Boolean = false
    private var pendingAutoStartLivestream: Boolean = false
    private var pendingStartLivestreamAfterOverlayGrant: Boolean = false

    @Volatile
    private var isLivestreamStealthActive: Boolean = false

    @Volatile
    private var isLivestreamOverlayHiddenByVolume: Boolean = false

    private var extOverlayWindowManager: WindowManager? = null
    private var extBoardOverlayView: BoardOverlayView? = null
    private var extFloatingHudView: FloatingHudView? = null
    private var extFloatingHudParams: WindowManager.LayoutParams? = null
    private val tmpWebViewLoc = IntArray(2)

    private val mediaExportExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "duckchess-inapp-export").apply { isDaemon = true }
    }
    private val vipStateListener: (ApkVipState) -> Unit = {
        mainHandler.post {
            if (!isFinishing && !isDestroyed) {
                enforceActiveVipEntitlementsMidSession()
                if (this::floatingHudView.isInitialized) {
                    renderAllFloatingHuds(LiveStateRepository.current)
                }
            }
        }
    }

    private var visionThread: HandlerThread? = null
    private var visionHandler: Handler? = null
    private val visionBusy = AtomicBoolean(false)
    private val engineReqGen = AtomicLong(0L)
    private val captureScrubGen = AtomicLong(0L)
    private var lastAppliedSettings: LiveSettings? = null

    private var uiCaptureBitmap: Bitmap? = null
    private var uiCaptureCanvas: Canvas? = null
    private var transferPixels: IntArray = IntArray(0)
    private var workerPixels: IntArray = IntArray(0)
    private val uiThumbScratch48: IntArray = IntArray(48 * 48)
    private var capW = 0
    private var capH = 0

    @Volatile
    private var captureMemoryDirty = true

    @Volatile
    private var isPasswordInputFocused = false

    @Volatile
    private var passwordSessionLatched = false

    @Volatile
    private var passwordLatchedInPopup = false

    @Volatile
    private var lastPasswordInteractionElapsedMs = 0L

    @Volatile
    private var passwordCooldownUntilElapsedMs = 0L

    @Volatile
    private var passwordLatchedOriginPath: String? = null

    @Volatile
    private var pendingMainFrameAuthNavigation = false

    @Volatile
    private var approvedCustomHost: String? = null

    @Volatile
    private var sawExternalOAuthInSession = false

    @Volatile
    private var pendingPersistSafeUrl: String? = null

    @Volatile
    private var lastSyncedRouteKey: String? = null

    private var mainFrameLoadFailed = false
    private var webViewDestroyed = false

    private data class SettledBaseline(
        val thumb: IntArray,
        val norm: NormalizedRect?
    )

    @Volatile
    private var settledBaseline: SettledBaseline? = null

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
    private var modalOccludedActive = false
    private val enableModalOcclusionPause = false

    @Volatile
    private var detectedNormRect: NormalizedRect? = null

    private var cachedDetectedRegion: BoardDetector.DetectedRegion? = null

    @Volatile
    private var currentSuggestions: List<MoveSuggestion> = emptyList()

    @Volatile
    private var prevFrameThumb: IntArray? = null

    @Volatile
    private var lastEvaluatedThumb: IntArray? = null

    @Volatile
    private var lastFailedProbeThumb: IntArray? = null
    private var pendingConfirmFen: String? = null
    private var holdingPieceSinceMs = 0L
    private var premoveQueuedSinceMs = 0L
    private var liveFrameVerifyCounter = 0

    @Volatile
    private var needsFollowUpCheck = false

    private var consecutiveRejectedFrames = 0
    private var staticSinceMs = 0L
    private var lastAutoProbeMs = 0L
    private var lastHeartbeatMs = 0L

    private val themeClearListener: () -> Unit = {
        val h = visionHandler
        if (h != null) {
            h.post {
                vision.clearThemeBank()
                LiveStateRepository.update { it.copy(learnedThemeCount = 0) }
            }
        } else {
            vision.clearThemeBank()
            LiveStateRepository.update { it.copy(learnedThemeCount = 0) }
        }
    }

    private val captureTickRunnable = object : Runnable {
        override fun run() {
            if (!activityResumed) return
            var nextDelay = 90L
            try {
                val nowElapsed = SystemClock.elapsedRealtime()
                if (nowElapsed - lastVipEntitlementCheckElapsedMs >= 2000L) {
                    lastVipEntitlementCheckElapsedMs = nowElapsed
                    enforceActiveVipEntitlementsMidSession()
                }
                val now = System.currentTimeMillis()
                nextDelay = when {
                    modalOccludedActive && !pendingSync && !pendingScrollRelocate -> 750L
                    hasValidBoardSync && !pendingSync && !pendingScrollRelocate && gameTracker.position.isGameOver() -> 380L
                    !hasValidBoardSync && !pendingSync && settledBaseline != null -> 380L
                    hasValidBoardSync &&
                        !pendingSync &&
                        !pendingScrollRelocate &&
                        !needsFollowUpCheck &&
                        (now - staticSinceMs) > 2000L -> 165L
                    else -> 90L
                }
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
        // Permanent FLAG_SECURE across InAppChessActivity's entire lifecycle:
        // blocks Recent Apps thumbnails & external screen recorders with zero IPC race,
        // while in-process chessWebView.draw(canvas) continues working normally.
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        applyNeutralChessTaskDescription()
        settingsStore = SettingsStore.get(this)
        if (settingsStore.isPendingOAuthCookiePurge()) {
            val pendingHosts = settingsStore.getPendingOAuthHosts()
            WebSessionCleaner.purgeExternalOAuthProviderCookiesOnly(pendingHosts)
            settingsStore.clearPendingOAuthCookiePurge()
        }

        // Stop external overlay service if active so two HUDs/engines never overlap
        if (LiveAnalyzerService.isRunning()) {
            startService(Intent(this, LiveAnalyzerService::class.java).apply {
                action = LiveAnalyzerService.ACTION_STOP
            })
        }

        stockfish = StockfishUciEngine(this)
        vision = DuckVisionEngine(File(filesDir, SettingsStore.THEME_BANK_FILENAME))
        vipManager = ApkVipManager.get(this)
        ghostVideoRecorder = GhostWebViewVideoRecorder(this)
        pendingAutoStartCleanVideo = intent?.getBooleanExtra(EXTRA_AUTO_START_CLEAN_VIDEO, false) == true
        pendingAutoStartLivestream = intent?.getBooleanExtra(EXTRA_AUTO_START_LIVESTREAM, false) == true

        val thread = HandlerThread("duckchess-inapp-vision").apply { start() }
        visionThread = thread
        visionHandler = Handler(thread.looper)

        LiveStateRepository.addThemeClearListener(themeClearListener)
        setContentView(buildRootLayout())
        applyWindowOverlayProtection(window)
        lastAppliedSettings = settingsStore.settings
        settingsStore.addListener(this)
        vipManager.addListener(vipStateListener)
        vipManager.refreshAsync(includeQr = false)

        val initialUrl = intent?.getStringExtra(EXTRA_INITIAL_URL)
            ?.takeIf { it.isNotBlank() }
            ?: settingsStore.settings.inAppChessUrl
        loadChessUrl(initialUrl, isExplicitUserInput = true)

        if (pendingAutoStartCleanVideo) {
            schedulePendingAutoCleanVideoStart()
        }
        if (pendingAutoStartLivestream) {
            schedulePendingAutoLivestreamStart()
        }
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (shouldBlockObscuredTouch(
                isLivestreamStealthActive = isLivestreamStealthActive,
                isSensitiveAuth = isSensitiveAuthState(),
                motionEventFlags = ev.flags
            )
        ) {
            return false
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (isLivestreamStealthActive && keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            if (event?.repeatCount == 0) {
                toggleLivestreamVolumePanicHide()
            }
            // Consume key so Android never renders the system Volume HUD popup on stream
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        if (isLivestreamStealthActive && keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    private fun applyWindowOverlayProtection(targetWindow: Window?) {
        if (targetWindow == null) return
        val allowOwnOverlayPassThrough = isLivestreamStealthActive && !isSensitiveAuthState()
        targetWindow.decorView.filterTouchesWhenObscured = !allowOwnOverlayPassThrough
        if (this::rootLayout.isInitialized) {
            rootLayout.filterTouchesWhenObscured = !allowOwnOverlayPassThrough
        }
        if (this::chessWebView.isInitialized && !webViewDestroyed) {
            chessWebView.filterTouchesWhenObscured = !allowOwnOverlayPassThrough
        }
        activeOAuthPopupContainer?.filterTouchesWhenObscured = true
        activeOAuthPopupWebView?.filterTouchesWhenObscured = true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                targetWindow.setHideOverlayWindows(!allowOwnOverlayPassThrough)
            } catch (_: SecurityException) {
            }
        }
    }

    private fun syncWindowSecureAndOverlayProtection() {
        val w = window
        if (w != null) {
            val mustSecure = shouldKeepWindowFlagSecure(
                isLivestreamStealthActive = isLivestreamStealthActive,
                isSensitiveAuth = isSensitiveAuthState()
            )
            if (mustSecure) {
                w.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            } else {
                w.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
            applyWindowOverlayProtection(w)
        }
        updateExternalLivestreamOverlaysVisibility(activityVisible = activityResumed)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val nextUrl = intent.getStringExtra(EXTRA_INITIAL_URL)?.takeIf { it.isNotBlank() }
        if (nextUrl != null) {
            loadChessUrl(nextUrl)
        }
        if (intent.getBooleanExtra(EXTRA_AUTO_START_CLEAN_VIDEO, false)) {
            pendingAutoStartCleanVideo = true
            schedulePendingAutoCleanVideoStart()
        }
        if (intent.getBooleanExtra(EXTRA_AUTO_START_LIVESTREAM, false)) {
            pendingAutoStartLivestream = true
            schedulePendingAutoLivestreamStart()
        }
    }

    override fun onResume() {
        super.onResume()
        activityResumed = true
        enforceActiveVipEntitlementsMidSession()
        if (!webViewDestroyed) {
            chessWebView.onResume()
            if (isSensitiveAuthState()) {
                scrubInAppCaptureMemory(releaseBitmap = false)
            }
        }
        if ((settingsStore.isPendingOAuthCookiePurge() || sawExternalOAuthInSession) &&
            activeOAuthPopupWebView == null
        ) {
            val currentUrl = if (!webViewDestroyed && this::chessWebView.isInitialized) chessWebView.url else null
            if (shouldExecuteDeferredOAuthCookiePurge(
                    hasActiveOAuthPopup = false,
                    isPasswordFocused = isPasswordInputFocused,
                    pendingMainFrameAuthNav = pendingMainFrameAuthNavigation,
                    currentMainFrameUrl = currentUrl
                )
            ) {
                val pendingHosts = collectObservedAndStoredOAuthHosts()
                setOAuthThirdPartyCookiesEnabled(false)
                WebSessionCleaner.purgeExternalOAuthProviderCookiesOnly(pendingHosts)
                clearObservedOAuthHosts()
                sawExternalOAuthInSession = false
                settingsStore.clearPendingOAuthCookiePurge()
            }
        }
        LiveStateRepository.update {
            it.copy(
                inAppModeActive = true,
                isProtectedBlackFrame = false,
                learnedThemeCount = vision.learnedThemeCount,
                statusMessage = if (hasValidBoardSync) it.statusMessage else "Đang tự tìm bàn cờ trên trang web…"
            )
        }
        syncWindowSecureAndOverlayProtection()
        if (isLivestreamStealthActive) {
            updateExternalLivestreamOverlaysVisibility(activityVisible = true)
            detectedNormRect?.let { syncOverlaysBoardNormRect(it) }
        }
        renderAllFloatingHuds(LiveStateRepository.current)
        if (pendingStartLivestreamAfterOverlayGrant && Settings.canDrawOverlays(this)) {
            pendingStartLivestreamAfterOverlayGrant = false
            mainHandler.postDelayed({ showPreLiveSetupGuideAndActivate() }, 180L)
        }
        mainHandler.removeCallbacks(captureTickRunnable)
        mainHandler.postDelayed(captureTickRunnable, 120L)
    }

    override fun onPause() {
        activityResumed = false
        mainHandler.removeCallbacks(captureTickRunnable)
        if (isLivestreamStealthActive) {
            updateExternalLivestreamOverlaysVisibility(activityVisible = false)
        }
        if (this::ghostVideoRecorder.isInitialized && ghostVideoRecorder.isRecording) {
            stopCleanVideoRecordingAndSave()
        }
        scrubInAppCaptureMemory(releaseBitmap = false)
        try {
            CookieManager.getInstance().flush()
        } catch (_: Throwable) {
        }
        if (!webViewDestroyed) {
            chessWebView.onPause()
        }
        super.onPause()
    }

    override fun onDestroy() {
        activityResumed = false
        engineReqGen.incrementAndGet()
        pendingOAuthPurgeRunnable = null
        popupAboutBlankTimeoutRunnable = null
        mainHandler.removeCallbacksAndMessages(null)
        if (this::settingsStore.isInitialized &&
            (sawExternalOAuthInSession || settingsStore.isPendingOAuthCookiePurge())
        ) {
            val hostsToPurge = collectObservedAndStoredOAuthHosts()
            setOAuthThirdPartyCookiesEnabled(false)
            WebSessionCleaner.purgeExternalOAuthProviderCookiesOnly(hostsToPurge)
            clearObservedOAuthHosts()
            sawExternalOAuthInSession = false
            settingsStore.clearPendingOAuthCookiePurge()
        }
        LiveStateRepository.removeThemeClearListener(themeClearListener)
        settingsStore.removeListener(this)
        if (this::vipManager.isInitialized) {
            vipManager.removeListener(vipStateListener)
        }
        dismissInAppVipPaywallModal()
        dismissInAppLiveWarningModal()
        dismissInAppOAuthPopup(recomputeWindowSecurity = false)
        destroyExternalLivestreamOverlays()
        if (this::ghostVideoRecorder.isInitialized) {
            ghostVideoRecorder.abortAndCleanup()
        }
        mediaExportExecutor.shutdown()
        scrubInAppCaptureMemory(releaseBitmap = true)
        visionThread?.quitSafely()
        visionThread = null
        visionHandler = null
        stockfish.shutdown()
        if (!webViewDestroyed) {
            webViewDestroyed = true
            try {
                workspaceContainer.removeView(chessWebView)
                chessWebView.stopLoading()
                chessWebView.destroy()
            } catch (_: Throwable) {
            }
        }
        LiveStateRepository.update {
            it.copy(
                inAppModeActive = false,
                isModalOccluded = false,
                isRecordingCleanVideo = false,
                recordingElapsedSec = 0,
                isLivestreamStealthActive = false,
                isLivestreamOverlayHiddenByVolume = false,
                statusMessage = "Đã đóng chế độ Web Cờ trong app"
            )
        }
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (activeLiveWarningModal != null) {
            dismissInAppLiveWarningModal()
            return
        }
        if (activeVipModal != null) {
            dismissInAppVipPaywallModal()
            return
        }
        val oauthPopup = activeOAuthPopupWebView
        if (oauthPopup != null) {
            if (oauthPopup.canGoBack()) {
                oauthPopup.goBack()
            } else {
                dismissInAppOAuthPopup()
            }
            return
        }
        if (this::chessWebView.isInitialized && chessWebView.canGoBack()) {
            chessWebView.goBack()
        } else if (isLivestreamStealthActive) {
            // In Livestream Mode, prevent Back from accidentally popping back to DuckChess Main screen on stream!
            return
        } else if (this::ghostVideoRecorder.isInitialized && ghostVideoRecorder.isRecording) {
            requestSafeExitActivity()
        } else {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }

    private fun requestSafeExitActivity() {
        if (isFinishing || isDestroyed || exitAfterVideoSaveInProgress) return
        if (this::ghostVideoRecorder.isInitialized && ghostVideoRecorder.isRecording) {
            exitAfterVideoSaveInProgress = true
            stopCleanVideoRecordingAndSave {
                exitAfterVideoSaveInProgress = false
                if (!isFinishing && !isDestroyed) {
                    finish()
                }
            }
        } else {
            finish()
        }
    }

    override fun onSettingsChanged(settings: LiveSettings) {
        val prev = lastAppliedSettings
        lastAppliedSettings = settings
        val needReanalysis = settings.requiresEngineReanalysis(prev)

        mainHandler.post {
            val snap = LiveStateRepository.current
            syncOverlaysDisplay(
                suggestions = currentSuggestions,
                evaluation = snap.analysis?.evaluation,
                orientation = snap.orientation,
                showArrows = settings.showOverlayArrows,
                showEvalBar = settings.showOverlayEvalBar,
                arrowOpacityPercent = settings.arrowOpacityPercent
            )
            renderAllFloatingHuds(snap)
            val activeUrl = if (this::chessWebView.isInitialized && !webViewDestroyed) {
                chessWebView.url?.takeIf { it.isNotBlank() && it != "about:blank" }
            } else {
                null
            }
            refreshTopSitePills(activeUrl ?: pendingPersistSafeUrl ?: settings.inAppChessUrl)
        }

        if (needReanalysis) {
            visionHandler?.post {
                if (activityResumed &&
                    hasValidBoardSync &&
                    !modalOccludedActive &&
                    !gameTracker.position.isGameOver()
                ) {
                    runEngineForCurrentPosition()
                }
            }
        }
    }

    private fun buildRootLayout(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0F120D"))
            filterTouchesWhenObscured = true
        }
        rootLayout = root

        // 1. Compact Top Navigation Bar (hidden completely when Livestream Stealth Mode is active)
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#141911"))
            setPadding(dp(8), dp(5), dp(8), dp(5))
        }
        topBarView = topBar

        val backBtn = TextView(this).apply {
            text = "←"
            textSize = 16f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#E8EBE2"))
            gravity = Gravity.CENTER
            background = pillBg(active = false)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            setOnClickListener { requestSafeExitActivity() }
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
            approvedCustomHost = null
            loadChessUrl(URL_CHESS_COM, isExplicitUserInput = false)
        }
        lichessPill = makeSitePill("Lichess") {
            approvedCustomHost = null
            loadChessUrl(URL_LICHESS, isExplicitUserInput = false)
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

        // 2. Workspace Container: WebView + Click-Through BoardOverlayView + Draggable FloatingHudView + Top ProgressBar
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

        // Thin Loading Progress Bar overlaid inside workspaceContainer (Gravity.TOP)
        // so showing/hiding it NEVER resizes chessWebView by 3dp!
        loadProgressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            visibility = View.GONE
            isClickable = false
            isFocusable = false
        }
        workspaceContainer.addView(
            loadProgressBar,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                dp(3),
                Gravity.TOP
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
            callbacks = buildHudCallbacks()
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

    private class SecureChessWebView(
        context: Context,
        private val onPasswordInputActive: (Boolean) -> Unit
    ) : WebView(context) {
        @SuppressLint("InlinedApi")
        override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
            val ic = super.onCreateInputConnection(outAttrs)
            outAttrs.imeOptions = outAttrs.imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            val inputType = outAttrs.inputType
            val inputClass = inputType and InputType.TYPE_MASK_CLASS
            val inputVariation = inputType and InputType.TYPE_MASK_VARIATION
            val isPasswordVariation = when (inputClass) {
                InputType.TYPE_CLASS_TEXT ->
                    inputVariation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                        inputVariation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD ||
                        inputVariation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                InputType.TYPE_CLASS_NUMBER ->
                    inputVariation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
                else -> false
            }
            val active = ic != null && isPasswordVariation
            if (Looper.myLooper() == Looper.getMainLooper()) {
                onPasswordInputActive(active)
            } else {
                post { onPasswordInputActive(active) }
            }
            return ic
        }

        override fun clearFocus() {
            super.clearFocus()
            if (Looper.myLooper() == Looper.getMainLooper()) {
                onPasswordInputActive(false)
            } else {
                post { onPasswordInputActive(false) }
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createConfiguredWebView(): WebView {
        WebView.setWebContentsDebuggingEnabled(false)
        val wv = SecureChessWebView(this) { active ->
            isPasswordInputFocused = active
            if (active) {
                val nowElapsed = SystemClock.elapsedRealtime()
                lastPasswordInteractionElapsedMs = nowElapsed
                passwordCooldownUntilElapsedMs = nowElapsed + PASSWORD_CAPTURE_COOLDOWN_MS
                passwordSessionLatched = true
                passwordLatchedOriginPath = extractOriginAndPath(
                    if (this::chessWebView.isInitialized && !webViewDestroyed) chessWebView.url else null
                )
                scrubInAppCaptureMemory(releaseBitmap = false)
                clearOverlayForAuthScreen()
            }
            syncWindowSecureAndOverlayProtection()
            updateExternalLivestreamOverlaysVisibility(activityVisible = activityResumed)
        }
        wv.filterTouchesWhenObscured = true
        val cookieMgr = CookieManager.getInstance()
        cookieMgr.setAcceptCookie(true)
        cookieMgr.setAcceptThirdPartyCookies(wv, false)

        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            @Suppress("DEPRECATION")
            databaseEnabled = false
            @Suppress("DEPRECATION")
            setGeolocationEnabled(false)
            javaScriptCanOpenWindowsAutomatically = true
            allowFileAccess = false
            allowContentAccess = false
            @Suppress("DEPRECATION")
            allowFileAccessFromFileURLs = false
            @Suppress("DEPRECATION")
            allowUniversalAccessFromFileURLs = false
            @Suppress("DEPRECATION")
            saveFormData = false
            @Suppress("DEPRECATION")
            savePassword = false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                safeBrowsingEnabled = true
            }
            loadsImagesAutomatically = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            useWideViewPort = true
            loadWithOverviewMode = true
            setSupportMultipleWindows(true)
            // RFC 8252 compliance: preserve Android WebView's default User-Agent (retaining "; wv")
            // and offload external Google / Apple / social OAuth providers to Chrome Custom Tabs.
            UrlSecurityValidator.resolveCompliantWebViewUserAgent(userAgentString)?.let { compliantUa ->
                if (userAgentString != compliantUa) {
                    userAgentString = compliantUa
                }
            }
        }

        wv.setOnScrollChangeListener { _, _, _, _, _ ->
            if (hasValidBoardSync && currentSuggestions.isNotEmpty()) {
                syncOverlaysArrowsSuppressed(true)
            }
            mainHandler.removeCallbacks(scrollSettledRunnable)
            mainHandler.postDelayed(scrollSettledRunnable, 110L)
        }

        wv.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                loadProgressBar.progress = newProgress
                loadProgressBar.visibility = if (newProgress in 1..99) View.VISIBLE else View.GONE
            }

            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message?
            ): Boolean {
                val msg = resultMsg ?: return false
                val transport = msg.obj as? WebView.WebViewTransport ?: return false
                val currentUrl = view?.url
                val allowPopup = UrlSecurityValidator.isExternalOAuthProviderUrl(currentUrl) ||
                    UrlSecurityValidator.isSensitiveAuthUrl(currentUrl) ||
                    (isUserGesture && (UrlSecurityValidator.classifySiteOrigin(currentUrl) !is UrlSecurityValidator.SiteOriginKind.Invalid))
                if (!allowPopup) return false

                // Support both window.open Google Identity Services (GIS postMessage + window.close())
                // and normal target="_blank" chess links 100% inside InAppChessActivity so OAuth never
                // jumps to Chrome Custom Tabs or gets hijacked by the external Chess.com native app.
                val popupWv = openInAppOAuthPopupWebView()
                transport.webView = popupWv
                msg.sendToTarget()
                return true
            }

            override fun onCloseWindow(window: WebView?) {
                if (window != null && window === activeOAuthPopupWebView) {
                    dismissInAppOAuthPopup()
                }
            }

            override fun onPermissionRequest(request: PermissionRequest?) {
                request?.deny()
            }

            override fun onGeolocationPermissionsShowPrompt(
                origin: String?,
                callback: GeolocationPermissions.Callback?
            ) {
                callback?.invoke(origin, false, false)
            }

            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                filePathCallback?.onReceiveValue(null)
                return true
            }

            override fun onJsPrompt(
                view: WebView?,
                url: String?,
                message: String?,
                defaultValue: String?,
                result: JsPromptResult?
            ): Boolean {
                result?.cancel()
                return true
            }

            override fun onJsAlert(
                view: WebView?,
                url: String?,
                message: String?,
                result: JsResult?
            ): Boolean {
                if (UrlSecurityValidator.classifySiteOrigin(view?.url) is UrlSecurityValidator.SiteOriginKind.Custom) {
                    result?.cancel()
                    return true
                }
                return super.onJsAlert(view, url, message, result)
            }

            override fun onJsConfirm(
                view: WebView?,
                url: String?,
                message: String?,
                result: JsResult?
            ): Boolean {
                if (UrlSecurityValidator.classifySiteOrigin(view?.url) is UrlSecurityValidator.SiteOriginKind.Custom) {
                    result?.cancel()
                    return true
                }
                return super.onJsConfirm(view, url, message, result)
            }

            override fun onJsBeforeUnload(
                view: WebView?,
                url: String?,
                message: String?,
                result: JsResult?
            ): Boolean {
                if (UrlSecurityValidator.classifySiteOrigin(view?.url) is UrlSecurityValidator.SiteOriginKind.Custom) {
                    result?.cancel()
                    return true
                }
                return super.onJsBeforeUnload(view, url, message, result)
            }
        }

        wv.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val req = request ?: return true
                val uri = req.url ?: return true
                val scheme = uri.scheme?.lowercase(Locale.US) ?: return true
                if (scheme == "https") {
                    val targetUrl = uri.toString()
                    if (req.isForMainFrame) {
                        if (!UrlSecurityValidator.isAllowedInAppMainFrameNavigation(targetUrl, approvedCustomHost)) {
                            if (UrlSecurityValidator.sanitizeUserChessUrl(targetUrl) != null) {
                                openExternalUrlInCustomTab(uri)
                            }
                            return true
                        }
                        val isSensitiveTarget = UrlSecurityValidator.isExternalOAuthProviderUrl(targetUrl) ||
                            UrlSecurityValidator.isSensitiveAuthUrl(targetUrl)
                        pendingMainFrameAuthNavigation = isSensitiveTarget
                        if (UrlSecurityValidator.requiresPendingOAuthCookiePurge(targetUrl)) {
                            markPendingOAuthCookiePurge(targetUrl)
                        }
                        if (isSensitiveTarget || isSensitiveAuthState(targetUrl)) {
                            clearOverlayForAuthScreen()
                            scrubInAppCaptureMemory(releaseBitmap = false)
                        }
                        syncWindowSecureAndOverlayProtection()
                        updateExternalLivestreamOverlaysVisibility(activityVisible = activityResumed)
                        refreshTopSitePills(targetUrl)
                        return false
                    }
                    // Subframe navigation: only enable 3P OAuth cookies for active OAuth popups or official Google GIS hosts
                    noteExternalOAuthNavigationAndEnableCookies(targetUrl, isForMainFrame = false)
                    return !UrlSecurityValidator.isAllowedWebViewRequestUrl(targetUrl)
                }
                if (scheme == "http") {
                    if (req.isForMainFrame) {
                        val upgraded = UrlSecurityValidator.upgradeMainFrameHttpToHttps(uri.toString())
                        if (upgraded != null) {
                            if (UrlSecurityValidator.isAllowedInAppMainFrameNavigation(upgraded, approvedCustomHost)) {
                                val isSensitiveUpgraded = UrlSecurityValidator.isExternalOAuthProviderUrl(upgraded) ||
                                    UrlSecurityValidator.isSensitiveAuthUrl(upgraded)
                                pendingMainFrameAuthNavigation = isSensitiveUpgraded
                                if (UrlSecurityValidator.requiresPendingOAuthCookiePurge(upgraded)) {
                                    markPendingOAuthCookiePurge(upgraded)
                                }
                                if (isSensitiveUpgraded || isSensitiveAuthState(upgraded)) {
                                    clearOverlayForAuthScreen()
                                    scrubInAppCaptureMemory(releaseBitmap = false)
                                }
                                syncWindowSecureAndOverlayProtection()
                                updateExternalLivestreamOverlaysVisibility(activityVisible = activityResumed)
                                view?.loadUrl(upgraded)
                            } else {
                                openExternalUrlInCustomTab(Uri.parse(upgraded))
                            }
                        }
                    }
                    return true
                }
                // Block javascript:, file:, content:, data:, market:, intent: deep links (also blocks intent:// jumping to Chess.com APK!)
                return true
            }

            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                val rawReqUrl = request?.url?.toString()
                val isMainFrame = request?.isForMainFrame == true
                val allowed = if (isMainFrame) {
                    UrlSecurityValidator.isAllowedWebViewRequestUrl(rawReqUrl, allowAboutBlank = true)
                } else {
                    UrlSecurityValidator.isAllowedWebViewSubresourceUrl(rawReqUrl)
                }
                if (allowed) {
                    noteExternalOAuthNavigationAndEnableCookies(rawReqUrl, isForMainFrame = isMainFrame)
                    return super.shouldInterceptRequest(view, request)
                }
                return WebResourceResponse(
                    "text/plain",
                    "UTF-8",
                    403,
                    "Forbidden",
                    emptyMap(),
                    ByteArrayInputStream(ByteArray(0))
                )
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                if (!url.isNullOrBlank() && !url.equals("about:blank", ignoreCase = true)) {
                    if (!UrlSecurityValidator.isAllowedInAppMainFrameNavigation(url, approvedCustomHost)) {
                        view?.stopLoading()
                        recoverBlockedMainFrameNavigation(view)
                        return
                    }
                    pendingMainFrameAuthNavigation =
                        UrlSecurityValidator.isExternalOAuthProviderUrl(url) ||
                            UrlSecurityValidator.isSensitiveAuthUrl(url)
                }
                mainFrameLoadFailed = false
                errorBanner.visibility = View.GONE
                if (UrlSecurityValidator.requiresPendingOAuthCookiePurge(url)) {
                    markPendingOAuthCookiePurge(url)
                }
                if (!UrlSecurityValidator.isSensitiveAuthUrl(url)) {
                    isPasswordInputFocused = false
                }
                releasePasswordLatchIfNavigatedToGameplay(url)
                if (isSensitiveAuthState(url)) {
                    clearOverlayForAuthScreen()
                    scrubInAppCaptureMemory(releaseBitmap = false)
                }
                syncWindowSecureAndOverlayProtection()
                updateExternalLivestreamOverlaysVisibility(activityVisible = activityResumed)
                if (!url.isNullOrBlank() && !url.equals("about:blank", ignoreCase = true)) {
                    refreshTopSitePills(url)
                }
            }

            override fun onReceivedHttpAuthRequest(
                view: WebView?,
                handler: HttpAuthHandler?,
                host: String?,
                realm: String?
            ) {
                handler?.cancel()
            }

            override fun onSafeBrowsingHit(
                view: WebView?,
                request: WebResourceRequest?,
                threatType: Int,
                callback: SafeBrowsingResponse?
            ) {
                mainFrameLoadFailed = true
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                    callback?.backToSafety(true)
                } else {
                    view?.stopLoading()
                }
            }

            override fun onReceivedSslError(view: WebView?, handler: SslErrorHandler?, error: SslError?) {
                // Never bypass invalid/MITM TLS certificates when users log into accounts
                handler?.cancel()
                mainFrameLoadFailed = true
                errorLabel.text = "⚠ Chứng chỉ HTTPS không hợp lệ — đã chặn kết nối để bảo vệ tài khoản"
                if (!isLivestreamStealthActive) {
                    errorBanner.visibility = View.VISIBLE
                }
            }

            override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                super.doUpdateVisitedHistory(view, url, isReload)
                if (!url.isNullOrBlank() && !url.equals("about:blank", ignoreCase = true)) {
                    if (!UrlSecurityValidator.isAllowedInAppMainFrameNavigation(url, approvedCustomHost)) {
                        view?.stopLoading()
                        recoverBlockedMainFrameNavigation(view)
                        return
                    }
                    pendingMainFrameAuthNavigation =
                        UrlSecurityValidator.isExternalOAuthProviderUrl(url) ||
                            UrlSecurityValidator.isSensitiveAuthUrl(url)
                }
                if (UrlSecurityValidator.requiresPendingOAuthCookiePurge(url)) {
                    markPendingOAuthCookiePurge(url)
                } else if (!url.isNullOrBlank() &&
                    UrlSecurityValidator.isAllowedInAppMainFrameNavigation(url, approvedCustomHost) &&
                    !UrlSecurityValidator.isSensitiveAuthUrl(url)
                ) {
                    completePendingOAuthCookiePurgeOnGameplayArrival()
                }
                releasePasswordLatchIfNavigatedToGameplay(url)
                if (isSensitiveAuthState(url)) {
                    clearOverlayForAuthScreen()
                    scrubInAppCaptureMemory(releaseBitmap = false)
                }
                syncWindowSecureAndOverlayProtection()
                updateExternalLivestreamOverlaysVisibility(activityVisible = activityResumed)
                if (!url.isNullOrBlank() && !url.equals("about:blank", ignoreCase = true)) {
                    refreshTopSitePills(url)
                }
                if (!isReload) {
                    val nextRoute = normalizeGameplayRouteKey(url)
                    if (nextRoute != null && nextRoute != lastSyncedRouteKey) {
                        lastSyncedRouteKey = nextRoute
                        hasValidBoardSync = false
                    }
                    settledBaseline = null
                    pendingSync = true
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (!url.isNullOrBlank() && !url.equals("about:blank", ignoreCase = true)) {
                    if (!UrlSecurityValidator.isAllowedInAppMainFrameNavigation(url, approvedCustomHost)) {
                        view?.stopLoading()
                        recoverBlockedMainFrameNavigation(view)
                        return
                    }
                    pendingMainFrameAuthNavigation =
                        UrlSecurityValidator.isExternalOAuthProviderUrl(url) ||
                            UrlSecurityValidator.isSensitiveAuthUrl(url)
                }
                if (UrlSecurityValidator.requiresPendingOAuthCookiePurge(url)) {
                    markPendingOAuthCookiePurge(url)
                }
                releasePasswordLatchIfNavigatedToGameplay(url)
                if (isSensitiveAuthState(url)) {
                    clearOverlayForAuthScreen()
                    scrubInAppCaptureMemory(releaseBitmap = false)
                }
                syncWindowSecureAndOverlayProtection()
                updateExternalLivestreamOverlaysVisibility(activityVisible = activityResumed)
                if (!mainFrameLoadFailed && !url.isNullOrBlank() && url.startsWith("https://", ignoreCase = true)) {
                    errorBanner.visibility = View.GONE
                    refreshTopSitePills(url)
                    val isNonAuthAllowedChessPage =
                        UrlSecurityValidator.isAllowedInAppMainFrameNavigation(url, approvedCustomHost) &&
                            !UrlSecurityValidator.isExternalOAuthProviderUrl(url) &&
                            !UrlSecurityValidator.isSensitiveAuthUrl(url)
                    if (isNonAuthAllowedChessPage) {
                        val safePersisted = UrlSecurityValidator.sanitizeUserChessUrl(url)?.persistedSafeUrl
                        if (safePersisted != null) {
                            pendingPersistSafeUrl = null
                            if (settingsStore.settings.inAppChessUrl != safePersisted) {
                                settingsStore.update { it.copy(inAppChessUrl = safePersisted) }
                            }
                        }
                        completePendingOAuthCookiePurgeOnGameplayArrival()
                    }
                }
                try {
                    CookieManager.getInstance().flush()
                } catch (_: Throwable) {
                }
                val nextRoute = normalizeGameplayRouteKey(url)
                if (nextRoute != null && nextRoute != lastSyncedRouteKey) {
                    lastSyncedRouteKey = nextRoute
                    hasValidBoardSync = false
                }
                settledBaseline = null
                pendingSync = true
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                super.onReceivedError(view, request, error)
                if (request?.isForMainFrame == true) {
                    mainFrameLoadFailed = true
                    errorLabel.text = "Không tải được trang cờ — kiểm tra kết nối mạng"
                    if (!isLivestreamStealthActive) {
                        errorBanner.visibility = View.VISIBLE
                    }
                }
            }

            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                isPasswordInputFocused = false
                scrubInAppCaptureMemory(releaseBitmap = false)
                webViewDestroyed = true
                try {
                    (view?.parent as? ViewGroup)?.removeView(view)
                    view?.destroy()
                } catch (_: Throwable) {
                }
                val nowElapsed = SystemClock.elapsedRealtime()
                val prevCrash = lastRendererCrashElapsedMs
                lastRendererCrashElapsedMs = nowElapsed
                val isRapidCrashLoop = prevCrash > 0L && (nowElapsed - prevCrash) < 15_000L
                if (!isFinishing && !isDestroyed) {
                    if (isRapidCrashLoop) {
                        settingsStore.update { it.copy(inAppChessUrl = URL_CHESS_COM) }
                        finish()
                    } else {
                        recreate()
                    }
                }
                return true
            }
        }
        return wv
    }

    private fun recoverBlockedMainFrameNavigation(view: WebView?) {
        val canGoBackToAllowed = try {
            if (view != null && view.canGoBack()) {
                val history = view.copyBackForwardList()
                val prevUrl = history.getItemAtIndex(history.currentIndex - 1)?.url
                !prevUrl.isNullOrBlank() &&
                    UrlSecurityValidator.isAllowedInAppMainFrameNavigation(prevUrl, approvedCustomHost)
            } else {
                false
            }
        } catch (_: Throwable) {
            false
        }
        if (canGoBackToAllowed) {
            view?.goBack()
        } else {
            approvedCustomHost = null
            loadChessUrl(UrlSecurityValidator.DEFAULT_SAFE_CHESS_URL, isExplicitUserInput = false)
        }
    }

    private fun navigateMainWebViewFromPopup(targetUrl: String) {
        val isSensitiveTarget = UrlSecurityValidator.isExternalOAuthProviderUrl(targetUrl) ||
            UrlSecurityValidator.isSensitiveAuthUrl(targetUrl)
        pendingMainFrameAuthNavigation = isSensitiveTarget
        if (UrlSecurityValidator.requiresPendingOAuthCookiePurge(targetUrl)) {
            markPendingOAuthCookiePurge(targetUrl)
        }
        if (isSensitiveTarget || isSensitiveAuthState(targetUrl)) {
            clearOverlayForAuthScreen()
            scrubInAppCaptureMemory(releaseBitmap = false)
        }
        syncWindowSecureAndOverlayProtection()
        updateExternalLivestreamOverlaysVisibility(activityVisible = activityResumed)
        chessWebView.loadUrl(targetUrl)
    }

    private fun loadChessUrl(rawUrl: String, isExplicitUserInput: Boolean = false) {
        val sanitized = UrlSecurityValidator.sanitizeUserChessUrl(rawUrl)
        if (sanitized == null) {
            Toast.makeText(
                this,
                "URL không hợp lệ — chỉ hỗ trợ trang cờ HTTPS công khai",
                Toast.LENGTH_SHORT
            ).show()
            return
        }

        val safeUrl = sanitized.loadableUrl
        val originKind = UrlSecurityValidator.classifySiteOrigin(safeUrl)
        if (UrlSecurityValidator.isExternalOAuthProviderUrl(safeUrl)) {
            markPendingOAuthCookiePurge(safeUrl)
        } else if (originKind is UrlSecurityValidator.SiteOriginKind.Custom) {
            if (isExplicitUserInput) {
                approvedCustomHost = originKind.host
            } else if (!UrlSecurityValidator.isAllowedInAppMainFrameNavigation(safeUrl, approvedCustomHost)) {
                openExternalUrlInCustomTab(Uri.parse(safeUrl))
                return
            }
        }

        mainFrameLoadFailed = false
        errorBanner.visibility = View.GONE
        isPasswordInputFocused = false
        passwordSessionLatched = false
        passwordLatchedInPopup = false
        lastPasswordInteractionElapsedMs = 0L
        passwordCooldownUntilElapsedMs = 0L
        passwordLatchedOriginPath = null
        pendingPersistSafeUrl = sanitized.persistedSafeUrl

        val isSensitiveTarget = UrlSecurityValidator.isExternalOAuthProviderUrl(safeUrl) ||
            UrlSecurityValidator.isSensitiveAuthUrl(safeUrl)
        pendingMainFrameAuthNavigation = isSensitiveTarget

        if (UrlSecurityValidator.requiresPendingOAuthCookiePurge(safeUrl)) {
            markPendingOAuthCookiePurge(safeUrl)
        }
        if (isSensitiveTarget) {
            clearOverlayForAuthScreen()
            scrubInAppCaptureMemory(releaseBitmap = false)
        }
        syncWindowSecureAndOverlayProtection()
        updateExternalLivestreamOverlaysVisibility(activityVisible = activityResumed)
        refreshTopSitePills(safeUrl)

        hasValidBoardSync = false
        modalOccludedActive = false
        detectedNormRect = null
        cachedDetectedRegion = null
        currentSuggestions = emptyList()
        engineReqGen.incrementAndGet()
        stockfish.stopCurrentSearch()
        resetLiveTrackingCache(clearEvaluatedThumb = true)
        pendingSync = true
        syncOverlaysBoardNormRect(null)
        chessWebView.loadUrl(safeUrl)
    }

    private fun openExternalUrlInCustomTab(uri: Uri) {
        try {
            CustomTabsIntent.Builder()
                .setShowTitle(true)
                .setShareState(CustomTabsIntent.SHARE_STATE_OFF)
                .setUrlBarHidingEnabled(false)
                .build()
                .launchUrl(this, uri)
        } catch (_: Throwable) {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, uri).apply {
                    addCategory(Intent.CATEGORY_BROWSABLE)
                })
            } catch (_: Throwable) {
            }
        }
    }

    private fun noteExternalOAuthNavigationAndEnableCookies(rawUrl: String?, isForMainFrame: Boolean) {
        if (!shouldEnableOAuthCookiesForRequest(
                rawUrl = rawUrl,
                isForMainFrame = isForMainFrame,
                hasActiveOAuthPopup = activeOAuthPopupWebView != null
            )
        ) {
            return
        }
        markPendingOAuthCookiePurge(rawUrl)
    }

    private fun recordObservedOAuthHosts(triggerUrl: String?) {
        val extracted = UrlSecurityValidator.extractExternalOAuthHosts(triggerUrl)
        if (extracted.isNotEmpty()) {
            synchronized(observedOAuthHosts) {
                for (host in extracted) {
                    if (observedOAuthHosts.size < 32) {
                        observedOAuthHosts.add(host)
                    }
                }
            }
        }
    }

    private fun collectObservedAndStoredOAuthHosts(): Set<String> {
        val merged = LinkedHashSet<String>()
        synchronized(observedOAuthHosts) {
            merged.addAll(observedOAuthHosts)
        }
        if (this::settingsStore.isInitialized) {
            merged.addAll(settingsStore.getPendingOAuthHosts())
        }
        return merged
    }

    private fun clearObservedOAuthHosts() {
        synchronized(observedOAuthHosts) {
            observedOAuthHosts.clear()
        }
    }

    private fun cancelPendingOAuthPurgeRunnable() {
        val cancelAction = Runnable {
            pendingOAuthPurgeRunnable?.let { mainHandler.removeCallbacks(it) }
            pendingOAuthPurgeRunnable = null
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            cancelAction.run()
        } else {
            mainHandler.post(cancelAction)
        }
    }

    private fun markPendingOAuthCookiePurge(triggerUrl: String?) {
        recordObservedOAuthHosts(triggerUrl)
        sawExternalOAuthInSession = true
        cancelPendingOAuthPurgeRunnable()
        setOAuthThirdPartyCookiesEnabled(true)
        settingsStore.markPendingOAuthCookiePurge(triggerUrl)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun openInAppOAuthPopupWebView(): WebView {
        dismissInAppOAuthPopup(recomputeWindowSecurity = false)
        cancelPendingOAuthPurgeRunnable()

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0F120D"))
            isClickable = true
            isFocusable = true
            filterTouchesWhenObscured = true
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#161D13"))
            setPadding(dp(12), dp(6), dp(10), dp(6))
        }

        val hostLabel = TextView(this).apply {
            text = POPUP_NEUTRAL_LOADING_TITLE
            setTextColor(Color.parseColor("#D9FF61"))
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            maxLines = 1
        }
        header.addView(hostLabel, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        val closePopupBtn = TextView(this).apply {
            text = "✕ Đóng"
            setTextColor(Color.parseColor("#FFD2CE"))
            textSize = 11.5f
            setTypeface(null, Typeface.BOLD)
            background = pillBg(active = false)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            setOnClickListener { dismissInAppOAuthPopup() }
        }
        header.addView(closePopupBtn, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            dp(28)
        ))
        container.addView(header, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            dp(40)
        ))

        var sawOAuthInPopup = false
        val popupWv = SecureChessWebView(this) { active ->
            isPasswordInputFocused = active
            if (active) {
                val nowElapsed = SystemClock.elapsedRealtime()
                lastPasswordInteractionElapsedMs = nowElapsed
                passwordCooldownUntilElapsedMs = nowElapsed + PASSWORD_CAPTURE_COOLDOWN_MS
                passwordSessionLatched = true
                passwordLatchedInPopup = true
                scrubInAppCaptureMemory(releaseBitmap = false)
                clearOverlayForAuthScreen()
            }
            syncWindowSecureAndOverlayProtection()
            updateExternalLivestreamOverlaysVisibility(activityVisible = activityResumed)
        }
        popupWv.filterTouchesWhenObscured = true
        val cookieMgr = CookieManager.getInstance()
        cookieMgr.setAcceptCookie(true)
        cookieMgr.setAcceptThirdPartyCookies(popupWv, true)

        popupWv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            @Suppress("DEPRECATION")
            databaseEnabled = false
            @Suppress("DEPRECATION")
            setGeolocationEnabled(false)
            javaScriptCanOpenWindowsAutomatically = false
            allowFileAccess = false
            allowContentAccess = false
            @Suppress("DEPRECATION")
            allowFileAccessFromFileURLs = false
            @Suppress("DEPRECATION")
            allowUniversalAccessFromFileURLs = false
            @Suppress("DEPRECATION")
            saveFormData = false
            @Suppress("DEPRECATION")
            savePassword = false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                safeBrowsingEnabled = true
            }
            loadsImagesAutomatically = true
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            useWideViewPort = true
            loadWithOverviewMode = true
            setSupportMultipleWindows(false)
            UrlSecurityValidator.resolveCompliantWebViewUserAgent(userAgentString)?.let { cleanUa ->
                if (userAgentString != cleanUa) {
                    userAgentString = cleanUa
                }
            }
        }

        popupWv.webChromeClient = object : WebChromeClient() {
            override fun onCloseWindow(window: WebView?) {
                try {
                    CookieManager.getInstance().flush()
                } catch (_: Throwable) {
                }
                dismissInAppOAuthPopup()
            }
        }

        popupWv.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val req = request ?: return true
                val uri = req.url ?: return true
                val scheme = uri.scheme?.lowercase(Locale.US) ?: return true
                val rawTarget = uri.toString()
                val targetUrl = if (scheme == "http" && req.isForMainFrame) {
                    UrlSecurityValidator.upgradeMainFrameHttpToHttps(rawTarget) ?: return true
                } else if (scheme == "https") {
                    rawTarget
                } else {
                    // Never allow intent:// or market:// inside popup to hijack out to native Chess.com APK!
                    return true
                }

                if (!req.isForMainFrame) {
                    return !UrlSecurityValidator.isAllowedWebViewRequestUrl(targetUrl)
                }

                return when (UrlSecurityValidator.decideMainFrameNavigation(targetUrl, approvedCustomHost)) {
                    UrlSecurityValidator.MainFrameNavigationAction.ALLOW_IN_WEBVIEW -> {
                        cancelPopupAboutBlankTimeout()
                        val isAuth = UrlSecurityValidator.isExternalOAuthProviderUrl(targetUrl) ||
                            UrlSecurityValidator.isSensitiveAuthUrl(targetUrl)
                        if (isAuth) {
                            sawOAuthInPopup = true
                            markPendingOAuthCookiePurge(targetUrl)
                            updatePopupHeaderHost(targetUrl)
                            if (scheme == "http") {
                                view?.loadUrl(targetUrl)
                                true
                            } else {
                                false
                            }
                        } else if (!sawOAuthInPopup) {
                            // Normal target="_blank" chess gameplay link -> hand straight to main chessWebView
                            dismissInAppOAuthPopup()
                            navigateMainWebViewFromPopup(targetUrl)
                            true
                        } else {
                            // OAuth redirect completed back to non-auth chess page inside popup -> flush cookies & sync main WebView
                            try {
                                CookieManager.getInstance().flush()
                            } catch (_: Throwable) {
                            }
                            dismissInAppOAuthPopup()
                            navigateMainWebViewFromPopup(targetUrl)
                            true
                        }
                    }
                    UrlSecurityValidator.MainFrameNavigationAction.OPEN_IN_CUSTOM_TAB -> {
                        dismissInAppOAuthPopup()
                        openExternalUrlInCustomTab(Uri.parse(targetUrl))
                        true
                    }
                    UrlSecurityValidator.MainFrameNavigationAction.BLOCK -> {
                        view?.stopLoading()
                        dismissInAppOAuthPopup()
                        true
                    }
                }
            }

            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                val rawReqUrl = request?.url?.toString()
                val isMainFrame = request?.isForMainFrame == true
                val allowed = if (isMainFrame) {
                    UrlSecurityValidator.isAllowedWebViewRequestUrl(rawReqUrl, allowAboutBlank = true)
                } else {
                    UrlSecurityValidator.isAllowedWebViewSubresourceUrl(rawReqUrl)
                }
                if (allowed) {
                    noteExternalOAuthNavigationAndEnableCookies(rawReqUrl, isForMainFrame = isMainFrame)
                    return super.shouldInterceptRequest(view, request)
                }
                return WebResourceResponse(
                    "text/plain",
                    "UTF-8",
                    403,
                    "Forbidden",
                    emptyMap(),
                    ByteArrayInputStream(ByteArray(0))
                )
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                if (url.isNullOrBlank() || url.equals("about:blank", ignoreCase = true)) {
                    activeOAuthPopupHostLabel?.text = POPUP_NEUTRAL_LOADING_TITLE
                    return
                }
                if (!UrlSecurityValidator.isAllowedInAppMainFrameNavigation(url, approvedCustomHost)) {
                    view?.stopLoading()
                    dismissInAppOAuthPopup()
                    return
                }
                cancelPopupAboutBlankTimeout()
                if (UrlSecurityValidator.requiresPendingOAuthCookiePurge(url)) {
                    sawOAuthInPopup = true
                    markPendingOAuthCookiePurge(url)
                }
                updatePopupHeaderHost(url)
                syncWindowSecureAndOverlayProtection()
                updateExternalLivestreamOverlaysVisibility(activityVisible = activityResumed)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                try {
                    CookieManager.getInstance().flush()
                } catch (_: Throwable) {
                }
                if (!url.isNullOrBlank() && !url.equals("about:blank", ignoreCase = true)) {
                    if (!UrlSecurityValidator.isAllowedInAppMainFrameNavigation(url, approvedCustomHost)) {
                        view?.stopLoading()
                        dismissInAppOAuthPopup()
                        return
                    }
                    cancelPopupAboutBlankTimeout()
                    if (url.startsWith("https://", ignoreCase = true) &&
                        !UrlSecurityValidator.isExternalOAuthProviderUrl(url) &&
                        !UrlSecurityValidator.isSensitiveAuthUrl(url)
                    ) {
                        dismissInAppOAuthPopup()
                        navigateMainWebViewFromPopup(url)
                    }
                }
            }

            override fun onReceivedSslError(view: WebView?, handler: SslErrorHandler?, error: SslError?) {
                handler?.cancel()
                dismissInAppOAuthPopup()
            }
        }

        container.addView(popupWv, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            0,
            1f
        ))

        // CRITICAL-01: Latch activeOAuthPopupWebView and enforce FLAG_SECURE + hide external overlays
        // BEFORE attaching the popup view to workspaceContainer or returning to resultMsg.sendToTarget()!
        activeOAuthPopupContainer = container
        activeOAuthPopupWebView = popupWv
        activeOAuthPopupHostLabel = hostLabel
        clearOverlayForAuthScreen()
        scrubInAppCaptureMemory(releaseBitmap = false)
        syncWindowSecureAndOverlayProtection()
        updateExternalLivestreamOverlaysVisibility(activityVisible = activityResumed)
        setOAuthThirdPartyCookiesEnabled(true)

        val blankTimeout = Runnable {
            if (activeOAuthPopupWebView === popupWv) {
                val curPopupUrl = try {
                    popupWv.url
                } catch (_: Throwable) {
                    null
                }
                if (curPopupUrl.isNullOrBlank() ||
                    curPopupUrl.equals("about:blank", ignoreCase = true) ||
                    !curPopupUrl.startsWith("https://", ignoreCase = true) ||
                    !UrlSecurityValidator.isAllowedInAppMainFrameNavigation(curPopupUrl, approvedCustomHost)
                ) {
                    try {
                        popupWv.stopLoading()
                    } catch (_: Throwable) {
                    }
                    dismissInAppOAuthPopup()
                }
            }
        }
        popupAboutBlankTimeoutRunnable = blankTimeout
        mainHandler.postDelayed(blankTimeout, POPUP_ABOUT_BLANK_TIMEOUT_MS)

        workspaceContainer.addView(
            container,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        return popupWv
    }

    private fun cancelPopupAboutBlankTimeout() {
        popupAboutBlankTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        popupAboutBlankTimeoutRunnable = null
    }

    private fun updatePopupHeaderHost(rawUrl: String?) {
        activeOAuthPopupHostLabel?.text = formatPopupHeaderTitle(rawUrl, approvedCustomHost)
    }

    private fun dismissInAppOAuthPopup(recomputeWindowSecurity: Boolean = true) {
        cancelPopupAboutBlankTimeout()
        val popupWv = activeOAuthPopupWebView
        val container = activeOAuthPopupContainer
        val hadPopup = popupWv != null || container != null
        activeOAuthPopupWebView = null
        activeOAuthPopupContainer = null
        activeOAuthPopupHostLabel = null
        if (container != null && this::workspaceContainer.isInitialized) {
            try {
                workspaceContainer.removeView(container)
            } catch (_: Throwable) {
            }
        }
        if (popupWv != null) {
            try {
                (popupWv.parent as? ViewGroup)?.removeView(popupWv)
                popupWv.stopLoading()
                popupWv.destroy()
            } catch (_: Throwable) {
            }
        }
        isPasswordInputFocused = false
        passwordLatchedInPopup = false
        if (!recomputeWindowSecurity) return

        val mainUrl = if (!webViewDestroyed && this::chessWebView.isInitialized) chessWebView.url else null
        if (!pendingMainFrameAuthNavigation &&
            !UrlSecurityValidator.isExternalOAuthProviderUrl(mainUrl) &&
            !UrlSecurityValidator.isSensitiveAuthUrl(mainUrl)
        ) {
            passwordSessionLatched = false
            passwordLatchedOriginPath = null
            lastPasswordInteractionElapsedMs = 0L
            passwordCooldownUntilElapsedMs = 0L
        }
        syncWindowSecureAndOverlayProtection()
        updateExternalLivestreamOverlaysVisibility(activityVisible = activityResumed)
        if (hadPopup && this::settingsStore.isInitialized) {
            completePendingOAuthCookiePurgeOnGameplayArrival()
        }
    }

    private fun completePendingOAuthCookiePurgeOnGameplayArrival() {
        if (!settingsStore.isPendingOAuthCookiePurge() && !sawExternalOAuthInSession) return
        if (activeOAuthPopupWebView != null) return
        pendingOAuthPurgeRunnable?.let { mainHandler.removeCallbacks(it) }
        val runnable = Runnable {
            pendingOAuthPurgeRunnable = null
            if (!this::settingsStore.isInitialized) return@Runnable
            if (!settingsStore.isPendingOAuthCookiePurge() && !sawExternalOAuthInSession) return@Runnable
            val currentUrl = if (!webViewDestroyed && this::chessWebView.isInitialized) chessWebView.url else null
            if (shouldExecuteDeferredOAuthCookiePurge(
                    hasActiveOAuthPopup = activeOAuthPopupWebView != null,
                    isPasswordFocused = isPasswordInputFocused,
                    pendingMainFrameAuthNav = pendingMainFrameAuthNavigation,
                    currentMainFrameUrl = currentUrl
                )
            ) {
                val hostsSnapshot = collectObservedAndStoredOAuthHosts()
                setOAuthThirdPartyCookiesEnabled(false)
                WebSessionCleaner.purgeExternalOAuthProviderCookiesOnly(hostsSnapshot)
                clearObservedOAuthHosts()
                sawExternalOAuthInSession = false
                settingsStore.clearPendingOAuthCookiePurge()
            }
        }
        pendingOAuthPurgeRunnable = runnable
        mainHandler.postDelayed(runnable, OAUTH_COOKIE_PURGE_SETTLE_DELAY_MS)
    }

    private fun openCustomUrlDialog() {
        val prefillUrl = if (this::chessWebView.isInitialized && !webViewDestroyed) {
            chessWebView.url?.takeIf { !it.isNullOrBlank() && it != "about:blank" }
                ?: settingsStore.settings.inAppChessUrl
        } else {
            settingsStore.settings.inAppChessUrl
        }
        val input = EditText(this).apply {
            setText(prefillUrl)
            setSelection(text.length)
            hint = "https://www.chess.com/play/online"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            @SuppressLint("InlinedApi")
            imeOptions = EditorInfo.IME_ACTION_GO or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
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
                loadChessUrl(input.text?.toString().orEmpty(), isExplicitUserInput = true)
            }
            .setNeutralButton("Xoá phiên đăng nhập") { _, _ ->
                clearWebSessionData()
            }
            .setNegativeButton("Huỷ", null)
            .create()

        input.setOnEditorActionListener { _, actionId, event ->
            val isEnter = actionId == EditorInfo.IME_ACTION_GO ||
                actionId == EditorInfo.IME_ACTION_DONE ||
                (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
            if (isEnter) {
                loadChessUrl(input.text?.toString().orEmpty(), isExplicitUserInput = true)
                dialog.dismiss()
                true
            } else {
                false
            }
        }
        dialog.show()
        applyWindowOverlayProtection(dialog.window)
    }

    private fun requestManualSync() {
        settledBaseline = null
        pendingManualSync = true
        pendingSync = true
    }

    private fun resetLiveTrackingCache(clearEvaluatedThumb: Boolean = true) {
        prevFrameThumb = null
        if (clearEvaluatedThumb) {
            lastEvaluatedThumb = null
            settledBaseline = null
        }
        holdingPieceSinceMs = 0L
        premoveQueuedSinceMs = 0L
        pendingConfirmFen = null
        needsFollowUpCheck = false
        consecutiveRejectedFrames = 0
        mainHandler.post {
            if (this::boardOverlayView.isInitialized) {
                syncOverlaysArrowsSuppressed(false)
            }
        }
    }

    private fun currentRegionForFrame(w: Int, h: Int, norm: NormalizedRect): BoardDetector.DetectedRegion {
        val left = (norm.left * w).roundToInt().coerceIn(0, max(0, w - 1))
        val top = (norm.top * h).roundToInt().coerceIn(0, max(0, h - 1))
        val size = min((norm.width() * w).roundToInt(), (norm.height() * h).roundToInt()).coerceAtLeast(1)
        val cached = cachedDetectedRegion
        if (cached != null &&
            abs(cached.left - left) <= 2 &&
            abs(cached.top - top) <= 2 &&
            abs(cached.size - size) <= 2
        ) {
            return cached
        }
        return BoardDetector.DetectedRegion(left, top, size, 1f).also { cachedDetectedRegion = it }
    }

    private fun enterModalOccludedState(curThumb: IntArray?, norm: NormalizedRect?) {
        modalOccludedActive = true
        engineReqGen.incrementAndGet()
        stockfish.stopCurrentSearch()
        currentSuggestions = emptyList()
        pendingConfirmFen = null
        needsFollowUpCheck = false
        holdingPieceSinceMs = 0L
        premoveQueuedSinceMs = 0L
        consecutiveRejectedFrames = 0
        if (curThumb != null) {
            lastEvaluatedThumb = curThumb
            settledBaseline = SettledBaseline(curThumb, norm)
        }
        mainHandler.post {
            syncOverlaysArrowsSuppressed(false)
            syncOverlaysDisplay(
                suggestions = emptyList(),
                evaluation = LiveStateRepository.current.analysis?.evaluation,
                orientation = vision.orientation,
                showArrows = settingsStore.settings.showOverlayArrows,
                showEvalBar = settingsStore.settings.showOverlayEvalBar,
                arrowOpacityPercent = settingsStore.settings.arrowOpacityPercent
            )
            LiveStateRepository.update {
                it.copy(
                    inAppModeActive = true,
                    isModalOccluded = true,
                    analysis = it.analysis?.copy(suggestions = emptyList()),
                    statusMessage = "Ván cờ kết thúc / bị che — đang chờ ván mới…"
                )
            }
            renderAllFloatingHuds(LiveStateRepository.current)
        }
    }

    private fun clearWebSessionData() {
        WebSessionCleaner.clearAllWebSessionData(
            context = this,
            settingsStore = settingsStore,
            activeWebView = if (this::chessWebView.isInitialized && !webViewDestroyed) chessWebView else null,
            onBeforeNavigateBlank = {
                cancelPendingOAuthPurgeRunnable()
                clearObservedOAuthHosts()
                sawExternalOAuthInSession = false
                isPasswordInputFocused = false
                passwordSessionLatched = false
                passwordLatchedInPopup = false
                lastPasswordInteractionElapsedMs = 0L
                passwordCooldownUntilElapsedMs = 0L
                passwordLatchedOriginPath = null
                pendingMainFrameAuthNavigation = false
                approvedCustomHost = null
                setOAuthThirdPartyCookiesEnabled(false)
                pendingPersistSafeUrl = null
                clearOverlayForAuthScreen()
                scrubInAppCaptureMemory(releaseBitmap = false)
            },
            onComplete = {
                if (!isFinishing && !isDestroyed && this::chessWebView.isInitialized && !webViewDestroyed) {
                    loadChessUrl(URL_CHESS_COM, isExplicitUserInput = false)
                    Toast.makeText(
                        this,
                        "Đã xoá sạch phiên đăng nhập & cookie Web",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        )
    }

    private fun setOAuthThirdPartyCookiesEnabled(enabled: Boolean) {
        val applyToggle = Runnable {
            if (!this::chessWebView.isInitialized || webViewDestroyed) return@Runnable
            try {
                CookieManager.getInstance().setAcceptThirdPartyCookies(chessWebView, enabled)
            } catch (_: Throwable) {
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            applyToggle.run()
        } else {
            mainHandler.post(applyToggle)
        }
    }

    private fun clearOverlayForAuthScreen() {
        hasValidBoardSync = false
        detectedNormRect = null
        cachedDetectedRegion = null
        currentSuggestions = emptyList()
        engineReqGen.incrementAndGet()
        if (this::stockfish.isInitialized) {
            stockfish.stopCurrentSearch()
        }
        val clearUi = Runnable {
            syncWindowSecureAndOverlayProtection()
            updateExternalLivestreamOverlaysVisibility(activityVisible = activityResumed)
            if (this::boardOverlayView.isInitialized) {
                syncOverlaysBoardNormRect(null)
                syncOverlaysDisplay(
                    suggestions = emptyList(),
                    evaluation = null,
                    orientation = vision.orientation,
                    showArrows = false,
                    showEvalBar = false,
                    arrowOpacityPercent = settingsStore.settings.arrowOpacityPercent
                )
            }
            LiveStateRepository.update {
                it.copy(
                    inAppModeActive = true,
                    analysis = null,
                    statusMessage = "🔒 Đang đăng nhập — tạm dừng quét bảo mật"
                )
            }
            if (this::floatingHudView.isInitialized) {
                renderAllFloatingHuds(LiveStateRepository.current)
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            clearUi.run()
        } else {
            mainHandler.post(clearUi)
        }
    }

    private fun extractOriginAndPath(rawUrl: String?): String? {
        val sanitized = UrlSecurityValidator.sanitizeUserChessUrl(rawUrl) ?: return null
        return normalizeGameplayRouteKey(sanitized.loadableUrl)
    }

    private fun releasePasswordLatchIfNavigatedToGameplay(url: String?) {
        if (!passwordSessionLatched &&
            !passwordLatchedInPopup &&
            passwordCooldownUntilElapsedMs == 0L &&
            lastPasswordInteractionElapsedMs == 0L
        ) {
            return
        }
        val currentOriginPath = extractOriginAndPath(url)
        if (shouldReleasePasswordLatchOnGameplay(
                passwordSessionLatched = passwordSessionLatched ||
                    passwordLatchedInPopup ||
                    passwordCooldownUntilElapsedMs > 0L,
                hasActiveOAuthPopup = activeOAuthPopupWebView != null,
                isPasswordFocused = isPasswordInputFocused,
                latchedOriginPath = passwordLatchedOriginPath,
                currentOriginPath = currentOriginPath,
                currentUrl = url
            )
        ) {
            passwordSessionLatched = false
            passwordLatchedInPopup = false
            lastPasswordInteractionElapsedMs = 0L
            passwordCooldownUntilElapsedMs = 0L
            passwordLatchedOriginPath = null
            syncWindowSecureAndOverlayProtection()
            updateExternalLivestreamOverlaysVisibility(activityVisible = activityResumed)
        }
    }

    private fun isSensitiveAuthState(
        url: String? = if (this::chessWebView.isInitialized && !webViewDestroyed) chessWebView.url else null
    ): Boolean {
        val cooldownActive = passwordCooldownUntilElapsedMs > 0L &&
            SystemClock.elapsedRealtime() < passwordCooldownUntilElapsedMs
        return computeIsSensitiveAuthState(
            hasActiveOAuthPopup = activeOAuthPopupWebView != null,
            pendingMainFrameAuthNavigation = pendingMainFrameAuthNavigation,
            isPasswordInputFocused = isPasswordInputFocused,
            passwordSessionLatched = passwordSessionLatched,
            passwordLatchedInPopup = passwordLatchedInPopup,
            passwordCooldownActive = cooldownActive,
            currentUrl = url
        )
    }

    private fun scrubInAppCaptureMemory(releaseBitmap: Boolean = false) {
        captureScrubGen.incrementAndGet()
        val bmp = uiCaptureBitmap
        if (captureMemoryDirty || releaseBitmap) {
            if (bmp != null && !bmp.isRecycled) {
                bmp.eraseColor(0)
            }
            if (transferPixels.isNotEmpty()) {
                transferPixels.fill(0)
            }
            if (workerPixels.isNotEmpty()) {
                workerPixels.fill(0)
            }
            uiThumbScratch48.fill(0)
            prevFrameThumb?.fill(0)
            prevFrameThumb = null
            lastEvaluatedThumb?.fill(0)
            lastEvaluatedThumb = null
            lastFailedProbeThumb?.fill(0)
            lastFailedProbeThumb = null
            settledBaseline?.thumb?.fill(0)
            settledBaseline = null
            captureMemoryDirty = false

            visionHandler?.post {
                if (workerPixels.isNotEmpty()) {
                    workerPixels.fill(0)
                }
                prevFrameThumb?.fill(0)
                prevFrameThumb = null
                lastEvaluatedThumb?.fill(0)
                lastEvaluatedThumb = null
                lastFailedProbeThumb?.fill(0)
                lastFailedProbeThumb = null
                settledBaseline?.thumb?.fill(0)
                settledBaseline = null
            }
        }
        if (releaseBitmap) {
            if (bmp != null && !bmp.isRecycled) {
                bmp.recycle()
            }
            uiCaptureBitmap = null
            uiCaptureCanvas = null
            transferPixels = IntArray(0)
            workerPixels = IntArray(0)
            capW = 0
            capH = 0
        }
    }

    private fun captureAndDispatchFrame() {
        if (!activityResumed || webViewDestroyed || visionBusy.get()) return
        // Privacy guard: permanent FLAG_SECURE is already active on Window; pause capture & scrub RAM on auth/password state
        if (isSensitiveAuthState(chessWebView.url)) {
            scrubInAppCaptureMemory(releaseBitmap = false)
            return
        }
        val vw = chessWebView.width
        val vh = chessWebView.height
        if (vw < 160 || vh < 160) return

        val targetW = min(512, max(384, vw / 2))
        val targetH = ((targetW.toFloat() * vh) / vw).roundToInt().coerceAtLeast(240)

        var bmp = uiCaptureBitmap
        var canvas = uiCaptureCanvas
        if (bmp == null || bmp.isRecycled || bmp.width != targetW || bmp.height != targetH || canvas == null) {
            bmp?.let {
                if (!it.isRecycled) {
                    try { it.eraseColor(0) } catch (_: Throwable) {}
                    it.recycle()
                }
            }
            bmp = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
            canvas = Canvas(bmp)
            uiCaptureBitmap = bmp
            uiCaptureCanvas = canvas
            transferPixels = IntArray(targetW * targetH)
            workerPixels = IntArray(targetW * targetH)
            settledBaseline = null
            capW = targetW
            capH = targetH
        }

        captureMemoryDirty = true
        canvas.drawColor(Color.BLACK)
        canvas.save()
        canvas.scale(targetW.toFloat() / vw.toFloat(), targetH.toFloat() / vh.toFloat())
        canvas.translate(-chessWebView.scrollX.toFloat(), -chessWebView.scrollY.toFloat())
        chessWebView.draw(canvas)
        canvas.restore()

        val frameW = capW
        val frameH = capH
        val frameLen = frameW * frameH
        val buf = transferPixels
        if (buf.size < frameLen) return
        bmp.getPixels(buf, 0, frameW, 0, 0, frameW, frameH)

        // Check 48x48 thumb diff BEFORE copying full pixels — eliminates 9–13 MB/s heap churn!
        val now = System.currentTimeMillis()
        val baseline = settledBaseline
        val isGameOver = hasValidBoardSync && gameTracker.position.isGameOver()
        val heartbeatDue = hasValidBoardSync &&
            currentSuggestions.isEmpty() &&
            !modalOccludedActive &&
            !isGameOver &&
            (now - lastHeartbeatMs) >= 650L

        if (baseline != null &&
            !pendingSync &&
            !pendingScrollRelocate &&
            !needsFollowUpCheck &&
            !heartbeatDue
        ) {
            val sampled = extractThumb48Into(buf, frameW, frameH, baseline.norm, uiThumbScratch48)
            if (sampled && maxSquareDiff48(baseline.thumb, uiThumbScratch48) <= 2.1f) {
                return
            }
        }

        var workerBuf = workerPixels
        if (workerBuf.size < frameLen) {
            workerBuf = IntArray(frameLen)
            workerPixels = workerBuf
        }
        val dispatchScrubGen = captureScrubGen.get()
        System.arraycopy(buf, 0, workerBuf, 0, frameLen)
        if (!visionBusy.compareAndSet(false, true)) return

        visionHandler?.post {
            try {
                if (dispatchScrubGen == captureScrubGen.get() && !isPasswordInputFocused) {
                    processCapturedPixels(workerBuf, frameW, frameH)
                }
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
                cachedDetectedRegion = relocated
                val norm = NormalizedRect(
                    relocated.left.toFloat() / w,
                    relocated.top.toFloat() / h,
                    (relocated.left + relocated.size).toFloat() / w,
                    (relocated.top + relocated.size).toFloat() / h
                )
                detectedNormRect = norm
                val thumb = extractBoardThumb48(pixels, w, h, norm)
                lastEvaluatedThumb = thumb
                settledBaseline = if (thumb != null) SettledBaseline(thumb, norm) else null
                mainHandler.post {
                    boardOverlayView.setBoardNormRect(norm)
                    boardOverlayView.setArrowsSuppressed(false)
                    floatingHudView.avoidBoardOverlap(norm, workspaceContainer.height)
                }
                return
            } else {
                // Board scrolled completely out of viewport: clear stale overlay box & arrows cleanly
                hasValidBoardSync = false
                modalOccludedActive = false
                detectedNormRect = null
                cachedDetectedRegion = null
                currentSuggestions = emptyList()
                engineReqGen.incrementAndGet()
                stockfish.stopCurrentSearch()
                val fullThumb = extractFullFrameThumb48(pixels, w, h)
                lastFailedProbeThumb = fullThumb
                settledBaseline = if (fullThumb != null) SettledBaseline(fullThumb, null) else null
                mainHandler.post {
                    syncOverlaysArrowsSuppressed(false)
                    syncOverlaysBoardNormRect(null)
                    syncOverlaysDisplay(
                        suggestions = emptyList(),
                        evaluation = null,
                        orientation = vision.orientation,
                        showArrows = settingsStore.settings.showOverlayArrows,
                        showEvalBar = false,
                        arrowOpacityPercent = settingsStore.settings.arrowOpacityPercent
                    )
                    LiveStateRepository.update {
                        it.copy(
                            boardNormRect = null,
                            isModalOccluded = false,
                            analysis = null,
                            statusMessage = "Đang tự tìm bàn cờ — hãy cuộn về bàn cờ…"
                        )
                    }
                    renderAllFloatingHuds(LiveStateRepository.current)
                }
                return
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
            val fullThumb = extractFullFrameThumb48(pixels, w, h)
            val prevFailed = lastFailedProbeThumb
            val staticUnchanged = prevFailed != null &&
                fullThumb != null &&
                maxSquareDiff48(prevFailed, fullThumb) <= 2.5f
            if (staticUnchanged) {
                settledBaseline = SettledBaseline(prevFailed!!, null)
                return
            }
            if (now - lastAutoProbeMs >= 650L) {
                lastAutoProbeMs = now
                val probe = BoardDetector.locateBoard(pixels, w, h)
                if (probe != null && probe.size >= 80) {
                    lastFailedProbeThumb = null
                    cachedDetectedRegion = probe
                    handleSyncPixels(pixels, w, h, isManualUserSync = false)
                    staticSinceMs = now
                } else {
                    lastFailedProbeThumb = fullThumb
                    settledBaseline = if (fullThumb != null) SettledBaseline(fullThumb, null) else null
                }
            }
            return
        }

        val norm = detectedNormRect ?: return
        val curThumb = extractBoardThumb48(pixels, w, h, norm) ?: return

        if (modalOccludedActive) {
            val prevEval = lastEvaluatedThumb
            val diff = if (prevEval != null) maxSquareDiff48(prevEval, curThumb) else 999f
            if (diff > 2.2f) {
                val reg = currentRegionForFrame(w, h, norm)
                if (BoardDetector.isCenterModalOccluded(pixels, w, h, reg)) {
                    lastEvaluatedThumb = curThumb
                    settledBaseline = SettledBaseline(curThumb, norm)
                } else {
                    modalOccludedActive = false
                    settledBaseline = null
                    LiveStateRepository.update { it.copy(isModalOccluded = false) }
                    handleSyncPixels(pixels, w, h, isManualUserSync = false)
                    staticSinceMs = now
                }
            } else {
                settledBaseline = SettledBaseline(curThumb, norm)
            }
            return
        }

        val prevFrame = prevFrameThumb
        val frameMotion = if (prevFrame != null) maxSquareDiff48(prevFrame, curThumb) else 0f
        prevFrameThumb = curThumb

        if (frameMotion > 4.0f) {
            // Keep settledBaseline unchanged while animating so next frame is guaranteed to dispatch!
            staticSinceMs = now
            return
        }

        val prevEval = lastEvaluatedThumb
        val deltaFromEvaluated = if (prevEval != null) maxSquareDiff48(prevEval, curThumb) else 999f
        val isGameOver = gameTracker.position.isGameOver()
        val heartbeatDue = currentSuggestions.isEmpty() && !isGameOver && (now - lastHeartbeatMs) >= 650L

        if (deltaFromEvaluated > 2.2f || needsFollowUpCheck || heartbeatDue) {
            handleLivePixels(pixels, w, h, norm, curThumb, now)
        } else if (prevEval != null) {
            settledBaseline = SettledBaseline(prevEval, norm)
        }
    }

    private fun handleSyncPixels(pixels: IntArray, w: Int, h: Int, isManualUserSync: Boolean) {
        val prevBoardFen = gameTracker.position.boardFen()
        val prevWhiteToMove = gameTracker.position.whiteToMove
        val wasSynced = hasValidBoardSync

        // Do NOT clear lastEvaluatedThumb before sync succeeds!
        resetLiveTrackingCache(clearEvaluatedThumb = false)
        val detected = BoardDetector.locateBoard(pixels, w, h)
        if (detected == null || detected.size < 80) {
            hasValidBoardSync = false
            modalOccludedActive = false
            detectedNormRect = null
            cachedDetectedRegion = null
            engineReqGen.incrementAndGet()
            stockfish.stopCurrentSearch()
            currentSuggestions = emptyList()
            val fullThumb = extractFullFrameThumb48(pixels, w, h)
            lastFailedProbeThumb = fullThumb
            settledBaseline = if (fullThumb != null) SettledBaseline(fullThumb, null) else null
            mainHandler.post {
                syncOverlaysBoardNormRect(null)
                syncOverlaysDisplay(
                    suggestions = emptyList(),
                    evaluation = null,
                    orientation = vision.orientation,
                    showArrows = settingsStore.settings.showOverlayArrows,
                    showEvalBar = false,
                    arrowOpacityPercent = settingsStore.settings.arrowOpacityPercent
                )
                LiveStateRepository.update {
                    it.copy(
                        boardNormRect = null,
                        isModalOccluded = false,
                        analysis = null,
                        statusMessage = "Đang tự tìm bàn cờ — hãy mở ván cờ trên trang web…"
                    )
                }
                renderAllFloatingHuds(LiveStateRepository.current)
            }
            return
        }

        lastFailedProbeThumb = null
        cachedDetectedRegion = detected
        val norm = NormalizedRect(
            detected.left.toFloat() / w,
            detected.top.toFloat() / h,
            (detected.left + detected.size).toFloat() / w,
            (detected.top + detected.size).toFloat() / h
        )
        detectedNormRect = norm

        if (enableModalOcclusionPause && BoardDetector.isCenterModalOccluded(pixels, w, h, detected)) {
            hasValidBoardSync = true
            mainHandler.post { syncOverlaysBoardNormRect(norm) }
            enterModalOccludedState(extractBoardThumb48(pixels, w, h, norm), norm)
            return
        }
        modalOccludedActive = false

        val canonical = vision.cropAndCanonicalize(pixels, w, h, detected.left, detected.top, detected.size)
        val opening = vision.inferOpeningPosition(canonical, maxPlies = 5, arrowMask = null)

        if (opening != null) {
            val pos = ChessPosition.fromFen(opening.fen) ?: ChessPosition.start()
            vision.calibrate(canonical, pos.boardFen(), opening.orientation, arrowMask = null)
            gameTracker.reset(pos, opening.movesUci.lastOrNull())
            hasValidBoardSync = true
            val thumb = extractBoardThumb48(pixels, w, h, norm)
            lastEvaluatedThumb = thumb
            settledBaseline = if (thumb != null) SettledBaseline(thumb, norm) else null
            val statusMsg = if (opening.movesUci.isEmpty()) {
                "Đã đồng bộ bàn đầu · Tự học bộ cờ"
            } else {
                "Đã đồng bộ (${opening.movesUci.size} nước đầu) · Tự học bộ cờ"
            }
            publishPositionUpdate(norm, statusMsg)
            runEngineForCurrentPosition()
            return
        }

        val preferredOri = if (wasSynced && !isManualUserSync) vision.orientation else null
        var rec = vision.recognizeBestOrientation(canonical, null, preferredOri)
        if (vision.isInvertedCampBitboards(rec.whiteBitboard, rec.blackBitboard)) {
            vision.orientation = if (vision.orientation == "white") "black" else "white"
            rec = vision.recognize(canonical, arrowMask = null)
        }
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
                gameTracker.correctTurnFromHighlight(rec.highlightedPair, rec.singleHighlightSquare)
                false
            } else {
                reconciled.outcome != GameStateTracker.Outcome.ADVANCED
            }
        }

        if (!needFullResync) {
            gameTracker.correctTurnFromHighlight(rec.highlightedPair, rec.singleHighlightSquare)
        } else {
            var obsPos = ChessPosition.fromFen("${rec.boardFen} w - - 0 1")
            var geoHl = if (obsPos != null) inferGeometricHighlightMove(obsPos, rec.highlightedPair) else null
            var inferredTurn = resolveSyncTurn(
                boardFen = rec.boardFen,
                hl = rec.highlightedPair,
                isManualUserSync = isManualUserSync,
                prevBoardFen = prevBoardFen,
                prevWhiteToMove = prevWhiteToMove,
                wasSynced = wasSynced
            )
            var synced = gameTracker.resyncPiecePlacement(
                rec.boardFen,
                inferredTurn,
                geoHl?.first,
                geoHl == null
            )

            if (!synced) {
                val origOri = vision.orientation
                val canTryAltOri = java.lang.Long.bitCount(rec.occupiedBitboard) <= 14 ||
                    vision.isInvertedCampBitboards(rec.whiteBitboard, rec.blackBitboard)
                if (canTryAltOri) {
                    val altOri = if (origOri == "white") "black" else "white"
                    vision.orientation = altOri
                    val altRec = vision.recognize(canonical, arrowMask = null)
                    if (!vision.isInvertedCampBitboards(altRec.whiteBitboard, altRec.blackBitboard)) {
                        rec = altRec
                        obsPos = ChessPosition.fromFen("${rec.boardFen} w - - 0 1")
                        geoHl = if (obsPos != null) inferGeometricHighlightMove(obsPos, rec.highlightedPair) else null
                        inferredTurn = resolveSyncTurn(
                            boardFen = rec.boardFen,
                            hl = rec.highlightedPair,
                            isManualUserSync = isManualUserSync,
                            prevBoardFen = prevBoardFen,
                            prevWhiteToMove = prevWhiteToMove,
                            wasSynced = wasSynced
                        )
                        synced = gameTracker.resyncPiecePlacement(
                            rec.boardFen,
                            inferredTurn,
                            geoHl?.first,
                            geoHl == null
                        )
                    }
                    if (!synced) {
                        vision.orientation = origOri
                    }
                }
            }

            if (!synced) {
                hasValidBoardSync = false
                engineReqGen.incrementAndGet()
                stockfish.stopCurrentSearch()
                currentSuggestions = emptyList()
                val fullThumb = extractFullFrameThumb48(pixels, w, h)
                lastFailedProbeThumb = fullThumb
                settledBaseline = if (fullThumb != null) SettledBaseline(fullThumb, null) else null
                mainHandler.post {
                    syncOverlaysBoardNormRect(norm)
                    syncOverlaysDisplay(
                        suggestions = emptyList(),
                        evaluation = null,
                        orientation = vision.orientation,
                        showArrows = settingsStore.settings.showOverlayArrows,
                        showEvalBar = false,
                        arrowOpacityPercent = settingsStore.settings.arrowOpacityPercent
                    )
                    LiveStateRepository.update {
                        it.copy(
                            boardNormRect = norm,
                            isModalOccluded = false,
                            analysis = null,
                            learnedThemeCount = vision.learnedThemeCount,
                            statusMessage = "Chưa rõ thế cờ — hãy mở bàn cờ rõ nét để tự đồng bộ"
                        )
                    }
                    renderAllFloatingHuds(LiveStateRepository.current)
                }
                return
            }
        }

        hasValidBoardSync = true
        val thumb = extractBoardThumb48(pixels, w, h, norm)
        lastEvaluatedThumb = thumb
        settledBaseline = if (thumb != null) SettledBaseline(thumb, norm) else null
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
        val region = currentRegionForFrame(w, h, norm)
        if (region.size < 64) return

        if (enableModalOcclusionPause && BoardDetector.isCenterModalOccluded(pixels, w, h, region)) {
            enterModalOccludedState(curThumb, norm)
            return
        }

        liveFrameVerifyCounter++
        if (liveFrameVerifyCounter % 8 == 0) {
            if (!BoardDetector.verifyCachedRegion(pixels, w, h, region)) {
                cachedDetectedRegion = null
                settledBaseline = null
                pendingScrollRelocate = true
                return
            }
        }

        val canonical = vision.cropAndCanonicalize(pixels, w, h, region.left, region.top, region.size)
        // Overlays are never drawn into chessWebView's Canvas, so arrowMask is always null!
        val rec = vision.recognize(canonical, arrowMask = null)

        val obsCount = java.lang.Long.bitCount(rec.occupiedBitboard)
        val curCount = java.lang.Long.bitCount(gameTracker.position.occupiedBitboard)
        if ((obsCount == 32 && curCount <= 29) ||
            vision.isInvertedCampBitboards(rec.whiteBitboard, rec.blackBitboard)
        ) {
            hasValidBoardSync = false
            settledBaseline = null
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

        if (res.outcome == GameStateTracker.Outcome.HOLDING_PIECE) {
            premoveQueuedSinceMs = 0L
            if (holdingPieceSinceMs == 0L) {
                holdingPieceSinceMs = nowMs
            }
            if (nowMs - holdingPieceSinceMs <= 850L) {
                // NEVER set lastEvaluatedThumb = curThumb or settledBaseline on HOLDING_PIECE!
                pendingConfirmFen = null
                consecutiveRejectedFrames = 0
                needsFollowUpCheck = true
                settledBaseline = null
                return
            } else {
                res = GameStateTracker.ReconciliationResult(
                    GameStateTracker.Outcome.REJECTED,
                    gameTracker.position,
                    detail = "Quá thời gian giữ quân (>850ms)"
                )
            }
        } else {
            holdingPieceSinceMs = 0L
        }

        if (res.outcome == GameStateTracker.Outcome.PREMOVE_QUEUED) {
            if (premoveQueuedSinceMs == 0L) {
                premoveQueuedSinceMs = nowMs
            }
            pendingConfirmFen = null
            consecutiveRejectedFrames = 0
            if (nowMs - premoveQueuedSinceMs < 350L) {
                needsFollowUpCheck = true
                settledBaseline = null
            } else {
                needsFollowUpCheck = false
                lastEvaluatedThumb = curThumb
                settledBaseline = SettledBaseline(curThumb, norm)
            }
            mainHandler.post {
                LiveStateRepository.update {
                    it.copy(statusMessage = "Đã đặt Premove · Chờ đối thủ đi")
                }
                renderAllFloatingHuds(LiveStateRepository.current)
            }
            return
        }

        if (res.outcome == GameStateTracker.Outcome.REJECTED && rec.occupiedBitboard != 0L) {
            val occRes = gameTracker.reconcileOccupancyAndColors(
                whiteMask = rec.whiteBitboard,
                blackMask = rec.blackBitboard,
                highlightedSquares = rec.highlightedPair,
                singleHighlightSquare = rec.singleHighlightSquare,
                maxPlies = 4,
                maxMismatches = 1,
                allowFuzzyOrMultiPlyCommit = secondConfirmReady
            )
            if (occRes.outcome == GameStateTracker.Outcome.HOLDING_PIECE) {
                if (holdingPieceSinceMs == 0L) {
                    holdingPieceSinceMs = nowMs
                }
                if (nowMs - holdingPieceSinceMs <= 850L) {
                    pendingConfirmFen = null
                    consecutiveRejectedFrames = 0
                    needsFollowUpCheck = true
                    settledBaseline = null
                    return
                }
            } else if (occRes.outcome == GameStateTracker.Outcome.PREMOVE_QUEUED) {
                if (premoveQueuedSinceMs == 0L) {
                    premoveQueuedSinceMs = nowMs
                }
                pendingConfirmFen = null
                consecutiveRejectedFrames = 0
                if (nowMs - premoveQueuedSinceMs < 350L) {
                    needsFollowUpCheck = true
                    settledBaseline = null
                } else {
                    needsFollowUpCheck = false
                    lastEvaluatedThumb = curThumb
                    settledBaseline = SettledBaseline(curThumb, norm)
                }
                return
            } else {
                res = occRes
            }
        }
        premoveQueuedSinceMs = 0L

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
                    holdingPieceSinceMs = 0L
                    premoveQueuedSinceMs = 0L
                    needsFollowUpCheck = false
                    consecutiveRejectedFrames = 0
                    lastEvaluatedThumb = curThumb
                    settledBaseline = SettledBaseline(curThumb, norm)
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
                settledBaseline = null
            }
            res.outcome == GameStateTracker.Outcome.UNCHANGED -> {
                pendingConfirmFen = null
                holdingPieceSinceMs = 0L
                premoveQueuedSinceMs = 0L
                needsFollowUpCheck = false
                consecutiveRejectedFrames = 0
                lastEvaluatedThumb = curThumb
                settledBaseline = SettledBaseline(curThumb, norm)
                if (gameTracker.correctTurnFromHighlight(rec.highlightedPair, rec.singleHighlightSquare)) {
                    publishPositionUpdate(norm, "Đã tự chuẩn hoá lượt đi")
                    runEngineForCurrentPosition()
                }
            }
            res.outcome == GameStateTracker.Outcome.ADVANCED -> {
                pendingConfirmFen = null
                holdingPieceSinceMs = 0L
                premoveQueuedSinceMs = 0L
                needsFollowUpCheck = false
                consecutiveRejectedFrames = 0
                lastEvaluatedThumb = curThumb
                settledBaseline = SettledBaseline(curThumb, norm)
                staticSinceMs = nowMs
                if (this::ghostVideoRecorder.isInitialized && ghostVideoRecorder.isRecording) {
                    val curPos = gameTracker.position
                    val snd = when {
                        curPos.isGameOver() -> MoveSoundPlayer.SoundKind.GAME_END
                        curPos.isInCheck() -> MoveSoundPlayer.SoundKind.CHECK
                        res.lastMoveSan?.contains('x') == true -> MoveSoundPlayer.SoundKind.CAPTURE
                        res.lastMoveSan?.startsWith("O-O") == true -> MoveSoundPlayer.SoundKind.CASTLE
                        else -> MoveSoundPlayer.SoundKind.MOVE
                    }
                    ghostVideoRecorder.notifyChessMoveSound(snd)
                }
                publishPositionUpdate(norm, "Đã nhận ${res.lastMoveSan ?: res.lastMoveUci ?: ""}")
                runEngineForCurrentPosition()
            }
            else -> {
                pendingConfirmFen = null
                needsFollowUpCheck = true
                settledBaseline = null
                consecutiveRejectedFrames++

                if (!BoardDetector.verifyCachedRegion(pixels, w, h, region)) {
                    if (enableModalOcclusionPause && BoardDetector.isCenterModalOccluded(pixels, w, h, region)) {
                        enterModalOccludedState(curThumb, norm)
                    } else {
                        cachedDetectedRegion = null
                        pendingScrollRelocate = true
                    }
                    return
                }

                val obsPos = ChessPosition.fromFen("${rec.boardFen} w - - 0 1")
                val isPlausible = obsPos != null &&
                    obsPos.isPlausiblePieceCounts() &&
                    (rec.occupiedBitboard == 0L || rec.occupiedBitboard == obsPos.occupiedBitboard)

                if (gameTracker.shouldAutoResync(rec.boardFen, isPlausible, nowMs)) {
                    consecutiveRejectedFrames = 0
                    pendingSync = true
                }
            }
        }
    }

    private fun publishPositionUpdate(norm: NormalizedRect, statusMsg: String) {
        modalOccludedActive = false
        val pos = gameTracker.position
        val checkSq = if (pos.isInCheck(pos.whiteToMove)) {
            val k = pos.kingSquare(pos.whiteToMove)
            if (k >= 0) ChessPosition.squareName(k) else null
        } else null

        currentSuggestions = emptyList()

        mainHandler.post {
            syncWindowSecureAndOverlayProtection()
            syncOverlaysBoardNormRect(norm)
            syncOverlaysArrowsSuppressed(false)
            syncOverlaysDisplay(
                suggestions = emptyList(),
                evaluation = LiveStateRepository.current.analysis?.evaluation,
                orientation = vision.orientation,
                showArrows = settingsStore.settings.showOverlayArrows,
                showEvalBar = settingsStore.settings.showOverlayEvalBar,
                arrowOpacityPercent = settingsStore.settings.arrowOpacityPercent
            )
            if (!isLivestreamStealthActive) {
                floatingHudView.avoidBoardOverlap(norm, workspaceContainer.height)
            }
            LiveStateRepository.update {
                it.copy(
                    inAppModeActive = true,
                    isProtectedBlackFrame = false,
                    isModalOccluded = false,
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
            renderAllFloatingHuds(LiveStateRepository.current)
        }
    }

    private data class SmartPremove(
        val uci: String,
        val san: String,
        val reason: String
    )

    private fun runEngineForCurrentPosition() {
        val pos = gameTracker.position
        val expectedFen = pos.toFen()
        val cfg = settingsStore.settings

        if (pos.isGameOver()) {
            engineReqGen.incrementAndGet()
            stockfish.stopCurrentSearch()
            val termEval = if (pos.isInCheck()) {
                EvalScore(EvalType.MATE, if (pos.whiteToMove) -1 else 1)
            } else {
                EvalScore(EvalType.CP, 0)
            }
            val snap = AnalysisSnapshot(
                fen = expectedFen,
                bestMove = null,
                bestSan = null,
                evaluation = termEval,
                depth = 0,
                suggestions = emptyList()
            )
            currentSuggestions = emptyList()
            mainHandler.post {
                if (gameTracker.position.toFen() != expectedFen) return@post
                syncOverlaysDisplay(
                    suggestions = emptyList(),
                    evaluation = termEval,
                    orientation = vision.orientation,
                    showArrows = cfg.showOverlayArrows,
                    showEvalBar = cfg.showOverlayEvalBar,
                    arrowOpacityPercent = cfg.arrowOpacityPercent
                )
                LiveStateRepository.update {
                    it.copy(
                        analysis = snap,
                        statusMessage = if (pos.isCheckmate()) {
                            "Chiếu hết · Đang chờ ván mới…"
                        } else {
                            "Hoà cờ · Đang chờ ván mới…"
                        }
                    )
                }
                renderAllFloatingHuds(LiveStateRepository.current)
            }
            return
        }

        val myGen = engineReqGen.incrementAndGet()
        val playerIsWhite = vision.orientation == "white"
        val isPlayerTurn = pos.whiteToMove == playerIsWhite

        val openingKey = if (pos.whiteToMove) cfg.whiteOpeningKey else cfg.blackOpeningKey
        val movetime = if (isPlayerTurn) cfg.movetimeMs else min(cfg.movetimeMs, 140)
        val multipv = if (isPlayerTurn) cfg.moveCount else 1

        stockfish.analyzeAsync(pos, movetime, multipv, cfg.elo) { rawSnap ->
            if (myGen != engineReqGen.get() || modalOccludedActive || gameTracker.position.toFen() != expectedFen) {
                return@analyzeAsync
            }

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
                val premove = if (cfg.showOverlayPremove) {
                    computeSmartPremove(pos, cfg.elo, myGen, expectedFen)
                } else {
                    null
                }
                if (myGen != engineReqGen.get() || modalOccludedActive || gameTracker.position.toFen() != expectedFen) {
                    return@analyzeAsync
                }
                val premoveList = if (premove != null) {
                    listOf(
                        MoveSuggestion(
                            move = premove.uci,
                            san = premove.san,
                            category = MoveCategory.PREMOVE,
                            reason = premove.reason
                        )
                    )
                } else emptyList()
                rawSnap.copy(
                    bestMove = premove?.uci ?: "Chờ đối thủ",
                    bestSan = premove?.san ?: "Chờ đối thủ",
                    suggestions = premoveList,
                    isPremove = premove != null
                )
            }

            currentSuggestions = finalSnap.suggestions

            mainHandler.post {
                if (myGen != engineReqGen.get() || modalOccludedActive || gameTracker.position.toFen() != expectedFen) {
                    return@post
                }
                syncOverlaysDisplay(
                    suggestions = finalSnap.suggestions,
                    evaluation = finalSnap.evaluation,
                    orientation = vision.orientation,
                    showArrows = cfg.showOverlayArrows,
                    showEvalBar = cfg.showOverlayEvalBar,
                    arrowOpacityPercent = cfg.arrowOpacityPercent
                )
                LiveStateRepository.update {
                    val topSuggestion = finalSnap.suggestions.firstOrNull()
                    val topReason = topSuggestion?.reason.orEmpty()
                    val promoVi = topSuggestion?.promotionVietnameseLabel()
                    val baseMoveTxt = finalSnap.bestSan ?: finalSnap.bestMove ?: "-"
                    val moveTxt = if (promoVi != null) "$baseMoveTxt ($promoVi)" else baseMoveTxt
                    it.copy(
                        analysis = finalSnap,
                        statusMessage = if (isPlayerTurn) {
                            when {
                                topReason.contains("Alien Gambit") -> "$topReason: $moveTxt"
                                topReason == "Trong sách khai cuộc" -> "Sách khai cuộc: $moveTxt"
                                else -> "Gợi ý: $moveTxt"
                            }
                        } else if (finalSnap.isPremove) {
                            topReason.ifEmpty { "Premove sẵn sàng" }
                        } else {
                            "Lượt đối thủ · Đang theo dõi"
                        }
                    )
                }
                renderAllFloatingHuds(LiveStateRepository.current)
            }
        }
    }

    private fun computeSmartPremove(
        pos: ChessPosition,
        elo: Int?,
        reqGen: Long,
        expectedFen: String
    ): SmartPremove? {
        if (reqGen != engineReqGen.get() || modalOccludedActive || gameTracker.position.toFen() != expectedFen) {
            return null
        }
        val replies = pos.legalMoves()
        if (replies.isEmpty()) return null
        if (replies.size == 1) {
            val only = replies[0]
            val after = pos.applyMove(only)
            if (after.isGameOver()) return null
            val res = stockfish.analyzeSync(after, movetimeMs = 150, multipv = 1, elo = elo)
            if (reqGen != engineReqGen.get() || modalOccludedActive || gameTracker.position.toFen() != expectedFen) {
                return null
            }
            val bm = res.bestMove ?: return null
            val mv = after.parseUciMove(bm) ?: return null
            val san = after.toSan(mv)
            return SmartPremove(
                uci = bm,
                san = san,
                reason = "Premove $san · đối thủ chỉ có ${pos.toSan(only)}"
            )
        }
        val mating = MoveQualityClassifier.findMatingPremove(pos) ?: return null
        if (reqGen != engineReqGen.get() || modalOccludedActive || gameTracker.position.toFen() != expectedFen) {
            return null
        }
        val sampleAfter = pos.applyMove(replies[0])
        val mv = sampleAfter.parseUciMove(mating.first)
        val san = if (mv != null) sampleAfter.toSan(mv) else mating.first
        return SmartPremove(
            uci = mating.first,
            san = san,
            reason = mating.second
        )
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

    private fun resolveSyncTurn(
        boardFen: String,
        hl: Pair<Int, Int>?,
        isManualUserSync: Boolean,
        prevBoardFen: String,
        prevWhiteToMove: Boolean,
        wasSynced: Boolean
    ): Boolean {
        val pos = ChessPosition.fromFen("$boardFen w - - 0 1") ?: return true
        if (boardFen == ChessPosition.STARTING_BOARD_FEN) return true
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

    private fun extractThumb48Into(
        pixels: IntArray,
        w: Int,
        h: Int,
        norm: NormalizedRect?,
        dest: IntArray
    ): Boolean {
        val thumbSize = 48
        if (dest.size < thumbSize * thumbSize || w < 32 || h < 32 || pixels.size < w * h) return false
        val left = if (norm != null) (norm.left * w).roundToInt().coerceIn(0, w - 1) else 0
        val top = if (norm != null) (norm.top * h).roundToInt().coerceIn(0, h - 1) else 0
        val right = if (norm != null) (norm.right * w).roundToInt().coerceIn(1, w) else w
        val bottom = if (norm != null) (norm.bottom * h).roundToInt().coerceIn(1, h) else h
        val rw = right - left
        val rh = bottom - top
        if (rw < 32 || rh < 32) return false

        val stepX = rw.toFloat() / thumbSize
        val stepY = rh.toFloat() / thumbSize
        for (y in 0 until thumbSize) {
            val py = (top + (y + 0.5f) * stepY).toInt().coerceIn(0, h - 1)
            val rowOff = py * w
            val dstOff = y * thumbSize
            for (x in 0 until thumbSize) {
                val px = (left + (x + 0.5f) * stepX).toInt().coerceIn(0, w - 1)
                dest[dstOff + x] = pixels[rowOff + px]
            }
        }
        return true
    }

    private fun extractFullFrameThumb48(pixels: IntArray, w: Int, h: Int): IntArray? {
        val small = IntArray(48 * 48)
        return if (extractThumb48Into(pixels, w, h, null, small)) small else null
    }

    private fun extractBoardThumb48(pixels: IntArray, w: Int, h: Int, norm: NormalizedRect): IntArray? {
        val small = IntArray(48 * 48)
        return if (extractThumb48Into(pixels, w, h, norm, small)) small else null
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

    private fun refreshTopSitePills(url: String?) {
        if (!this::chessComPill.isInitialized) return
        val kind = UrlSecurityValidator.classifySiteOrigin(url)
        val isChessCom = kind is UrlSecurityValidator.SiteOriginKind.ChessCom
        val isLichess = kind is UrlSecurityValidator.SiteOriginKind.Lichess
        val isCustom = kind is UrlSecurityValidator.SiteOriginKind.Custom

        chessComPill.background = pillBg(isChessCom)
        chessComPill.setTextColor(Color.parseColor(if (isChessCom) "#D9FF61" else "#E8EBE2"))

        lichessPill.background = pillBg(isLichess)
        lichessPill.setTextColor(Color.parseColor(if (isLichess) "#D9FF61" else "#E8EBE2"))

        customUrlPill.background = pillBg(isCustom)
        customUrlPill.setTextColor(Color.parseColor(if (isCustom) "#D9FF61" else "#E8EBE2"))
        customUrlPill.text = if (kind is UrlSecurityValidator.SiteOriginKind.Custom) {
            "🔗 " + UrlSecurityValidator.formatVisibleDomainLabel(kind.host, maxLen = 22)
        } else {
            "🔗 URL"
        }
    }

    private fun pillBg(active: Boolean): GradientDrawable {
        return GradientDrawable().apply {
            setColor(Color.parseColor(if (active) "#242F19" else "#1D2318"))
            cornerRadius = dp(8).toFloat()
            setStroke(dp(1), Color.parseColor(if (active) "#D9FF61" else "#34402B"))
        }
    }

    private fun normalizeGameplayRouteKey(url: String?): String? {
        if (url.isNullOrBlank() || url.equals("about:blank", ignoreCase = true)) return null
        return try {
            val u = Uri.parse(url)
            val host = u.host?.lowercase(Locale.ROOT) ?: return null
            val path = u.path?.trimEnd('/')?.ifEmpty { "/" } ?: "/"
            "$host$path"
        } catch (_: Throwable) {
            null
        }
    }

    private fun buildHudCallbacks(): FloatingHudView.Callbacks {
        return object : FloatingHudView.Callbacks {
            override fun onCleanScreenshotClicked() {
                captureAndExportCleanWebViewScreenshot()
            }

            override fun onCleanVideoClicked() {
                handleCleanVideoButtonTapped()
            }

            override fun onLivestreamClicked() {
                handleLivestreamButtonTapped()
            }

            override fun onOpenVipModalClicked() {
                if (isLivestreamStealthActive) {
                    stopLivestreamStealthMode()
                }
                showInAppVipPaywallModal(
                    tier = ApkVipTier.VIDEO_10K,
                    autoStartVideoOnUnlock = false
                )
            }

            override fun onOpenLiveVipModalClicked() {
                if (isLivestreamStealthActive) {
                    stopLivestreamStealthMode()
                }
                handleLiveVipManageTapped()
            }

            override fun onStopClicked() {
                if (isLivestreamStealthActive) {
                    stopLivestreamStealthMode()
                    return
                }
                requestSafeExitActivity()
            }
        }
    }

    private fun applyNeutralChessTaskDescription() {
        try {
            val sizePx = dp(48).coerceAtLeast(48)
            val iconBmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
            val c = Canvas(iconBmp)
            val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
            val pad = sizePx * 0.12f
            val half = (sizePx - pad * 2f) * 0.5f
            p.color = Color.parseColor("#1E281B")
            c.drawRoundRect(0f, 0f, sizePx.toFloat(), sizePx.toFloat(), sizePx * 0.18f, sizePx * 0.18f, p)
            p.color = Color.parseColor("#EEEED2")
            c.drawRect(pad, pad, pad + half, pad + half, p)
            c.drawRect(pad + half, pad + half, pad + half * 2f, pad + half * 2f, p)
            p.color = Color.parseColor("#769656")
            c.drawRect(pad + half, pad, pad + half * 2f, pad + half, p)
            c.drawRect(pad, pad + half, pad + half, pad + half * 2f, p)
            @Suppress("DEPRECATION")
            setTaskDescription(ActivityManager.TaskDescription("Chess Web", iconBmp, Color.parseColor("#141911")))
        } catch (_: Throwable) {
        }
    }

    private fun queryRealScreenSizePx(): Pair<Int, Int> {
        val wm = getSystemService(WINDOW_SERVICE) as? WindowManager
        if (wm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val b = wm.maximumWindowMetrics.bounds
            return max(360, b.width()) to max(360, b.height())
        }
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm?.defaultDisplay?.getRealMetrics(dm)
        return if (dm.widthPixels >= 360 && dm.heightPixels >= 360) {
            dm.widthPixels to dm.heightPixels
        } else {
            val resDm = resources.displayMetrics
            max(360, resDm.widthPixels) to max(360, resDm.heightPixels)
        }
    }

    private fun mapWebViewNormToScreenNorm(norm: NormalizedRect?): NormalizedRect? {
        if (norm == null || !this::chessWebView.isInitialized || webViewDestroyed) return null
        val wvW = chessWebView.width
        val wvH = chessWebView.height
        if (wvW < 64 || wvH < 64) return null
        val (screenW, screenH) = queryRealScreenSizePx()
        extBoardOverlayView?.setScreenMetrics(screenW, screenH)
        chessWebView.getLocationOnScreen(tmpWebViewLoc)
        val wx = tmpWebViewLoc[0].toFloat()
        val wy = tmpWebViewLoc[1].toFloat()
        return NormalizedRect(
            left = (wx + norm.left * wvW) / screenW,
            top = (wy + norm.top * wvH) / screenH,
            right = (wx + norm.right * wvW) / screenW,
            bottom = (wy + norm.bottom * wvH) / screenH
        )
    }

    private fun syncOverlaysBoardNormRect(norm: NormalizedRect?) {
        if (this::boardOverlayView.isInitialized) {
            boardOverlayView.setBoardNormRect(norm)
        }
        val ext = extBoardOverlayView
        if (ext != null) {
            ext.setBoardNormRect(mapWebViewNormToScreenNorm(norm))
        }
    }

    private fun syncOverlaysArrowsSuppressed(suppressed: Boolean) {
        if (this::boardOverlayView.isInitialized) {
            boardOverlayView.setArrowsSuppressed(suppressed)
        }
        extBoardOverlayView?.setArrowsSuppressed(suppressed)
    }

    private fun syncOverlaysDisplay(
        suggestions: List<MoveSuggestion>,
        evaluation: EvalScore?,
        orientation: String,
        showArrows: Boolean,
        showEvalBar: Boolean,
        arrowOpacityPercent: Int
    ) {
        if (this::boardOverlayView.isInitialized) {
            boardOverlayView.updateDisplay(
                suggestions = suggestions,
                evaluation = evaluation,
                orientation = orientation,
                showArrows = showArrows,
                showEvalBar = showEvalBar,
                arrowOpacityPercent = arrowOpacityPercent
            )
        }
        extBoardOverlayView?.updateDisplay(
            suggestions = suggestions,
            evaluation = evaluation,
            orientation = orientation,
            showArrows = showArrows,
            showEvalBar = showEvalBar,
            arrowOpacityPercent = arrowOpacityPercent
        )
    }

    private fun renderAllFloatingHuds(snap: LiveStatusSnapshot) {
        if (this::floatingHudView.isInitialized) {
            floatingHudView.render(snap)
        }
        extFloatingHudView?.render(snap)
    }

    private fun showSafeInAppToast(message: String, duration: Int = Toast.LENGTH_SHORT) {
        if (isLivestreamStealthActive) {
            // Never trigger Android window Toasts inside the recorded Chess Web Task during Livestream!
            LiveStateRepository.update { it.copy(statusMessage = message) }
            renderAllFloatingHuds(LiveStateRepository.current)
            return
        }
        Toast.makeText(this, message, duration).show()
    }

    private fun schedulePendingAutoCleanVideoStart(attempt: Int = 0) {
        if (!pendingAutoStartCleanVideo) return
        mainHandler.postDelayed({
            if (isFinishing || isDestroyed || !pendingAutoStartCleanVideo) return@postDelayed
            if (!this::chessWebView.isInitialized || chessWebView.width < 64 || chessWebView.height < 64) {
                if (attempt < 10) {
                    schedulePendingAutoCleanVideoStart(attempt + 1)
                }
                return@postDelayed
            }
            pendingAutoStartCleanVideo = false
            handleCleanVideoButtonTapped()
        }, 450L)
    }

    private fun schedulePendingAutoLivestreamStart(attempt: Int = 0) {
        if (!pendingAutoStartLivestream) return
        mainHandler.postDelayed({
            if (isFinishing || isDestroyed || !pendingAutoStartLivestream) return@postDelayed
            if (!this::chessWebView.isInitialized || chessWebView.width < 64 || chessWebView.height < 64) {
                if (attempt < 10) {
                    schedulePendingAutoLivestreamStart(attempt + 1)
                }
                return@postDelayed
            }
            pendingAutoStartLivestream = false
            handleLivestreamButtonTapped()
        }, 380L)
    }

    private fun handleLiveVipManageTapped() {
        if (!ApkVipContract.isDeviceAndroid14OrAbove() && !acceptedBelowAndroid14InSession) {
            showInAppLiveWarningModal(Android14LivestreamWarningModalView.Mode.ANDROID_BELOW_14_DISCLAIMER) {
                acceptedBelowAndroid14InSession = true
                showInAppVipPaywallModal(
                    tier = ApkVipTier.LIVESTREAM_50K,
                    autoStartVideoOnUnlock = false,
                    autoStartLivestreamOnUnlock = false
                )
            }
            return
        }
        showInAppVipPaywallModal(
            tier = ApkVipTier.LIVESTREAM_50K,
            autoStartVideoOnUnlock = false,
            autoStartLivestreamOnUnlock = false
        )
    }

    private fun handleLivestreamButtonTapped() {
        if (isLivestreamStealthActive) {
            stopLivestreamStealthMode()
            return
        }
        val proceedAfterVersionGate = {
            if (!vipManager.isLiveVipCurrentlyActive()) {
                showInAppVipPaywallModal(
                    tier = ApkVipTier.LIVESTREAM_50K,
                    autoStartVideoOnUnlock = false,
                    autoStartLivestreamOnUnlock = true
                )
            } else {
                ensureOverlayPermissionThenShowPreLiveGuide()
            }
        }
        if (!ApkVipContract.isDeviceAndroid14OrAbove() && !acceptedBelowAndroid14InSession) {
            showInAppLiveWarningModal(Android14LivestreamWarningModalView.Mode.ANDROID_BELOW_14_DISCLAIMER) {
                acceptedBelowAndroid14InSession = true
                proceedAfterVersionGate()
            }
        } else {
            proceedAfterVersionGate()
        }
    }

    private fun ensureOverlayPermissionThenShowPreLiveGuide() {
        if (!Settings.canDrawOverlays(this)) {
            pendingStartLivestreamAfterOverlayGrant = true
            Toast.makeText(
                this,
                "Cần cấp quyền Hiển thị trên ứng dụng khác để tách mũi tên ra ngoài luồng Livestream",
                Toast.LENGTH_LONG
            ).show()
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            } catch (_: Throwable) {
            }
            return
        }
        showPreLiveSetupGuideAndActivate()
    }

    private fun showPreLiveSetupGuideAndActivate() {
        showInAppLiveWarningModal(Android14LivestreamWarningModalView.Mode.PRE_LIVE_SETUP_GUIDE) {
            startLivestreamStealthMode()
        }
    }

    private fun showInAppLiveWarningModal(
        mode: Android14LivestreamWarningModalView.Mode,
        onConfirmed: () -> Unit
    ) {
        if (activeLiveWarningModal != null || isFinishing || isDestroyed) return
        val modal = Android14LivestreamWarningModalView(
            context = this,
            mode = mode,
            onConfirm = {
                dismissInAppLiveWarningModal()
                onConfirmed()
            },
            onCancel = {
                dismissInAppLiveWarningModal()
            }
        )
        activeLiveWarningModal = modal
        workspaceContainer.addView(
            modal,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        modal.requestFocus()
    }

    private fun dismissInAppLiveWarningModal() {
        val modal = activeLiveWarningModal ?: return
        activeLiveWarningModal = null
        try {
            workspaceContainer.removeView(modal)
        } catch (_: Throwable) {
        }
    }

    private fun enforceActiveVipEntitlementsMidSession() {
        if (isFinishing || isDestroyed || !this::vipManager.isInitialized) return
        if (isLivestreamStealthActive && !vipManager.isLiveVipCurrentlyActive()) {
            stopLivestreamStealthMode()
            Toast.makeText(
                this,
                "Gói VIP Livestream đã hết hạn — đã tắt chế độ Livestream.",
                Toast.LENGTH_LONG
            ).show()
        }
        if (this::ghostVideoRecorder.isInitialized &&
            ghostVideoRecorder.isRecording &&
            !vipManager.isVipCurrentlyActive()
        ) {
            stopCleanVideoRecordingAndSave()
            showSafeInAppToast(
                "Gói VIP Quay Video đã hết hạn — đã lưu và dừng quay.",
                Toast.LENGTH_LONG
            )
        }
    }

    private fun startLivestreamStealthMode() {
        if (isLivestreamStealthActive || isFinishing || isDestroyed) return
        if (!vipManager.isLiveVipCurrentlyActive()) {
            showInAppVipPaywallModal(
                tier = ApkVipTier.LIVESTREAM_50K,
                autoStartVideoOnUnlock = false,
                autoStartLivestreamOnUnlock = true
            )
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            ensureOverlayPermissionThenShowPreLiveGuide()
            return
        }
        dismissInAppVipPaywallModal()
        dismissInAppLiveWarningModal()

        val wm = getSystemService(WINDOW_SERVICE) as? WindowManager ?: return
        extOverlayWindowManager = wm
        val (screenW, screenH) = queryRealScreenSizePx()
        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val extArrows = BoardOverlayView(this).apply {
            useLocalContainerBounds = false
            setScreenMetrics(screenW, screenH)
        }
        val arrowLp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val maxOp = (getSystemService(Context.INPUT_SERVICE) as? InputManager)
                    ?.maximumObscuringOpacityForTouch ?: 0.8f
                alpha = (maxOp * 0.95f).coerceIn(0.35f, 0.78f)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        val hudLp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(10)
            y = dp(44)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        val extHud = FloatingHudView(
            context = this,
            windowManager = wm,
            windowLayoutParams = hudLp,
            settingsStore = settingsStore,
            callbacks = buildHudCallbacks()
        )

        try {
            wm.addView(extArrows, arrowLp)
            wm.addView(extHud, hudLp)
        } catch (_: Throwable) {
            try { wm.removeView(extArrows) } catch (_: Throwable) {}
            try { wm.removeView(extHud) } catch (_: Throwable) {}
            return
        }

        extBoardOverlayView = extArrows
        extFloatingHudView = extHud
        extFloatingHudParams = hudLp
        isLivestreamStealthActive = true
        isLivestreamOverlayHiddenByVolume = false

        // Hide 100% of in-Task chrome & overlays so Android 14+ Single-App Share (`Chess Web`) records ONLY pure chessWebView!
        topBarView.visibility = View.GONE
        errorBanner.visibility = View.GONE
        boardOverlayView.visibility = View.GONE
        floatingHudView.visibility = View.GONE
        applyNeutralChessTaskDescription()
        syncWindowSecureAndOverlayProtection()

        val cfg = settingsStore.settings
        val snapBefore = LiveStateRepository.current
        syncOverlaysDisplay(
            suggestions = currentSuggestions,
            evaluation = snapBefore.analysis?.evaluation,
            orientation = snapBefore.orientation,
            showArrows = cfg.showOverlayArrows,
            showEvalBar = cfg.showOverlayEvalBar,
            arrowOpacityPercent = cfg.arrowOpacityPercent
        )

        LiveStateRepository.update {
            it.copy(
                isLivestreamStealthActive = true,
                isLivestreamOverlayHiddenByVolume = false,
                statusMessage = "📡 Đang bật Livestream (Chọn Một ứng dụng → Chess Web · Vol- ẩn nhanh)"
            )
        }
        renderAllFloatingHuds(LiveStateRepository.current)

        // Re-align board rect after topBarView (42dp) hides and chessWebView expands fullscreen
        mainHandler.postDelayed({
            if (!isFinishing && !isDestroyed && isLivestreamStealthActive) {
                settledBaseline = null
                pendingScrollRelocate = true
                detectedNormRect?.let { syncOverlaysBoardNormRect(it) }
            }
        }, 90L)
    }

    private fun stopLivestreamStealthMode() {
        if (!isLivestreamStealthActive) return
        isLivestreamStealthActive = false
        isLivestreamOverlayHiddenByVolume = false
        destroyExternalLivestreamOverlays()

        if (this::topBarView.isInitialized) {
            topBarView.visibility = View.VISIBLE
        }
        if (this::boardOverlayView.isInitialized) {
            boardOverlayView.visibility = View.VISIBLE
        }
        if (this::floatingHudView.isInitialized) {
            floatingHudView.visibility = View.VISIBLE
        }
        syncWindowSecureAndOverlayProtection()

        LiveStateRepository.update {
            it.copy(
                isLivestreamStealthActive = false,
                isLivestreamOverlayHiddenByVolume = false,
                statusMessage = "Đã tắt chế độ Livestream ẩn giao diện"
            )
        }
        renderAllFloatingHuds(LiveStateRepository.current)

        mainHandler.postDelayed({
            if (!isFinishing && !isDestroyed) {
                settledBaseline = null
                pendingScrollRelocate = true
            }
        }, 90L)
    }

    private fun toggleLivestreamVolumePanicHide() {
        if (!isLivestreamStealthActive) return
        val nextHidden = !isLivestreamOverlayHiddenByVolume
        isLivestreamOverlayHiddenByVolume = nextHidden
        updateExternalLivestreamOverlaysVisibility(activityVisible = activityResumed)
        LiveStateRepository.update {
            it.copy(
                isLivestreamOverlayHiddenByVolume = nextHidden,
                statusMessage = if (nextHidden) {
                    "Đã ẩn khẩn cấp bằng phím Âm lượng"
                } else {
                    "📡 Đã hiện lại mũi tên & HUD Livestream"
                }
            )
        }
        if (!nextHidden) {
            renderAllFloatingHuds(LiveStateRepository.current)
        }
    }

    private fun updateExternalLivestreamOverlaysVisibility(activityVisible: Boolean) {
        val show = shouldShowExternalLivestreamOverlays(
            isLivestreamStealthActive = isLivestreamStealthActive,
            activityVisible = activityVisible,
            hiddenByVolume = isLivestreamOverlayHiddenByVolume,
            isSensitiveAuth = isSensitiveAuthState()
        )
        extBoardOverlayView?.visibility = if (show) View.VISIBLE else View.GONE
        extFloatingHudView?.visibility = if (show) View.VISIBLE else View.GONE
    }

    private fun destroyExternalLivestreamOverlays() {
        val wm = extOverlayWindowManager
        val extArrows = extBoardOverlayView
        val extHud = extFloatingHudView
        extBoardOverlayView = null
        extFloatingHudView = null
        extFloatingHudParams = null
        if (wm != null) {
            if (extArrows != null) {
                try { wm.removeView(extArrows) } catch (_: Throwable) {}
            }
            if (extHud != null) {
                try { wm.removeView(extHud) } catch (_: Throwable) {}
            }
        }
    }

    private fun captureAndExportCleanWebViewScreenshot() {
        if (!this::chessWebView.isInitialized || webViewDestroyed) return
        if (isSensitiveAuthState()) {
            showSafeInAppToast("Đang ở màn hình đăng nhập bảo mật — chưa thể chụp ảnh")
            return
        }
        val cleanBmp = GhostWebViewVideoRecorder.captureCleanWebViewBitmap(chessWebView, maxWidth = 1080)
        if (cleanBmp == null) {
            showSafeInAppToast("Trang cờ chưa tải xong để chụp ảnh")
            return
        }
        val appCtx = applicationContext
        mediaExportExecutor.execute {
            val res = CleanMediaExporter.exportCleanScreenshot(appCtx, cleanBmp)
            try {
                cleanBmp.recycle()
            } catch (_: Throwable) {
            }
            mainHandler.post {
                if (isFinishing || isDestroyed) return@post
                res.onSuccess {
                    showSafeInAppToast("📷 Đã lưu ảnh sạch vào Bộ sưu tập (Screenshots)")
                }.onFailure { err ->
                    showSafeInAppToast("Không lưu được ảnh: ${err.message ?: "lỗi bộ nhớ"}")
                }
            }
        }
    }

    private fun handleCleanVideoButtonTapped() {
        if (ghostVideoRecorder.isRecording) {
            stopCleanVideoRecordingAndSave()
            return
        }
        if (!vipManager.isVipCurrentlyActive()) {
            if (isLivestreamStealthActive) {
                stopLivestreamStealthMode()
            }
            showInAppVipPaywallModal(
                tier = ApkVipTier.VIDEO_10K,
                autoStartVideoOnUnlock = true
            )
            return
        }
        startCleanVideoRecording()
    }

    private fun startCleanVideoRecording() {
        if (ghostVideoRecorder.isRecording || webViewDestroyed) return
        if (!vipManager.isVipCurrentlyActive()) {
            if (isLivestreamStealthActive) {
                stopLivestreamStealthMode()
            }
            showInAppVipPaywallModal(
                tier = ApkVipTier.VIDEO_10K,
                autoStartVideoOnUnlock = true
            )
            return
        }
        if (isSensitiveAuthState()) {
            showSafeInAppToast("Hãy hoàn tất đăng nhập tài khoản cờ trước khi bấm quay video")
            return
        }
        val started = ghostVideoRecorder.start(
            webViewProvider = { if (!webViewDestroyed && this::chessWebView.isInitialized) chessWebView else null },
            isPausedOrSensitiveProvider = { !activityResumed || isSensitiveAuthState() },
            onTickSeconds = { sec ->
                if (sec > 0 && sec % 2 == 0) {
                    enforceActiveVipEntitlementsMidSession()
                }
                LiveStateRepository.update {
                    it.copy(
                        isRecordingCleanVideo = true,
                        recordingElapsedSec = sec
                    )
                }
                if (!isFinishing && !isDestroyed && this::floatingHudView.isInitialized) {
                    renderAllFloatingHuds(LiveStateRepository.current)
                }
            },
            onError = { errMsg ->
                LiveStateRepository.update {
                    it.copy(
                        isRecordingCleanVideo = false,
                        recordingElapsedSec = 0
                    )
                }
                if (!isFinishing && !isDestroyed) {
                    if (this::floatingHudView.isInitialized) {
                        renderAllFloatingHuds(LiveStateRepository.current)
                    }
                    showSafeInAppToast(errMsg, Toast.LENGTH_LONG)
                }
            }
        )
        if (started) {
            LiveStateRepository.update {
                it.copy(
                    isRecordingCleanVideo = true,
                    recordingElapsedSec = 0
                )
            }
            renderAllFloatingHuds(LiveStateRepository.current)
            showSafeInAppToast("🎥 Đang quay video ẩn tool (video lưu ra không dính mũi tên & DuckChess)")
        }
    }

    private fun stopCleanVideoRecordingAndSave(onAfterExport: (() -> Unit)? = null) {
        if (!ghostVideoRecorder.isRecording) {
            onAfterExport?.invoke()
            return
        }
        LiveStateRepository.update {
            it.copy(
                isRecordingCleanVideo = false,
                recordingElapsedSec = 0
            )
        }
        if (this::floatingHudView.isInitialized) {
            renderAllFloatingHuds(LiveStateRepository.current)
        }
        val appCtx = applicationContext
        val silentToast = isLivestreamStealthActive
        ghostVideoRecorder.stopAndExport { result ->
            mainHandler.post {
                result.onSuccess {
                    if (silentToast && !isFinishing && !isDestroyed) {
                        showSafeInAppToast("🎥 Đã lưu video sạch vào Movies/ScreenRecordings")
                    } else {
                        Toast.makeText(
                            appCtx,
                            "🎥 Đã lưu video sạch vào Bộ sưu tập (Movies/ScreenRecordings)",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }.onFailure { err ->
                    if (silentToast && !isFinishing && !isDestroyed) {
                        showSafeInAppToast("Không xuất được video: ${err.message ?: "lỗi mã hoá"}")
                    } else {
                        Toast.makeText(
                            appCtx,
                            "Không xuất được video: ${err.message ?: "lỗi mã hoá"}",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
                onAfterExport?.invoke()
            }
        }
    }

    private fun showInAppVipPaywallModal(
        tier: ApkVipTier = ApkVipTier.VIDEO_10K,
        autoStartVideoOnUnlock: Boolean = false,
        autoStartLivestreamOnUnlock: Boolean = false
    ) {
        if (activeVipModal != null || isFinishing || isDestroyed) return
        val modal = VipPaywallModalView(
            context = this,
            vipManager = vipManager,
            tier = tier,
            onSaveQrBitmap = { qrBmp, code ->
                val copyBmp = qrBmp.copy(Bitmap.Config.ARGB_8888, false)
                val appCtx = applicationContext
                mediaExportExecutor.execute {
                    val saved = CleanMediaExporter.exportQrImageToGallery(appCtx, copyBmp, code)
                    try {
                        copyBmp.recycle()
                    } catch (_: Throwable) {
                    }
                    mainHandler.post {
                        if (!isFinishing && !isDestroyed) {
                            Toast.makeText(
                                this@InAppChessActivity,
                                saved.fold(
                                    onSuccess = { "💾 Đã lưu ảnh mã VietQR vào Thư viện ảnh" },
                                    onFailure = { "Không lưu được ảnh QR: ${it.message}" }
                                ),
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                }
            },
            onVipActivated = {
                dismissInAppVipPaywallModal()
                renderAllFloatingHuds(LiveStateRepository.current)
                if (autoStartLivestreamOnUnlock) {
                    ensureOverlayPermissionThenShowPreLiveGuide()
                } else if (autoStartVideoOnUnlock) {
                    startCleanVideoRecording()
                }
            },
            onDismissRequest = {
                dismissInAppVipPaywallModal()
            }
        )
        activeVipModal = modal
        workspaceContainer.addView(
            modal,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        modal.requestFocus()
    }

    private fun dismissInAppVipPaywallModal() {
        val modal = activeVipModal ?: return
        activeVipModal = null
        try {
            workspaceContainer.removeView(modal)
        } catch (_: Throwable) {
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    companion object {
        const val EXTRA_INITIAL_URL = "extra_initial_url"
        const val EXTRA_AUTO_START_CLEAN_VIDEO = "extra_auto_start_clean_video"
        const val EXTRA_AUTO_START_LIVESTREAM = "extra_auto_start_livestream"
        const val URL_CHESS_COM = "https://www.chess.com/play/online"
        const val URL_LICHESS = "https://lichess.org/"
        internal const val WORKSPACE_DOCUMENT_URI = "chessweb://workspace"
        internal const val POPUP_NEUTRAL_LOADING_TITLE = "Đang mở trang đăng nhập…"
        private const val POPUP_ABOUT_BLANK_TIMEOUT_MS = 2_000L
        private const val OAUTH_COOKIE_PURGE_SETTLE_DELAY_MS = 1_500L
        private const val PASSWORD_CAPTURE_COOLDOWN_MS = 20_000L

        @Volatile
        private var lastRendererCrashElapsedMs = -1L

        internal fun computeIsSensitiveAuthState(
            hasActiveOAuthPopup: Boolean,
            pendingMainFrameAuthNavigation: Boolean,
            isPasswordInputFocused: Boolean,
            passwordSessionLatched: Boolean,
            passwordLatchedInPopup: Boolean,
            passwordCooldownActive: Boolean,
            currentUrl: String?
        ): Boolean {
            return hasActiveOAuthPopup ||
                pendingMainFrameAuthNavigation ||
                isPasswordInputFocused ||
                passwordSessionLatched ||
                passwordLatchedInPopup ||
                passwordCooldownActive ||
                UrlSecurityValidator.isExternalOAuthProviderUrl(currentUrl) ||
                UrlSecurityValidator.isSensitiveAuthUrl(currentUrl)
        }

        internal fun shouldKeepWindowFlagSecure(
            isLivestreamStealthActive: Boolean,
            isSensitiveAuth: Boolean
        ): Boolean {
            return !isLivestreamStealthActive || isSensitiveAuth
        }

        internal fun shouldShowExternalLivestreamOverlays(
            isLivestreamStealthActive: Boolean,
            activityVisible: Boolean,
            hiddenByVolume: Boolean,
            isSensitiveAuth: Boolean
        ): Boolean {
            return isLivestreamStealthActive &&
                activityVisible &&
                !hiddenByVolume &&
                !isSensitiveAuth
        }

        internal fun shouldBlockObscuredTouch(
            isLivestreamStealthActive: Boolean,
            isSensitiveAuth: Boolean,
            motionEventFlags: Int
        ): Boolean {
            return (!isLivestreamStealthActive || isSensitiveAuth) &&
                (motionEventFlags and MotionEvent.FLAG_WINDOW_IS_OBSCURED) != 0
        }

        internal fun shouldExecuteDeferredOAuthCookiePurge(
            hasActiveOAuthPopup: Boolean,
            isPasswordFocused: Boolean,
            pendingMainFrameAuthNav: Boolean,
            currentMainFrameUrl: String?
        ): Boolean {
            return !hasActiveOAuthPopup &&
                !isPasswordFocused &&
                !pendingMainFrameAuthNav &&
                !currentMainFrameUrl.isNullOrBlank() &&
                !UrlSecurityValidator.isExternalOAuthProviderUrl(currentMainFrameUrl) &&
                !UrlSecurityValidator.isSensitiveAuthUrl(currentMainFrameUrl) &&
                !UrlSecurityValidator.requiresPendingOAuthCookiePurge(currentMainFrameUrl)
        }

        internal fun shouldReleasePasswordLatchOnGameplay(
            passwordSessionLatched: Boolean,
            hasActiveOAuthPopup: Boolean,
            isPasswordFocused: Boolean,
            latchedOriginPath: String?,
            currentOriginPath: String?,
            currentUrl: String?
        ): Boolean {
            if (!passwordSessionLatched) return false
            if (hasActiveOAuthPopup ||
                isPasswordFocused ||
                UrlSecurityValidator.isExternalOAuthProviderUrl(currentUrl) ||
                UrlSecurityValidator.isSensitiveAuthUrl(currentUrl)
            ) {
                return false
            }
            if (currentOriginPath.isNullOrBlank()) return false
            return latchedOriginPath == null || currentOriginPath != latchedOriginPath
        }

        internal fun shouldEnableOAuthCookiesForRequest(
            rawUrl: String?,
            isForMainFrame: Boolean,
            hasActiveOAuthPopup: Boolean
        ): Boolean {
            if (rawUrl.isNullOrBlank() || !UrlSecurityValidator.isExternalOAuthProviderUrl(rawUrl)) {
                return false
            }
            return isForMainFrame ||
                hasActiveOAuthPopup ||
                UrlSecurityValidator.isGoogleIdentityHost(rawUrl)
        }

        internal fun formatPopupHeaderTitle(rawUrl: String?, approvedCustomHost: String?): String {
            if (rawUrl.isNullOrBlank() || rawUrl.equals("about:blank", ignoreCase = true)) {
                return POPUP_NEUTRAL_LOADING_TITLE
            }
            if (!rawUrl.startsWith("https://", ignoreCase = true) ||
                !UrlSecurityValidator.isAllowedInAppMainFrameNavigation(rawUrl, approvedCustomHost)
            ) {
                return POPUP_NEUTRAL_LOADING_TITLE
            }
            val host = UrlSecurityValidator.sanitizeUserChessUrl(rawUrl)?.host
                ?: return POPUP_NEUTRAL_LOADING_TITLE
            val safeLabel = UrlSecurityValidator.formatVisibleDomainLabel(host, maxLen = 28)
            return "🔒 Đăng nhập · $safeLabel"
        }

        fun open(
            context: Context,
            initialUrl: String? = null,
            fromService: Boolean = false,
            autoStartCleanVideo: Boolean = false,
            autoStartLivestream: Boolean = false
        ) {
            launch(
                context = context,
                initialUrl = initialUrl,
                fromService = fromService,
                autoStartCleanVideo = autoStartCleanVideo,
                autoStartLivestream = autoStartLivestream
            )
        }

        fun launch(
            context: Context,
            initialUrl: String? = null,
            fromService: Boolean = false,
            autoStartCleanVideo: Boolean = false,
            autoStartLivestream: Boolean = false
        ) {
            val intent = Intent(context, InAppChessActivity::class.java).apply {
                data = Uri.parse(WORKSPACE_DOCUMENT_URI)
                addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT)
                if (!initialUrl.isNullOrBlank()) {
                    putExtra(EXTRA_INITIAL_URL, initialUrl)
                }
                if (autoStartCleanVideo) {
                    putExtra(EXTRA_AUTO_START_CLEAN_VIDEO, true)
                }
                if (autoStartLivestream) {
                    putExtra(EXTRA_AUTO_START_LIVESTREAM, true)
                }
                if (fromService || context !is Activity) {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }
            context.startActivity(intent)
        }
    }
}
