package com.duckchess.live.chess

import com.duckchess.live.model.EvalScore
import com.duckchess.live.model.MoveRecord
import com.duckchess.live.model.PlayedMoveQuality
import kotlin.math.abs

/**
 * Tracks legal game state, full move history, reconciles noisy 1..4 ply board observations
 * (with bitboard Hamming pruning), protects both own-turn and opponent-turn lifted/dragged
 * pieces and visual premoves, repairs wrong side-to-move from 2-square highlights,
 * and gates mid-game auto-resync safely.
 */
class GameStateTracker {
    enum class Outcome {
        UNCHANGED,
        ADVANCED,
        HOLDING_PIECE,
        PREMOVE_QUEUED,
        AMBIGUOUS,
        REJECTED
    }

    data class ReconciliationResult(
        val outcome: Outcome,
        val position: ChessPosition,
        val lastMoveUci: String? = null,
        val lastMoveSan: String? = null,
        val detail: String? = null,
        val plyCount: Int = 0,
        val wasFuzzy: Boolean = false,
        val needsSecondConfirmation: Boolean = false,
        val committedMoves: List<MoveRecord> = emptyList()
    )

    @Volatile
    var position: ChessPosition = ChessPosition.start()
        private set

    @Volatile
    var startingFen: String = ChessPosition.STARTING_FEN
        private set

    private val history = ArrayList<MoveRecord>()

    @Volatile
    var lastMoveUci: String? = null
        private set

    @Volatile
    var lastMoveSan: String? = null
        private set

    private var stuckTicks = 0
    private var lastRejectedBoardFen: String? = null
    private var sameRejectedCount = 0
    private var sameRejectedSinceMs = 0L

    @Synchronized
    fun getMoveHistory(): List<MoveRecord> = history.toList()

    @Synchronized
    fun reset(pos: ChessPosition, lastMove: String? = null) {
        position = pos
        startingFen = pos.toFen()
        history.clear()
        lastMoveUci = lastMove
        lastMoveSan = null
        clearRejectionState()
    }

    @Synchronized
    fun resetFromOpening(movesUci: List<String>) {
        var cur = ChessPosition.start()
        startingFen = cur.toFen()
        history.clear()
        var lastSan: String? = null
        var lastUci: String? = null
        var ply = 0
        for (uci in movesUci) {
            val mv = cur.parseUciMove(uci) ?: break
            val san = cur.toSan(mv)
            val before = cur.toFen()
            val whiteMoved = cur.whiteToMove
            val moveNo = cur.fullmoveNumber
            val next = cur.applyMove(mv)
            ply++
            history.add(
                MoveRecord(
                    ply = ply,
                    moveNumber = moveNo,
                    whiteMoved = whiteMoved,
                    uci = mv.uci(),
                    san = san,
                    fenBefore = before,
                    fenAfter = next.toFen(),
                    quality = PlayedMoveQuality.BOOK
                )
            )
            cur = next
            lastSan = san
            lastUci = mv.uci()
        }
        position = cur
        lastMoveUci = lastUci
        lastMoveSan = lastSan
        clearRejectionState()
    }

    @Synchronized
    fun loadParsedGame(parsed: PgnCodec.ParsedGame) {
        startingFen = parsed.startingFen
        history.clear()
        history.addAll(parsed.moves)
        position = parsed.finalPosition
        val last = history.lastOrNull()
        lastMoveUci = last?.uci
        lastMoveSan = last?.san
        clearRejectionState()
    }

    @Synchronized
    fun updateMoveEvaluation(
        ply: Int,
        evalBefore: EvalScore?,
        evalAfter: EvalScore?,
        quality: PlayedMoveQuality?,
        cpLoss: Int
    ) {
        val idx = history.indexOfFirst { it.ply == ply }
        if (idx >= 0) {
            val old = history[idx]
            history[idx] = old.copy(
                evalBefore = evalBefore ?: old.evalBefore,
                evalAfter = evalAfter ?: old.evalAfter,
                quality = quality ?: old.quality,
                cpLoss = cpLoss
            )
        }
    }

