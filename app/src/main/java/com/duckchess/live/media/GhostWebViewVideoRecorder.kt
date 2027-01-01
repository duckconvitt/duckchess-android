package com.duckchess.live.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.opengl.GLUtils
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.view.Surface
import android.webkit.WebView
import com.duckchess.live.audio.MoveSoundPlayer
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Real-time 24 FPS H.264 + AAC Ghost WebView recorder and clean screenshot helper.
 *
 * Captures exclusively the underlying [WebView] canvas so overlays and floating HUD
 * controls remain visible on screen while remaining 100% absent from exported media.
 */
class GhostWebViewVideoRecorder(context: Context? = null) {

    internal enum class RecorderState {
        IDLE,
        STARTING,
        RECORDING,
        STOPPING
    }

    private enum class SlotState {
        FREE,
        UI_WRITING,
        READY,
        GL_READING
    }

    private class ActiveSoundCursor(
        val samples: ShortArray,
        var offset: Int = 0
    )

    private class PendingMuxSample(
        val isVideo: Boolean,
        val data: ByteArray,
        val presentationTimeUs: Long,
        val flags: Int
    )

    @Volatile
    private var appContext: Context? = context?.applicationContext ?: context

    private val mainHandler = Handler(Looper.getMainLooper())
    private val state = AtomicReference(RecorderState.IDLE)

    @Volatile
    private var currentElapsedSeconds: Int = 0

    val isRecording: Boolean
        get() = state.get() == RecorderState.RECORDING

    val elapsedSeconds: Int
        get() = currentElapsedSeconds

    // Session state
    private var webViewProvider: (() -> WebView?)? = null
    private var isPausedProvider: () -> Boolean = { false }
    private var onTickCallback: (Int) -> Unit = {}
    private var onErrorCallback: (String) -> Unit = {}
    private var sessionStartElapsedMs: Long = 0L

    private var videoW: Int = 0
    private var videoH: Int = 0
    private var tempMp4File: File? = null

    // Double-buffered software ARGB_8888 capture slots
    private val slotLock = Any()
    private val slotBitmaps = arrayOfNulls<Bitmap>(2)
    private val slotCanvases = arrayOfNulls<Canvas>(2)
    private val slotStates = arrayOf(SlotState.FREE, SlotState.FREE)

    @Volatile
    private var slotsScrubbedForPause: Boolean = false

    // Audio synthesis queue (22,050 Hz 16-bit mono wooden chess clicks)
    private val pendingMoveSounds = ConcurrentLinkedQueue<ActiveSoundCursor>()

    // Encoder thread & hardware codecs
    private var encoderThread: HandlerThread? = null
    private var encoderHandler: Handler? = null

    private var videoEncoder: MediaCodec? = null
    private var audioEncoder: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var mediaMuxer: MediaMuxer? = null

    private var audioEnabled: Boolean = false
    private var muxerStarted: Boolean = false
    private var videoTrackIndex: Int = -1
    private var audioTrackIndex: Int = -1
    private val pendingMuxSamples = ArrayList<PendingMuxSample>(32)

    private var startMonotonicNs: Long = 0L
    private var videoFramesSubmitted: Long = 0L
    private var lastVideoInputPtsNs: Long = 0L
    private var lastMuxedVideoPtsUs: Long = -1L
    private var lastMuxedAudioPtsUs: Long = -1L
    private var muxedVideoSampleCount: Long = 0L
    private var totalAudioSamplesFed: Long = 0L

    private val activeSounds = ArrayList<ActiveSoundCursor>(MAX_ACTIVE_SOUNDS)
    private val mixScratchSamples = ShortArray(AAC_FRAME_SAMPLES)
    private val mixScratchBytes = ByteArray(AAC_FRAME_BYTES)
    private val videoBufferInfo = MediaCodec.BufferInfo()
    private val audioBufferInfo = MediaCodec.BufferInfo()

    // Minimal self-contained EGL14 + GLES20 state (owned strictly by encoderThread)
    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var glProgram: Int = 0
    private var glTextureId: Int = 0
    private var aPositionLoc: Int = -1
    private var aTexCoordLoc: Int = -1
    private var uTextureLoc: Int = -1
    private var textureInitialized: Boolean = false
    private var awaitingFreshFrameAfterPause: Boolean = false
    private var vertexBuffer: FloatBuffer? = null
    private var texCoordBuffer: FloatBuffer? = null

    private val soundPcmBank: Map<MoveSoundPlayer.SoundKind, ShortArray> by lazy {
        mapOf(
            MoveSoundPlayer.SoundKind.MOVE to MoveSoundPlayer.synthPcm(
                listOf(Triple(210.0, 0.055, 0.38))
            ),
            MoveSoundPlayer.SoundKind.CAPTURE to MoveSoundPlayer.synthPcm(
                listOf(
                    Triple(320.0, 0.045, 0.50),
                    Triple(150.0, 0.055, 0.35)
                )
            ),
            MoveSoundPlayer.SoundKind.CASTLE to MoveSoundPlayer.synthPcm(
                listOf(
                    Triple(220.0, 0.045, 0.36),
                    Triple(260.0, 0.055, 0.36)
                )
            ),
            MoveSoundPlayer.SoundKind.CHECK to MoveSoundPlayer.synthPcm(
                listOf(
                    Triple(520.0, 0.075, 0.44),
                    Triple(660.0, 0.090, 0.40)
                )
            ),
            MoveSoundPlayer.SoundKind.GAME_END to MoveSoundPlayer.synthPcm(
                listOf(
                    Triple(440.0, 0.090, 0.36),
                    Triple(554.37, 0.090, 0.36),
                    Triple(659.25, 0.160, 0.40)
                )
            )
        )
    }

    private val uiCaptureTickRunnable = object : Runnable {
        override fun run() {
            if (state.get() != RecorderState.RECORDING) return
            val tickStartMs = SystemClock.elapsedRealtime()
            try {
                captureWebViewToFreeSlotOnUi()
            } catch (_: Throwable) {
            }
            if (state.get() == RecorderState.RECORDING) {
                val spentMs = SystemClock.elapsedRealtime() - tickStartMs
                val delayMs = (UI_FRAME_INTERVAL_MS - spentMs).coerceIn(8L, UI_FRAME_INTERVAL_MS)
                mainHandler.postDelayed(this, delayMs)
            }
        }
    }

    private val elapsedSecondTickRunnable = object : Runnable {
        override fun run() {
            if (state.get() != RecorderState.RECORDING) return
            val sec = ((SystemClock.elapsedRealtime() - sessionStartElapsedMs) / 1000L)
                .toInt()
                .coerceAtLeast(0)
            currentElapsedSeconds = sec
            try {
                onTickCallback(sec)
            } catch (_: Throwable) {
            }
            if (state.get() == RecorderState.RECORDING) {
                mainHandler.postDelayed(this, 1000L)
            }
        }
    }

