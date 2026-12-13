package com.duckchess.live.engine

import com.duckchess.live.chess.ChessPosition
import com.duckchess.live.model.EngineLine
import com.duckchess.live.model.EvalScore
import com.duckchess.live.model.EvalType
import com.duckchess.live.model.MoveCategory
import com.duckchess.live.model.MoveRecord
import com.duckchess.live.model.MoveSuggestion
import com.duckchess.live.model.PlayedMoveQuality
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Move quality classification for both candidate suggestions and played moves:
 * - Sacrificial Brilliant (!!) with depth >= 12 & decisive PV1-PV2 gap
 * - Best (★ / ✓) and Good (✓) tiers
 * - Played move grading (BOOK / BRILLIANT / GREAT / BEST / EXCELLENT / GOOD / INACCURACY / MISTAKE / BLUNDER)
 * - Lichess-style side accuracy percentage
 * - Forced-reply & all-replies-mate Premove finder
 */
object MoveQualityClassifier {
    private val PIECE_VALUES = mapOf(
        'p' to 1,
        'n' to 3,
        'b' to 3,
        'r' to 5,
        'q' to 9,
        'k' to 20
    )

    fun scoreForSideToMove(pos: ChessPosition, eval: EvalScore?): Int? {
        return scoreForPerspective(pos.whiteToMove, eval)
    }

    fun scoreForPerspective(whitePerspective: Boolean, eval: EvalScore?): Int? {
        if (eval == null) return null
        val sign = if (whitePerspective) 1 else -1
        return if (eval.type == EvalType.MATE) {
            val relMate = eval.value * sign
            when {
                relMate > 0 -> 100_000 - min(9_000, abs(relMate) * 100)
                relMate < 0 -> -100_000 + min(9_000, abs(relMate) * 100)
                else -> 0
            }
        } else {
            eval.value * sign
        }
    }

    fun classifyPlayedMove(
        posBefore: ChessPosition,
        playedUci: String,
        evalBefore: EvalScore?,
        evalAfter: EvalScore?,
        bestMoveUci: String?,
        secondBestEval: EvalScore? = null,
        isBookMove: Boolean = false
    ): Pair<PlayedMoveQuality, Int> {
        if (isBookMove) return PlayedMoveQuality.BOOK to 0
        if (evalBefore == null || evalAfter == null) {
            return (if (bestMoveUci != null && playedUci == bestMoveUci) PlayedMoveQuality.BEST else PlayedMoveQuality.GOOD) to 0
        }

        val whiteMoved = posBefore.whiteToMove
        val beforeCp = scoreForPerspective(whiteMoved, evalBefore) ?: 0
        val afterCp = scoreForPerspective(whiteMoved, evalAfter) ?: 0
        val rawCpLoss = max(0, beforeCp - afterCp)
        val displayCpLoss = rawCpLoss.coerceAtMost(2000)

        val winBefore = evalBefore.winPercentFor(whiteMoved)
        val winAfter = evalAfter.winPercentFor(whiteMoved)
        val winLoss = max(0.0, winBefore - winAfter)

        val matchedBest = bestMoveUci != null && playedUci.equals(bestMoveUci, ignoreCase = true)
        if (matchedBest) {
            if (isSacrifice(posBefore, playedUci) && afterCp >= -15) {
                return PlayedMoveQuality.BRILLIANT to 0
            }
            if (secondBestEval != null) {
                val secondWin = secondBestEval.winPercentFor(whiteMoved)
                if (winBefore - secondWin >= 14.0 && winAfter >= 45.0) {
                    return PlayedMoveQuality.GREAT to 0
                }
            }
            return PlayedMoveQuality.BEST to 0
        }

        // Missed forced mate or blundered into opponent forced mate
        val missedMate = evalBefore.type == EvalType.MATE &&
            (scoreForPerspective(whiteMoved, evalBefore) ?: 0) > 0 &&
            (scoreForPerspective(whiteMoved, evalAfter) ?: 0) < 500
        val walkedIntoMate = evalAfter.type == EvalType.MATE &&
            (scoreForPerspective(whiteMoved, evalAfter) ?: 0) < 0 &&
            (scoreForPerspective(whiteMoved, evalBefore) ?: 0) > -500

        val quality = when {
            missedMate || walkedIntoMate || winLoss >= 20.0 || displayCpLoss >= 250 -> PlayedMoveQuality.BLUNDER
            winLoss >= 10.0 || displayCpLoss >= 120 -> PlayedMoveQuality.MISTAKE
            winLoss >= 5.0 || displayCpLoss >= 50 -> PlayedMoveQuality.INACCURACY
            winLoss <= 1.5 && displayCpLoss <= 15 -> PlayedMoveQuality.EXCELLENT
            else -> PlayedMoveQuality.GOOD
        }
        return quality to displayCpLoss
    }