    private fun commitChosenMoves(startPos: ChessPosition, moves: List<ChessPosition.Move>): List<MoveRecord> {
        var cur = startPos
        val added = ArrayList<MoveRecord>(moves.size)
        for (mv in moves) {
            val san = cur.toSan(mv)
            val beforeFen = cur.toFen()
            val whiteMoved = cur.whiteToMove
            val moveNo = cur.fullmoveNumber
            val next = cur.applyMove(mv)
            val rec = MoveRecord(
                ply = history.size + 1,
                moveNumber = moveNo,
                whiteMoved = whiteMoved,
                uci = mv.uci(),
                san = san,
                fenBefore = beforeFen,
                fenAfter = next.toFen()
            )
            history.add(rec)
            added.add(rec)
            cur = next
        }
        position = cur
        lastMoveUci = added.lastOrNull()?.uci
        lastMoveSan = added.lastOrNull()?.san
        clearRejectionState()
        return added
    }

    @Synchronized
    fun resetToStart() {
        reset(ChessPosition.start(), null)
    }

    private fun clearRejectionState() {
        stuckTicks = 0
        lastRejectedBoardFen = null
        sameRejectedCount = 0
        sameRejectedSinceMs = 0L
    }

    @Synchronized
    fun reconcilePiecePlacement(
        observedBoardFen: String,
        highlightedSquares: Pair<Int, Int>? = null,
        singleHighlightSquare: Int? = null,
        observedWhiteMask: Long = 0L,
        observedBlackMask: Long = 0L,
        maxSquareMismatches: Int = 1,
        maxPlies: Int = 4,
        allowFuzzyOrMultiPlyCommit: Boolean = true
    ): ReconciliationResult {
        val observed = ChessPosition.fromFen("$observedBoardFen w - - 0 1")
            ?: return ReconciliationResult(Outcome.REJECTED, position, detail = "Bố trí quân không hợp lệ")

        if (observedBoardFen == position.boardFen()) {
            clearRejectionState()
            return ReconciliationResult(Outcome.UNCHANGED, position, lastMoveUci, lastMoveSan)
        }

        // 1. Mid-drag / lifted piece / finger occlusion guard (works on BOTH own turn & opponent turn!)
        if (isFingerHoldingOrOccluding(position, observed, observedWhiteMask, observedBlackMask)) {
            clearRejectionState()
            return ReconciliationResult(
                Outcome.HOLDING_PIECE,
                position,
                lastMoveUci,
                lastMoveSan,
                "Đang cầm quân — chờ thả quân để nhận diện…"
            )
        }

        val targetSig = placementTuple(observed)
        val targetWhiteBb = observed.whiteBitboard
        val targetBlackBb = observed.blackBitboard
        val hlSet = if (highlightedSquares != null) {
            setOf(highlightedSquares.first, highlightedSquares.second)
        } else emptySet()
        val depthLimit = maxPlies.coerceIn(1, 4)

        data class Node(val pos: ChessPosition, val moves: List<ChessPosition.Move>)

        val startPos = position.withInferredHomeCastlingRights()
        var frontier = listOf(Node(startPos, emptyList()))
        val depth1Candidates = ArrayList<Node>()
        var matches = ArrayList<Node>()
        var fallbackShorterMatches: ArrayList<Node>? = null
        var usedFuzzy = false

        // Helper: check whether 2-square highlight explicitly proves active side (position.whiteToMove) just moved last
        val activeSideHighlightedLast = run {
            if (highlightedSquares == null) false
            else {
                val p1 = observed.pieceAt(highlightedSquares.first)
                val p2 = observed.pieceAt(highlightedSquares.second)
                if ((p1 == '.') == (p2 == '.')) false
                else {
                    val occupiedPiece = if (p1 != '.') p1 else p2
                    occupiedPiece.isUpperCase() == position.whiteToMove
                }
            }
        }

        for (depth in 1..depthLimit) {
            // Check 1-ply out-of-turn Visual Premove Preview BEFORE depth >= 3 so a fake 3-ply
            // triangulation (e.g. 1...Nf6 2.Nf3 Ng8) can never swallow a 1-ply premove preview!
            if (depth == 3 && matches.isEmpty() && fallbackShorterMatches == null && !activeSideHighlightedLast) {
                if (isQueuedPremovePreview(position, observed, targetSig, observedWhiteMask, observedBlackMask)) {
                    clearRejectionState()
                    return ReconciliationResult(
                        Outcome.PREMOVE_QUEUED,
                        position,
                        lastMoveUci,
                        lastMoveSan,
                        "Đã đặt Premove — chờ đối thủ đi…"
                    )
                }
            }

            val rem = depthLimit - depth
            val nextFrontier = ArrayList<Node>()
            val depthMatches = ArrayList<Node>()
            for (parent in frontier) {
                for (m in parent.pos.legalMoves()) {
                    val nextPos = parent.pos.applyMove(m)
                    val item = Node(nextPos, parent.moves + m)
                    if (depth == 1) {
                        depth1Candidates.add(item)
                    }
                    val armyDiff = java.lang.Long.bitCount(nextPos.whiteBitboard xor targetWhiteBb) +
                        java.lang.Long.bitCount(nextPos.blackBitboard xor targetBlackBb)
                    if (armyDiff == 0 && placementTuple(nextPos).contentEquals(targetSig)) {
                        depthMatches.add(item)
                    } else if (rem > 0 && armyDiff <= 4 * rem && nextFrontier.size < 4500) {
                        // Exact lossless bitboard Hamming bound (<= 4 bit-flips per ply including castling)
                        nextFrontier.add(item)
                    }
                }
            }
            if (depthMatches.isNotEmpty()) {
                if (hlSet.isNotEmpty()) {
                    val hlMatches = depthMatches.filter {
                        val lm = it.moves.last()
                        setOf(lm.from, lm.to) == hlSet
                    }
                    if (hlMatches.isNotEmpty()) {
                        matches = ArrayList(hlMatches)
                        break
                    } else if (depth < depthLimit && nextFrontier.isNotEmpty()) {
                        // A longer sequence (e.g. 2-ply or 3-ply premove chain) may end on the highlighted squares!
                        if (fallbackShorterMatches == null) {
                            fallbackShorterMatches = depthMatches
                        }
                        frontier = nextFrontier
                        continue
                    }
                } else if (singleHighlightSquare != null && depthMatches.size > 1) {
                    val singleHl = depthMatches.filter {
                        val lm = it.moves.last()
                        lm.from == singleHighlightSquare || lm.to == singleHighlightSquare
                    }
                    if (singleHl.isNotEmpty()) {
                        matches = ArrayList(singleHl)
                        break
                    }
                }
                matches = depthMatches
                break
            }
            frontier = nextFrontier
            if (frontier.isEmpty()) break
        }

        if (matches.isEmpty() && fallbackShorterMatches != null) {
            matches = fallbackShorterMatches
        }

        // 2. Visual Premove Preview guard (Chess.com / Lichess mobile move the waiting player's piece on screen!)
        if (matches.isEmpty() && isQueuedPremovePreview(position, observed, targetSig, observedWhiteMask, observedBlackMask)) {
            clearRejectionState()
            return ReconciliationResult(
                Outcome.PREMOVE_QUEUED,
                position,
                lastMoveUci,
                lastMoveSan,
                "Đã đặt Premove — chờ đối thủ đi…"
            )
        }

        // 3. Strict 1-ply fuzzy fallback: NEVER allow premature detection when m.from is still occupied!
        if (matches.isEmpty() && maxSquareMismatches > 0) {
            val obsOcc = if ((observedWhiteMask or observedBlackMask) != 0L) {
                observedWhiteMask or observedBlackMask
            } else {
                observed.occupiedBitboard
            }
            val obsMoverArmy = if ((observedWhiteMask or observedBlackMask) != 0L) {
                if (position.whiteToMove) observedWhiteMask else observedBlackMask
            } else {
                if (position.whiteToMove) observed.whiteBitboard else observed.blackBitboard
            }
            val obsOccCount = java.lang.Long.bitCount(obsOcc)

            var bestDist = Int.MAX_VALUE
            var bestList = ArrayList<Node>()
            for (cand in depth1Candidates) {
                val mv = cand.moves[0]
                val fromBit = 1L shl mv.from
                val toBit = 1L shl mv.to

                // Invariant 1: Origin square MUST actually be vacated!
                if (observed.pieceAt(mv.from) != '.' || (obsOcc and fromBit) != 0L) continue
                // Invariant 2: Destination square MUST hold a piece of the mover's army!
                val obsToPiece = observed.pieceAt(mv.to)
                if (obsToPiece == '.' || obsToPiece.isUpperCase() != position.whiteToMove) continue
                if ((obsMoverArmy and toBit) == 0L) continue
                // Invariant 3: Total piece count conservation (prevents hallucinating captures before mover leaves)
                if (obsOccCount != java.lang.Long.bitCount(cand.pos.occupiedBitboard)) continue

                val d = boardDiff(observed, cand.pos)
                if (d < bestDist) {
                    bestDist = d
                    bestList = arrayListOf(cand)
                } else if (d == bestDist) {
                    bestList.add(cand)
                }
            }
            if (bestDist <= maxSquareMismatches && bestList.size == 1) {
                matches.add(bestList[0])
                usedFuzzy = true
            }
        }

        if (matches.isEmpty()) {
            stuckTicks++
            return ReconciliationResult(
                Outcome.REJECTED,
                position,
                lastMoveUci,
                lastMoveSan,
                detail = "Chưa khớp nước hợp lệ ($stuckTicks)"
            )
        }

        val unique = LinkedHashMap<String, Node>()
        for (m in matches) {
            unique.putIfAbsent("${m.pos.boardFen()}|${m.pos.whiteToMove}|${m.pos.castlingMask}|${m.pos.epSquare}", m)
        }
        if (unique.size > 1) {
            stuckTicks++
            return ReconciliationResult(Outcome.AMBIGUOUS, position, lastMoveUci, lastMoveSan, "Có ${unique.size} thế cờ khớp")
        }

        val chosen = unique.values.first()
        // Only fuzzy (1-mismatch) matches require a second confirmation frame;
        // exact 0-mismatch 1..4 ply legal moves commit immediately once motion has settled!
        if (usedFuzzy && !allowFuzzyOrMultiPlyCommit) {
            return ReconciliationResult(
                Outcome.UNCHANGED,
                position,
                lastMoveUci,
                lastMoveSan,
                detail = "Đang xác nhận nước đi…",
                plyCount = chosen.moves.size,
                wasFuzzy = true,
                needsSecondConfirmation = true
            )
        }

        val added = commitChosenMoves(startPos, chosen.moves)
        return ReconciliationResult(
            Outcome.ADVANCED,
            position,
            lastMoveUci,
            lastMoveSan,
            plyCount = chosen.moves.size,
            wasFuzzy = usedFuzzy,
            committedMoves = added
        )
    }