    private val encoderFrameLoopRunnable = object : Runnable {
        override fun run() {
            if (state.get() != RecorderState.RECORDING) return
            try {
                processEncoderFrameTick()
            } catch (t: Throwable) {
                handleEncoderRuntimeError("Lỗi bộ mã hóa video: ${t.message ?: "unknown"}")
                return
            }
            val handler = encoderHandler
            if (handler != null && state.get() == RecorderState.RECORDING) {
                val targetNextNs = startMonotonicNs +
                    (videoFramesSubmitted * 1_000_000_000L) / VIDEO_FPS.toLong()
                val nowNs = SystemClock.elapsedRealtimeNanos()
                val delayMs = ((targetNextNs - nowNs) / 1_000_000L).coerceIn(1L, 42L)
                handler.postDelayed(this, delayMs)
            }
        }
    }

    fun captureCleanWebViewBitmap(webView: WebView, maxWidth: Int = 1080): Bitmap? {
        return Companion.captureCleanWebViewBitmap(webView, maxWidth)
    }

    fun start(
        webViewProvider: () -> WebView?,
        isPausedOrSensitiveProvider: () -> Boolean = { false },
        onTickSeconds: (Int) -> Unit = {},
        onError: (String) -> Unit = {}
    ): Boolean {
        if (!state.compareAndSet(RecorderState.IDLE, RecorderState.STARTING)) {
            return false
        }

        val webView = try {
            webViewProvider()
        } catch (_: Throwable) {
            null
        }
        if (webView == null || webView.width < MIN_WEBVIEW_DIM || webView.height < MIN_WEBVIEW_DIM) {
            state.set(RecorderState.IDLE)
            onError("WebView chưa sẵn sàng để quay video")
            return false
        }

        val resolvedCtx = appContext ?: webView.context.applicationContext ?: webView.context
        appContext = resolvedCtx

        val (alignedW, alignedH) = alignVideoDimensions(webView.width, webView.height, MAX_SHORT_SIDE)
        val outTempFile = File(
            resolvedCtx.cacheDir,
            "screen_rec_tmp_${System.currentTimeMillis()}.mp4"
        )

        val bmp0: Bitmap
        val bmp1: Bitmap
        try {
            bmp0 = Bitmap.createBitmap(alignedW, alignedH, Bitmap.Config.ARGB_8888)
            bmp1 = Bitmap.createBitmap(alignedW, alignedH, Bitmap.Config.ARGB_8888)
        } catch (oom: OutOfMemoryError) {
            state.set(RecorderState.IDLE)
            onError("Không đủ bộ nhớ RAM để khởi tạo bộ đệm video")
            return false
        }

        synchronized(slotLock) {
            slotBitmaps[0] = bmp0
            slotBitmaps[1] = bmp1
            slotCanvases[0] = Canvas(bmp0)
            slotCanvases[1] = Canvas(bmp1)
            slotStates[0] = SlotState.FREE
            slotStates[1] = SlotState.FREE
        }

        this.webViewProvider = webViewProvider
        this.isPausedProvider = isPausedOrSensitiveProvider
        this.onTickCallback = onTickSeconds
        this.onErrorCallback = onError
        this.videoW = alignedW
        this.videoH = alignedH
        this.tempMp4File = outTempFile
        this.currentElapsedSeconds = 0
        this.slotsScrubbedForPause = false
        this.pendingMoveSounds.clear()

        // Capture initial clean frame immediately if already on UI thread and not paused
        if (Looper.myLooper() == Looper.getMainLooper()) {
            try {
                captureWebViewToFreeSlotOnUi()
            } catch (_: Throwable) {
            }
        }

        val thread = HandlerThread("clean-webview-video-enc")
        thread.start()
        val handler = Handler(thread.looper)
        encoderThread = thread
        encoderHandler = handler

        val initLatch = CountDownLatch(1)
        var initError: String? = null

        handler.post {
            try {
                initEncoderPipelineOnThread(alignedW, alignedH, outTempFile)
            } catch (t: Throwable) {
                initError = t.message ?: "Không thể khởi tạo MediaCodec H.264"
                releaseEncoderResourcesOnThread(deleteTempFile = true)
            } finally {
                initLatch.countDown()
            }
        }

        val awaited = try {
            initLatch.await(2500L, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            false
        }

        if (!awaited || initError != null) {
            val errMsg = initError ?: "Quá thời gian khởi tạo bộ mã hóa video"
            handler.post {
                releaseEncoderResourcesOnThread(deleteTempFile = true)
                try {
                    thread.quitSafely()
                } catch (_: Throwable) {
                }
            }
            encoderHandler = null
            encoderThread = null
            recycleSlotBitmapsOnMain()
            state.set(RecorderState.IDLE)
            onError(errMsg)
            return false
        }

        sessionStartElapsedMs = SystemClock.elapsedRealtime()
        currentElapsedSeconds = 0
        if (!state.compareAndSet(RecorderState.STARTING, RecorderState.RECORDING)) {
            abortAndCleanup()
            return false
        }

        handler.post(encoderFrameLoopRunnable)
        mainHandler.post {
            if (state.get() == RecorderState.RECORDING) {
                try {
                    onTickCallback(0)
                } catch (_: Throwable) {
                }
                mainHandler.post(uiCaptureTickRunnable)
                mainHandler.postDelayed(elapsedSecondTickRunnable, 1000L)
            }
        }
        return true
    }

    fun notifyChessMoveSound(kind: MoveSoundPlayer.SoundKind) {
        if (state.get() != RecorderState.RECORDING) return
        val samples = soundPcmBank[kind] ?: return
        if (samples.isEmpty()) return
        while (pendingMoveSounds.size >= MAX_ACTIVE_SOUNDS) {
            pendingMoveSounds.poll()
        }
        pendingMoveSounds.offer(ActiveSoundCursor(samples = samples, offset = 0))
    }

    fun stopAndExport(onFinished: (Result<Uri>) -> Unit = {}) {
        if (!state.compareAndSet(RecorderState.RECORDING, RecorderState.STOPPING)) {
            mainHandler.post {
                onFinished(Result.failure(IllegalStateException("Hiện không có phiên quay video đang chạy")))
            }
            return
        }

        mainHandler.removeCallbacks(uiCaptureTickRunnable)
        mainHandler.removeCallbacks(elapsedSecondTickRunnable)

        val handler = encoderHandler
        val thread = encoderThread
        val ctx = appContext
        val outTemp = tempMp4File

        if (handler == null || thread == null || ctx == null || outTemp == null) {
            cleanupMainReferencesAndBitmaps()
            state.set(RecorderState.IDLE)
            mainHandler.post {
                onFinished(Result.failure(IOException("Phiên quay video bị gián đoạn trước khi xuất file")))
            }
            return
        }

        handler.removeCallbacks(encoderFrameLoopRunnable)
        handler.post {
            val exportResult: Result<Uri> = try {
                finalizeAndStopMuxerOnThread()
                releaseEncoderResourcesOnThread(deleteTempFile = false)
                CleanMediaExporter.exportCleanVideo(ctx, outTemp)
            } catch (t: Throwable) {
                releaseEncoderResourcesOnThread(deleteTempFile = true)
                Result.failure(t)
            } finally {
                try {
                    if (outTemp.exists()) {
                        outTemp.delete()
                    }
                } catch (_: Throwable) {
                }
                try {
                    thread.quitSafely()
                } catch (_: Throwable) {
                }
            }

            encoderHandler = null
            encoderThread = null
            tempMp4File = null
            currentElapsedSeconds = 0
            state.set(RecorderState.IDLE)
            cleanupMainReferencesAndBitmaps()

            mainHandler.post {
                onFinished(exportResult)
            }
        }
    }

    fun abortAndCleanup() {
        while (true) {
            val current = state.get()
            if (current == RecorderState.IDLE) return
            if (shouldPreserveInFlightExportOnAbort(current)) {
                // An export/finalize task submitted by stopAndExport() is already running on encoderHandler.
                // Never wipe encoderHandler callbacks, quit encoderThread prematurely, or delete tempMp4File here;
                // allow the in-flight stopAndExport runnable to finish writing MediaStore and tear down cleanly.
                mainHandler.removeCallbacks(uiCaptureTickRunnable)
                mainHandler.removeCallbacks(elapsedSecondTickRunnable)
                pendingMoveSounds.clear()
                webViewProvider = null
                onTickCallback = {}
                onErrorCallback = {}
                return
            }
            if (state.compareAndSet(current, RecorderState.IDLE)) {
                break
            }
        }

        mainHandler.removeCallbacks(uiCaptureTickRunnable)
        mainHandler.removeCallbacks(elapsedSecondTickRunnable)
        pendingMoveSounds.clear()
        currentElapsedSeconds = 0

        val handler = encoderHandler
        val thread = encoderThread
        encoderHandler = null
        encoderThread = null

        if (handler != null && thread != null) {
            handler.removeCallbacksAndMessages(null)
            handler.post {
                releaseEncoderResourcesOnThread(deleteTempFile = true)
                try {
                    thread.quitSafely()
                } catch (_: Throwable) {
                }
                tempMp4File = null
                cleanupMainReferencesAndBitmaps()
            }
        } else {
            tempMp4File?.let { file ->
                try {
                    if (file.exists()) file.delete()
                } catch (_: Throwable) {
                }
            }
            tempMp4File = null
            cleanupMainReferencesAndBitmaps()
        }
    }

    // -------------------------------------------------------------------------
    // UI Thread Capture into Double-Buffered Software Slot
    // -------------------------------------------------------------------------

    private fun scrubFreeAndReadySlotsToBlack() {
        synchronized(slotLock) {
            var allFree = true
            for (i in 0..1) {
                if (slotStates[i] == SlotState.FREE || slotStates[i] == SlotState.READY) {
                    val bmp = slotBitmaps[i]
                    if (bmp != null && !bmp.isRecycled) {
                        try {
                            bmp.eraseColor(Color.BLACK)
                        } catch (_: Throwable) {
                        }
                    }
                    slotStates[i] = SlotState.FREE
                } else {
                    allFree = false
                }
            }
            if (allFree) {
                slotsScrubbedForPause = true
            }
        }
    }

    private fun captureWebViewToFreeSlotOnUi() {
        val paused = try {
            isPausedProvider()
        } catch (_: Throwable) {
            true
        }
        if (paused) {
            if (!slotsScrubbedForPause) {
                scrubFreeAndReadySlotsToBlack()
            }
            return
        }
        slotsScrubbedForPause = false

        val webView = try {
            webViewProvider?.invoke()
        } catch (_: Throwable) {
            null
        } ?: return

        val vw = webView.width
        val vh = webView.height
        if (vw < MIN_WEBVIEW_DIM || vh < MIN_WEBVIEW_DIM) return

        var writeSlot = -1
        var slotCanvas: Canvas? = null
        synchronized(slotLock) {
            val candidate = when {
                slotStates[0] == SlotState.FREE -> 0
                slotStates[1] == SlotState.FREE -> 1
                else -> -1
            }
            if (candidate >= 0) {
                val bmp = slotBitmaps[candidate]
                val cvs = slotCanvases[candidate]
                if (bmp != null && !bmp.isRecycled && cvs != null) {
                    slotStates[candidate] = SlotState.UI_WRITING
                    writeSlot = candidate
                    slotCanvas = cvs
                }
            }
        }

        if (writeSlot < 0 || slotCanvas == null) return

        var drawSucceeded = false
        try {
            val canvas = slotCanvas!!
            val targetW = videoW
            val targetH = videoH
            canvas.drawColor(Color.BLACK)
            val saveCount = canvas.save()
            try {
                val scale = min(targetW.toFloat() / vw.toFloat(), targetH.toFloat() / vh.toFloat())
                val dx = (targetW.toFloat() - vw.toFloat() * scale) * 0.5f
                val dy = (targetH.toFloat() - vh.toFloat() * scale) * 0.5f
                canvas.translate(dx, dy)
                canvas.scale(scale, scale)
                canvas.translate(-webView.scrollX.toFloat(), -webView.scrollY.toFloat())
                webView.draw(canvas)
                drawSucceeded = true
            } finally {
                canvas.restoreToCount(saveCount)
            }
        } catch (_: Throwable) {
            drawSucceeded = false
        } finally {
            val pausedAfterDraw = try {
                isPausedProvider()
            } catch (_: Throwable) {
                true
            }
            synchronized(slotLock) {
                if (drawSucceeded && !pausedAfterDraw) {
                    val other = 1 - writeSlot
                    if (slotStates[other] == SlotState.READY) {
                        slotStates[other] = SlotState.FREE
                    }
                    slotStates[writeSlot] = SlotState.READY
                } else {
                    if (pausedAfterDraw) {
                        val bmp = slotBitmaps[writeSlot]
                        if (bmp != null && !bmp.isRecycled) {
                            try {
                                bmp.eraseColor(Color.BLACK)
                            } catch (_: Throwable) {
                            }
                        }
                    }
                    slotStates[writeSlot] = SlotState.FREE
                }
            }
            if (pausedAfterDraw && !slotsScrubbedForPause) {
                scrubFreeAndReadySlotsToBlack()
            }
        }
    }

    // -------------------------------------------------------------------------
    // Encoder HandlerThread: MediaCodec (H.264 + AAC) + EGL14/GLES20 + MediaMuxer
    // -------------------------------------------------------------------------

    private fun initEncoderPipelineOnThread(width: Int, height: Int, outTempFile: File) {
        muxerStarted = false
        videoTrackIndex = -1
        audioTrackIndex = -1
        pendingMuxSamples.clear()
        activeSounds.clear()
        videoFramesSubmitted = 0L
        lastVideoInputPtsNs = 0L
        lastMuxedVideoPtsUs = -1L
        lastMuxedAudioPtsUs = -1L
        muxedVideoSampleCount = 0L
        totalAudioSamplesFed = 0L
        textureInitialized = false
        awaitingFreshFrameAfterPause = false

        // 1. Video H.264 encoder with Surface input
        val videoFormat = MediaFormat.createVideoFormat(
            MediaFormat.MIMETYPE_VIDEO_AVC,
            width,
            height
        ).apply {
            setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
            )
            setInteger(MediaFormat.KEY_BIT_RATE, VIDEO_BIT_RATE)
            setInteger(MediaFormat.KEY_FRAME_RATE, VIDEO_FPS)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, VIDEO_IFRAME_INTERVAL_SEC)
        }
        val vCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        vCodec.configure(videoFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val surface = vCodec.createInputSurface()
        vCodec.start()
        videoEncoder = vCodec
        inputSurface = surface

        // 2. EGL14 + GLES20 textured quad attached to MediaCodec input Surface
        initEglAndGlOnThread(surface, width, height)

        // 3. Audio AAC-LC encoder (22,050 Hz mono matching MoveSoundPlayer 1:1) with safe fallback
        audioEnabled = try {
            val audioFormat = MediaFormat.createAudioFormat(
                MediaFormat.MIMETYPE_AUDIO_AAC,
                AUDIO_SAMPLE_RATE,
                AUDIO_CHANNEL_COUNT
            ).apply {
                setInteger(
                    MediaFormat.KEY_AAC_PROFILE,
                    MediaCodecInfo.CodecProfileLevel.AACObjectLC
                )
                setInteger(MediaFormat.KEY_BIT_RATE, AUDIO_BIT_RATE)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 8192)
            }
            val aCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            aCodec.configure(audioFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            aCodec.start()
            audioEncoder = aCodec
            true
        } catch (_: Throwable) {
            try {
                audioEncoder?.release()
            } catch (_: Throwable) {
            }
            audioEncoder = null
            false
        }

        // 4. MP4 MediaMuxer
        outTempFile.parentFile?.mkdirs()
        if (outTempFile.exists()) {
            outTempFile.delete()
        }
        mediaMuxer = MediaMuxer(
            outTempFile.absolutePath,
            MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
        )
        startMonotonicNs = SystemClock.elapsedRealtimeNanos()
    }

