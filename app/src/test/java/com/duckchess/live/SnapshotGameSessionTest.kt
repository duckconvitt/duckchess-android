package com.duckchess.live

import com.duckchess.live.chess.ChessPosition
import com.duckchess.live.play.SnapshotGameSession
import com.duckchess.live.play.SnapshotGameSession.PlayMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SnapshotGameSessionTest {

    @Test
    fun loadsFullFenAndBareBoardFenWithInferredCastling() {
        val session = SnapshotGameSession()

        val fullFen = "r1bqkbnr/pppp1ppp/2n5/4p3/4P3/5N2/PPPP1PPP/RNBQKB1R w KQkq - 2 3"
        assertTrue(session.loadPosition(fullFen, orientation = "black", initialLastMoveUci = "b8c6"))
        assertEquals("black", session.orientation)
        assertEquals("b8c6", session.lastMoveUci)
        assertEquals(3, session.currentPosition.fullmoveNumber)
        assertTrue(session.currentPosition.whiteToMove)
        assertTrue(session.isAiTurn())

        val bareHomeBoardFen = "rnbqkbnr/pppp1ppp/8/4p3/4P3/8/PPPP1PPP/RNBQKBNR"
        assertTrue(session.loadPosition(bareHomeBoardFen, orientation = "white"))
        assertEquals(
            "rnbqkbnr/pppp1ppp/8/4p3/4P3/8/PPPP1PPP/RNBQKBNR w KQkq - 0 1",
            session.currentPosition.toFen()
        )
        assertNull(session.lastMoveUci)
        assertFalse(session.isAiTurn())

        val bareEndgameBoardFen = "4k3/8/8/8/8/8/4P3/4K3"
        assertTrue(session.loadPosition(bareEndgameBoardFen, orientation = "white"))
        assertEquals("4k3/8/8/8/8/8/4P3/4K3 w - - 0 1", session.currentPosition.toFen())

        // Invalid FENs must be rejected without corrupting existing valid position
        assertFalse(session.loadPosition("8/8/8/8/8/8/8/8 w - - 0 1", orientation = "white"))
        assertFalse(session.loadPosition("4k3/4Q3/4K3/8/8/8/8/8 w - - 0 1", orientation = "white"))
        assertEquals("4k3/8/8/8/8/8/4P3/4K3 w - - 0 1", session.currentPosition.toFen())
    }

    @Test
    fun makesLegalMovesRejectsIllegalMovesAndSupportsUnderpromotion() {
        val session = SnapshotGameSession()
        val e2 = ChessPosition.parseSquare("e2")
        val e4 = ChessPosition.parseSquare("e4")
        val e5 = ChessPosition.parseSquare("e5")

        assertNull(session.makeMove(e2, e5))
        val m1 = session.makeMove(e2, e4)
        assertNotNull(m1)
        assertEquals("e2e4", m1!!.uci())
        assertFalse(session.currentPosition.whiteToMove)

        // Pawn promotion with explicit underpromotion to Knight
        assertTrue(session.loadPosition("7k/4P3/8/8/8/8/8/4K3 w - - 0 1", "white"))
        val e7 = ChessPosition.parseSquare("e7")
        val e8 = ChessPosition.parseSquare("e8")
        assertTrue(session.requiresPromotion(e7, e8))
        val promo = session.makeMove(e7, e8, 'n')
        assertNotNull(promo)
        assertEquals("e7e8n", promo!!.uci())
        assertEquals('N', session.currentPosition.pieceAt(e8))
    }

    @Test
    fun supportsUndoRedoStepFirstPreviousNextLastAndRedoTruncation() {
        val session = SnapshotGameSession()
        assertNotNull(session.makeUciMove("e2e4"))
        assertNotNull(session.makeUciMove("e7e5"))
        assertNotNull(session.makeUciMove("g1f3"))

        assertEquals(3, session.cursor)
        assertTrue(session.canStepBack())
        assertFalse(session.canStepForward())
        assertEquals("g1f3", session.lastMoveUci)

        assertTrue(session.stepPrevious())
        assertEquals(2, session.cursor)
        assertEquals("e7e5", session.lastMoveUci)
        assertTrue(session.canStepForward())

        assertTrue(session.stepFirst())
        assertEquals(0, session.cursor)
        assertNull(session.lastMoveUci)
        assertFalse(session.canStepBack())
        assertTrue(session.canStepForward())

        assertTrue(session.stepNext())
        assertEquals(1, session.cursor)
        assertEquals("e2e4", session.lastMoveUci)

        assertTrue(session.stepLast())
        assertEquals(3, session.cursor)
        assertEquals("g1f3", session.lastMoveUci)
        assertFalse(session.canStepForward())

        // Step back twice (to after 1. e4) and play a new move (1... c5) -> redo tail must truncate
        assertTrue(session.stepPrevious())
        assertTrue(session.stepPrevious())
        assertEquals(1, session.cursor)
        assertNotNull(session.makeUciMove("c7c5"))
        assertEquals(2, session.cursor)
        assertEquals(2, session.movesUci.size)
        assertFalse(session.canStepForward())
        assertEquals("c7c5", session.lastMoveUci)
    }

    @Test
    fun toggleTurnFlipsValidPositionAndRejectsIllegalKingInCheckFlip() {
        val session = SnapshotGameSession()
        assertTrue(
            session.loadPosition(
                "rnbqkbnr/pppp1ppp/8/4p3/4P3/8/PPPP1PPP/RNBQKBNR w KQkq - 0 1",
                "white"
            )
        )
        val ok = session.toggleTurn()
        assertTrue(ok.isSuccess)
        assertFalse(session.currentPosition.whiteToMove)

        // White is currently in check from Black rook on e2; flipping to Black to move is illegal
        assertTrue(session.loadPosition("4k3/8/8/8/8/8/4r3/4K3 w - - 0 1", "white"))
        val rejected = session.toggleTurn()
        assertTrue(rejected.isFailure)
        assertEquals(
            "Không thể đổi lượt vì bên kia đang bị chiếu",
            rejected.exceptionOrNull()?.message
        )
        assertTrue(session.currentPosition.whiteToMove)
    }

    @Test
    fun queuesAndExecutesValidPremoveAndRejectsIllegalPremove() {
        val session = SnapshotGameSession()
        assertTrue(
            session.loadPosition(
                "rnbqkbnr/pppppppp/8/8/4P3/8/PPPP1PPP/RNBQKBNR b KQkq - 0 1",
                orientation = "white"
            )
        )
        assertTrue(session.canPremove())

        val g1 = ChessPosition.parseSquare("g1")
        val f3 = ChessPosition.parseSquare("f3")
        val g3 = ChessPosition.parseSquare("g3")
        val e7 = ChessPosition.parseSquare("e7")
        val e5 = ChessPosition.parseSquare("e5")

        assertTrue(f3 in session.premoveTargetsFor(g1))
        assertFalse(session.queuePremove(e7, e5)) // Opponent piece
        assertFalse(session.queuePremove(g1, g3)) // Illegal knight geometry
        assertTrue(session.queuePremove(g1, f3))
        assertNotNull(session.queuedPremove)

        // AI/opponent plays 1... e5, then queued premove g1f3 executes automatically
        assertNotNull(session.makeUciMove("e7e5"))
        assertNotNull(session.queuedPremove)
        val executed = session.tryExecutePremove()
        assertNotNull(executed)
        assertEquals("g1f3", executed!!.uci())
        assertNull(session.queuedPremove)
        assertFalse(session.currentPosition.whiteToMove)

        // Illegal premove rejection when opponent gives check that the premove does not resolve
        assertTrue(session.loadPosition("4k3/8/8/8/8/8/1r6/R3K3 b - - 0 1", orientation = "white"))
        val a1 = ChessPosition.parseSquare("a1")
        val a8 = ChessPosition.parseSquare("a8")
        assertTrue(session.queuePremove(a1, a8))
        assertNotNull(session.makeUciMove("b2e2")) // Check on e1!
        val illegalExec = session.tryExecutePremove()
        assertNull(illegalExec)
        assertNull(session.queuedPremove)
        assertTrue(session.currentPosition.whiteToMove)
    }

    @Test
    fun reportsCheckmateStalematePlayModesOrientationFlipAndReset() {
        val session = SnapshotGameSession()

        // Fool's mate variant: Black checkmates White on e1
        assertTrue(
            session.loadPosition(
                "rnb1kbnr/pppp1ppp/4p3/8/6Pq/5P2/PPPPP2P/RNBQKBNR w KQkq - 1 3",
                "white"
            )
        )
        assertEquals("e1", session.checkedKingSquare())
        assertEquals("Chiếu hết · Đen thắng", session.outcomeTextVi())
        assertFalse(session.isAiTurn())

        // White Queen checkmates Black King on e8
        assertTrue(session.loadPosition("4k3/4Q3/4K3/8/8/8/8/8 b - - 0 1", "white"))
        assertEquals("e8", session.checkedKingSquare())
        assertEquals("Chiếu hết · Trắng thắng", session.outcomeTextVi())

        // Stalemate: Black King on h8 has no legal moves and is not in check
        assertTrue(session.loadPosition("7k/5Q2/6K1/8/8/8/8/8 b - - 0 1", "white"))
        assertNull(session.checkedKingSquare())
        assertEquals("Hòa cờ (hết nước đi)", session.outcomeTextVi())

        // PlayMode definitions parity with Windows Desktop
        assertEquals(1700, PlayMode.fromCode("ai_1700").elo)
        assertEquals(1350, PlayMode.fromCode("ai_1350").elo)
        assertEquals(2200, PlayMode.fromCode("ai_2200").elo)
        assertNull(PlayMode.fromCode("ai_max").elo)
        assertNull(PlayMode.fromCode("ai_both").elo)
        assertEquals(5, PlayMode.PLAY_MODE_OPTIONS.size)

        // Orientation flip & resetToSnapshot
        assertTrue(
            session.loadPosition(
                "rnbqkbnr/pppp1ppp/8/4p3/4P3/8/PPPP1PPP/RNBQKBNR w KQkq - 0 1",
                orientation = "white",
                initialLastMoveUci = "e7e5"
            )
        )
        assertEquals("black", session.flipOrientation())
        assertNotNull(session.makeUciMove("g1f3"))
        session.resetToSnapshot()
        assertEquals(0, session.cursor)
        assertEquals("e7e5", session.lastMoveUci)
    }
}