    @Synchronized
    fun reconcileOccupancyAndColors(
        whiteMask: Long,
        blackMask: Long,
        highlightedSquares: Pair<Int, Int>? = null,
        singleHighlightSquare: Int? = null,
        maxPlies: Int = 4,
        maxMismatches: Int = 1,
        allowFuzzyOrMultiPlyCommit: Boolean = true
    ): ReconciliationResult {
        val currentWhite = position.whiteBitboard
        val currentBlack = position.blackBitboard
        if (whiteMask == currentWhite && blackMask == currentBlack) {
            clearRejectionState()
            return ReconciliationResult(Outcome.UNCHANGED, position, lastMoveUci, lastMoveSan)
        }

        val obsOcc = whiteMask or blackMask
        val obsMoverMask = if (position.whiteToMove) whiteMask else blackMask

        // Color-agnostic mid-drag / lifted-piece guard (protects BOTH own turn and opponent-turn premove pickup!)
        val missingWhite = currentWhite and whiteMask.inv()
        val missingBlack = currentBlack and blackMask.inv()
        val addedWhite = whiteMask and currentWhite.inv()
        val addedBlack = blackMask and currentBlack.inv()
        if (addedWhite == 0L && addedBlack == 0L) {
            val mw = java.lang.Long.bitCount(missingWhite)
            val mb = java.lang.Long.bitCount(missingBlack)
            if ((mw in 1..2 && mb == 0) || (mb in 1..2 && mw == 0) || (mw == 1 && mb == 1)) {
                clearRejectionState()
                return ReconciliationResult(Outcome.HOLDING_PIECE, position, lastMoveUci, lastMoveSan, "Đang cầm quân — chờ thả quân…")
            }
        }

        val hlSet = if (highlightedSquares != null) setOf(highlightedSquares.first, highlightedSquares.second) else emptySet()
        data class Node(val pos: ChessPosition, val moves: List<ChessPosition.Move>, val diff: Int)

        val depthLimit = maxPlies.coerceIn(1, 4)
        val startPos = position.withInferredHomeCastlingRights()
        var frontier = listOf(Node(startPos, emptyList(), 64))
        var bestExact = ArrayList<Node>()
        var fallbackShorterExact: ArrayList<Node>? = null
        var bestFuzzy = ArrayList<Node>()
        var bestFuzzyDiff = Int.MAX_VALUE

        val activeSideBitboardHighlightedLast = run {
            if (highlightedSquares == null) false
            else {
                val b1 = 1L shl highlightedSquares.first
                val b2 = 1L shl highlightedSquares.second
                val occ1 = (obsOcc and b1) != 0L
                val occ2 = (obsOcc and b2) != 0L
                if (occ1 == occ2) false
                else {
                    val dstBit = if (occ1) b1 else b2
                    (obsMoverMask and dstBit) != 0L
                }
            }
        }

        for (depth in 1..depthLimit) {
            if (depth == 3 && bestExact.isEmpty() && fallbackShorterExact == null && !activeSideBitboardHighlightedLast) {
                if (isQueuedPremoveBitboards(position, whiteMask, blackMask)) {
                    clearRejectionState()
                    return ReconciliationResult(
                        Outcome.PREMOVE_QUEUED,
                        position,
                        lastMoveUci,
                        lastMoveSan,
                        "Đã đặt Premove — chờ đối thủ đi…"
                    )
                }
            }

            val rem = depthLimit - depth
            val nextFrontier = ArrayList<Node>()
            val depthExact = ArrayList<Node>()
            for (parent in frontier) {
                for (m in parent.pos.legalMoves()) {
                    val nextPos = parent.pos.applyMove(m)
                    val diff = java.lang.Long.bitCount(nextPos.whiteBitboard xor whiteMask) +
                        java.lang.Long.bitCount(nextPos.blackBitboard xor blackMask)
                    val node = Node(nextPos, parent.moves + m, diff)
                    if (diff == 0) {
                        depthExact.add(node)
                    } else {
                        if (diff <= maxMismatches && depth == 1) {
                            val fromVacated = (obsOcc and (1L shl m.from)) == 0L
                            val toOccupiedByMover = (obsMoverMask and (1L shl m.to)) != 0L
                            val countMatches = java.lang.Long.bitCount(obsOcc) == java.lang.Long.bitCount(nextPos.occupiedBitboard)
                            if (fromVacated && toOccupiedByMover && countMatches) {
                                if (diff < bestFuzzyDiff) {
                                    bestFuzzyDiff = diff
                                    bestFuzzy = arrayListOf(node)
                                } else if (diff == bestFuzzyDiff) {
                                    bestFuzzy.add(node)
                                }
                            }
                        }
                        if (rem > 0 && diff <= 4 * rem && nextFrontier.size < 4000) {
                            nextFrontier.add(node)
                        }
                    }
                }
            }
            if (depthExact.isNotEmpty()) {
                if (hlSet.isNotEmpty()) {
                    val hl = depthExact.filter { setOf(it.moves.last().from, it.moves.last().to) == hlSet }
                    if (hl.isNotEmpty()) {
                        bestExact = ArrayList(hl)
                        break
                    } else if (depth < depthLimit && nextFrontier.isNotEmpty()) {
                        if (fallbackShorterExact == null) fallbackShorterExact = depthExact
                        frontier = nextFrontier
                        continue
                    }
                } else if (singleHighlightSquare != null && depthExact.size > 1) {
                    val shl = depthExact.filter {
                        val lm = it.moves.last()
                        lm.from == singleHighlightSquare || lm.to == singleHighlightSquare
                    }
                    if (shl.isNotEmpty()) {
                        bestExact = ArrayList(shl)
                        break
                    }
                }
                bestExact = depthExact
                break
            }
            frontier = nextFrontier
            if (frontier.isEmpty()) break
        }

        if (bestExact.isEmpty() && fallbackShorterExact != null) {
            bestExact = fallbackShorterExact
        }

        // Visual Premove Preview check on bitboards
        if (bestExact.isEmpty() && bestFuzzy.isEmpty() && isQueuedPremoveBitboards(position, whiteMask, blackMask)) {
            clearRejectionState()
            return ReconciliationResult(Outcome.PREMOVE_QUEUED, position, lastMoveUci, lastMoveSan, "Đã đặt Premove — chờ đối thủ đi…")
        }

        val usedFuzzy = bestExact.isEmpty()
        val chosenList = if (bestExact.isNotEmpty()) bestExact else bestFuzzy
        if (chosenList.isEmpty()) {
            stuckTicks++
            return ReconciliationResult(Outcome.REJECTED, position, lastMoveUci, lastMoveSan)
        }
        val unique = LinkedHashMap<String, Node>()
        for (n in chosenList) {
            unique.putIfAbsent("${n.pos.boardFen()}|${n.pos.whiteToMove}", n)
        }
        if (unique.size > 1) {
            stuckTicks++
            return ReconciliationResult(Outcome.AMBIGUOUS, position, lastMoveUci, lastMoveSan)
        }
        val chosen = unique.values.first()
        if (usedFuzzy && !allowFuzzyOrMultiPlyCommit) {
            return ReconciliationResult(
                Outcome.UNCHANGED,
                position,
                lastMoveUci,
                lastMoveSan,
                plyCount = chosen.moves.size,
                wasFuzzy = true,
                needsSecondConfirmation = true
            )
        }
        val added = commitChosenMoves(startPos, chosen.moves)
        return ReconciliationResult(
            Outcome.ADVANCED,
            position,
            lastMoveUci,
            lastMoveSan,
            plyCount = chosen.moves.size,
            wasFuzzy = usedFuzzy,
            committedMoves = added
        )
    }

