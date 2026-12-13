package com.duckchess.live.service

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowManager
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
import com.duckchess.live.ui.InAppChessActivity
import com.duckchess.live.ui.LiveMainActivity
import com.duckchess.live.vision.BoardDetector
import com.duckchess.live.vision.DuckVisionEngine
import java.io.File
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class LiveAnalyzerService : Service(), SettingsListener {
    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var settingsStore: SettingsStore
    private lateinit var stockfish: StockfishUciEngine
    private lateinit var vision: DuckVisionEngine
    private val gameTracker = GameStateTracker()
    private lateinit var session: LiveChessSession

    private var windowManager: WindowManager? = null
    private var displayManager: DisplayManager? = null
    private var boardOverlayView: BoardOverlayView? = null
    private var arrowParams: WindowManager.LayoutParams? = null
    private var floatingHudView: FloatingHudView? = null
    private var hudParams: WindowManager.LayoutParams? = null

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null

    @Volatile
    private var serviceAlive = false

    @Volatile
    private var pendingSync = false

    @Volatile
    private var pendingManualSync = false

    @Volatile
    private var hideOverlaysUntilMs = 0L

    @Volatile
    private var overlayViewportW = 0

    @Volatile
    private var overlayViewportH = 0

    @Volatile
    private var overlayBaselineRefreshAtMs = 0L

    private var realScreenW = 1080
    private var realScreenH = 2400
    private var screenDpi = 420
    private var capW = 540
    private var capH = 1200

    private var latestFrameBitmap: Bitmap? = null
    private var reusablePixels: IntArray = IntArray(0)
    private var latestFrameTimestampMs = 0L
    private var syncRequestedAtMs = 0L
    private var consecutiveBlackProbes = 0

    private val failsafeUnsuppressArrowsRunnable = Runnable {
        session.arrowsTemporarilySuppressed = false
        boardOverlayView?.setArrowsSuppressed(false)
        boardOverlayView?.nudgeCompositorFlush()
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            if (displayId == Display.DEFAULT_DISPLAY) {
                captureHandler?.post { ensureDisplayMetricsMatch() }
            }
        }
    }

    private val failsafeRestoreRunnable = Runnable {
        restoreOverlaysAfterSync()
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        serviceAlive = true
        settingsStore = SettingsStore.get(this)
        stockfish = StockfishUciEngine(this)
        vision = DuckVisionEngine(File(filesDir, "theme_bank_v1.json"))

        session = LiveChessSession(
            settingsStore = settingsStore,
            stockfish = stockfish,
            vision = vision,
            gameTracker = gameTracker,
            callbacks = object : LiveChessSession.HostCallbacks {
                override fun onBoardRectChanged(norm: NormalizedRect?) {
                    boardOverlayView?.setBoardNormRect(norm)
                }

                override fun onDisplayUpdated(
                    suggestions: List<MoveSuggestion>,
                    evaluation: EvalScore?,
                    orientation: String
                ) {
                    val cfg = settingsStore.settings
                    boardOverlayView?.updateDisplay(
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
                    floatingHudView?.render(snapshot)
                }

                override fun onAvoidBoardOverlap(norm: NormalizedRect) {
                    floatingHudView?.avoidBoardOverlap(norm, realScreenH)
                }

                override fun onRestoreOverlaysAfterSync() {
                    restoreOverlaysAfterSync()
                }

                override fun onRequestCompositorNudge() {
                    requestCompositorNudge()
                }

                override fun onSuppressArrowsForCleanRead() {
                    suppressOverlayArrowsForCleanRead()
                }

                override fun onRestoreSuppressedArrowsIfUnchanged() {
                    restoreSuppressedArrowsIfUnchanged()
                    overlayBaselineRefreshAtMs = System.currentTimeMillis() + 115L
                }

                override fun onScheduleOverlayBaselineRefresh() {
                    overlayBaselineRefreshAtMs = System.currentTimeMillis() + 115L
                }

                override fun onTriggerDelayedSync(delayMs: Long) {
                    triggerCleanSync(delayMs)
                }
            }
        )

        displayManager = getSystemService(DISPLAY_SERVICE) as? DisplayManager
        displayManager?.registerDisplayListener(displayListener, mainHandler)

        createOverlayWindows()
        updateOverlayVisibilityForHostApp(LiveStateRepository.isMainActivityVisible)
        LiveStateRepository.onMainActivityVisibilityChanged = { inHostApp ->
            mainHandler.post {
                updateOverlayVisibilityForHostApp(inHostApp)
            }
            if (!inHostApp && mediaProjection != null) {
                triggerCleanSync(180L)
            }
        }
        settingsStore.addListener(this)
        LiveStateRepository.update {
            it.copy(
                serviceRunning = true,
                learnedThemeCount = vision.learnedThemeCount,
                statusMessage = "Đang chờ cấp quyền quay màn hình…"
            )
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        captureHandler?.post { ensureDisplayMetricsMatch() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_SYNC_NOW -> {
                triggerCleanSync(manualUserRequest = true)
                return START_STICKY
            }
            ACTION_CLEAR_THEMES -> {
                vision.clearThemeBank()
                LiveStateRepository.update { it.copy(learnedThemeCount = 0) }
                return START_STICKY
            }
            ACTION_START_PROJECTION -> {
                val code = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                @Suppress("DEPRECATION")
                val data: Intent? = intent.getParcelableExtra(EXTRA_RESULT_DATA)
                if (code == Activity.RESULT_OK && data != null) {
                    startAsForeground()
                    startScreenCapture(code, data)
                }
                return START_STICKY
            }
        }
        return START_STICKY
    }

    override fun onSettingsChanged(settings: LiveSettings) {
        mainHandler.post {
            val snap = LiveStateRepository.current
            boardOverlayView?.updateDisplay(
                suggestions = session.currentSuggestions,
                evaluation = snap.analysis?.evaluation,
                orientation = snap.orientation,
                showArrows = settings.showOverlayArrows,
                showEvalBar = settings.showOverlayEvalBar,
                arrowOpacityPercent = settings.arrowOpacityPercent,
                showReplyArrow = settings.showReplyArrow
            )
            floatingHudView?.render(snap)
        }
        if (mediaProjection != null && gameTracker.position.toFen() == LiveStateRepository.current.fen) {
            session.runEngineForCurrentPosition()
        }
    }

    private fun startAsForeground() {
        val channelId = "duckchess_live_channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(channelId, "duckchess Live", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(ch)
        }
        val openApp = PendingIntent.getActivity(
            this, 0, Intent(this, LiveMainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, channelId)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        val notif = builder
            .setContentTitle("duckchess v3.0 đang theo dõi trực tiếp")
            .setContentText("Bấm ↻ trên khung nổi để đồng bộ bàn cờ")
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentIntent(openApp)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(101, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(101, notif)
        }
    }

    private fun createOverlayWindows() {
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        windowManager = wm
        refreshScreenMetrics()

        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val arrowView = BoardOverlayView(this).apply {
            setScreenMetrics(realScreenW, realScreenH)
            onViewportChanged = { vw, vh ->
                overlayViewportW = vw
                overlayViewportH = vh
                captureHandler?.post { ensureDisplayMetricsMatch() }
            }
        }
        val aParams = WindowManager.LayoutParams(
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
        }
        wm.addView(arrowView, aParams)
        boardOverlayView = arrowView
        arrowParams = aParams

        val hParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 24
            y = 140
        }
        val hud = FloatingHudView(
            this,
            wm,
            hParams,
            settingsStore,
            object : FloatingHudView.Callbacks {
                override fun onSyncClicked() {
                    if (mediaProjection == null) {
                        ProjectionRequestActivity.launch(this@LiveAnalyzerService)
                    } else {
                        triggerCleanSync(manualUserRequest = true)
                    }
                }

                override fun onStopClicked() {
                    stopSelf()
                }

                override fun onOpenInAppWebClicked() {
                    InAppChessActivity.launch(this@LiveAnalyzerService, fromService = true)
                    stopSelf()
                }
            }
        )
        wm.addView(hud, hParams)
        floatingHudView = hud
        hudParams = hParams
    }

    private fun queryPhysicalDisplayMetrics(): DisplayMetrics {
        val dm = DisplayMetrics()
        val disp = displayManager?.getDisplay(Display.DEFAULT_DISPLAY)
        if (disp != null) {
            @Suppress("DEPRECATION")
            disp.getRealMetrics(dm)
        } else {
            @Suppress("DEPRECATION")
            windowManager?.defaultDisplay?.getRealMetrics(dm)
        }
        val vw = overlayViewportW
        val vh = overlayViewportH
        if (vw >= 360 && vh >= 360 && dm.widthPixels > 0 && dm.heightPixels > 0) {
            val dmLandscape = dm.widthPixels > dm.heightPixels
            val viewLandscape = vw > vh
            if (dmLandscape != viewLandscape) {
                val tmp = dm.widthPixels
                dm.widthPixels = dm.heightPixels
                dm.heightPixels = tmp
            }
        }
        return dm
    }

    private fun refreshScreenMetrics() {
        val dm = queryPhysicalDisplayMetrics()
        realScreenW = max(360, dm.widthPixels)
        realScreenH = max(360, dm.heightPixels)
        screenDpi = max(160, dm.densityDpi)
        boardOverlayView?.setScreenMetrics(realScreenW, realScreenH)
    }

    private fun startScreenCapture(resultCode: Int, resultData: Intent) {
        stopCaptureOnly()
        refreshScreenMetrics()
        val mgr = getSystemService(MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager ?: return
        val proj = mgr.getMediaProjection(resultCode, resultData) ?: return
        mediaProjection = proj

        val thread = HandlerThread("duckchess-capture").apply { start() }
        captureThread = thread
        val handler = Handler(thread.looper)
        captureHandler = handler

        proj.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                mainHandler.post {
                    LiveStateRepository.update {
                        it.copy(
                            hasProjection = false,
                            statusMessage = "Quyền quay màn hình đã dừng — bấm ↻ để cấp lại"
                        )
                    }
                    floatingHudView?.render(LiveStateRepository.current)
                }
            }
        }, handler)

        capW = min(720, max(480, realScreenW / 2))
        capH = ((capW.toFloat() * realScreenH) / realScreenW).roundToInt().coerceAtLeast(360)
        val reader = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 2)
        imageReader = reader

        virtualDisplay = proj.createVirtualDisplay(
            "duckchess_live_display",
            capW,
            capH,
            max(160, (screenDpi * capW) / realScreenW),
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            handler
        )

        LiveStateRepository.update {
            it.copy(
                hasProjection = true,
                statusMessage = if (LiveStateRepository.isMainActivityVisible) {
                    "Đã bật theo dõi — hãy mở app cờ để bắt đầu"
                } else {
                    "Đang tìm bàn cờ & đồng bộ…"
                }
            )
        }
        if (!LiveStateRepository.isMainActivityVisible) {
            triggerCleanSync()
        }
        scheduleNextFrame(80L)
    }

    private fun updateOverlayVisibilityForHostApp(inHostApp: Boolean) {
        val vis = if (inHostApp) View.GONE else View.VISIBLE
        boardOverlayView?.visibility = vis
        floatingHudView?.visibility = vis
    }

    private fun requestCompositorNudge() {
        mainHandler.post {
            boardOverlayView?.nudgeCompositorFlush()
        }
    }

    private fun releaseLatestFrameBitmap() {
        val old = latestFrameBitmap
        latestFrameBitmap = null
        if (old != null && !old.isRecycled) {
            old.recycle()
        }
    }

    fun triggerCleanSync(delayMs: Long = 160L, manualUserRequest: Boolean = false) {
        val now = System.currentTimeMillis()
        syncRequestedAtMs = now
        if (manualUserRequest) {
            pendingManualSync = true
        }
        hideOverlaysUntilMs = now + max(150L, delayMs)
        mainHandler.post {
            boardOverlayView?.alpha = 0f
            floatingHudView?.alpha = 0f
            boardOverlayView?.nudgeCompositorFlush()
            floatingHudView?.invalidate()
            val t = System.currentTimeMillis()
            syncRequestedAtMs = t
            hideOverlaysUntilMs = t + max(140L, delayMs)
            if (manualUserRequest) {
                pendingManualSync = true
            }
            pendingSync = true
            mainHandler.removeCallbacks(failsafeRestoreRunnable)
            mainHandler.postDelayed(failsafeRestoreRunnable, 1100L)
        }
    }

    private fun restoreOverlaysAfterSync() {
        mainHandler.removeCallbacks(failsafeRestoreRunnable)
        mainHandler.removeCallbacks(failsafeUnsuppressArrowsRunnable)
        session.arrowsTemporarilySuppressed = false
        boardOverlayView?.setArrowsSuppressed(false)
        boardOverlayView?.alpha = 1f
        floatingHudView?.alpha = 1f
        boardOverlayView?.nudgeCompositorFlush()
    }

    private fun scheduleNextFrame(delayMs: Long) {
        if (!serviceAlive) return
        captureHandler?.postDelayed(::processFrame, delayMs)
    }

    private fun processFrame() {
        if (!serviceAlive) return
        var nextDelay = 55L
        var img: Image? = null
        try {
            if (LiveStateRepository.isMainActivityVisible) {
                nextDelay = 220L
                return
            }
            if (ensureDisplayMetricsMatch()) {
                nextDelay = 120L
                return
            }
            if (System.currentTimeMillis() < hideOverlaysUntilMs) {
                nextDelay = 40L
                return
            }
            val reader = imageReader ?: return
            val now = System.currentTimeMillis()
            img = reader.acquireLatestImage()
            var gotFreshImage = false
            if (img != null) {
                val decoded = imageToBitmap(img)
                img.close()
                img = null
                if (decoded != null) {
                    val oldBmp = latestFrameBitmap
                    latestFrameBitmap = decoded
                    latestFrameTimestampMs = now
                    if (oldBmp != null && oldBmp !== decoded && !oldBmp.isRecycled) {
                        oldBmp.recycle()
                    }
                    gotFreshImage = true
                }
            }

            val bmp = latestFrameBitmap
            if (bmp == null || bmp.isRecycled) {
                requestCompositorNudge()
                nextDelay = 50L
                return
            }

            if (pendingSync) {
                if (!gotFreshImage && latestFrameTimestampMs < syncRequestedAtMs && (now - syncRequestedAtMs) < 280L) {
                    requestCompositorNudge()
                    nextDelay = 45L
                    return
                }
                val isManual = pendingManualSync
                pendingSync = false
                pendingManualSync = false
                handleSyncFrame(bmp, isManualUserSync = isManual)
                session.staticSinceMs = now
            } else if (!session.hasValidBoardSync) {
                if (now - session.lastAutoProbeMs >= 750L) {
                    session.lastAutoProbeMs = now
                    requestCompositorNudge()
                    if (isFrameBlackedOut(bmp)) {
                        recordBlackFrameObservation(isBlack = true)
                    } else {
                        recordBlackFrameObservation(isBlack = false)
                        val pixels = copyBitmapPixels(bmp)
                        val probe = BoardDetector.locateBoard(pixels, bmp.width, bmp.height)
                        val curThumb = session.extractBoardThumb48(bmp)
                        val prevEval = session.lastEvaluatedThumb
                        val moved = curThumb == null || prevEval == null || session.maxSquareDiff48(prevEval, curThumb) > 2.5f
                        if (probe != null && (session.detectedNormRect == null || moved)) {
                            session.lastEvaluatedThumb = curThumb
                            triggerCleanSync(150L)
                        }
                    }
                }
                nextDelay = 120L
            } else {
                val curThumb = session.extractBoardThumb48(bmp)
                if (curThumb != null) {
                    val frameMotion: Float
                    if (gotFreshImage) {
                        val prevFrame = session.prevFrameThumb
                        frameMotion = if (prevFrame != null) session.maxSquareDiff48(prevFrame, curThumb) else 0f
                        session.prevFrameThumb = curThumb
                    } else {
                        frameMotion = 0f
                        session.prevFrameThumb = curThumb
                    }

                    val refreshBaselineAt = overlayBaselineRefreshAtMs
                    if (refreshBaselineAt > 0L) {
                        if (now < refreshBaselineAt || frameMotion > 4.2f) {
                            if (!gotFreshImage) requestCompositorNudge()
                            nextDelay = 45L
                        } else {
                            session.lastEvaluatedThumb = curThumb
                            overlayBaselineRefreshAtMs = 0L
                            session.arrowSuppressedOnceForCurrentMove = false
                            session.rejectedWithArrowsCount = 0
                        }
                    } else if (frameMotion > 4.2f) {
                        session.staticSinceMs = now
                        nextDelay = 45L
                    } else {
                        val prevEval = session.lastEvaluatedThumb
                        val deltaFromEvaluated = if (prevEval != null) session.maxSquareDiff48(prevEval, curThumb) else 999f
                        val heartbeatDue = session.currentSuggestions.isEmpty() && (now - session.lastHeartbeatMs) >= 600L

                        if (deltaFromEvaluated > 2.4f || session.needsFollowUpCheck || heartbeatDue) {
                            if (deltaFromEvaluated > 6.0f && !session.arrowsTemporarilySuppressed) {
                                session.arrowSuppressedOnceForCurrentMove = false
                            }
                            handleLiveFrame(bmp, curThumb, now)
                            nextDelay = if (session.needsFollowUpCheck) 45L else 60L
                        } else if (now - session.staticSinceMs > 2000L) {
                            nextDelay = 100L
                        }
                    }
                }
            }
        } catch (_: Exception) {
        } finally {
            try {
                img?.close()
            } catch (_: Exception) {
            }
            scheduleNextFrame(nextDelay)
        }
    }

    private fun copyBitmapPixels(bmp: Bitmap): IntArray {
        val need = bmp.width * bmp.height
        if (reusablePixels.size < need) {
            reusablePixels = IntArray(need)
        }
        bmp.getPixels(reusablePixels, 0, bmp.width, 0, 0, bmp.width, bmp.height)
        return reusablePixels
    }

    private fun handleSyncFrame(bmp: Bitmap, isManualUserSync: Boolean) {
        try {
            val frameBlack = isFrameBlackedOut(bmp)
            recordBlackFrameObservation(frameBlack)
            if (frameBlack) {
                session.hasValidBoardSync = false
                session.detectedNormRect = null
                mainHandler.post {
                    restoreOverlaysAfterSync()
                    LiveStateRepository.update {
                        it.copy(
                            isProtectedBlackFrame = true,
                            statusMessage = "App cờ chặn quay màn hình — bấm 🌐 Mở Web Cờ"
                        )
                    }
                    floatingHudView?.render(LiveStateRepository.current)
                }
                return
            }
            val pixels = copyBitmapPixels(bmp)
            session.handleSyncPixels(
                pixels = pixels,
                w = bmp.width,
                h = bmp.height,
                isManualUserSync = isManualUserSync,
                isOverlayMode = true
            )
        } finally {
            mainHandler.post { restoreOverlaysAfterSync() }
        }
    }

    private fun handleLiveFrame(bmp: Bitmap, curThumb: IntArray, nowMs: Long) {
        val norm = session.detectedNormRect ?: return
        if (isFrameBlackedOut(bmp)) {
            recordBlackFrameObservation(true)
            session.hasValidBoardSync = false
            session.detectedNormRect = null
            mainHandler.post { boardOverlayView?.setBoardNormRect(null) }
            return
        }
        recordBlackFrameObservation(false)
        val pixels = copyBitmapPixels(bmp)
        session.handleLivePixels(
            pixels = pixels,
            w = bmp.width,
            h = bmp.height,
            norm = norm,
            curThumb = curThumb,
            nowMs = nowMs,
            isOverlayMode = true
        )
    }

    private fun ensureDisplayMetricsMatch(): Boolean {
        val dm = queryPhysicalDisplayMetrics()
        val curW = max(360, dm.widthPixels)
        val curH = max(360, dm.heightPixels)
        if (curW == realScreenW && curH == realScreenH) return false

        val orientationFlipped = (curW > curH) != (realScreenW > realScreenH)
        realScreenW = curW
        realScreenH = curH
        screenDpi = max(160, dm.densityDpi)
        capW = min(720, max(480, realScreenW / 2))
        capH = ((capW.toFloat() * realScreenH) / realScreenW).roundToInt().coerceAtLeast(360)

        releaseLatestFrameBitmap()
        if (orientationFlipped) {
            session.detectedNormRect = null
            session.hasValidBoardSync = false
            resetLiveTrackingCache()
        }

        val oldReader = imageReader
        if (virtualDisplay != null) {
            val newReader = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 2)
            imageReader = newReader
            virtualDisplay?.resize(capW, capH, max(160, (screenDpi * capW) / realScreenW))
            virtualDisplay?.setSurface(newReader.surface)
            oldReader?.close()
        }

        mainHandler.post {
            boardOverlayView?.setScreenMetrics(realScreenW, realScreenH)
            if (orientationFlipped) {
                boardOverlayView?.setBoardNormRect(null)
            }
        }
        triggerCleanSync(220L)
        return true
    }

    private fun resetLiveTrackingCache() {
        session.resetTrackingCache()
        overlayBaselineRefreshAtMs = 0L
        mainHandler.post {
            mainHandler.removeCallbacks(failsafeUnsuppressArrowsRunnable)
            boardOverlayView?.setArrowsSuppressed(false)
        }
    }

    private fun suppressOverlayArrowsForCleanRead() {
        if (session.arrowsTemporarilySuppressed) return
        session.arrowsTemporarilySuppressed = true
        hideOverlaysUntilMs = System.currentTimeMillis() + 80L
        mainHandler.post {
            mainHandler.removeCallbacks(failsafeUnsuppressArrowsRunnable)
            boardOverlayView?.setArrowsSuppressed(true)
            boardOverlayView?.nudgeCompositorFlush()
            mainHandler.postDelayed(failsafeUnsuppressArrowsRunnable, 650L)
        }
    }

    private fun restoreSuppressedArrowsIfUnchanged() {
        mainHandler.removeCallbacks(failsafeUnsuppressArrowsRunnable)
        if (!session.arrowsTemporarilySuppressed) {
            mainHandler.post { boardOverlayView?.setArrowsSuppressed(false) }
            return
        }
        session.arrowsTemporarilySuppressed = false
        mainHandler.post {
            boardOverlayView?.setArrowsSuppressed(false)
            boardOverlayView?.nudgeCompositorFlush()
        }
    }

    private fun isFrameBlackedOut(bmp: Bitmap): Boolean {
        val bw = bmp.width
        val bh = bmp.height
        if (bw < 64 || bh < 64) return false

        val hud = floatingHudView
        val hp = hudParams
        var hudL = -1
        var hudT = -1
        var hudR = -1
        var hudB = -1
        if (hud != null && hp != null && hud.visibility == View.VISIBLE && hud.alpha > 0.05f &&
            realScreenW > 0 && realScreenH > 0
        ) {
            val hw = if (hud.width > 0) hud.width else 480
            val hh = if (hud.height > 0) hud.height else 160
            hudL = ((hp.x - 16).toFloat() / realScreenW * bw).toInt()
            hudT = ((hp.y - 16).toFloat() / realScreenH * bh).toInt()
            hudR = ((hp.x + hw + 16).toFloat() / realScreenW * bw).toInt()
            hudB = ((hp.y + hh + 16).toFloat() / realScreenH * bh).toInt()
        }

        var validSamples = 0
        var blackSamples = 0
        val cols = 10
        val rows = 14
        for (ry in 0 until rows) {
            val py = ((0.10f + 0.80f * (ry / (rows - 1f))) * bh).toInt().coerceIn(0, bh - 1)
            for (cx in 0 until cols) {
                val px = ((0.08f + 0.84f * (cx / (cols - 1f))) * bw).toInt().coerceIn(0, bw - 1)
                if (px in hudL..hudR && py in hudT..hudB) continue
                validSamples++
                val c = bmp.getPixel(px, py)
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                if (r <= 8 && g <= 8 && b <= 8) {
                    blackSamples++
                }
            }
        }
        return validSamples >= 35 && blackSamples >= (validSamples * 0.96f).toInt()
    }

    private fun recordBlackFrameObservation(isBlack: Boolean) {
        if (isBlack) {
            consecutiveBlackProbes++
            if (consecutiveBlackProbes >= 2 && !LiveStateRepository.current.isProtectedBlackFrame) {
                mainHandler.post {
                    LiveStateRepository.update {
                        it.copy(
                            isProtectedBlackFrame = true,
                            statusMessage = "App cờ chặn quay màn hình — bấm 🌐 Mở Web Cờ"
                        )
                    }
                    floatingHudView?.render(LiveStateRepository.current)
                }
            }
        } else {
            val wasProtected = LiveStateRepository.current.isProtectedBlackFrame
            consecutiveBlackProbes = 0
            if (wasProtected) {
                mainHandler.post {
                    LiveStateRepository.update {
                        it.copy(
                            isProtectedBlackFrame = false,
                            statusMessage = if (session.hasValidBoardSync) it.statusMessage else "Đang tự tìm bàn cờ — hãy mở ván cờ…"
                        )
                    }
                    floatingHudView?.render(LiveStateRepository.current)
                }
            }
        }
    }

    private fun imageToBitmap(image: Image): Bitmap? {
        val planes = image.planes
        if (planes.isEmpty()) return null
        val buffer = planes[0].buffer
        val pixelStride = planes[0].pixelStride
        val rowStride = planes[0].rowStride
        val width = image.width
        val height = image.height
        val rowPadding = rowStride - pixelStride * width
        val bmp = Bitmap.createBitmap(width + rowPadding / pixelStride, height, Bitmap.Config.ARGB_8888)
        bmp.copyPixelsFromBuffer(buffer)
        return if (bmp.width != width) {
            val cropped = Bitmap.createBitmap(bmp, 0, 0, width, height)
            bmp.recycle()
            cropped
        } else {
            bmp
        }
    }

    private fun stopCaptureOnly() {
        virtualDisplay?.release()
        virtualDisplay = null
        imageReader?.close()
        imageReader = null
        mediaProjection?.stop()
        mediaProjection = null
        captureThread?.quitSafely()
        captureThread = null
        captureHandler = null
        releaseLatestFrameBitmap()
    }

    override fun onDestroy() {
        serviceAlive = false
        instance = null
        LiveStateRepository.onMainActivityVisibilityChanged = null
        displayManager?.unregisterDisplayListener(displayListener)
        mainHandler.removeCallbacksAndMessages(null)
        settingsStore.removeListener(this)
        stopCaptureOnly()
        stockfish.shutdown()
        val wm = windowManager
        if (wm != null) {
            boardOverlayView?.let { try { wm.removeView(it) } catch (_: Exception) {} }
            floatingHudView?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        }
        boardOverlayView = null
        floatingHudView = null
        LiveStateRepository.update {
            it.copy(
                serviceRunning = false,
                hasProjection = false,
                isProtectedBlackFrame = false,
                statusMessage = "Đã dừng theo dõi trực tiếp"
            )
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_START_PROJECTION = "com.duckchess.live.START_PROJECTION"
        const val ACTION_SYNC_NOW = "com.duckchess.live.SYNC_NOW"
        const val ACTION_CLEAR_THEMES = "com.duckchess.live.CLEAR_THEMES"
        const val ACTION_STOP = "com.duckchess.live.STOP"
        const val EXTRA_RESULT_CODE = "resultCode"
        const val EXTRA_RESULT_DATA = "resultData"

        @Volatile
        private var instance: LiveAnalyzerService? = null

        fun isRunning(): Boolean = instance != null
    }
}
