package com.duckchess.live

import com.duckchess.live.chess.ChessPosition
import com.duckchess.live.vision.DuckVisionEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * End-to-end regression suite for Android v2.5 user tickets:
 * - #16a (`okbrochillchill`): FloatingHudView long status ellipsis & maxWidth clamping so ↻ ⚙ − ✕ never clip
 * - #16b (`okbrochillchill`): Dual-army material overflow repair + thin low-contrast gray custom piece sets
 * - #14 (`anh họ`, `ʬʬ Bum ʬʬ`): Playing Black in Web Cờ never locks onto lobby White orientation
 * - #15 (`Hira`): Multi-color Chess.com last-move highlights (Blue, Orange, Red/Coral) vs Check & Premove
 */
class AndroidTicketsV25RegressionTest {

    private fun pieceSdf(kind: Char, x: Float, y: Float): Float {
        val dx = abs(x - 0.5f)
        return when (kind) {
            'p' -> min(
                hypot((x - 0.5f).toDouble(), (y - 0.30f).toDouble()).toFloat() - 0.11f,
                max(y - 0.84f, max(0.38f - y, dx - 0.22f))
            )
            'r' -> max(abs(y - 0.52f) - 0.28f, dx - 0.20f)
            'n' -> hypot(((x - 0.48f) * 1.1f).toDouble(), ((y - 0.50f) * 0.9f).toDouble()).toFloat() - 0.22f
            'b' -> hypot(((x - 0.5f) * 1.2f).toDouble(), ((y - 0.50f) * 0.85f).toDouble()).toFloat() - 0.20f
            'q' -> max(abs(y - 0.50f) - 0.30f, dx - 0.25f)
            else -> max(abs(y - 0.50f) - 0.32f, dx - 0.22f)
        }
    }