    /**
     * Port of Desktop GameState.correct_turn_from_highlight (worker.py lines 1004-1049):
     * If all 64 pieces match current position, verify whether a clear 2-square last-move highlight
     * (1 empty origin + 1 occupied destination matching piece geometry) proves side-to-move was flipped.
     */
    @Synchronized
    fun correctTurnFromHighlight(highlightedSquares: Pair<Int, Int>?): Boolean {
        if (highlightedSquares == null) return false
        val s1 = highlightedSquares.first
        val s2 = highlightedSquares.second
        val p1 = position.pieceAt(s1)
        val p2 = position.pieceAt(s2)
        if ((p1 == '.') == (p2 == '.')) return false

        val src = if (p1 == '.') s1 else s2
        val dst = if (p1 == '.') s2 else s1
        val movedPiece = position.pieceAt(dst)
        if (!ChessPosition.matchesMoveGeometry(movedPiece, src, dst)) return false

        val expectedWhiteToMove = !movedPiece.isUpperCase()
        if (expectedWhiteToMove == position.whiteToMove) return false

        val turnChar = if (expectedWhiteToMove) "w" else "b"
        val castleStr = ChessPosition.inferHomeCastlingFen(position.board)
        var epName = "-"
        if (movedPiece.lowercaseChar() == 'p' && (src and 7) == (dst and 7) && abs((src shr 3) - (dst shr 3)) == 2) {
            epName = ChessPosition.squareName((src + dst) ushr 1)
        }
        val bfen = position.boardFen()
        var repaired = ChessPosition.fromFen("$bfen $turnChar $castleStr $epName 0 ${position.fullmoveNumber}")
        if (repaired == null || !repaired.isValid()) {
            repaired = ChessPosition.fromFen("$bfen $turnChar $castleStr - 0 ${position.fullmoveNumber}")
        }
        if (repaired == null || !repaired.isValid()) return false

        position = repaired
        lastMoveUci = "${ChessPosition.squareName(src)}${ChessPosition.squareName(dst)}"
        lastMoveSan = null
        clearRejectionState()
        return true
    }