    fun computeSideAccuracy(moves: List<MoveRecord>, white: Boolean): Int? {
        val sideMoves = moves.filter { it.whiteMoved == white && it.evalBefore != null && it.evalAfter != null }
        if (sideMoves.isEmpty()) return null
        var sum = 0.0
        for (rec in sideMoves) {
            val winBefore = rec.evalBefore!!.winPercentFor(white)
            val winAfter = rec.evalAfter!!.winPercentFor(white)
            val winLoss = max(0.0, winBefore - winAfter)
            val moveAcc = (103.1668 * exp(-0.04354 * winLoss) - 3.1669).coerceIn(0.0, 100.0)
            sum += moveAcc
        }
        return (sum / sideMoves.size).roundToInt().coerceIn(0, 100)
    }

    fun classifyBestMoveQuality(
        pos: ChessPosition,
        lines: List<EngineLine>
    ): Pair<MoveCategory, String?> {
        if (lines.size < 2 || lines[0].move.isEmpty()) return MoveCategory.BEST to null

        val minDepth = min(lines[0].depth, lines[1].depth)
        if (minDepth < 12) return MoveCategory.BEST to null

        val topScore = scoreForSideToMove(pos, lines[0].evaluation) ?: return MoveCategory.BEST to null
        val secondScore = scoreForSideToMove(pos, lines[1].evaluation) ?: return MoveCategory.BEST to null

        val sacrifice = isSacrifice(pos, lines[0].move)
        if (!sacrifice) return MoveCategory.BEST to null

        if (topScore >= 90_000 && secondScore < 90_000) {
            return MoveCategory.BRILLIANT to "Thí quân ép chiếu hết bắt buộc"
        }

        if (topScore >= -15 && secondScore < 400) {
            if (topScore >= 80 && (topScore - secondScore >= 60 || secondScore <= 30)) {
                return MoveCategory.BRILLIANT to "Thí quân chính xác tạo ưu thế quyết định"
            }
            if (topScore >= -15 && secondScore <= -150) {
                return MoveCategory.BRILLIANT to "Thí quân thiên tài cứu ván cờ"
            }
        }
        return MoveCategory.BEST to null
    }

    fun buildMoveSuggestions(
        pos: ChessPosition,
        lines: List<EngineLine>
    ): List<MoveSuggestion> {
        if (lines.isEmpty() || lines[0].move.isEmpty()) return emptyList()
        val (bestCategory, qualityReason) = classifyBestMoveQuality(pos, lines)
        val bestScore = scoreForSideToMove(pos, lines[0].evaluation)

        val top = ArrayList<MoveSuggestion>(3)
        val good = ArrayList<MoveSuggestion>(3)
        val used = HashSet<String>()
        var hasBrilliant = bestCategory == MoveCategory.BRILLIANT

        for ((index, line) in lines.withIndex()) {
            val move = line.move
            if (move.isEmpty() || !used.add(move)) continue
            val score = scoreForSideToMove(pos, line.evaluation)
            val loss = if (index == 0) {
                0
            } else if (score != null && bestScore != null) {
                max(0, bestScore - score)
            } else {
                null
            }
            if (loss == null || loss > 100) continue

            val category: MoveCategory
            var reason: String? = null
            if (index == 0 && hasBrilliant) {
                category = MoveCategory.BRILLIANT
                reason = qualityReason
            } else if (
                !hasBrilliant &&
                top.size < 3 &&
                index > 0 &&
                loss <= 25 &&
                score != null && score >= 100 &&
                bestScore != null && bestScore < 600 &&
                line.depth >= 14 &&
                isSacrifice(pos, move) &&
                isForcingLine(pos, line.pv)
            ) {
                category = MoveCategory.BRILLIANT
                reason = "Hy sinh buộc, gần như ngang nước máy tốt nhất"
                hasBrilliant = true
            } else if (loss <= 20 && top.size < 3) {
                category = MoveCategory.BEST
            } else if (loss > 0 && good.size < 3) {
                category = MoveCategory.GOOD
            } else {
                continue
            }

            val pvSanStr = line.pvSan.ifEmpty { pos.formatPvSan(line.pv, maxPlies = 6) }
            val item = MoveSuggestion(
                move = move,
                san = line.san,
                category = category,
                evaluation = line.evaluation,
                depth = line.depth,
                lossCp = loss,
                reason = reason,
                pvUci = line.pv,
                pvSan = pvSanStr
            )
            if (category == MoveCategory.GOOD) good.add(item) else top.add(item)
        }
        return top + good
    }

