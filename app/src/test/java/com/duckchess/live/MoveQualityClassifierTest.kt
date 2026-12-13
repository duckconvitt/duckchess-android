package com.duckchess.live

import com.duckchess.live.chess.ChessPosition
import com.duckchess.live.engine.MoveQualityClassifier
import com.duckchess.live.model.EngineLine
import com.duckchess.live.model.EvalScore
import com.duckchess.live.model.EvalType
import com.duckchess.live.model.MoveCategory
import com.duckchess.live.model.MoveRecord
import com.duckchess.live.model.PlayedMoveQuality
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MoveQualityClassifierTest {
    @Test
    fun brilliantRequiresDeepSearchAndRealSacrifice() {
        // Greek Gift sacrifice position: White can play Bxh7+ (b3h7 -> wait, Bd3xh7+ = d3h7)
        val pos = ChessPosition.fromFen("r1bq1rk1/pppn1ppp/4pn2/3p4/2PP4/2NBPN2/PP3PPP/R1BQ1RK1 w - - 0 8")!!
        val shallowLines = listOf(
            EngineLine(1, "d3h7", "Bxh7+", EvalScore(EvalType.CP, 260), depth = 8, pv = listOf("d3h7", "g8h7")),
            EngineLine(2, "e1g1", "O-O", EvalScore(EvalType.CP, 30), depth = 8, pv = listOf("e1g1"))
        )
        assertEquals(MoveCategory.BEST, MoveQualityClassifier.classifyBestMoveQuality(pos, shallowLines).first)

        val deepLines = listOf(
            EngineLine(1, "d3h7", "Bxh7+", EvalScore(EvalType.CP, 260), depth = 14, pv = listOf("d3h7", "g8h7")),
            EngineLine(2, "e1g1", "O-O", EvalScore(EvalType.CP, 30), depth = 14, pv = listOf("e1g1"))
        )
        assertEquals(MoveCategory.BRILLIANT, MoveQualityClassifier.classifyBestMoveQuality(pos, deepLines).first)
    }

    @Test
    fun findMatingPremoveDetectsForcedMateAfterEveryReply() {
        // Black king on h8, only legal move Kh7 or Kg8; White Queen on f6 and Rook on e1 -> Wait: simple back-rank
        // Black to move: only Kh8->g8 (Kh7 blocked by pawn), White Qe7# or Re8#
        val pos = ChessPosition.fromFen("7k/5p1p/5Q2/8/8/8/8/4R1K1 b - - 0 1")!!
        val premove = MoveQualityClassifier.findMatingPremove(pos)
        assertNotNull(premove)
    }

    @Test
    fun classifyPlayedMoveDetectsBlunderBestAndAccuracy() {
        val start = ChessPosition.start()
        val (blunderQ, blunderLoss) = MoveQualityClassifier.classifyPlayedMove(
            posBefore = start,
            playedUci = "f2f3",
            evalBefore = EvalScore(EvalType.CP, 30),
            evalAfter = EvalScore(EvalType.CP, -320),
            bestMoveUci = "e2e4",
            isBookMove = false
        )
        assertEquals(PlayedMoveQuality.BLUNDER, blunderQ)
        assertTrue(blunderLoss >= 300)

        val (bestQ, bestLoss) = MoveQualityClassifier.classifyPlayedMove(
            posBefore = start,
            playedUci = "e2e4",
            evalBefore = EvalScore(EvalType.CP, 30),
            evalAfter = EvalScore(EvalType.CP, 35),
            bestMoveUci = "e2e4",
            isBookMove = false
        )
        assertEquals(PlayedMoveQuality.BEST, bestQ)
        assertEquals(0, bestLoss)

        val acc = MoveQualityClassifier.computeSideAccuracy(
            listOf(
                MoveRecord(
                    ply = 1,
                    moveNumber = 1,
                    whiteMoved = true,
                    uci = "e2e4",
                    san = "e4",
                    fenBefore = start.toFen(),
                    fenAfter = start.applyUci("e2e4")!!.toFen(),
                    evalBefore = EvalScore(EvalType.CP, 30),
                    evalAfter = EvalScore(EvalType.CP, 30),
                    quality = PlayedMoveQuality.BEST
                )
            ),
            white = true
        )
        assertNotNull(acc)
        assertTrue(acc!! >= 95)
    }
}