    private fun processEncoderFrameTick() {
        val nowNs = SystemClock.elapsedRealtimeNanos()
        val elapsedNs = max(
            (nowNs - startMonotonicNs).coerceAtLeast(0L),
            if (videoFramesSubmitted == 0L) 0L else lastVideoInputPtsNs + MIN_FRAME_STEP_NS
        )

        uploadReadySlotAndSwapGlFrame(elapsedNs)
        drainVideoEncoder(endOfStream = false)

        if (audioEnabled) {
            feedAndDrainAudioUpTo(elapsedNs)
            // Guard against broken emulator AAC encoders that never emit output format
            if (!muxerStarted && videoTrackIndex >= 0 && audioTrackIndex < 0 &&
                elapsedNs >= AUDIO_FORMAT_TIMEOUT_NS
            ) {
                disableBrokenAudioTrackBeforeMuxStart()
            }
        }
    }

    private fun uploadReadySlotAndSwapGlFrame(ptsNs: Long) {
        val paused = try {
            isPausedProvider()
        } catch (_: Throwable) {
            true
        }

        if (paused) {
            awaitingFreshFrameAfterPause = true
            if (!slotsScrubbedForPause) {
                scrubFreeAndReadySlotsToBlack()
            }
        } else {
            var readSlot = -1
            var bitmapToUpload: Bitmap? = null
            synchronized(slotLock) {
                val readyIdx = when {
                    slotStates[0] == SlotState.READY -> 0
                    slotStates[1] == SlotState.READY -> 1
                    else -> -1
                }
                if (readyIdx >= 0) {
                    val bmp = slotBitmaps[readyIdx]
                    if (bmp != null && !bmp.isRecycled) {
                        slotStates[readyIdx] = SlotState.GL_READING
                        readSlot = readyIdx
                        bitmapToUpload = bmp
                    } else {
                        slotStates[readyIdx] = SlotState.FREE
                    }
                }
            }

            if (readSlot >= 0 && bitmapToUpload != null) {
                try {
                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, glTextureId)
                    if (!textureInitialized) {
                        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmapToUpload, 0)
                        textureInitialized = true
                    } else {
                        GLUtils.texSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, bitmapToUpload)
                    }
                    awaitingFreshFrameAfterPause = false
                } finally {
                    synchronized(slotLock) {
                        slotStates[readSlot] = SlotState.FREE
                    }
                }
            }
        }

        GLES20.glViewport(0, 0, videoW, videoH)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        if (shouldDrawEncodedTextureQuad(paused, textureInitialized, awaitingFreshFrameAfterPause)) {
            GLES20.glUseProgram(glProgram)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, glTextureId)
            GLES20.glUniform1i(uTextureLoc, 0)

            val vBuf = vertexBuffer
            val tBuf = texCoordBuffer
            if (vBuf != null && tBuf != null) {
                vBuf.position(0)
                GLES20.glEnableVertexAttribArray(aPositionLoc)
                GLES20.glVertexAttribPointer(aPositionLoc, 2, GLES20.GL_FLOAT, false, 0, vBuf)

                tBuf.position(0)
                GLES20.glEnableVertexAttribArray(aTexCoordLoc)
                GLES20.glVertexAttribPointer(aTexCoordLoc, 2, GLES20.GL_FLOAT, false, 0, tBuf)

                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

                GLES20.glDisableVertexAttribArray(aPositionLoc)
                GLES20.glDisableVertexAttribArray(aTexCoordLoc)
            }
        }

        EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, ptsNs)
        EGL14.eglSwapBuffers(eglDisplay, eglSurface)
        lastVideoInputPtsNs = ptsNs
        videoFramesSubmitted++
    }

    private fun feedAndDrainAudioUpTo(elapsedNs: Long) {
        val aCodec = audioEncoder ?: return
        val targetSamples = ((elapsedNs * AUDIO_SAMPLE_RATE.toLong()) / 1_000_000_000L) +
            AAC_FRAME_SAMPLES.toLong()
        var chunksThisTick = 0
        while (totalAudioSamplesFed < targetSamples && chunksThisTick < MAX_AUDIO_CHUNKS_PER_TICK) {
            val inIdx = try {
                aCodec.dequeueInputBuffer(0L)
            } catch (_: Throwable) {
                disableOrIgnoreAudioRuntimeFailure()
                return
            }
            if (inIdx < 0) break

            val inBuf = aCodec.getInputBuffer(inIdx)
            if (inBuf == null) {
                aCodec.queueInputBuffer(inIdx, 0, 0, currentAudioPtsUs(), 0)
                break
            }
            inBuf.clear()
            val maxSamples = min(AAC_FRAME_SAMPLES, inBuf.remaining() / 2)
            if (maxSamples <= 0) {
                aCodec.queueInputBuffer(inIdx, 0, 0, currentAudioPtsUs(), 0)
                break
            }
            mixNextPcmChunk(maxSamples)
            val byteLen = maxSamples * 2
            val ptsUs = currentAudioPtsUs()
            inBuf.put(mixScratchBytes, 0, byteLen)
            aCodec.queueInputBuffer(inIdx, 0, byteLen, ptsUs, 0)
            totalAudioSamplesFed += maxSamples.toLong()
            chunksThisTick++
        }
        drainAudioEncoder(endOfStream = false)
    }

    private fun currentAudioPtsUs(): Long {
        return (totalAudioSamplesFed * 1_000_000L) / AUDIO_SAMPLE_RATE.toLong()
    }

    private fun mixNextPcmChunk(sampleCount: Int) {
        mixScratchSamples.fill(0, 0, sampleCount)

        while (activeSounds.size < MAX_ACTIVE_SOUNDS) {
            val next = pendingMoveSounds.poll() ?: break
            activeSounds.add(next)
        }

        if (activeSounds.isNotEmpty()) {
            val iterator = activeSounds.iterator()
            while (iterator.hasNext()) {
                val cursor = iterator.next()
                val remaining = cursor.samples.size - cursor.offset
                if (remaining <= 0) {
                    iterator.remove()
                    continue
                }
                val toMix = min(sampleCount, remaining)
                val src = cursor.samples
                val baseOffset = cursor.offset
                for (i in 0 until toMix) {
                    val mixed = mixScratchSamples[i].toInt() + src[baseOffset + i].toInt()
                    mixScratchSamples[i] = mixed.coerceIn(-32767, 32767).toShort()
                }
                cursor.offset += toMix
                if (cursor.offset >= cursor.samples.size) {
                    iterator.remove()
                }
            }
        }

        for (i in 0 until sampleCount) {
            val s = mixScratchSamples[i].toInt()
            mixScratchBytes[i * 2] = (s and 0xFF).toByte()
            mixScratchBytes[i * 2 + 1] = ((s ushr 8) and 0xFF).toByte()
        }
    }

    private fun drainVideoEncoder(endOfStream: Boolean) {
        val vCodec = videoEncoder ?: return
        val muxer = mediaMuxer ?: return

        if (endOfStream) {
            vCodec.signalEndOfInputStream()
        }

        var eosSpins = 0
        while (true) {
            val timeoutUs = if (endOfStream) DRAIN_TIMEOUT_US else 0L
            val outIdx = vCodec.dequeueOutputBuffer(videoBufferInfo, timeoutUs)
            when {
                outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!endOfStream) break
                    eosSpins++
                    if (eosSpins >= MAX_EOS_DRAIN_SPINS) break
                }
                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    if (!muxerStarted && videoTrackIndex < 0) {
                        videoTrackIndex = muxer.addTrack(vCodec.outputFormat)
                        tryStartMuxerAndFlushPending()
                    }
                }
                outIdx >= 0 -> {
                    val outBuf = vCodec.getOutputBuffer(outIdx)
                    if ((videoBufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                        videoBufferInfo.size = 0
                    }
                    if (videoBufferInfo.size > 0 && outBuf != null) {
                        enqueueOrWriteSample(
                            isVideo = true,
                            buffer = outBuf,
                            info = videoBufferInfo
                        )
                    }
                    val reachedEos =
                        (videoBufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                    vCodec.releaseOutputBuffer(outIdx, false)
                    if (reachedEos) break
                }
            }
        }
    }

    private fun drainAudioEncoder(endOfStream: Boolean) {
        val aCodec = audioEncoder ?: return
        val muxer = mediaMuxer ?: return

        if (endOfStream) {
            var queuedEos = false
            for (attempt in 0 until 20) {
                val inIdx = try {
                    aCodec.dequeueInputBuffer(DRAIN_TIMEOUT_US)
                } catch (_: Throwable) {
                    break
                }
                if (inIdx >= 0) {
                    aCodec.queueInputBuffer(
                        inIdx,
                        0,
                        0,
                        currentAudioPtsUs(),
                        MediaCodec.BUFFER_FLAG_END_OF_STREAM
                    )
                    queuedEos = true
                    break
                }
            }
            if (!queuedEos) return
        }

        var eosSpins = 0
        while (true) {
            val timeoutUs = if (endOfStream) DRAIN_TIMEOUT_US else 0L
            val outIdx = try {
                aCodec.dequeueOutputBuffer(audioBufferInfo, timeoutUs)
            } catch (_: Throwable) {
                disableOrIgnoreAudioRuntimeFailure()
                return
            }
            when {
                outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!endOfStream) break
                    eosSpins++
                    if (eosSpins >= MAX_EOS_DRAIN_SPINS) break
                }
                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    if (!muxerStarted && audioEnabled && audioTrackIndex < 0) {
                        audioTrackIndex = muxer.addTrack(aCodec.outputFormat)
                        tryStartMuxerAndFlushPending()
                    }
                }
                outIdx >= 0 -> {
                    val outBuf = aCodec.getOutputBuffer(outIdx)
                    if ((audioBufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                        audioBufferInfo.size = 0
                    }
                    if (audioEnabled && audioBufferInfo.size > 0 && outBuf != null) {
                        enqueueOrWriteSample(
                            isVideo = false,
                            buffer = outBuf,
                            info = audioBufferInfo
                        )
                    }
                    val reachedEos =
                        (audioBufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                    aCodec.releaseOutputBuffer(outIdx, false)
                    if (reachedEos) break
                }
            }
        }
    }

    private fun tryStartMuxerAndFlushPending() {
        val muxer = mediaMuxer ?: return
        if (muxerStarted) return
        if (videoTrackIndex < 0) return
        if (audioEnabled && audioTrackIndex < 0) return

        muxer.start()
        muxerStarted = true

        if (pendingMuxSamples.isNotEmpty()) {
            val scratchInfo = MediaCodec.BufferInfo()
            for (sample in pendingMuxSamples) {
                if (!sample.isVideo && (!audioEnabled || audioTrackIndex < 0)) continue
                val direct = ByteBuffer.allocateDirect(sample.data.size)
                direct.put(sample.data)
                direct.flip()
                scratchInfo.set(0, sample.data.size, sample.presentationTimeUs, sample.flags)
                writeMonotonicSampleToMuxer(sample.isVideo, direct, scratchInfo)
            }
            pendingMuxSamples.clear()
        }
    }

    private fun enqueueOrWriteSample(
        isVideo: Boolean,
        buffer: ByteBuffer,
        info: MediaCodec.BufferInfo
    ) {
        buffer.position(info.offset)
        buffer.limit(info.offset + info.size)

        if (muxerStarted) {
            writeMonotonicSampleToMuxer(isVideo, buffer, info)
        } else if (pendingMuxSamples.size < MAX_PENDING_STARTUP_SAMPLES) {
            val copy = ByteArray(info.size)
            buffer.get(copy)
            pendingMuxSamples.add(
                PendingMuxSample(
                    isVideo = isVideo,
                    data = copy,
                    presentationTimeUs = info.presentationTimeUs,
                    flags = info.flags
                )
            )
        }
    }

    private fun writeMonotonicSampleToMuxer(
        isVideo: Boolean,
        buffer: ByteBuffer,
        info: MediaCodec.BufferInfo
    ) {
        val muxer = mediaMuxer ?: return
        val trackIndex = if (isVideo) videoTrackIndex else audioTrackIndex
        if (trackIndex < 0 || info.size <= 0) return

        val safePtsUs = if (isVideo) {
            val nextPts = if (lastMuxedVideoPtsUs < 0L) {
                max(0L, info.presentationTimeUs)
            } else {
                max(info.presentationTimeUs, lastMuxedVideoPtsUs + 1L)
            }
            lastMuxedVideoPtsUs = nextPts
            muxedVideoSampleCount++
            nextPts
        } else {
            val nextPts = if (lastMuxedAudioPtsUs < 0L) {
                max(0L, info.presentationTimeUs)
            } else {
                max(info.presentationTimeUs, lastMuxedAudioPtsUs + 1L)
            }
            lastMuxedAudioPtsUs = nextPts
            nextPts
        }

        val cleanFlags = info.flags and
            (MediaCodec.BUFFER_FLAG_KEY_FRAME or MediaCodec.BUFFER_FLAG_END_OF_STREAM)
        val outInfo = MediaCodec.BufferInfo()
        outInfo.set(buffer.position(), info.size, safePtsUs, cleanFlags)
        muxer.writeSampleData(trackIndex, buffer, outInfo)
    }

    private fun disableBrokenAudioTrackBeforeMuxStart() {
        audioEnabled = false
        try {
            audioEncoder?.stop()
        } catch (_: Throwable) {
        }
        try {
            audioEncoder?.release()
        } catch (_: Throwable) {
        }
        audioEncoder = null
        audioTrackIndex = -1
        tryStartMuxerAndFlushPending()
    }

    private fun disableOrIgnoreAudioRuntimeFailure() {
        if (!muxerStarted) {
            disableBrokenAudioTrackBeforeMuxStart()
        } else {
            audioEnabled = false
        }
    }

    private fun finalizeAndStopMuxerOnThread() {
        // Guarantee at least 2 video frames so MP4 moov atom always finalizes cleanly
        while (videoFramesSubmitted < 2L) {
            val nextNs = if (videoFramesSubmitted == 0L) {
                0L
            } else {
                lastVideoInputPtsNs + (1_000_000_000L / VIDEO_FPS.toLong())
            }
            uploadReadySlotAndSwapGlFrame(nextNs)
            drainVideoEncoder(endOfStream = false)
            if (audioEnabled) {
                feedAndDrainAudioUpTo(nextNs)
            }
        }

        // If audio never emitted format on a very short clip, finalize cleanly as video-only
        if (!muxerStarted && videoTrackIndex >= 0 && audioEnabled && audioTrackIndex < 0) {
            disableBrokenAudioTrackBeforeMuxStart()
        }

        drainVideoEncoder(endOfStream = true)
        if (audioEnabled && audioEncoder != null) {
            drainAudioEncoder(endOfStream = true)
        }

        if (!muxerStarted && videoTrackIndex >= 0) {
            audioEnabled = false
            tryStartMuxerAndFlushPending()
        }

        val muxer = mediaMuxer ?: throw IOException("MediaMuxer was not initialized")
        if (!muxerStarted || muxedVideoSampleCount <= 0L) {
            throw IOException("Phiên quay quá ngắn, chưa có khung hình video hợp lệ")
        }
        muxer.stop()
    }

    // -------------------------------------------------------------------------
    // Minimal Self-Contained EGL14 + GLES20 Setup & Teardown
    // -------------------------------------------------------------------------

    private fun initEglAndGlOnThread(surface: Surface, width: Int, height: Int) {
        val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (display == EGL14.EGL_NO_DISPLAY) {
            throw IllegalStateException("eglGetDisplay failed")
        }
        val version = IntArray(2)
        if (!EGL14.eglInitialize(display, version, 0, version, 1)) {
            throw IllegalStateException("eglInitialize failed")
        }
        eglDisplay = display

        val recordableAttribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        var foundConfig = EGL14.eglChooseConfig(
            display,
            recordableAttribs,
            0,
            configs,
            0,
            configs.size,
            numConfigs,
            0
        ) && numConfigs[0] > 0 && configs[0] != null

        if (!foundConfig) {
            val fallbackAttribs = intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_NONE
            )
            foundConfig = EGL14.eglChooseConfig(
                display,
                fallbackAttribs,
                0,
                configs,
                0,
                configs.size,
                numConfigs,
                0
            ) && numConfigs[0] > 0 && configs[0] != null
        }

        val chosenConfig = configs[0]
        if (!foundConfig || chosenConfig == null) {
            throw IllegalStateException("eglChooseConfig failed")
        }

        val contextAttribs = intArrayOf(
            EGL14.EGL_CONTEXT_CLIENT_VERSION, 2,
            EGL14.EGL_NONE
        )
        val context = EGL14.eglCreateContext(
            display,
            chosenConfig,
            EGL14.EGL_NO_CONTEXT,
            contextAttribs,
            0
        )
        if (context == null || context == EGL14.EGL_NO_CONTEXT) {
            throw IllegalStateException("eglCreateContext failed")
        }
        eglContext = context

        val surfaceAttribs = intArrayOf(EGL14.EGL_NONE)
        val windowSurface = EGL14.eglCreateWindowSurface(
            display,
            chosenConfig,
            surface,
            surfaceAttribs,
            0
        )
        if (windowSurface == null || windowSurface == EGL14.EGL_NO_SURFACE) {
            throw IllegalStateException("eglCreateWindowSurface failed")
        }
        eglSurface = windowSurface

        if (!EGL14.eglMakeCurrent(display, windowSurface, windowSurface, context)) {
            throw IllegalStateException("eglMakeCurrent failed")
        }

        val vs = compileShader(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER_SRC)
        val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER_SRC)
        val program = GLES20.glCreateProgram()
        if (program == 0) {
            GLES20.glDeleteShader(vs)
            GLES20.glDeleteShader(fs)
            throw IllegalStateException("glCreateProgram failed")
        }
        GLES20.glAttachShader(program, vs)
        GLES20.glAttachShader(program, fs)
        GLES20.glLinkProgram(program)
        GLES20.glDeleteShader(vs)
        GLES20.glDeleteShader(fs)

        val linkStatus = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linkStatus, 0)
        if (linkStatus[0] != GLES20.GL_TRUE) {
            val info = GLES20.glGetProgramInfoLog(program)
            GLES20.glDeleteProgram(program)
            throw IllegalStateException("GL program link failed: $info")
        }
        glProgram = program
        aPositionLoc = GLES20.glGetAttribLocation(program, "aPosition")
        aTexCoordLoc = GLES20.glGetAttribLocation(program, "aTexCoord")
        uTextureLoc = GLES20.glGetUniformLocation(program, "uTexture")

        val texIds = IntArray(1)
        GLES20.glGenTextures(1, texIds, 0)
        glTextureId = texIds[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, glTextureId)
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 4)
        GLES20.glTexParameteri(
            GLES20.GL_TEXTURE_2D,
            GLES20.GL_TEXTURE_MIN_FILTER,
            GLES20.GL_LINEAR
        )
        GLES20.glTexParameteri(
            GLES20.GL_TEXTURE_2D,
            GLES20.GL_TEXTURE_MAG_FILTER,
            GLES20.GL_LINEAR
        )
        GLES20.glTexParameteri(
            GLES20.GL_TEXTURE_2D,
            GLES20.GL_TEXTURE_WRAP_S,
            GLES20.GL_CLAMP_TO_EDGE
        )
        GLES20.glTexParameteri(
            GLES20.GL_TEXTURE_2D,
            GLES20.GL_TEXTURE_WRAP_T,
            GLES20.GL_CLAMP_TO_EDGE
        )

        vertexBuffer = createFloatBuffer(QUAD_VERTICES)
        texCoordBuffer = createFloatBuffer(QUAD_TEX_COORDS_FLIPPED_V)
        GLES20.glViewport(0, 0, width, height)
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        if (shader == 0) {
            throw IllegalStateException("glCreateShader failed for type=$type")
        }
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val compiled = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0)
        if (compiled[0] != GLES20.GL_TRUE) {
            val log = GLES20.glGetShaderInfoLog(shader)
            GLES20.glDeleteShader(shader)
            throw IllegalStateException("GL shader compile failed: $log")
        }
        return shader
    }

    private fun createFloatBuffer(coords: FloatArray): FloatBuffer {
        val bb = ByteBuffer.allocateDirect(coords.size * 4)
            .order(ByteOrder.nativeOrder())
        val fb = bb.asFloatBuffer()
        fb.put(coords)
        fb.position(0)
        return fb
    }

    private fun handleEncoderRuntimeError(message: String) {
        val wasRecording = state.compareAndSet(RecorderState.RECORDING, RecorderState.IDLE)
        if (!wasRecording) return

        mainHandler.removeCallbacks(uiCaptureTickRunnable)
        mainHandler.removeCallbacks(elapsedSecondTickRunnable)
        pendingMoveSounds.clear()
        currentElapsedSeconds = 0

        val errCb = onErrorCallback
        val thread = encoderThread
        encoderHandler = null
        encoderThread = null

        releaseEncoderResourcesOnThread(deleteTempFile = true)
        tempMp4File = null
        try {
            thread?.quitSafely()
        } catch (_: Throwable) {
        }
        cleanupMainReferencesAndBitmaps()

        mainHandler.post {
            try {
                errCb(message)
            } catch (_: Throwable) {
            }
        }
    }

    private fun releaseEncoderResourcesOnThread(deleteTempFile: Boolean) {
        pendingMuxSamples.clear()
        activeSounds.clear()

        mediaMuxer?.let { muxer ->
            try {
                muxer.release()
            } catch (_: Throwable) {
            }
        }
        mediaMuxer = null
        muxerStarted = false

        videoEncoder?.let { codec ->
            try {
                codec.stop()
            } catch (_: Throwable) {
            }
            try {
                codec.release()
            } catch (_: Throwable) {
            }
        }
        videoEncoder = null

        audioEncoder?.let { codec ->
            try {
                codec.stop()
            } catch (_: Throwable) {
            }
            try {
                codec.release()
            } catch (_: Throwable) {
            }
        }
        audioEncoder = null
        audioEnabled = false

        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            try {
                if (eglContext != EGL14.EGL_NO_CONTEXT && eglSurface != EGL14.EGL_NO_SURFACE) {
                    EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)
                    if (glTextureId != 0) {
                        GLES20.glDeleteTextures(1, intArrayOf(glTextureId), 0)
                        glTextureId = 0
                    }
                    if (glProgram != 0) {
                        GLES20.glDeleteProgram(glProgram)
                        glProgram = 0
                    }
                }
            } catch (_: Throwable) {
            }
            try {
                EGL14.eglMakeCurrent(
                    eglDisplay,
                    EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_CONTEXT
                )
            } catch (_: Throwable) {
            }
            if (eglSurface != EGL14.EGL_NO_SURFACE) {
                try {
                    EGL14.eglDestroySurface(eglDisplay, eglSurface)
                } catch (_: Throwable) {
                }
                eglSurface = EGL14.EGL_NO_SURFACE
            }
            if (eglContext != EGL14.EGL_NO_CONTEXT) {
                try {
                    EGL14.eglDestroyContext(eglDisplay, eglContext)
                } catch (_: Throwable) {
                }
                eglContext = EGL14.EGL_NO_CONTEXT
            }
            try {
                EGL14.eglTerminate(eglDisplay)
            } catch (_: Throwable) {
            }
            eglDisplay = EGL14.EGL_NO_DISPLAY
        }

        inputSurface?.let { s ->
            try {
                s.release()
            } catch (_: Throwable) {
            }
        }
        inputSurface = null
        vertexBuffer = null
        texCoordBuffer = null
        textureInitialized = false
        awaitingFreshFrameAfterPause = false

        if (deleteTempFile) {
            tempMp4File?.let { file ->
                try {
                    if (file.exists()) file.delete()
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun cleanupMainReferencesAndBitmaps() {
        webViewProvider = null
        isPausedProvider = { false }
        onTickCallback = {}
        onErrorCallback = {}
        recycleSlotBitmapsOnMain()
    }

    private fun recycleSlotBitmapsOnMain() {
        mainHandler.post {
            val toRecycle = ArrayList<Bitmap>(2)
            synchronized(slotLock) {
                for (i in 0..1) {
                    slotBitmaps[i]?.let { toRecycle.add(it) }
                    slotBitmaps[i] = null
                    slotCanvases[i] = null
                    slotStates[i] = SlotState.FREE
                }
            }
            for (bmp in toRecycle) {
                if (!bmp.isRecycled) {
                    try {
                        bmp.eraseColor(Color.TRANSPARENT)
                    } catch (_: Throwable) {
                    }
                    try {
                        bmp.recycle()
                    } catch (_: Throwable) {
                    }
                }
            }
        }
    }

    companion object {
        private const val EGL_RECORDABLE_ANDROID = 0x3142
        private const val MIN_WEBVIEW_DIM = 64
        private const val MIN_ALIGNED_VIDEO_DIM = 256
        private const val MAX_ALIGNED_VIDEO_DIM = 4096
        private const val MACROBLOCK_ALIGN = 16
        private const val MAX_SHORT_SIDE = 720

        private const val VIDEO_FPS = 24
        private const val UI_FRAME_INTERVAL_MS = 42L
        private const val VIDEO_BIT_RATE = 3_200_000
        private const val VIDEO_IFRAME_INTERVAL_SEC = 1
        private const val MIN_FRAME_STEP_NS = 1_000_000L

        private const val AUDIO_SAMPLE_RATE = 22050
        private const val AUDIO_CHANNEL_COUNT = 1
        private const val AUDIO_BIT_RATE = 64_000
        private const val AAC_FRAME_SAMPLES = 1024
        private const val AAC_FRAME_BYTES = AAC_FRAME_SAMPLES * 2
        private const val MAX_ACTIVE_SOUNDS = 4
        private const val MAX_AUDIO_CHUNKS_PER_TICK = 4
        private const val AUDIO_FORMAT_TIMEOUT_NS = 800_000_000L

        private const val DRAIN_TIMEOUT_US = 10_000L
        private const val MAX_EOS_DRAIN_SPINS = 120
        private const val MAX_PENDING_STARTUP_SAMPLES = 64

        private val QUAD_VERTICES = floatArrayOf(
            -1.0f, -1.0f,
             1.0f, -1.0f,
            -1.0f,  1.0f,
             1.0f,  1.0f
        )

        // Vertical flip (1.0 - v) maps top-down Android Bitmap onto bottom-up OpenGL clip space
        private val QUAD_TEX_COORDS_FLIPPED_V = floatArrayOf(
            0.0f, 1.0f,
            1.0f, 1.0f,
            0.0f, 0.0f,
            1.0f, 0.0f
        )

        private const val VERTEX_SHADER_SRC = """
            attribute vec4 aPosition;
            attribute vec2 aTexCoord;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = aPosition;
                vTexCoord = aTexCoord;
            }
        """

        private const val FRAGMENT_SHADER_SRC = """
            precision mediump float;
            varying vec2 vTexCoord;
            uniform sampler2D uTexture;
            void main() {
                gl_FragColor = texture2D(uTexture, vTexCoord);
            }
        """

        fun captureCleanWebViewBitmap(webView: WebView, maxWidth: Int = 1080): Bitmap? {
            val vw = webView.width
            val vh = webView.height
            if (vw < MIN_WEBVIEW_DIM || vh < MIN_WEBVIEW_DIM) return null

            val clampedMaxW = maxWidth.coerceAtLeast(MIN_WEBVIEW_DIM)
            val scale = if (vw > clampedMaxW) {
                clampedMaxW.toFloat() / vw.toFloat()
            } else {
                1.0f
            }
            val outW = min(clampedMaxW, (vw.toFloat() * scale).roundToInt())
                .coerceAtLeast(MIN_WEBVIEW_DIM)
            val outH = (vh.toFloat() * scale).roundToInt()
                .coerceAtLeast(MIN_WEBVIEW_DIM)

            return try {
                val bitmap = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bitmap)
                canvas.drawColor(Color.BLACK)
                val saveCount = canvas.save()
                try {
                    canvas.scale(scale, scale)
                    canvas.translate(-webView.scrollX.toFloat(), -webView.scrollY.toFloat())
                    webView.draw(canvas)
                } finally {
                    canvas.restoreToCount(saveCount)
                }
                bitmap
            } catch (_: Throwable) {
                null
            }
        }

        internal fun shouldPreserveInFlightExportOnAbort(currentState: RecorderState): Boolean {
            return currentState == RecorderState.STOPPING
        }

        internal fun shouldDrawEncodedTextureQuad(
            isPaused: Boolean,
            textureInitialized: Boolean,
            awaitingFreshFrameAfterPause: Boolean
        ): Boolean {
            return !isPaused && textureInitialized && !awaitingFreshFrameAfterPause
        }

        internal fun alignVideoDimensions(
            rawW: Int,
            rawH: Int,
            maxShortSide: Int = MAX_SHORT_SIDE
        ): Pair<Int, Int> {
            val safeW = rawW.coerceAtLeast(1)
            val safeH = rawH.coerceAtLeast(1)
            val targetShort = maxShortSide.coerceAtLeast(MIN_ALIGNED_VIDEO_DIM)
            val shortSide = min(safeW, safeH)

            val scaledW: Int
            val scaledH: Int
            if (shortSide > targetShort) {
                scaledW = ((safeW.toDouble() * targetShort.toDouble()) / shortSide.toDouble()).roundToInt()
                scaledH = ((safeH.toDouble() * targetShort.toDouble()) / shortSide.toDouble()).roundToInt()
            } else {
                scaledW = safeW
                scaledH = safeH
            }

            val alignedW = ((scaledW / MACROBLOCK_ALIGN) * MACROBLOCK_ALIGN)
                .coerceIn(MIN_ALIGNED_VIDEO_DIM, MAX_ALIGNED_VIDEO_DIM)
            val alignedH = ((scaledH / MACROBLOCK_ALIGN) * MACROBLOCK_ALIGN)
                .coerceIn(MIN_ALIGNED_VIDEO_DIM, MAX_ALIGNED_VIDEO_DIM)
            return alignedW to alignedH
        }
    }
}