    private fun blendRgb(bg: Int, fg: Int, alpha: Float): Int {
        val inv = 1f - alpha
        val r = (((bg shr 16) and 0xFF) * inv + ((fg shr 16) and 0xFF) * alpha).toInt().coerceIn(0, 255)
        val g = (((bg shr 8) and 0xFF) * inv + ((fg shr 8) and 0xFF) * alpha).toInt().coerceIn(0, 255)
        val b = ((bg and 0xFF) * inv + (fg and 0xFF) * alpha).toInt().coerceIn(0, 255)
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    private fun renderCanonicalBoard(
        pos: ChessPosition,
        orientation: String = "white",
        lightTile: Int = 0xFFEEEED2.toInt(),
        darkTile: Int = 0xFF769656.toInt(),
        whiteFill: Int = 0xFFF8F8F4.toInt(),
        blackFill: Int = 0xFF424242.toInt(),
        outlineColor: Int = 0xFF2A2A2A.toInt(),
        outlineThickness: Float = 0.045f,
        highlightSquares: Set<Int> = emptySet(),
        highlightOverlayRgb: Int = 0xFFF6F669.toInt(),
        highlightAlpha: Float = 0.62f,
        checkRedSquares: Set<Int> = emptySet()
    ): IntArray {
        val size = DuckVisionEngine.BOARD_SIZE
        val pixels = IntArray(size * size)
        val cell = size / 8f

        for (y in 0 until size) {
            val row = (y / cell).toInt().coerceIn(0, 7)
            for (x in 0 until size) {
                val col = (x / cell).toInt().coerceIn(0, 7)
                val visIdx = row * 8 + col
                val sq = ChessPosition.visualIndexToSquare(visIdx, orientation)
                val isLight = ((row + col) and 1) == 0

                var bg = if (isLight) lightTile else darkTile
                if (sq in highlightSquares) {
                    bg = blendRgb(bg, highlightOverlayRgb, highlightAlpha)
                }
                if (sq in checkRedSquares) {
                    bg = blendRgb(bg, 0xFFE94242.toInt(), 0.72f)
                }

                val lx = (x - col * cell) / cell
                val ly = (y - row * cell) / cell
                val piece = pos.pieceAt(sq)
                var pxColor = bg
                if (piece != '.') {
                    val dist = pieceSdf(piece.lowercaseChar(), lx, ly)
                    if (dist < 0f) {
                        val isW = piece.isUpperCase()
                        pxColor = if (dist > -outlineThickness) {
                            outlineColor
                        } else {
                            if (isW) whiteFill else blackFill
                        }
                    }
                }
                pixels[y * size + x] = pxColor
            }
        }
        return pixels
    }

    // -------------------------------------------------------------------------
    // Ticket #16a: FloatingHudView text overflow prevention
    // -------------------------------------------------------------------------
    @Test
    fun ticket16a_floatingHudClampsStatusAndSummaryWithEllipsisAndWeight() {
        val candidates = listOf(
            File("src/main/java/com/duckchess/live/overlay/FloatingHudView.kt"),
            File("app/src/main/java/com/duckchess/live/overlay/FloatingHudView.kt")
        )
        val hudFile = candidates.firstOrNull { it.exists() }
        assertNotNull("FloatingHudView.kt must exist", hudFile)
        val src = hudFile!!.readText()

        assertTrue(
            "Both summaryText and statusText must use TextUtils.TruncateAt.END",
            Regex("ellipsize\\s*=\\s*TextUtils\\.TruncateAt\\.END").findAll(src).count() >= 2
        )
        assertTrue(
            "infoCol must use weighted horizontal layout LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)",
            src.contains("LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)")
        )
        assertTrue(
            "FloatingHudView must dynamically clamp maxWidth via computeMaxInfoColWidthPx()",
            src.contains("computeMaxInfoColWidthPx")
        )
    }

    // -------------------------------------------------------------------------
    // Ticket #16b: Simultaneous dual-army overflow + low-contrast sketchy pieces
    // -------------------------------------------------------------------------
    @Test
    fun ticket16b_dualArmyMaterialOverflowRepairsBothSidesIndependently() {
        // Both White and Black have 8 pawns + 3 bishops (b1 Knight -> 'B' and b8 Knight -> 'b')
        val dualOverflowFen = "rbbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RBBQKB1R".replace("KB1R", "KBNR")
        val pos = ChessPosition.fromFen("$dualOverflowFen w - - 0 1")!!
        assertFalse("Dual 8P+3B overflow on both sides must be implausible", pos.isPlausiblePieceCounts())

        val board = CharArray(64) { pos.pieceAt(it) }
        val b1 = ChessPosition.parseSquare("b1")
        val b8 = ChessPosition.parseSquare("b8")

        val fixes = DuckVisionEngine.repairArmyMaterialOverflow(board) { sq, ch ->
            when {
                sq == b1 && ch == 'B' -> 0.050f
                sq == b1 && ch == 'N' -> 0.058f
                sq == b8 && ch == 'b' -> 0.048f
                sq == b8 && ch == 'n' -> 0.055f
                ch == board[sq] -> 0.020f
                else -> 0.280f
            }
        }

        assertEquals("White b1 excess Bishop must repair to missing Knight", 'N', fixes[b1])
        assertEquals("Black b8 excess Bishop must repair to missing Knight", 'n', fixes[b8])
        for ((sq, ch) in fixes) board[sq] = ch

        val sb = StringBuilder()
        for (rank in 7 downTo 0) {
            var empty = 0
            for (file in 0 until 8) {
                val c = board[rank * 8 + file]
                if (c == '.') empty++ else {
                    if (empty > 0) { sb.append(empty); empty = 0 }
                    sb.append(c)
                }
            }
            if (empty > 0) sb.append(empty)
            if (rank > 0) sb.append('/')
        }
        val repairedPos = ChessPosition.fromFen("$sb w KQkq - 0 1")!!
        assertEquals(ChessPosition.STARTING_BOARD_FEN, repairedPos.boardFen())
        assertTrue(repairedPos.isPlausiblePieceCounts())
    }

    @Test
    fun ticket16b_lowContrastSketchPieceSetSyncsBlackOpeningWithoutOutlineInversion() {
        // Reproduces okbrochillchill's board: 1.e4 e5 2.d4 as Black, where White pieces fill matches
        // light tile brightness (~0xEDEDD4 vs 0xEEEED2) with a thin dark sketch outline, and Black
        // pieces are light gray (0x848480).
        val pos = ChessPosition.start()
            .applyUci("e2e4")!!
            .applyUci("e7e5")!!
            .applyUci("d2d4")!!
        val d2 = ChessPosition.parseSquare("d2")
        val d4 = ChessPosition.parseSquare("d4")

        val canonical = renderCanonicalBoard(
            pos = pos,
            orientation = "black",
            lightTile = 0xFFEEEED2.toInt(),
            darkTile = 0xFF769656.toInt(),
            whiteFill = 0xFFEDEDD4.toInt(), // nearly identical L* to light tile!
            blackFill = 0xFF82847E.toInt(), // soft medium-gray Black pieces
            outlineColor = 0xFF3A3C38.toInt(),
            outlineThickness = 0.036f,
            highlightSquares = setOf(d2, d4)
        )

        val engine = DuckVisionEngine(null)
        val opening = engine.inferOpeningPosition(canonical, maxPlies = 5)
        assertNotNull("Low-contrast thin-outline set at 1.e4 e5 2.d4 must infer opening", opening)
        assertEquals("black", opening!!.orientation)
        assertEquals(pos.boardFen(), opening.boardFen)
    }

    // -------------------------------------------------------------------------
    // Ticket #14: Playing Black in Web Cờ overrides stale lobby White orientation
    // -------------------------------------------------------------------------
    @Test
    fun ticket14_playingBlackOverridesStaleWhiteLobbyOrientationAndDetectsCampInversion() {
        val engine = DuckVisionEngine(null)
        // Step 1: Simulate Web Cờ loading Chess.com lobby preview board as White-at-bottom
        val lobbyWhite = renderCanonicalBoard(ChessPosition.start(), orientation = "white")
        engine.calibrate(lobbyWhite, ChessPosition.STARTING_BOARD_FEN, "white")
        assertEquals("white", engine.orientation)

        // Step 2: Match starts as Black after White plays 1.e4 e5 2.Nf3 Nc6 3.Bc4 Bc5 4.c3 Nf6 (8 plies > 5)
        val midBlackPos = ChessPosition.start()
            .applyUci("e2e4")!!.applyUci("e7e5")!!
            .applyUci("g1f3")!!.applyUci("b8c6")!!
            .applyUci("f1c4")!!.applyUci("f8c5")!!
            .applyUci("c2c3")!!.applyUci("g8f6")!!
        val blackCanonical = renderCanonicalBoard(
            pos = midBlackPos,
            orientation = "black",
            highlightSquares = setOf(ChessPosition.parseSquare("g8"), ChessPosition.parseSquare("f6"))
        )

        // If recognized naively under stale "white" orientation, camp bitboards MUST be flagged inverted
        val staleRec = engine.recognize(blackCanonical)
        assertTrue(
            "Recognizing a Black-at-bottom board under stale 'white' orientation must trigger camp inversion guard",
            engine.isInvertedCampBitboards(staleRec.whiteBitboard, staleRec.blackBitboard)
        )

        // Even if preferredOrientation = "white" was passed, recognizeBestOrientation must switch to "black"
        val autoRec = engine.recognizeBestOrientation(blackCanonical, preferredOrientation = "white")
        assertEquals("black", engine.orientation)
        assertFalse(engine.isInvertedCampBitboards(autoRec.whiteBitboard, autoRec.blackBitboard))
    }

    // -------------------------------------------------------------------------
    // Ticket #15: Multi-color Chess.com last-move highlights (Blue, Orange, Red)
    // -------------------------------------------------------------------------
    @Test
    fun ticket15_detectsBlueOrangeAndRedMoveHighlightsWithoutConfusingSingleCheckGlow() {
        val engine = DuckVisionEngine(null)
        val afterE4 = ChessPosition.start().applyUci("e2e4")!!
        val e2 = ChessPosition.parseSquare("e2")
        val e4 = ChessPosition.parseSquare("e4")
        val expectedVisSet = setOf(
            ChessPosition.squareToVisualIndex(e2, "white"),
            ChessPosition.squareToVisualIndex(e4, "white")
        )

        // 1. Chess.com Sky-Blue highlight across opposite-parity squares (e2 light -> e4 light is same parity;
        //    also test g1 dark -> f3 light opposite parity!)
        val afterNf3 = ChessPosition.start().applyUci("g1f3")!!
        val g1 = ChessPosition.parseSquare("g1")
        val f3 = ChessPosition.parseSquare("f3")
        val nf3VisSet = setOf(
            ChessPosition.squareToVisualIndex(g1, "white"),
            ChessPosition.squareToVisualIndex(f3, "white")
        )

        val blueBoard = renderCanonicalBoard(
            pos = afterNf3,
            orientation = "white",
            highlightSquares = setOf(g1, f3),
            highlightOverlayRgb = 0xFF3292E6.toInt(),
            highlightAlpha = 0.65f
        )
        val blueHl = engine.inferHighlightedVisualPair(blueBoard, recognizedPos = afterNf3, ori = "white")
        assertNotNull("Sky-Blue opposite-parity highlight g1->f3 must be detected", blueHl)
        assertEquals(nf3VisSet, setOf(blueHl!!.first, blueHl.second))

        // 2. Chess.com Orange / Amber highlight across opposite-parity squares (g1 -> f3)
        val orangeBoard = renderCanonicalBoard(
            pos = afterNf3,
            orientation = "white",
            highlightSquares = setOf(g1, f3),
            highlightOverlayRgb = 0xFFF5821E.toInt(),
            highlightAlpha = 0.68f
        )
        val orangeHl = engine.inferHighlightedVisualPair(orangeBoard, recognizedPos = afterNf3, ori = "white")
        assertNotNull("Orange opposite-parity highlight g1->f3 must be detected", orangeHl)
        assertEquals(nf3VisSet, setOf(orangeHl!!.first, orangeHl.second))

        // 3. Chess.com Red / Coral 2-square last-move highlight (g1 -> f3)
        val redMoveBoard = renderCanonicalBoard(
            pos = afterNf3,
            orientation = "white",
            highlightSquares = setOf(g1, f3),
            highlightOverlayRgb = 0xFFE84C4C.toInt(),
            highlightAlpha = 0.65f
        )
        val redHl = engine.inferHighlightedVisualPair(redMoveBoard, recognizedPos = afterNf3, ori = "white")
        assertNotNull("2-square geometrically valid Red last-move highlight g1->f3 must be detected", redHl)
        assertEquals(nf3VisSet, setOf(redHl!!.first, redHl.second))

        // 4. Single-square Checked-King Red glow MUST still return null (never treated as move highlight!)
        val e1 = ChessPosition.parseSquare("e1")
        val singleCheckBoard = renderCanonicalBoard(
            pos = afterE4,
            orientation = "white",
            checkRedSquares = setOf(e1)
        )
        val checkHl = engine.inferHighlightedVisualPair(singleCheckBoard, recognizedPos = afterE4, ori = "white")
        assertNull("Single Checked-King red square must not be misread as a move highlight", checkHl)
        assertEquals(2, expectedVisSet.size)
    }
}