    /**
     * Desktop-grade safe auto-resync gate: requires an identical, plausible chess board
     * to stay completely settled across >= 16 reads (>= 1.25s) so dragging or pausing a finger
     * mid-move NEVER triggers a premature destructive resync after 180ms.
     */
    @Synchronized
    fun shouldAutoResync(observedBoardFen: String, isPlausible: Boolean, nowMs: Long): Boolean {
        if (!isPlausible) {
            lastRejectedBoardFen = null
            sameRejectedCount = 0
            sameRejectedSinceMs = 0L
            return false
        }
        if (observedBoardFen != lastRejectedBoardFen) {
            lastRejectedBoardFen = observedBoardFen
            sameRejectedCount = 1
            sameRejectedSinceMs = nowMs
            return false
        }
        sameRejectedCount++
        return sameRejectedCount >= 16 && (nowMs - sameRejectedSinceMs) >= 1250L
    }

    @Synchronized
    fun resyncPiecePlacement(boardFen: String, whiteToMove: Boolean, lastMove: String? = null): Boolean {
        val observed = ChessPosition.fromFen("$boardFen w - - 0 1") ?: return false
        val castleStr = ChessPosition.inferHomeCastlingFen(observed.board)

        for (candidateTurn in listOf(whiteToMove, !whiteToMove)) {
            var epName = "-"
            if (lastMove != null && lastMove.length >= 4) {
                val from = ChessPosition.parseSquare(lastMove.substring(0, 2))
                val to = ChessPosition.parseSquare(lastMove.substring(2, 4))
                if (from >= 0 && to >= 0) {
                    val moved = observed.pieceAt(to)
                    if (moved.lowercaseChar() == 'p' && moved.isUpperCase() != candidateTurn &&
                        (from and 7) == (to and 7) && abs((from shr 3) - (to shr 3)) == 2
                    ) {
                        epName = ChessPosition.squareName((from + to) ushr 1)
                    }
                }
            }
            val turnChar = if (candidateTurn) "w" else "b"
            var recovered = ChessPosition.fromFen("$boardFen $turnChar $castleStr $epName 0 1")
            if (recovered == null || !recovered.isValid()) {
                recovered = ChessPosition.fromFen("$boardFen $turnChar $castleStr - 0 1")
            }
            if (recovered == null || !recovered.isValid()) {
                recovered = ChessPosition.fromFen("$boardFen $turnChar - - 0 1")
            }
            if (recovered != null && recovered.isValid()) {
                position = recovered
                startingFen = recovered.toFen()
                history.clear()
                lastMoveUci = lastMove
                lastMoveSan = null
                clearRejectionState()
                return true
            }
        }
        return false
    }

