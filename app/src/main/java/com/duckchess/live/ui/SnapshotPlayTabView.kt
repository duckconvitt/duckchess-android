package com.duckchess.live.ui

import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import com.duckchess.live.audio.MoveSoundPlayer
import com.duckchess.live.chess.ChessPosition
import com.duckchess.live.config.SettingsStore
import com.duckchess.live.engine.StockfishUciEngine
import com.duckchess.live.model.EvalScore
import com.duckchess.live.model.EvalType
import com.duckchess.live.model.LiveStateRepository
import com.duckchess.live.model.MoveSuggestion
import com.duckchess.live.play.SnapshotGameSession
import com.duckchess.live.play.SnapshotGameSession.PlayMode
import com.duckchess.live.vision.BoardDetector
import com.duckchess.live.vision.DuckVisionEngine
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Desktop-parity Tab 2 ("♟ Chơi từ ảnh chụp") view for Android:
 * - Recognizes chessboards from gallery screenshots, clipboard images, FEN strings, or Tab 1 Live state
 * - Interactive play vs Stockfish (1350 / 1700 / 2200 / Max / AI-vs-AI) with premove & promotion support
 * - Live candidate arrows + vertical EvalBar on human turn, wooden chess move audio, and full move transport.
 */
class SnapshotPlayTabView(
    context: Context,
    private val settingsStore: SettingsStore,
    private val onPickImageRequested: () -> Unit
) : LinearLayout(context) {

    val session = SnapshotGameSession()

    private val mainHandler = Handler(Looper.getMainLooper())
    private val stockfish = StockfishUciEngine(context.applicationContext)
    private val visionEngine = DuckVisionEngine(
        File(context.applicationContext.filesDir, SettingsStore.THEME_BANK_FILENAME)
    )
    private val visionExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "duckchess-snapshot-vision").apply { isDaemon = true }
    }

    private val engineGen = AtomicLong(0L)
    private val visionGen = AtomicLong(0L)

    @Volatile
    private var isShutDown = false

    private var isTabActive = false
    private var aiThinking = false
    private var hasLoadedSnapshot = false
    private var isUpdatingModeSpinner = false

    private var currentSuggestions: List<MoveSuggestion> = emptyList()
    private var currentEvaluation: EvalScore? = null

    private val boardView: InteractiveChessBoardView
    private val pickImageBtn: Button
    private val fromLiveBtn: Button
    private val pasteFenBtn: Button
    private val moreToggleBtn: Button
    private val firstBtn: Button
    private val prevBtn: Button
    private val playPauseBtn: Button
    private val nextBtn: Button
    private val lastBtn: Button
    private val morePanel: LinearLayout
    private val modeSpinner: Spinner
    private val flipTurnBtn: Button
    private val flipBoardBtn: Button
    private val resetSnapshotBtn: Button
    private val turnLabel: TextView
    private val statusLabel: TextView

    private val delayedAiMoveRunnable = Runnable {
        if (!isShutDown && !session.isGameEnded() && session.isAiTurn() && !session.canStepForward()) {
            triggerAiMoveNow(forceSingleMove = false)
        }
    }

    private val autoplayRunnable = Runnable {
        if (!isShutDown &&
            isTabActive &&
            session.playMode == PlayMode.AI_BOTH &&
            session.aiPlayEnabled &&
            !session.isGameEnded()
        ) {
            triggerAiMoveNow(forceSingleMove = false)
        }
    }

    private val themeClearListener: () -> Unit = {
        if (!isShutDown) {
            try {
                visionExecutor.execute {
                    visionEngine.clearThemeBank()
                }
            } catch (_: RejectedExecutionException) {
            }
        }
    }

    init {
        orientation = VERTICAL
        setBackgroundColor(Color.parseColor(COLOR_BG))
        filterTouchesWhenObscured = true

        val scroll = ScrollView(context).apply {
            isFillViewport = true
            setBackgroundColor(Color.parseColor(COLOR_BG))
            filterTouchesWhenObscured = true
        }
        val content = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(dp(10), dp(6), dp(10), dp(14))
            filterTouchesWhenObscured = true
        }
        scroll.addView(
            content,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
        )
        addView(scroll, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        // 1. Interactive Board + Vertical Eval Bar
        boardView = InteractiveChessBoardView(context).apply {
            interactive = true
            showEvalBar = true
            maxHeightFractionOfScreen = 0.43f
            filterTouchesWhenObscured = true
        }
        wireBoardCallbacks()
        content.addView(
            boardView,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            }
        )

        // 2. Controls Card (#171B14 with #2A3025 1dp border & 11dp radius)
        val controlsCard = makeCard().apply {
            bottomMargin(dp(8))
        }

        // 2a. Top source row: 📁 Chọn ảnh | 🎯 Từ Trực tiếp | 📋 Dán FEN | ⋯
        val sourceRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        pickImageBtn = makeActionButton(
            label = "📁 Chọn ảnh",
            primaryLime = true,
            textSp = 11.5f
        ) {
            onPickImageRequested.invoke()
        }
        fromLiveBtn = makeActionButton(
            label = "🎯 Từ Trực tiếp",
            primaryLime = false,
            textSp = 11.2f
        ) {
            importFromLiveTab()
        }
        pasteFenBtn = makeActionButton(
            label = "📋 Dán FEN",
            primaryLime = false,
            textSp = 11.2f
        ) {
            pasteFromClipboard()
        }
        moreToggleBtn = makeActionButton(
            label = "⋯",
            primaryLime = false,
            textSp = 15f
        ) {
            toggleMorePanel()
        }

        sourceRow.addView(
            pickImageBtn,
            LayoutParams(0, dp(38), 1.15f).apply { marginEnd = dp(5) }
        )
        sourceRow.addView(
            fromLiveBtn,
            LayoutParams(0, dp(38), 1.28f).apply { marginEnd = dp(5) }
        )
        sourceRow.addView(
            pasteFenBtn,
            LayoutParams(0, dp(38), 1.05f).apply { marginEnd = dp(5) }
        )
        sourceRow.addView(
            moreToggleBtn,
            LayoutParams(dp(38), dp(38))
        )
        controlsCard.addView(
            sourceRow,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(7)
            }
        )

        // 2b. Transport row (5 equal buttons): |‹ · ‹ · ▶/⏸ · › · ›|
        val transportRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        firstBtn = makeActionButton("|‹", primaryLime = false, textSp = 13.5f) { onStepFirstClicked() }
        prevBtn = makeActionButton("‹", primaryLime = false, textSp = 15f) { onStepPreviousClicked() }
        playPauseBtn = makeActionButton("▶", primaryLime = false, textSp = 13.5f) { onPlayPauseClicked() }
        nextBtn = makeActionButton("›", primaryLime = false, textSp = 15f) { onStepNextClicked() }
        lastBtn = makeActionButton("›|", primaryLime = false, textSp = 13.5f) { onStepLastClicked() }

        val transportButtons = listOf(firstBtn, prevBtn, playPauseBtn, nextBtn, lastBtn)
        for (i in transportButtons.indices) {
            val lp = LayoutParams(0, dp(35), 1f).apply {
                if (i < transportButtons.lastIndex) marginEnd = dp(6)
            }
            transportRow.addView(transportButtons[i], lp)
        }
        controlsCard.addView(
            transportRow,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
        )

        // 2c. Expandable morePanel (collapsed by default)
        morePanel = LinearLayout(context).apply {
            orientation = VERTICAL
            visibility = View.GONE
            setPadding(0, dp(8), 0, 0)
        }
        modeSpinner = createPlayModeSpinner()
        morePanel.addView(
            modeSpinner,
            LayoutParams(LayoutParams.MATCH_PARENT, dp(38)).apply {
                bottomMargin = dp(7)
            }
        )

        val utilityRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        flipTurnBtn = makeActionButton("⇄ Đổi lượt", primaryLime = false, textSp = 11.5f) {
            onFlipTurnClicked()
        }
        flipBoardBtn = makeActionButton("⟳ Xoay bàn", primaryLime = false, textSp = 11.5f) {
            onFlipBoardClicked()
        }
        resetSnapshotBtn = makeActionButton("↺ Từ ảnh", primaryLime = false, textSp = 11.5f) {
            onResetSnapshotClicked()
        }
        utilityRow.addView(flipTurnBtn, LayoutParams(0, dp(35), 1f).apply { marginEnd = dp(6) })
        utilityRow.addView(flipBoardBtn, LayoutParams(0, dp(35), 1f).apply { marginEnd = dp(6) })
        utilityRow.addView(resetSnapshotBtn, LayoutParams(0, dp(35), 1f))
        morePanel.addView(
            utilityRow,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
        )

        controlsCard.addView(
            morePanel,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
        )
        content.addView(controlsCard)

        // 3. Status Card (#171B14 with #2A3025 1dp border & 11dp radius)
        val statusCard = makeCard()
        turnLabel = TextView(context).apply {
            text = session.turnLabelTextVi()
            setTextColor(Color.parseColor(COLOR_LIME))
            textSize = 13.5f
            setTypeface(null, Typeface.BOLD)
            setPadding(0, 0, 0, dp(3))
        }
        statusLabel = TextView(context).apply {
            text = "Bấm 📁 Chọn ảnh, 🎯 Từ Trực tiếp hoặc 📋 Dán FEN để bắt đầu chơi với máy"
            setTextColor(Color.parseColor(COLOR_STATUS_TEXT))
            textSize = 12f
        }
        statusCard.addView(
            turnLabel,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
        )
        statusCard.addView(
            statusLabel,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
        )
        content.addView(statusCard)

        LiveStateRepository.addThemeClearListener(themeClearListener)
        refreshUi()
    }

    private fun wireBoardCallbacks() {
        boardView.canSelectSquareProvider = { sq ->
            when {
                session.isGameEnded() -> false
                session.canPremove() -> {
                    val p = session.currentPosition.pieceAt(sq)
                    p != '.' && p.isUpperCase() == session.playerIsWhite()
                }
                aiThinking || (session.playMode == PlayMode.AI_BOTH && session.aiPlayEnabled) -> false
                else -> {
                    val p = session.currentPosition.pieceAt(sq)
                    p != '.' && p.isUpperCase() == session.currentPosition.whiteToMove
                }
            }
        }

        boardView.legalTargetsProvider = { sq ->
            if (session.canPremove()) {
                session.premoveTargetsFor(sq)
            } else {
                session.legalTargetsFor(sq)
            }
        }

        boardView.requiresPromotionProvider = { fromSq, toSq ->
            session.requiresPromotion(fromSq, toSq)
        }

        boardView.onMoveAttempted = { fromSq, toSq, promotion ->
            handleUserMoveAttempt(fromSq, toSq, promotion)
        }

        boardView.onEmptyOrCancelTapped = {
            if (session.clearPremove()) {
                refreshUi()
                setStatus("Đã hủy Premove")
            }
        }
    }

    // -------------------------------------------------------------------------
    // Public API for LiveMainActivity
    // -------------------------------------------------------------------------

    fun loadFromBitmap(bitmap: Bitmap) {
        if (isShutDown) return
        if (bitmap.isRecycled || bitmap.width < 32 || bitmap.height < 32) {
            setStatus("Ảnh bàn cờ không hợp lệ hoặc quá nhỏ", isError = true)
            return
        }
        cancelAllPendingWork()
        refreshUi()
        setStatus("Đang nhận diện bàn cờ từ ảnh…")

        val safeBmp = prepareSoftwareBitmap(bitmap, maxSidePx = 1440)
        if (safeBmp == null) {
            setStatus("Không thể đọc dữ liệu điểm ảnh từ ảnh đã chọn", isError = true)
            return
        }
        val preferredOri = session.orientation
        val reqId = visionGen.incrementAndGet()

        try {
            visionExecutor.execute {
                if (isShutDown || reqId != visionGen.get()) return@execute
                val result = recognizeBoardBitmapSync(safeBmp, preferredOri)
                if (isShutDown || reqId != visionGen.get()) return@execute
                mainHandler.post {
                    if (isShutDown || reqId != visionGen.get()) return@post
                    result.fold(
                        onSuccess = { rec ->
                            val loaded = session.loadPosition(rec.fen, rec.orientation, rec.lastMoveUci)
                            if (!loaded) {
                                setStatus("Ảnh bàn cờ chưa tạo thành thế cờ hợp lệ", isError = true)
                                return@post
                            }
                            hasLoadedSnapshot = true
                            currentSuggestions = emptyList()
                            currentEvaluation = null
                            boardView.clearSelectionState()
                            refreshUi()
                            val pct = (rec.confidence * 100f).toInt().coerceIn(1, 100)
                            setStatus("Đã nhận diện bàn cờ từ ảnh ($pct%)")
                            triggerEngineAfterPositionLoaded()
                        },
                        onFailure = { err ->
                            refreshUi()
                            setStatus(
                                err.message ?: "Không nhận diện được bàn cờ từ ảnh đã chọn",
                                isError = true
                            )
                        }
                    )
                }
            }
        } catch (_: RejectedExecutionException) {
        }
    }

    fun importFromLiveTab() {
        if (isShutDown) return
        cancelAllPendingWork()
        val snap = LiveStateRepository.current
        val loaded = session.loadPosition(snap.fen, snap.orientation, snap.lastMoveUci) ||
            session.loadPosition(snap.boardFen, snap.orientation, snap.lastMoveUci)
        if (!loaded) {
            refreshUi()
            setStatus("Thế cờ ở Tab Trực tiếp chưa hợp lệ", isError = true)
            return
        }
        hasLoadedSnapshot = true
        currentSuggestions = emptyList()
        currentEvaluation = snap.analysis?.evaluation
        boardView.clearSelectionState()
        refreshUi()
        setStatus("Đã nạp thế cờ từ Tab Trực tiếp")
        triggerEngineAfterPositionLoaded()
    }

    fun pasteFromClipboard() {
        if (isShutDown) return
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val clip = cm?.primaryClip
        if (clip == null || clip.itemCount <= 0) {
            setStatus("Clipboard chưa có mã FEN hoặc ảnh bàn cờ", isError = true)
            return
        }

        val itemCount = min(clip.itemCount, 4)
        for (i in 0 until itemCount) {
            val item = clip.getItemAt(i) ?: continue
            val rawText = item.text?.toString()?.trim()
            if (!rawText.isNullOrEmpty() && rawText.length <= 2048) {
                val validFen = extractValidFenCandidate(rawText)
                if (validFen != null) {
                    cancelAllPendingWork()
                    session.loadPosition(validFen, session.orientation, null)
                    hasLoadedSnapshot = true
                    currentSuggestions = emptyList()
                    currentEvaluation = null
                    boardView.clearSelectionState()
                    refreshUi()
                    setStatus("Đã dán mã FEN từ Clipboard")
                    triggerEngineAfterPositionLoaded()
                    return
                }
            }
        }

        for (i in 0 until itemCount) {
            val uri = clip.getItemAt(i)?.uri ?: continue
            if (isSafeExternalContentUri(uri)) {
                decodeUriAndLoadBitmap(uri)
                return
            }
        }

        setStatus("Clipboard chưa có mã FEN hoặc ảnh bàn cờ", isError = true)
    }

    fun onTabSelected() {
        if (isShutDown) return
        isTabActive = true
        refreshUi()
        if (!aiThinking && !session.isGameEnded()) {
            if (session.isAiTurn() && !session.canStepForward()) {
                scheduleAiMove(220L)
            } else if (currentSuggestions.isEmpty()) {
                analyzeForHumanTurn()
            }
        }
    }

    fun onTabUnselected() {
        if (isShutDown) return
        isTabActive = false
        mainHandler.removeCallbacks(autoplayRunnable)
        mainHandler.removeCallbacks(delayedAiMoveRunnable)
        if (session.playMode == PlayMode.AI_BOTH && session.aiPlayEnabled) {
            session.aiPlayEnabled = false
            cancelEngineSearchOnly()
            refreshUi()
            setStatus("Đã tạm dừng Máy tự đánh 2 bên")
        } else if (aiThinking) {
            cancelEngineSearchOnly()
            refreshUi()
        }
    }

    fun shutdown() {
        if (isShutDown) return
        isShutDown = true
        isTabActive = false
        LiveStateRepository.removeThemeClearListener(themeClearListener)
        mainHandler.removeCallbacksAndMessages(null)
        engineGen.incrementAndGet()
        visionGen.incrementAndGet()
        stockfish.shutdown()
        visionExecutor.shutdownNow()
    }

    // -------------------------------------------------------------------------
    // Move & Button Handlers
    // -------------------------------------------------------------------------

    private fun handleUserMoveAttempt(fromSq: Int, toSq: Int, promotion: Char) {
        isTabActive = true
        if (session.isGameEnded()) return
        if (session.canPremove()) {
            if (session.queuePremove(fromSq, toSq, promotion)) {
                refreshUi()
                setStatus("Đã đặt Premove · Chạm ô trống để hủy")
            }
            return
        }
        if (aiThinking) return
        if (session.playMode == PlayMode.AI_BOTH && session.aiPlayEnabled) {
            session.aiPlayEnabled = false
        }

        cancelAllPendingWork()
        val before = session.currentPosition
        val move = session.makeMove(fromSq, toSq, promotion) ?: return
        val after = session.currentPosition
        currentSuggestions = emptyList()

        val soundKind = MoveSoundPlayer.classifyMoveSound(before, move, after)
        MoveSoundPlayer.play(soundKind, enabled = settingsStore.settings.soundEnabled)

        val outcome = session.outcomeTextVi()
        if (outcome != null) {
            updateTerminalEvaluation(after)
            refreshUi()
            setStatus(outcome)
            return
        }

        refreshUi()
        if (session.isAiTurn()) {
            setStatus("Bạn đi ${before.toSan(move)} · Máy đang chuẩn bị đáp trả…")
            scheduleAiMove(260L)
        } else {
            analyzeForHumanTurn()
        }
    }

    private fun toggleMorePanel() {
        val expand = morePanel.visibility != View.VISIBLE
        morePanel.visibility = if (expand) View.VISIBLE else View.GONE
        moreToggleBtn.text = if (expand) "▴" else "⋯"
        moreToggleBtn.background = makeButtonBg(
            primaryLime = false,
            highlightedBorder = expand
        )
    }

    private fun onStepFirstClicked() {
        cancelAllPendingWork()
        if (!session.stepFirst()) {
            refreshUi()
            return
        }
        currentSuggestions = emptyList()
        boardView.clearSelectionState()
        refreshUi()
        setStatus("Đã về nước đầu tiên · Bấm › để xem tiếp")
        analyzeForHumanTurn()
    }

    private fun onStepPreviousClicked() {
        cancelAllPendingWork()
        if (!session.stepPrevious()) {
            refreshUi()
            return
        }
        currentSuggestions = emptyList()
        boardView.clearSelectionState()
        refreshUi()
        setStatus("Đã lùi 1 nước · Bấm › để tiến hoặc đi nước mới")
        analyzeForHumanTurn()
    }

    private fun onPlayPauseClicked() {
        if (session.isGameEnded()) return
        if (session.playMode == PlayMode.AI_BOTH) {
            val nextActive = !session.aiPlayEnabled
            cancelAllPendingWork()
            session.aiPlayEnabled = nextActive
            session.clearPremove()
            if (nextActive) {
                currentSuggestions = emptyList()
                refreshUi()
                triggerAiMoveNow(forceSingleMove = true)
            } else {
                refreshUi()
                setStatus("Đã tạm dừng Máy tự đánh 2 bên")
                analyzeForHumanTurn()
            }
        } else {
            if (aiThinking) return
            cancelAllPendingWork()
            triggerAiMoveNow(forceSingleMove = true)
        }
    }

    private fun onStepNextClicked() {
        cancelAllPendingWork()
        if (session.canStepForward()) {
            val before = session.currentPosition
            if (!session.stepNext()) return
            val after = session.currentPosition
            val played = session.lastMoveUci?.let { before.parseUciMove(it) }
            if (played != null) {
                MoveSoundPlayer.play(
                    MoveSoundPlayer.classifyMoveSound(before, played, after),
                    enabled = settingsStore.settings.soundEnabled
                )
            }
            currentSuggestions = emptyList()
            boardView.clearSelectionState()
            refreshUi()
            if (!session.canStepForward() && session.isAiTurn() && session.playMode != PlayMode.AI_BOTH) {
                scheduleAiMove(260L)
            } else {
                setStatus("Đã tiến 1 nước")
                analyzeForHumanTurn()
            }
            return
        }

        if (!session.isGameEnded() && session.isAiTurn()) {
            triggerAiMoveNow(forceSingleMove = true)
        }
    }

    private fun onStepLastClicked() {
        cancelAllPendingWork()
        if (!session.stepLast()) {
            refreshUi()
            return
        }
        currentSuggestions = emptyList()
        boardView.clearSelectionState()
        refreshUi()
        if (session.isAiTurn() && session.playMode != PlayMode.AI_BOTH) {
            scheduleAiMove(260L)
        } else {
            setStatus("Đã tới nước mới nhất")
            analyzeForHumanTurn()
        }
    }

    private fun onPlayModeSelected(nextMode: PlayMode) {
        if (session.playMode == nextMode) return
        cancelAllPendingWork()
        session.playMode = nextMode
        if (nextMode != PlayMode.AI_BOTH) {
            session.aiPlayEnabled = false
        } else {
            session.clearPremove()
        }
        currentSuggestions = emptyList()
        refreshUi()
        setStatus("Chế độ: ${nextMode.labelVi}")
        if (session.isAiTurn() && !session.canStepForward()) {
            scheduleAiMove(260L)
        } else {
            analyzeForHumanTurn()
        }
    }

    private fun onFlipTurnClicked() {
        cancelAllPendingWork()
        val res = session.toggleTurn()
        res.fold(
            onSuccess = {
                currentSuggestions = emptyList()
                boardView.clearSelectionState()
                refreshUi()
                setStatus("Đã đổi lượt đi")
                triggerEngineAfterPositionLoaded()
            },
            onFailure = { err ->
                refreshUi()
                setStatus(err.message ?: SnapshotGameSession.TURN_FLIP_CHECK_ERROR_VI, isError = true)
            }
        )
    }

    private fun onFlipBoardClicked() {
        cancelAllPendingWork()
        val nextOri = session.flipOrientation()
        currentSuggestions = emptyList()
        boardView.clearSelectionState()
        refreshUi()
        val sideVi = if (nextOri == "white") "Trắng" else "Đen"
        setStatus("Đã xoay bàn cờ · Bạn cầm quân $sideVi")
        triggerEngineAfterPositionLoaded()
    }

    private fun onResetSnapshotClicked() {
        cancelAllPendingWork()
        session.resetToSnapshot()
        currentSuggestions = emptyList()
        currentEvaluation = null
        boardView.clearSelectionState()
        refreshUi()
        setStatus("Đã đưa bàn cờ về thế ban đầu")
        triggerEngineAfterPositionLoaded()
    }

    // -------------------------------------------------------------------------
    // Stockfish Engine Orchestration
    // -------------------------------------------------------------------------

    private fun triggerEngineAfterPositionLoaded() {
        val outcome = session.outcomeTextVi()
        if (outcome != null) {
            updateTerminalEvaluation(session.currentPosition)
            refreshUi()
            setStatus(outcome)
            return
        }
        if (session.isAiTurn() && !session.canStepForward()) {
            scheduleAiMove(260L)
        } else {
            analyzeForHumanTurn()
        }
    }

    private fun scheduleAiMove(delayMs: Long) {
        if (isShutDown || session.isGameEnded()) return
        mainHandler.removeCallbacks(delayedAiMoveRunnable)
        mainHandler.postDelayed(delayedAiMoveRunnable, delayMs.coerceAtLeast(0L))
    }

    private fun triggerAiMoveNow(forceSingleMove: Boolean) {
        if (isShutDown || session.isGameEnded()) return
        if (!forceSingleMove && (!session.isAiTurn() || session.canStepForward())) return

        mainHandler.removeCallbacks(delayedAiMoveRunnable)
        mainHandler.removeCallbacks(autoplayRunnable)

        val pos = session.currentPosition
        val expectedFen = pos.toFen()
        val modeElo = session.playMode.elo
        val reqGen = engineGen.incrementAndGet()

        aiThinking = true
        currentSuggestions = emptyList()
        refreshUi()
        setStatus("Stockfish đang suy nghĩ nước đi…")

        stockfish.analyzeAsync(
            pos = pos,
            movetimeMs = 350,
            multipv = 1,
            elo = modeElo
        ) { snap ->
            mainHandler.post {
                if (isShutDown || reqGen != engineGen.get()) return@post
                aiThinking = false
                if (session.currentPosition.toFen() != expectedFen) {
                    refreshUi()
                    return@post
                }

                val eval = snap.evaluation ?: snap.suggestions.firstOrNull()?.evaluation
                if (eval != null) {
                    currentEvaluation = eval
                }

                val chosenUci = snap.bestMove ?: pos.legalMoves().firstOrNull()?.uci()
                if (chosenUci == null) {
                    refreshUi()
                    return@post
                }

                val beforeAi = session.currentPosition
                val aiMove = session.makeUciMove(chosenUci)
                if (aiMove == null) {
                    refreshUi()
                    return@post
                }
                val afterAi = session.currentPosition
                val aiSan = beforeAi.toSan(aiMove)

                MoveSoundPlayer.play(
                    MoveSoundPlayer.classifyMoveSound(beforeAi, aiMove, afterAi),
                    enabled = settingsStore.settings.soundEnabled
                )

                val outcomeAfterAi = session.outcomeTextVi()
                if (outcomeAfterAi != null) {
                    session.clearPremove()
                    updateTerminalEvaluation(afterAi)
                    refreshUi()
                    setStatus(outcomeAfterAi)
                    return@post
                }

                if (session.queuedPremove != null) {
                    val beforePm = session.currentPosition
                    val pmMove = session.tryExecutePremove()
                    if (pmMove != null) {
                        val afterPm = session.currentPosition
                        MoveSoundPlayer.play(
                            MoveSoundPlayer.classifyMoveSound(beforePm, pmMove, afterPm),
                            enabled = settingsStore.settings.soundEnabled
                        )
                        val outcomeAfterPm = session.outcomeTextVi()
                        if (outcomeAfterPm != null) {
                            updateTerminalEvaluation(afterPm)
                            refreshUi()
                            setStatus(outcomeAfterPm)
                            return@post
                        }
                        refreshUi()
                        if (session.isAiTurn()) {
                            setStatus("Máy đi $aiSan · Đã khớp Premove ${beforePm.toSan(pmMove)}")
                            scheduleAiMove(260L)
                        } else {
                            analyzeForHumanTurn()
                        }
                        return@post
                    } else {
                        refreshUi()
                        setStatus("Máy đi $aiSan · Premove bị hủy vì không hợp lệ")
                        analyzeForHumanTurn()
                        return@post
                    }
                }

                refreshUi()
                if (session.playMode == PlayMode.AI_BOTH && session.aiPlayEnabled && isTabActive) {
                    setStatus("Máy đi $aiSan · Nước tiếp theo…")
                    mainHandler.postDelayed(autoplayRunnable, AUTOPLAY_STEP_DELAY_MS)
                } else if (session.isAiTurn() && !session.canStepForward()) {
                    setStatus("Máy đi $aiSan · Đang tính nước đáp trả…")
                    scheduleAiMove(260L)
                } else {
                    setStatus("Máy đi $aiSan · Đến lượt bạn")
                    analyzeForHumanTurn()
                }
            }
        }
    }

    private fun analyzeForHumanTurn() {
        if (isShutDown) return
        val pos = session.currentPosition
        if (session.isGameEnded()) {
            updateTerminalEvaluation(pos)
            currentSuggestions = emptyList()
            refreshBoardOnly()
            return
        }
        if (session.playMode == PlayMode.AI_BOTH && session.aiPlayEnabled) {
            return
        }

        val expectedFen = pos.toFen()
        val reqGen = engineGen.incrementAndGet()
        stockfish.analyzeAsync(
            pos = pos,
            movetimeMs = 320,
            multipv = 3,
            elo = null
        ) { snap ->
            mainHandler.post {
                if (isShutDown || reqGen != engineGen.get()) return@post
                if (session.currentPosition.toFen() != expectedFen) return@post
                if (aiThinking || (session.playMode == PlayMode.AI_BOTH && session.aiPlayEnabled)) return@post

                val eval = snap.evaluation ?: snap.suggestions.firstOrNull()?.evaluation
                if (eval != null) {
                    currentEvaluation = eval
                }
                val maxArrows = settingsStore.settings.moveCount.coerceIn(1, 3)
                currentSuggestions = snap.suggestions.take(maxArrows)
                refreshBoardOnly()
            }
        }
    }

    private fun updateTerminalEvaluation(pos: ChessPosition) {
        currentEvaluation = if (pos.isCheckmate()) {
            EvalScore(EvalType.MATE, if (pos.whiteToMove) -1 else 1)
        } else {
            EvalScore(EvalType.CP, 0)
        }
    }

    private fun cancelEngineSearchOnly() {
        engineGen.incrementAndGet()
        stockfish.stopCurrentSearch()
        aiThinking = false
    }

    private fun cancelAllPendingWork() {
        mainHandler.removeCallbacks(delayedAiMoveRunnable)
        mainHandler.removeCallbacks(autoplayRunnable)
        if (session.playMode == PlayMode.AI_BOTH && session.aiPlayEnabled) {
            session.aiPlayEnabled = false
        }
        cancelEngineSearchOnly()
    }

    // -------------------------------------------------------------------------
    // Vision & Clipboard Decoding
    // -------------------------------------------------------------------------

    private data class RecognizedBoardSnapshot(
        val fen: String,
        val orientation: String,
        val lastMoveUci: String?,
        val confidence: Float
    )

    private fun recognizeBoardBitmapSync(
        bitmap: Bitmap,
        preferredOrientation: String
    ): Result<RecognizedBoardSnapshot> {
        val w = bitmap.width
        val h = bitmap.height
        if (w < 64 || h < 64) {
            return Result.failure(IllegalArgumentException("Ảnh quá nhỏ để nhận diện bàn cờ"))
        }
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)

        val detected = BoardDetector.locateBoard(pixels, w, h)
        val cropLeft: Int
        val cropTop: Int
        val cropSize: Int
        if (detected != null && detected.size >= 64) {
            cropLeft = detected.left
            cropTop = detected.top
            cropSize = detected.size
        } else {
            val minDim = min(w, h)
            val maxDim = max(w, h)
            val aspectRatio = minDim.toFloat() / maxDim.toFloat()
            if (minDim < 64 || aspectRatio < 0.78f) {
                return Result.failure(
                    IllegalArgumentException("Không tìm thấy bàn cờ 8×8 trong ảnh. Hãy chọn ảnh chụp rõ bàn cờ.")
                )
            }
            cropSize = minDim
            cropLeft = (w - cropSize) / 2
            cropTop = (h - cropSize) / 2
        }

        val canonical = visionEngine.cropAndCanonicalize(
            pixels,
            w,
            h,
            cropLeft,
            cropTop,
            cropSize
        )

        val opening = visionEngine.inferOpeningPosition(canonical, maxPlies = 5, arrowMask = null)
        if (opening != null) {
            val pos = ChessPosition.fromFen(opening.fen)
            if (pos != null && pos.isValid()) {
                visionEngine.calibrate(canonical, pos.boardFen(), opening.orientation, arrowMask = null)
                LiveStateRepository.update { it.copy(learnedThemeCount = visionEngine.learnedThemeCount) }
                return Result.success(
                    RecognizedBoardSnapshot(
                        fen = pos.toFen(),
                        orientation = opening.orientation,
                        lastMoveUci = opening.movesUci.lastOrNull(),
                        confidence = opening.confidence.coerceIn(0.60f, 1.0f)
                    )
                )
            }
        }

        var rec = visionEngine.recognizeBestOrientation(
            canonicalPixels = canonical,
            arrowMask = null,
            preferredOrientation = preferredOrientation
        )
        if (visionEngine.isInvertedCampBitboards(rec.whiteBitboard, rec.blackBitboard)) {
            visionEngine.orientation = if (visionEngine.orientation == "white") "black" else "white"
            rec = visionEngine.recognize(canonical, arrowMask = null)
        }

        if (rec.confidence < 0.42f) {
            val lowPct = (rec.confidence * 100f).roundToInt()
            return Result.failure(
                IllegalArgumentException("Độ tin cậy nhận diện thấp ($lowPct%). Hãy chọn ảnh chụp rõ bàn cờ hơn.")
            )
        }

        var resolved = resolveValidRecognizedPosition(
            boardFen = rec.boardFen,
            orientation = visionEngine.orientation,
            highlightedPair = rec.highlightedPair
        )

        if (resolved == null) {
            val origOri = visionEngine.orientation
            val altOri = if (origOri == "white") "black" else "white"
            visionEngine.orientation = altOri
            val altRec = visionEngine.recognize(canonical, arrowMask = null)
            if (altRec.confidence >= 0.42f &&
                !visionEngine.isInvertedCampBitboards(altRec.whiteBitboard, altRec.blackBitboard)
            ) {
                val altResolved = resolveValidRecognizedPosition(
                    boardFen = altRec.boardFen,
                    orientation = altOri,
                    highlightedPair = altRec.highlightedPair
                )
                if (altResolved != null) {
                    rec = altRec
                    resolved = altResolved
                } else {
                    visionEngine.orientation = origOri
                }
            } else {
                visionEngine.orientation = origOri
            }
        }

        val (validPos, lastMoveUci) = resolved
            ?: return Result.failure(
                IllegalArgumentException("Ảnh bàn cờ chưa tạo thành thế cờ hợp lệ. Hãy kiểm tra lại ảnh chụp.")
            )

        return Result.success(
            RecognizedBoardSnapshot(
                fen = validPos.toFen(),
                orientation = visionEngine.orientation,
                lastMoveUci = lastMoveUci,
                confidence = rec.confidence.coerceIn(0.01f, 1.0f)
            )
        )
    }

    private fun resolveValidRecognizedPosition(
        boardFen: String,
        orientation: String,
        highlightedPair: Pair<Int, Int>?
    ): Pair<ChessPosition, String?>? {
        val probe = ChessPosition.fromFen("$boardFen w - - 0 1") ?: return null
        val geoHl = inferGeometricHighlightMove(probe, highlightedPair)
        val wInCheck = probe.isInCheck(true)
        val bInCheck = probe.isInCheck(false)
        val playerIsWhite = orientation != "black"

        val candidateTurns: List<Boolean> = when {
            wInCheck && !bInCheck -> listOf(true, false)
            bInCheck && !wInCheck -> listOf(false, true)
            geoHl != null -> listOf(geoHl.second, !geoHl.second)
            else -> listOf(playerIsWhite, !playerIsWhite)
        }

        val inferredCastling = ChessPosition.inferHomeCastlingFen(probe.board)
        val castlingOptions = if (inferredCastling == "-") listOf("-") else listOf(inferredCastling, "-")
        for (whiteTurn in candidateTurns) {
            val turnTok = if (whiteTurn) "w" else "b"
            for (castleTok in castlingOptions) {
                val cand = ChessPosition.fromFen("$boardFen $turnTok $castleTok - 0 1")
                if (cand != null && cand.isValid()) {
                    return cand to geoHl?.first
                }
            }
        }
        return null
    }

    private fun inferGeometricHighlightMove(
        pos: ChessPosition,
        hl: Pair<Int, Int>?
    ): Pair<String, Boolean>? {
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

    private fun extractValidFenCandidate(rawText: String): String? {
        val cleaned = rawText
            .lineSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() }
            ?: return null

        val unwrapped = if (cleaned.startsWith("[FEN ", ignoreCase = true) && cleaned.endsWith("]")) {
            cleaned.substringAfter('"', "").substringBeforeLast('"', "")
        } else {
            cleaned.removePrefix("FEN:").removePrefix("fen:").trim().trim('"', '\'')
        }
        if (unwrapped.isEmpty() || !unwrapped.contains('/')) return null
        val tester = SnapshotGameSession()
        return if (tester.loadPosition(unwrapped, "white", null)) unwrapped else null
    }

    private fun isSafeExternalContentUri(uri: Uri): Boolean {
        val scheme = uri.scheme?.lowercase() ?: return false
        if (scheme == "content") return true
        if (scheme == "file") {
            val path = uri.path ?: return false
            val canonical = try {
                File(path).canonicalPath
            } catch (_: Throwable) {
                return false
            }
            val appDataDir = try {
                File(context.applicationInfo.dataDir).canonicalPath
            } catch (_: Throwable) {
                ""
            }
            return appDataDir.isEmpty() || !canonical.startsWith(appDataDir)
        }
        return false
    }

    private fun decodeUriAndLoadBitmap(uri: Uri) {
        cancelAllPendingWork()
        refreshUi()
        setStatus("Đang đọc ảnh bàn cờ từ Clipboard…")
        val reqId = visionGen.incrementAndGet()

        try {
            visionExecutor.execute {
                if (isShutDown || reqId != visionGen.get()) return@execute
                val decoded = decodeDownsampledBitmapFromUri(uri, maxDimPx = 1440)
                if (isShutDown || reqId != visionGen.get()) return@execute
                if (decoded == null) {
                    mainHandler.post {
                        if (!isShutDown && reqId == visionGen.get()) {
                            setStatus("Clipboard chưa có mã FEN hoặc ảnh bàn cờ", isError = true)
                        }
                    }
                    return@execute
                }
                val result = recognizeBoardBitmapSync(decoded, session.orientation)
                if (isShutDown || reqId != visionGen.get()) return@execute
                mainHandler.post {
                    if (isShutDown || reqId != visionGen.get()) return@post
                    result.fold(
                        onSuccess = { rec ->
                            if (session.loadPosition(rec.fen, rec.orientation, rec.lastMoveUci)) {
                                hasLoadedSnapshot = true
                                currentSuggestions = emptyList()
                                currentEvaluation = null
                                boardView.clearSelectionState()
                                refreshUi()
                                val pct = (rec.confidence * 100f).toInt().coerceIn(1, 100)
                                setStatus("Đã nhận diện bàn cờ từ ảnh ($pct%)")
                                triggerEngineAfterPositionLoaded()
                            } else {
                                setStatus("Ảnh bàn cờ chưa tạo thành thế cờ hợp lệ", isError = true)
                            }
                        },
                        onFailure = { err ->
                            refreshUi()
                            setStatus(
                                err.message ?: "Không nhận diện được bàn cờ từ ảnh Clipboard",
                                isError = true
                            )
                        }
                    )
                }
            }
        } catch (_: RejectedExecutionException) {
        }
    }

    private fun decodeDownsampledBitmapFromUri(uri: Uri, maxDimPx: Int): Bitmap? {
        return try {
            val resolver = context.contentResolver
            val boundsOpts = BitmapFactory.Options().apply {
                inJustDecodeBounds = true
            }
            resolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, boundsOpts)
            }
            val outW = boundsOpts.outWidth
            val outH = boundsOpts.outHeight
            if (outW <= 0 || outH <= 0 || outW > 16_384 || outH > 16_384) return null

            var sampleSize = 1
            while (max(outW / sampleSize, outH / sampleSize) > maxDimPx * 2) {
                sampleSize *= 2
            }
            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val raw = resolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, decodeOpts)
            } ?: return null

            prepareSoftwareBitmap(raw, maxDimPx)
        } catch (_: Throwable) {
            null
        }
    }

    private fun prepareSoftwareBitmap(src: Bitmap, maxSidePx: Int): Bitmap? {
        return try {
            val soft = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                src.config == Bitmap.Config.HARDWARE
            ) {
                src.copy(Bitmap.Config.ARGB_8888, false) ?: return null
            } else {
                src
            }
            val maxDim = max(soft.width, soft.height)
            if (maxDim <= maxSidePx) {
                soft
            } else {
                val scale = maxSidePx.toFloat() / maxDim.toFloat()
                val nw = (soft.width * scale).roundToInt().coerceAtLeast(1)
                val nh = (soft.height * scale).roundToInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(soft, nw, nh, true)
            }
        } catch (_: Throwable) {
            null
        }
    }

    // -------------------------------------------------------------------------
    // UI State Synchronization & Styling Helpers
    // -------------------------------------------------------------------------

    private fun refreshUi() {
        refreshBoardOnly()
        turnLabel.text = session.turnLabelTextVi()

        val canBack = session.canStepBack()
        val canFwd = session.canStepForward()
        val gameOver = session.isGameEnded()

        setButtonEnabledStyled(firstBtn, canBack)
        setButtonEnabledStyled(prevBtn, canBack)
        setButtonEnabledStyled(lastBtn, canFwd)

        val canNext = canFwd || (!gameOver && !aiThinking && session.isAiTurn())
        setButtonEnabledStyled(nextBtn, canNext)

        if (session.playMode == PlayMode.AI_BOTH) {
            playPauseBtn.text = if (session.aiPlayEnabled) "⏸" else "▶"
            setButtonEnabledStyled(playPauseBtn, !gameOver)
        } else {
            playPauseBtn.text = "▶"
            setButtonEnabledStyled(playPauseBtn, !gameOver && !aiThinking)
        }

        val canReset = hasLoadedSnapshot || canBack || canFwd
        setButtonEnabledStyled(resetSnapshotBtn, canReset)

        val targetModeIdx = PlayMode.PLAY_MODE_OPTIONS.indexOf(session.playMode).coerceAtLeast(0)
        if (modeSpinner.selectedItemPosition != targetModeIdx) {
            isUpdatingModeSpinner = true
            modeSpinner.setSelection(targetModeIdx, false)
            isUpdatingModeSpinner = false
        }
    }

    private fun refreshBoardOnly() {
        val pos = session.currentPosition
        val visibleSuggestions = if (aiThinking || (session.playMode == PlayMode.AI_BOTH && session.aiPlayEnabled)) {
            emptyList()
        } else {
            currentSuggestions
        }
        boardView.renderState(
            boardFen = pos.boardFen(),
            orientation = session.orientation,
            lastMoveUci = session.lastMoveUci,
            checkSquare = session.checkedKingSquare(),
            suggestions = visibleSuggestions,
            evaluation = currentEvaluation,
            premoveUci = session.queuedPremove?.toSquareNamePair()
        )
    }

    private fun setStatus(message: String, isError: Boolean = false) {
        statusLabel.text = message
        statusLabel.setTextColor(
            Color.parseColor(if (isError) COLOR_ERROR_TEXT else COLOR_STATUS_TEXT)
        )
    }

    private fun createPlayModeSpinner(): Spinner {
        val modes = PlayMode.PLAY_MODE_OPTIONS
        val adapter = object : ArrayAdapter<PlayMode>(
            context,
            android.R.layout.simple_spinner_item,
            modes
        ) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val tv = super.getView(position, convertView, parent) as TextView
                tv.text = modes[position].labelVi
                tv.setTextColor(Color.parseColor(COLOR_PRIMARY_TEXT))
                tv.setTypeface(null, Typeface.BOLD)
                tv.textSize = 12.5f
                tv.setPadding(dp(10), 0, dp(10), 0)
                return tv
            }

            override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View {
                val tv = super.getDropDownView(position, convertView, parent) as TextView
                tv.text = modes[position].labelVi
                tv.setBackgroundColor(Color.parseColor(COLOR_CARD_BG))
                val selected = modes[position] == session.playMode
                tv.setTextColor(Color.parseColor(if (selected) COLOR_LIME else COLOR_PRIMARY_TEXT))
                tv.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
                tv.setPadding(dp(12), dp(10), dp(12), dp(10))
                return tv
            }
        }

        return Spinner(context).apply {
            this.adapter = adapter
            background = makeCardBg(COLOR_SECONDARY_BTN, COLOR_CARD_BORDER, 8)
            val initIdx = modes.indexOf(session.playMode).coerceAtLeast(0)
            setSelection(initIdx, false)
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                    if (!isUpdatingModeSpinner && pos in modes.indices) {
                        onPlayModeSelected(modes[pos])
                    }
                }

                override fun onNothingSelected(p: AdapterView<*>?) {}
            }
        }
    }

    private fun makeCard(): LinearLayout {
        return LinearLayout(context).apply {
            orientation = VERTICAL
            background = makeCardBg(COLOR_CARD_BG, COLOR_CARD_BORDER, 11)
            setPadding(dp(11), dp(10), dp(11), dp(10))
            layoutParams = LayoutParams(
                LayoutParams.MATCH_PARENT,
                LayoutParams.WRAP_CONTENT
            )
        }
    }

    private fun LinearLayout.bottomMargin(px: Int) {
        (layoutParams as? LayoutParams)?.bottomMargin = px
    }

    private fun makeActionButton(
        label: String,
        primaryLime: Boolean,
        textSp: Float,
        onClick: () -> Unit
    ): Button {
        return Button(context).apply {
            text = label
            textSize = textSp
            isAllCaps = false
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            setPadding(dp(6), 0, dp(6), 0)
            setTypeface(null, Typeface.BOLD)
            setTextColor(
                Color.parseColor(if (primaryLime) COLOR_LIME_TEXT else COLOR_PRIMARY_TEXT)
            )
            background = makeButtonBg(primaryLime = primaryLime, highlightedBorder = false)
            filterTouchesWhenObscured = true
            setOnClickListener { onClick() }
        }
    }

    private fun setButtonEnabledStyled(button: Button, enabled: Boolean) {
        button.isEnabled = enabled
        button.alpha = if (enabled) 1.0f else 0.40f
    }

    private fun makeButtonBg(primaryLime: Boolean, highlightedBorder: Boolean): GradientDrawable {
        return if (primaryLime) {
            makeCardBg(COLOR_LIME, COLOR_LIME, 9)
        } else {
            val border = if (highlightedBorder) COLOR_LIME else COLOR_BTN_BORDER
            makeCardBg(COLOR_SECONDARY_BTN, border, 9)
        }
    }

    private fun makeCardBg(fillHex: String, strokeHex: String, radiusDp: Int): GradientDrawable {
        return GradientDrawable().apply {
            setColor(Color.parseColor(fillHex))
            cornerRadius = dp(radiusDp).toFloat()
            setStroke(dp(1), Color.parseColor(strokeHex))
        }
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).roundToInt().coerceAtLeast(1)

    companion object {
        private const val COLOR_BG = "#0D100C"
        private const val COLOR_CARD_BG = "#171B14"
        private const val COLOR_CARD_BORDER = "#2A3025"
        private const val COLOR_LIME = "#D9FF61"
        private const val COLOR_LIME_TEXT = "#12150D"
        private const val COLOR_SECONDARY_BTN = "#252B20"
        private const val COLOR_BTN_BORDER = "#353E2D"
        private const val COLOR_PRIMARY_TEXT = "#E8EBE2"
        private const val COLOR_STATUS_TEXT = "#A5B09B"
        private const val COLOR_ERROR_TEXT = "#FF7A70"
        private const val AUTOPLAY_STEP_DELAY_MS = 850L
    }
}
