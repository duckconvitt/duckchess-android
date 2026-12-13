package com.duckchess.live.service

import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import com.duckchess.live.chess.ChessPosition
import com.duckchess.live.chess.GameStateTracker
import com.duckchess.live.chess.OpeningBook
import com.duckchess.live.chess.PgnCodec
import com.duckchess.live.config.SettingsStore
import com.duckchess.live.engine.MoveQualityClassifier
import com.duckchess.live.engine.StockfishUciEngine
import com.duckchess.live.engine.WittyCommentator
import com.duckchess.live.model.AnalysisSnapshot
import com.duckchess.live.model.EvalScore
import com.duckchess.live.model.LiveStateRepository
import com.duckchess.live.model.LiveStatusSnapshot
import com.duckchess.live.model.MoveCategory
import com.duckchess.live.model.MoveRecord
import com.duckchess.live.model.MoveSuggestion
import com.duckchess.live.model.NormalizedRect
import com.duckchess.live.model.PlayedMoveQuality
import com.duckchess.live.vision.BoardDetector
import com.duckchess.live.vision.DuckVisionEngine
import com.duckchess.live.vision.GeometricArrowMask
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Shared live vision -> GameStateTracker -> Stockfish Multi-PV -> Move Quality / Blunder
 * coordinator used by both LiveAnalyzerService (external overlay) and InAppChessActivity.
 */