    private fun isFingerHoldingOrOccluding(
        cur: ChessPosition,
        obs: ChessPosition,
        obsWhiteMask: Long,
        obsBlackMask: Long
    ): Boolean {
        val hasBitboards = (obsWhiteMask or obsBlackMask) != 0L
        val obsW = if (hasBitboards) obsWhiteMask else obs.whiteBitboard
        val obsB = if (hasBitboards) obsBlackMask else obs.blackBitboard
        val curW = cur.whiteBitboard
        val curB = cur.blackBitboard

        val missingW = curW and obsW.inv()
        val missingB = curB and obsB.inv()
        val addedW = obsW and curW.inv()
        val addedB = obsB and curB.inv()

        // 1. Piece lifted into the air or covered by finger (either army — works on opponent's turn too!)
        if (addedW == 0L && addedB == 0L) {
            val mw = java.lang.Long.bitCount(missingW)
            val mb = java.lang.Long.bitCount(missingB)
            if ((mw in 1..2 && mb == 0) || (mb in 1..2 && mw == 0) || (mw == 1 && mb == 1)) {
                return true
            }
        }

        // Also check board[] directly in case bitboards were unavailable
        var missingWhiteBoard = 0
        var missingBlackBoard = 0
        var otherBoardDiffs = 0
        for (sq in 0 until 64) {
            val c = cur.pieceAt(sq)
            val o = obs.pieceAt(sq)
            if (c == o) continue
            if (c != '.' && o == '.') {
                if (c.isUpperCase()) missingWhiteBoard++ else missingBlackBoard++
            } else {
                otherBoardDiffs++
            }
        }
        if (otherBoardDiffs == 0 &&
            ((missingWhiteBoard in 1..2 && missingBlackBoard == 0) ||
                (missingBlackBoard in 1..2 && missingWhiteBoard == 0) ||
                (missingWhiteBoard == 1 && missingBlackBoard == 1))
        ) {
            return true
        }
        return false
    }

