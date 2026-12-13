package com.duckchess.live

import com.duckchess.live.chess.ChessPosition
import com.duckchess.live.engine.WittyCommentator
import com.duckchess.live.model.AnalysisSnapshot
import com.duckchess.live.model.EvalScore
import com.duckchess.live.model.EvalType
import com.duckchess.live.model.MoveCategory
import com.duckchess.live.model.MoveRecord
import com.duckchess.live.model.MoveSuggestion
import com.duckchess.live.model.PlayedMoveQuality
import com.duckchess.live.model.WittyMood
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WittyCommentatorTest {
    @Test
    fun alienGambitAndBrilliantProduceHypeCommentary() {
        val pos = ChessPosition.fromFen("rnbqkb1r/pp2pppp/2p2n2/3p2N1/3PP3/2N5/PPP2PPP/R1BQKB1R w KQkq - 0 5")!!
        val snap = AnalysisSnapshot(
            fen = pos.toFen(),
            bestMove = "g5f7",
            bestSan = "Nxf7",
            evaluation = EvalScore(EvalType.CP, 45),
            depth = 16,
            suggestions = listOf(
                MoveSuggestion(
                    move = "g5f7",
                    san = "Nxf7",
                    category = MoveCategory.BRILLIANT,
                    reason = "⚠ Alien Gambit — Bắt Buộc Thí Mã"
                )
            )
        )
        val comment = WittyCommentator.comment(pos, "white", snap)
        assertEquals(WittyMood.HYPE, comment.mood)
        assertTrue(comment.headline.contains("ALIEN GAMBIT"))
        assertTrue(comment.message.contains("Nxf7"))
    }

    @Test
    fun opponentBlunderVsPlayerBlunderAreDistinguished() {
        val pos = ChessPosition.start().applyUci("e2e4")!!.applyUci("f7f6")!!
        val oppBlunder = MoveRecord(
            ply = 2,
            moveNumber = 1,
            whiteMoved = false,
            uci = "f7f6",
            san = "f6",
            fenBefore = ChessPosition.start().applyUci("e2e4")!!.toFen(),
            fenAfter = pos.toFen(),
            quality = PlayedMoveQuality.BLUNDER,
            cpLoss = 260
        )
        val snap = AnalysisSnapshot(
            fen = pos.toFen(),
            bestMove = "d2d4",
            bestSan = "d4",
            evaluation = EvalScore(EvalType.CP, 290),
            depth = 14,
            suggestions = listOf(MoveSuggestion("d2d4", "d4", MoveCategory.BEST))
        )
        val whiteComment = WittyCommentator.comment(pos, "white", snap, oppBlunder)
        assertEquals(WittyMood.WINNING, whiteComment.mood)
        assertTrue(whiteComment.headline.contains("f6"))

        val blackComment = WittyCommentator.comment(pos, "black", snap, oppBlunder)
        assertEquals(WittyMood.ROAST, blackComment.mood)
        assertTrue(blackComment.headline.contains("BLUNDER"))
    }

    @Test
    fun mateInNProducesMateCallout() {
        val pos = ChessPosition.fromFen("6k1/5ppp/8/8/8/8/5PPP/4R1K1 w - - 0 1")!!
        val snap = AnalysisSnapshot(
            fen = pos.toFen(),
            bestMove = "e1e8",
            bestSan = "Re8#",
            evaluation = EvalScore(EvalType.MATE, 1),
            depth = 12,
            suggestions = listOf(MoveSuggestion("e1e8", "Re8#", MoveCategory.BEST))
        )
        val comment = WittyCommentator.comment(pos, "white", snap)
        assertEquals(WittyMood.HYPE, comment.mood)
        assertTrue(comment.headline.contains("CHIẾU HẾT"))
    }
}