class LiveChessSession(
    private val settingsStore: SettingsStore,
    val stockfish: StockfishUciEngine,
    val vision: DuckVisionEngine,
    val gameTracker: GameStateTracker,
    private val callbacks: HostCallbacks
) {
    interface HostCallbacks {
        fun onBoardRectChanged(norm: NormalizedRect?)
        fun onDisplayUpdated(
            suggestions: List<MoveSuggestion>,
            evaluation: EvalScore?,
            orientation: String
        )
        fun onRenderHud(snapshot: LiveStatusSnapshot)
        fun onAvoidBoardOverlap(norm: NormalizedRect)
        fun onRestoreOverlaysAfterSync() {}
        fun onRequestCompositorNudge() {}
        fun onSuppressArrowsForCleanRead() {}
        fun onRestoreSuppressedArrowsIfUnchanged() {}
        fun onScheduleOverlayBaselineRefresh() {}
        fun onBlackFrameDetected() {}
        fun onTriggerDelayedSync(delayMs: Long)
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var reusableThumbRowBuf: IntArray = IntArray(0)

    @Volatile
    var hasValidBoardSync: Boolean = false

    @Volatile
    var detectedNormRect: NormalizedRect? = null

    @Volatile
    var currentSuggestions: List<MoveSuggestion> = emptyList()

    @Volatile
    var currentArrowMask: BooleanArray? = null

    var prevFrameThumb: IntArray? = null
    var lastEvaluatedThumb: IntArray? = null
    var pendingConfirmFen: String? = null
    var needsFollowUpCheck: Boolean = false
    var consecutiveRejectedLiveFrames: Int = 0
    var staticSinceMs: Long = 0L
    var lastAutoProbeMs: Long = 0L
    var lastHeartbeatMs: Long = 0L

    var arrowsTemporarilySuppressed: Boolean = false
    var arrowSuppressedOnceForCurrentMove: Boolean = false
    var rejectedWithArrowsCount: Int = 0

    // Tracks previous analysis so every newly played move is graded for Accuracy & Blunders
    private var lastAnalyzedFen: String? = null
    private var lastAnalysisSnapshot: AnalysisSnapshot? = null
    private var pendingMoveToGrade: MoveRecord? = null
    private var pendingPosBefore: ChessPosition? = null
    private var pendingAnalysisBefore: AnalysisSnapshot? = null
    private var lastAlertMessage: String? = null

    fun resetTrackingCache() {
        prevFrameThumb = null
        lastEvaluatedThumb = null
        pendingConfirmFen = null
        needsFollowUpCheck = false
        consecutiveRejectedLiveFrames = 0
        arrowsTemporarilySuppressed = false
        arrowSuppressedOnceForCurrentMove = false
        rejectedWithArrowsCount = 0
    }

    private fun clearPendingMoveGrade() {
        pendingMoveToGrade = null
        pendingPosBefore = null
        pendingAnalysisBefore = null
        lastAlertMessage = null
    }

    fun handleSyncPixels(
        pixels: IntArray,
        w: Int,
        h: Int,
        isManualUserSync: Boolean,
        isOverlayMode: Boolean
    ) {
        val prevBoardFen = gameTracker.position.boardFen()
        val prevWhiteToMove = gameTracker.position.whiteToMove
        val wasSynced = hasValidBoardSync

        resetTrackingCache()
        val detected = locateWithCachedFallback(pixels, w, h)
        if (detected == null || detected.size < 80) {
            hasValidBoardSync = false
            detectedNormRect = null
            mainHandler.post {
                if (isOverlayMode) callbacks.onRestoreOverlaysAfterSync()
                callbacks.onBoardRectChanged(null)
                LiveStateRepository.update {
                    it.copy(
                        boardNormRect = null,
                        statusMessage = if (isOverlayMode) {
                            "Đang tự tìm bàn cờ — hãy mở ván cờ…"
                        } else {
                            "Đang tự tìm bàn cờ — hãy mở ván cờ trên trang web…"
                        }
                    )
                }
                callbacks.onRenderHud(LiveStateRepository.current)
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
            gameTracker.resetFromOpening(opening.movesUci)
            clearPendingMoveGrade()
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
            if (reconciled.outcome == GameStateTracker.Outcome.ADVANCED) {
                prepareMoveGrade(reconciled.committedMoves)
            }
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
                    if (isOverlayMode) callbacks.onRestoreOverlaysAfterSync()
                    callbacks.onBoardRectChanged(norm)
                    LiveStateRepository.update {
                        it.copy(
                            boardNormRect = norm,
                            learnedThemeCount = vision.learnedThemeCount,
                            statusMessage = "Chưa rõ thế cờ — hãy mở bàn cờ rõ nét và bấm ↻"
                        )
                    }
                    callbacks.onRenderHud(LiveStateRepository.current)
                }
                return
            }
            clearPendingMoveGrade()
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

    fun handleLivePixels(
        pixels: IntArray,
        w: Int,
        h: Int,
        norm: NormalizedRect,
        curThumb: IntArray,
        nowMs: Long,
        isOverlayMode: Boolean
    ) {
        lastHeartbeatMs = nowMs
        val left = (norm.left * w).roundToInt().coerceIn(0, w - 1)
        val top = (norm.top * h).roundToInt().coerceIn(0, h - 1)
        val size = min((norm.width() * w).roundToInt(), (norm.height() * h).roundToInt()).coerceAtLeast(1)
        if (size < 64) return

        val canonical = vision.cropAndCanonicalize(pixels, w, h, left, top, size)
        val activeMask = if (!isOverlayMode || arrowsTemporarilySuppressed) null else currentArrowMask
        val rec = vision.recognize(canonical, activeMask)

        val obsCount = java.lang.Long.bitCount(rec.occupiedBitboard)
        val curCount = java.lang.Long.bitCount(gameTracker.position.occupiedBitboard)
        if (obsCount == 32 && curCount <= 29) {
            callbacks.onTriggerDelayedSync(130L)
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
            rejectedWithArrowsCount = 0
            consecutiveRejectedLiveFrames = 0
            needsFollowUpCheck = false
            lastEvaluatedThumb = curThumb
            if (isOverlayMode && arrowsTemporarilySuppressed) {
                callbacks.onRestoreSuppressedArrowsIfUnchanged()
            }
            if (res.outcome == GameStateTracker.Outcome.PREMOVE_QUEUED) {
                mainHandler.post {
                    LiveStateRepository.update {
                        it.copy(statusMessage = "Đã đặt Premove · Chờ đối thủ đi")
                    }
                    callbacks.onRenderHud(LiveStateRepository.current)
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
                rejectedWithArrowsCount = 0
                consecutiveRejectedLiveFrames = 0
                needsFollowUpCheck = false
                lastEvaluatedThumb = curThumb
                if (isOverlayMode && arrowsTemporarilySuppressed) {
                    callbacks.onRestoreSuppressedArrowsIfUnchanged()
                }
                return
            }
        }

        // Fast auto-switch when starting a new game or flipping colors early
        if (res.outcome == GameStateTracker.Outcome.REJECTED && obsCount >= 28) {
            val possibleNewGame = vision.inferOpeningPosition(canonical, maxPlies = 5, arrowMask = activeMask)
            if (possibleNewGame != null &&
                (possibleNewGame.orientation != vision.orientation || possibleNewGame.boardFen != gameTracker.position.boardFen())
            ) {
                val newPos = ChessPosition.fromFen(possibleNewGame.fen)
                if (newPos != null) {
                    vision.calibrate(canonical, newPos.boardFen(), possibleNewGame.orientation, arrowMask = activeMask)
                    gameTracker.resetFromOpening(possibleNewGame.movesUci)
                    clearPendingMoveGrade()
                    pendingConfirmFen = null
                    needsFollowUpCheck = false
                    arrowsTemporarilySuppressed = false
                    arrowSuppressedOnceForCurrentMove = false
                    rejectedWithArrowsCount = 0
                    consecutiveRejectedLiveFrames = 0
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
                if (isOverlayMode) callbacks.onRequestCompositorNudge()
            }
            res.outcome == GameStateTracker.Outcome.UNCHANGED -> {
                pendingConfirmFen = null
                needsFollowUpCheck = false
                rejectedWithArrowsCount = 0
                consecutiveRejectedLiveFrames = 0
                lastEvaluatedThumb = curThumb
                if (isOverlayMode && arrowsTemporarilySuppressed) {
                    callbacks.onRestoreSuppressedArrowsIfUnchanged()
                }
                if (gameTracker.correctTurnFromHighlight(rec.highlightedPair)) {
                    clearPendingMoveGrade()
                    publishPositionUpdate(norm, "Đã tự chuẩn hoá lượt đi")
                    runEngineForCurrentPosition()
                }
            }
            res.outcome == GameStateTracker.Outcome.ADVANCED -> {
                pendingConfirmFen = null
                needsFollowUpCheck = false
                arrowsTemporarilySuppressed = false
                arrowSuppressedOnceForCurrentMove = false
                rejectedWithArrowsCount = 0
                consecutiveRejectedLiveFrames = 0
                lastEvaluatedThumb = curThumb
                staticSinceMs = nowMs
                prepareMoveGrade(res.committedMoves)
                publishPositionUpdate(norm, "Đã nhận ${res.lastMoveSan ?: res.lastMoveUci ?: ""}")
                runEngineForCurrentPosition()
            }
            else -> {
                pendingConfirmFen = null
                needsFollowUpCheck = true
                consecutiveRejectedLiveFrames++
                if (isOverlayMode) callbacks.onRequestCompositorNudge()

                val obsPos = ChessPosition.fromFen("${rec.boardFen} w - - 0 1")
                val isPlausible = obsPos != null &&
                    obsPos.isPlausiblePieceCounts() &&
                    (rec.occupiedBitboard == 0L || rec.occupiedBitboard == obsPos.occupiedBitboard)

                if (isOverlayMode && currentSuggestions.isNotEmpty() &&
                    !arrowsTemporarilySuppressed && !arrowSuppressedOnceForCurrentMove
                ) {
                    rejectedWithArrowsCount++
                    if (rejectedWithArrowsCount >= 2) {
                        arrowSuppressedOnceForCurrentMove = true
                        rejectedWithArrowsCount = 0
                        callbacks.onSuppressArrowsForCleanRead()
                    }
                } else if (gameTracker.shouldAutoResync(rec.boardFen, isPlausible, nowMs) ||
                    consecutiveRejectedLiveFrames >= (if (isOverlayMode) 7 else 6)
                ) {
                    consecutiveRejectedLiveFrames = 0
                    callbacks.onTriggerDelayedSync(130L)
                }
            }
        }
    }

    private fun prepareMoveGrade(committedMoves: List<MoveRecord>) {
        if (committedMoves.size != 1) {
            clearPendingMoveGrade()
            return
        }
        val moveRec = committedMoves[0]
        val prevSnap = lastAnalysisSnapshot
        if (prevSnap != null && lastAnalyzedFen == moveRec.fenBefore) {
            pendingMoveToGrade = moveRec
            pendingPosBefore = ChessPosition.fromFen(moveRec.fenBefore)
            pendingAnalysisBefore = prevSnap
        } else {
            clearPendingMoveGrade()
        }
    }

    fun loadManualFenOrPgn(rawText: String): Boolean {
        val parsed = PgnCodec.parseFenOrPgn(rawText) ?: return false
        gameTracker.loadParsedGame(parsed)
        clearPendingMoveGrade()
        val pos = gameTracker.position
        val checkSq = if (pos.isInCheck(pos.whiteToMove)) {
            val k = pos.kingSquare(pos.whiteToMove)
            if (k >= 0) ChessPosition.squareName(k) else null
        } else null

        mainHandler.post {
            LiveStateRepository.update {
                it.copy(
                    fen = pos.toFen(),
                    boardFen = pos.boardFen(),
                    startingFen = gameTracker.startingFen,
                    whiteToMove = pos.whiteToMove,
                    fullmoveNumber = pos.fullmoveNumber,
                    lastMoveUci = gameTracker.lastMoveUci,
                    lastMoveSan = gameTracker.lastMoveSan,
                    lastMoveQuality = null,
                    lastMoveCpLoss = 0,
                    checkSquare = checkSq,
                    alertMessage = null,
                    moveHistory = gameTracker.getMoveHistory(),
                    whiteAccuracy = null,
                    blackAccuracy = null,
                    statusMessage = if (parsed.moves.isEmpty()) "Đã nạp FEN thủ công" else "Đã nạp PGN (${parsed.moves.size} nước)"
                )
            }
        }
        runEngineForCurrentPosition()
        return true
    }

    fun publishPositionUpdate(norm: NormalizedRect?, statusMsg: String) {
        val pos = gameTracker.position
        val checkSq = if (pos.isInCheck(pos.whiteToMove)) {
            val k = pos.kingSquare(pos.whiteToMove)
            if (k >= 0) ChessPosition.squareName(k) else null
        } else null

        currentSuggestions = emptyList()
        currentArrowMask = null

        val historySnap = gameTracker.getMoveHistory()
        val wAcc = MoveQualityClassifier.computeSideAccuracy(historySnap, true)
        val bAcc = MoveQualityClassifier.computeSideAccuracy(historySnap, false)

        mainHandler.post {
            callbacks.onBoardRectChanged(norm)
            callbacks.onDisplayUpdated(
                suggestions = emptyList(),
                evaluation = LiveStateRepository.current.analysis?.evaluation,
                orientation = vision.orientation
            )
            if (norm != null) {
                callbacks.onAvoidBoardOverlap(norm)
            }
            LiveStateRepository.update {
                it.copy(
                    fen = pos.toFen(),
                    boardFen = pos.boardFen(),
                    startingFen = gameTracker.startingFen,
                    orientation = vision.orientation,
                    whiteToMove = pos.whiteToMove,
                    fullmoveNumber = pos.fullmoveNumber,
                    lastMoveUci = gameTracker.lastMoveUci,
                    lastMoveSan = gameTracker.lastMoveSan,
                    checkSquare = checkSq,
                    statusMessage = statusMsg,
                    moveHistory = historySnap,
                    whiteAccuracy = wAcc,
                    blackAccuracy = bAcc,
                    learnedThemeCount = vision.learnedThemeCount,
                    boardNormRect = norm
                )
            }
            callbacks.onRenderHud(LiveStateRepository.current)
        }
    }

    fun runEngineForCurrentPosition() {
        val pos = gameTracker.position
        val expectedFen = pos.toFen()
        val cfg = settingsStore.settings
        val playerIsWhite = vision.orientation == "white"
        val isPlayerTurn = pos.whiteToMove == playerIsWhite

        val openingKey = if (pos.whiteToMove) cfg.whiteOpeningKey else cfg.blackOpeningKey
        val movetime = if (isPlayerTurn) cfg.movetimeMs else min(cfg.movetimeMs, 160)
        val multipv = if (isPlayerTurn) cfg.moveCount else 2

        stockfish.analyzeAsync(pos, movetime, multipv, cfg.elo) { rawSnap ->
            if (gameTracker.position.toFen() != expectedFen) return@analyzeAsync

            // Grade the move that led to this position if we have a cached pre-move analysis
            var gradedQuality: PlayedMoveQuality? = null
            var gradedCpLoss = 0
            val moveToGrade = pendingMoveToGrade
            val posBefore = pendingPosBefore
            val snapBefore = pendingAnalysisBefore
            if (moveToGrade != null && posBefore != null && snapBefore != null && moveToGrade.fenAfter == expectedFen) {
                val sideOpeningKey = if (posBefore.whiteToMove) cfg.whiteOpeningKey else cfg.blackOpeningKey
                val isBook = sideOpeningKey.isNotEmpty() &&
                    moveToGrade.uci in OpeningBook.preferredOpeningMoves(posBefore, sideOpeningKey)
                val secondEval = snapBefore.pvLines.getOrNull(1)?.evaluation
                val (q, loss) = MoveQualityClassifier.classifyPlayedMove(
                    posBefore = posBefore,
                    playedUci = moveToGrade.uci,
                    evalBefore = snapBefore.evaluation,
                    evalAfter = rawSnap.evaluation,
                    bestMoveUci = snapBefore.bestMove,
                    secondBestEval = secondEval,
                    isBookMove = isBook
                )
                gradedQuality = q
                gradedCpLoss = loss
                gameTracker.updateMoveEvaluation(
                    ply = moveToGrade.ply,
                    evalBefore = snapBefore.evaluation,
                    evalAfter = rawSnap.evaluation,
                    quality = q,
                    cpLoss = loss
                )
                lastAlertMessage = if (cfg.showBlunderAlerts && q.isError()) {
                    val sideLabel = if (moveToGrade.whiteMoved) "Trắng" else "Đen"
                    val bestHint = snapBefore.bestSan ?: snapBefore.bestMove ?: ""
                    val lossPawns = String.format(java.util.Locale.US, "%.1f", loss / 100.0)
                    "${q.badge} $sideLabel ${moveToGrade.san} (${q.viLabel}, -$lossPawns) · Nên đi $bestHint"
                } else null
                pendingMoveToGrade = null
                pendingPosBefore = null
                pendingAnalysisBefore = null
            }

            // Store baseline analysis for grading the NEXT move
            lastAnalyzedFen = expectedFen
            lastAnalysisSnapshot = rawSnap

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
            currentArrowMask = GeometricArrowMask.buildMask(
                DuckVisionEngine.BOARD_SIZE,
                vision.orientation,
                finalSnap.suggestions,
                cfg.showOverlayArrows
            )

            val historySnap = gameTracker.getMoveHistory()
            val wAcc = MoveQualityClassifier.computeSideAccuracy(historySnap, true)
            val bAcc = MoveQualityClassifier.computeSideAccuracy(historySnap, false)
            val wittyComment = WittyCommentator.comment(
                pos = pos,
                orientation = vision.orientation,
                analysis = finalSnap,
                lastMove = historySnap.lastOrNull()
            )

            mainHandler.post {
                if (gameTracker.position.toFen() != expectedFen) return@post
                callbacks.onDisplayUpdated(
                    suggestions = finalSnap.suggestions,
                    evaluation = finalSnap.evaluation,
                    orientation = vision.orientation
                )
                if (finalSnap.suggestions.isNotEmpty() && cfg.showOverlayArrows) {
                    callbacks.onScheduleOverlayBaselineRefresh()
                }
                LiveStateRepository.update {
                    val topReason = finalSnap.suggestions.firstOrNull()?.reason.orEmpty()
                    val moveTxt = finalSnap.bestSan ?: finalSnap.bestMove ?: "-"
                    val baseStatus = if (isPlayerTurn) {
                        when {
                            topReason.contains("Alien Gambit") -> "$topReason: $moveTxt"
                            topReason == "Trong sách khai cuộc" -> "Sách khai cuộc: $moveTxt"
                            else -> "Gợi ý: $moveTxt (d${finalSnap.depth})"
                        }
                    } else if (finalSnap.isPremove) {
                        finalSnap.suggestions.firstOrNull()?.reason ?: "Premove sẵn sàng"
                    } else {
                        "Lượt đối thủ · Đang theo dõi"
                    }
                    it.copy(
                        analysis = finalSnap,
                        moveHistory = historySnap,
                        whiteAccuracy = wAcc,
                        blackAccuracy = bAcc,
                        lastMoveQuality = gradedQuality ?: it.lastMoveQuality,
                        lastMoveCpLoss = if (gradedQuality != null) gradedCpLoss else it.lastMoveCpLoss,
                        alertMessage = lastAlertMessage,
                        wittyComment = wittyComment,
                        statusMessage = baseStatus
                    )
                }
                callbacks.onRenderHud(LiveStateRepository.current)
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

    private fun locateWithCachedFallback(pixels: IntArray, w: Int, h: Int): BoardDetector.DetectedRegion? {
        val cached = detectedNormRect
        if (cached != null) {
            val fast = BoardDetector.verifyCachedRegion(pixels, w, h, cached.left, cached.top, cached.width())
            if (fast != null) return fast
        }
        return BoardDetector.locateBoard(pixels, w, h)
    }

    fun extractBoardThumb48(bmp: Bitmap, norm: NormalizedRect? = detectedNormRect): IntArray? {
        norm ?: return null
        val thumbSize = 48
        val rect = Rect(
            (norm.left * bmp.width).roundToInt().coerceIn(0, bmp.width - 1),
            (norm.top * bmp.height).roundToInt().coerceIn(0, bmp.height - 1),
            (norm.right * bmp.width).roundToInt().coerceIn(1, bmp.width),
            (norm.bottom * bmp.height).roundToInt().coerceIn(1, bmp.height)
        )
        val rw = rect.width()
        val rh = rect.height()
        if (rw < 32 || rh < 32) return null

        val need = rw * rh
        if (reusableThumbRowBuf.size < need) {
            reusableThumbRowBuf = IntArray(need)
        }
        val roi = reusableThumbRowBuf
        bmp.getPixels(roi, 0, rw, rect.left, rect.top, rw, rh)
        return extractBoardThumb48FromRoi(roi, rw, rh, thumbSize)
    }

    fun extractBoardThumb48(pixels: IntArray, w: Int, h: Int, norm: NormalizedRect): IntArray? {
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

    private fun extractBoardThumb48FromRoi(roi: IntArray, rw: Int, rh: Int, thumbSize: Int): IntArray {
        val small = IntArray(thumbSize * thumbSize)
        val stepX = rw.toFloat() / thumbSize
        val stepY = rh.toFloat() / thumbSize
        for (y in 0 until thumbSize) {
            val py = ((y + 0.5f) * stepY).toInt().coerceIn(0, rh - 1)
            val rowOff = py * rw
            for (x in 0 until thumbSize) {
                val px = ((x + 0.5f) * stepX).toInt().coerceIn(0, rw - 1)
                small[y * thumbSize + x] = roi[rowOff + px]
            }
        }
        return small
    }

    fun maxSquareDiff48(a: IntArray, b: IntArray): Float {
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
}