    /**
     * Detects when a chess app (like Chess.com Mobile or Lichess Mobile) visually renders
     * the waiting player's queued 1-ply Premove on screen before the active side has moved.
     */
    private fun isQueuedPremovePreview(
        cur: ChessPosition,
        obs: ChessPosition,
        targetSig: LongArray,
        obsWhiteMask: Long,
        obsBlackMask: Long
    ): Boolean {
        val waitingSideWhite = !cur.whiteToMove
        val waitingStart = cur.withInferredHomeCastlingRights().withTurn(waitingSideWhite)
        for (m in waitingStart.legalMoves()) {
            val after = waitingStart.applyMove(m)
            if (placementTuple(after).contentEquals(targetSig)) {
                return true
            }
        }

        // Chess.com & Lichess also allow premoving a pawn diagonally forward onto a currently empty square
        // (anticipating an opponent capture/arrival) or recapturing onto a square even while waiting.
        val dir = if (waitingSideWhite) 1 else -1
        val pawnChar = if (waitingSideWhite) 'P' else 'p'
        for (sq in 0 until 64) {
            if (cur.pieceAt(sq) != pawnChar) continue
            val r = sq shr 3
            val f = sq and 7
            val nr = r + dir
            if (nr !in 0..7) continue
            for (df in intArrayOf(-1, 1)) {
                val nf = f + df
                if (nf !in 0..7) continue
                val dst = nr * 8 + nf
                if (cur.pieceAt(dst) != '.') continue
                val promo = if (nr == 0 || nr == 7) 'q' else '\u0000'
                val after = waitingStart.applyMoveUnchecked(ChessPosition.Move(sq, dst, promo))
                if (placementTuple(after).contentEquals(targetSig)) {
                    return true
                }
            }
        }

        if ((obsWhiteMask or obsBlackMask) != 0L && isQueuedPremoveBitboards(cur, obsWhiteMask, obsBlackMask)) {
            // Confirm board diff is at most 2 squares (from + to)
            if (boardDiff(cur, obs) <= 2) return true
        }
        return false
    }

