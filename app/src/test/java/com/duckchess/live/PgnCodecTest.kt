package com.duckchess.live

import com.duckchess.live.chess.ChessPosition
import com.duckchess.live.chess.GameStateTracker
import com.duckchess.live.chess.PgnCodec
import com.duckchess.live.model.EvalScore
import com.duckchess.live.model.EvalType
import com.duckchess.live.model.PlayedMoveQuality
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PgnCodecTest {
    @Test
    fun parseFenAndExportRoundTripPgn() {
        val samplePgn = """
            [Event "Test Game"]
            [White "Alice"]
            [Black "Bob"]
            [Result "*"]

            1. e4 e5 { King's Pawn } 2. Nf3 (2. f4 exf4) Nc6 3. Bb5 a6 *
        """.trimIndent()

        val parsed = PgnCodec.parseFenOrPgn(samplePgn)
        assertNotNull(parsed)
        assertEquals(6, parsed!!.moves.size)
        assertEquals("e2e4", parsed.moves[0].uci)
        assertEquals("e4", parsed.moves[0].san)
        assertEquals("b1a6".length, 4)
        assertEquals("a7a6", parsed.moves[5].uci)

        val tracker = GameStateTracker()
        tracker.loadParsedGame(parsed)
        tracker.updateMoveEvaluation(
            ply = 1,
            evalBefore = EvalScore(EvalType.CP, 20),
            evalAfter = EvalScore(EvalType.CP, 30),
            quality = PlayedMoveQuality.BOOK,
            cpLoss = 0
        )

        val exported = PgnCodec.exportPgn(tracker.startingFen, tracker.getMoveHistory())
        assertTrue(exported.contains("1. e4"))
        assertTrue(exported.contains("3. Bb5 a6"))

        val reparsed = PgnCodec.parseFenOrPgn(exported)
        assertNotNull(reparsed)
        assertEquals(parsed.finalPosition.boardFen(), reparsed!!.finalPosition.boardFen())
    }

    @Test
    fun parseMidGameFenAndCustomFenHeaderPgn() {
        val customFen = "r1bqkbnr/pppp1ppp/2n5/4p3/4P3/5N2/PPPP1PPP/RNBQKB1R w KQkq - 2 3"
        val fenParsed = PgnCodec.parseFenOrPgn(customFen)
        assertNotNull(fenParsed)
        assertEquals(0, fenParsed!!.moves.size)
        assertEquals(customFen, fenParsed.finalPosition.toFen())

        val midPgn = """
            [SetUp "1"]
            [FEN "$customFen"]

            3. Bb5 a6 4. Ba4 *
        """.trimIndent()
        val parsedMid = PgnCodec.parseFenOrPgn(midPgn)
        assertNotNull(parsedMid)
        assertEquals(3, parsedMid!!.moves.size)
        assertEquals("f1b5", parsedMid.moves[0].uci)
        assertEquals("b5a4", parsedMid.moves[2].uci)

        assertNull(PgnCodec.parseFenOrPgn("not a valid fen or pgn"))
    }

    @Test
    fun parseSanHandlesCastlingPromotionAndDisambiguation() {
        val castlePos = ChessPosition.fromFen("r3k2r/8/8/8/8/8/8/R3K2R w KQkq - 0 1")!!
        val oo = castlePos.parseSanMove("O-O")
        val ooo = castlePos.parseSanMove("0-0-0+")
        assertNotNull(oo)
        assertNotNull(ooo)
        assertEquals("e1g1", oo!!.uci())
        assertEquals("e1c1", ooo!!.uci())

        val promoPos = ChessPosition.fromFen("4k3/P7/8/8/8/8/8/4K3 w - - 0 1")!!
        val promo = promoPos.parseSanMove("a8=Q+")
        assertNotNull(promo)
        assertEquals("a7a8q", promo!!.uci())

        val disambigPos = ChessPosition.fromFen("4k3/8/8/8/8/8/8/R3K2R w - - 0 1")!!
        val rookD1 = disambigPos.parseSanMove("Rad1")
        assertNotNull(rookD1)
        assertEquals("a1d1", rookD1!!.uci())
    }
}