    fun isSacrifice(pos: ChessPosition, moveUci: String): Boolean {
        val move = pos.parseUciMove(moveUci) ?: return false
        val piece = pos.pieceAt(move.from)
        val kind = piece.lowercaseChar()
        if (piece == '.' || kind == 'p' || kind == 'k') return false

        val moverIsWhite = pos.whiteToMove
        val captured = pos.pieceAt(move.to)
        val capturedValue = if (captured != '.') PIECE_VALUES[captured.lowercaseChar()] ?: 0 else 0
        val movedValue = PIECE_VALUES[kind] ?: 0

        val after = pos.applyMove(move)
        if (after.isCheckmate()) return false

        val replies = after.legalMoves()
        val directCandidate = movedValue >= 3 && (movedValue - capturedValue >= 2 || capturedValue == 0)
        if (directCandidate) {
            for (reply in replies) {
                if (reply.to != move.to || !after.isCapture(reply)) continue
                val attacker = after.pieceAt(reply.from)
                val attackerValue = PIECE_VALUES[attacker.lowercaseChar()] ?: 99
                if (!after.isAttackedBy(move.to, moverIsWhite) ||
                    (attackerValue < movedValue && movedValue - capturedValue - attackerValue >= -1)
                ) {
                    return true
                }
            }
        }

        for (sq in 0 until 64) {
            val victim = after.pieceAt(sq)
            if (victim == '.' || victim.isUpperCase() != moverIsWhite || sq == move.to) continue
            val victimValue = PIECE_VALUES[victim.lowercaseChar()] ?: 0
            if (victimValue < 3 || capturedValue >= victimValue - 1) continue

            val attackedByCheaperOrHanging = replies.any { reply ->
                if (reply.to != sq || !after.isCapture(reply)) return@any false
                if (!after.isAttackedBy(sq, moverIsWhite)) return@any true
                val attacker = after.pieceAt(reply.from)
                val attackerVal = PIECE_VALUES[attacker.lowercaseChar()] ?: 99
                attackerVal <= victimValue - 2
            }
            if (!attackedByCheaperOrHanging) continue

            val savedBefore = pos.legalMoves().any { alt ->
                if (alt == move) return@any false
                val altAfter = pos.applyMove(alt)
                altAfter.legalMoves().none { resp -> resp.to == sq && altAfter.isCapture(resp) }
            }
            if (savedBefore) return true
        }
        return false
    }

    fun isForcingLine(pos: ChessPosition, pv: List<String>): Boolean {
        var cur = pos
        var forcing = 0
        for (uci in pv.take(5)) {
            val move = cur.parseUciMove(uci) ?: break
            if (cur.givesCheck(move) || cur.isCapture(move) || move.promotion != '\u0000') {
                forcing++
            }
            cur = cur.applyMove(move)
        }
        return forcing >= 2
    }

    /**
     * Find a premove when it is the opponent's turn:
     * 1) If opponent has only 1 legal reply -> analyze resulting board (caller runs engine)
     * 2) If opponent has multiple replies -> check if one move mates after EVERY legal reply
     */
    fun findMatingPremove(pos: ChessPosition): Pair<String, String>? {
        val replies = pos.legalMoves()
        if (replies.isEmpty()) return null
        var candidates: List<ChessPosition.Move>? = null
        for (reply in replies) {
            val after = pos.applyMove(reply)
            if (after.isGameOver()) return null
            val pool = candidates ?: after.legalMoves()
            val mates = ArrayList<ChessPosition.Move>()
            for (mv in pool) {
                if (candidates != null && !after.isLegal(mv)) continue
                if (!after.givesCheck(mv)) continue
                val after2 = after.applyMove(mv)
                if (after2.isCheckmate()) {
                    mates.add(mv)
                }
            }
            if (mates.isEmpty()) return null
            candidates = mates
        }
        val chosen = candidates?.firstOrNull() ?: return null
        val sampleAfter = pos.applyMove(replies[0])
        return chosen.uci() to "Premove ${sampleAfter.toSan(chosen)} · chiếu hết sau mọi nước đáp"
    }
}