    private fun isQueuedPremoveBitboards(cur: ChessPosition, whiteMask: Long, blackMask: Long): Boolean {
        val waitingSideWhite = !cur.whiteToMove
        val waitingStart = cur.withInferredHomeCastlingRights().withTurn(waitingSideWhite)
        for (m in waitingStart.legalMoves()) {
            val after = waitingStart.applyMove(m)
            if (after.whiteBitboard == whiteMask && after.blackBitboard == blackMask) {
                return true
            }
        }
        val dir = if (waitingSideWhite) 1 else -1
        val pawnChar = if (waitingSideWhite) 'P' else 'p'
        for (sq in 0 until 64) {
            if (cur.pieceAt(sq) != pawnChar) continue
            val r = sq shr 3
            val f = sq and 7
            val nr = r + dir
            if (nr !in 0..7) continue
            for (df in intArrayOf(-1, 1)) {
                val nf = f + df
                if (nf !in 0..7) continue
                val dst = nr * 8 + nf
                if (cur.pieceAt(dst) != '.') continue
                val after = waitingStart.applyMoveUnchecked(ChessPosition.Move(sq, dst))
                if (after.whiteBitboard == whiteMask && after.blackBitboard == blackMask) {
                    return true
                }
            }
        }
        return false
    }

    private fun boardDiff(a: ChessPosition, b: ChessPosition): Int {
        var d = 0
        for (sq in 0 until 64) {
            if (a.board[sq] != b.board[sq]) d++
        }
        return d
    }

    private fun placementTuple(p: ChessPosition): LongArray = longArrayOf(
        p.pawnsBitboard,
        p.knightsBitboard,
        p.bishopsBitboard,
        p.rooksBitboard,
        p.queensBitboard,
        p.kingsBitboard,
        p.whiteBitboard,
        p.blackBitboard
    )
}
