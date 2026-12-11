package com.duckchess.live.vision

import com.duckchess.live.chess.ChessPosition
import com.duckchess.live.model.MoveCategory
import com.duckchess.live.model.MoveSuggestion
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Rasterizes active overlay arrows, wide triangle heads, glows, and corner badges
 * into a canonical 384x384 boolean mask so MediaProjection frames containing
 * our own overlay never pollute piece recognition.
 */
object GeometricArrowMask {
    fun buildMask(
        boardSize: Int,
        orientation: String,
        suggestions: List<MoveSuggestion>,
        showArrows: Boolean
    ): BooleanArray? {
        if (!showArrows || suggestions.isEmpty()) return null
        val mask = BooleanArray(boardSize * boardSize)
        val cell = boardSize / 8f
        val badgeRadius = max(7f, cell * 0.24f) + 4f

        for (s in suggestions) {
            if (s.move.length < 4) continue
            val fromSq = ChessPosition.parseSquare(s.move.substring(0, 2))
            val toSq = ChessPosition.parseSquare(s.move.substring(2, 4))
            if (fromSq < 0 || toSq < 0) continue

            val fromVis = ChessPosition.squareToVisualIndex(fromSq, orientation)
            val toVis = ChessPosition.squareToVisualIndex(toSq, orientation)
            val x1 = ((fromVis % 8) + 0.5f) * cell
            val y1 = ((fromVis / 8) + 0.5f) * cell
            val x2 = ((toVis % 8) + 0.5f) * cell
            val y2 = ((toVis / 8) + 0.5f) * cell

            if (s.category == MoveCategory.PREMOVE) {
                // Premove tints origin and destination squares; mask arrow shaft + head
                paintCapsule(mask, boardSize, x1, y1, x2, y2, max(4.5f, cell * 0.08f) + 2.5f)
            } else {
                val shaftHalfW = if (s.category == MoveCategory.BRILLIANT) {
                    max(5.5f, cell * 0.11f) + 2.5f
                } else {
                    max(3.6f, cell * 0.065f) + 2.0f
                }
                paintCapsule(mask, boardSize, x1, y1, x2, y2, shaftHalfW)
            }

            // Full arrowhead triangle (matches BoardOverlayView tip=0.13*cell, base=0.36*cell, wing=0.20*cell)
            val dx = x2 - x1
            val dy = y2 - y1
            val len = hypot(dx.toDouble(), dy.toDouble()).toFloat()
            if (len >= 1f) {
                val ux = dx / len
                val uy = dy / len
                val tipX = x2 - ux * (cell * 0.08f)
                val tipY = y2 - uy * (cell * 0.08f)
                val baseX = x2 - ux * (cell * 0.40f)
                val baseY = y2 - uy * (cell * 0.40f)
                val wing = cell * 0.25f + 4f
                val nx = -uy * wing
                val ny = ux * wing
                paintTriangle(
                    mask,
                    boardSize,
                    tipX, tipY,
                    baseX + nx, baseY + ny,
                    baseX - nx, baseY - ny
                )
            }

            // Corner marker badge (★ / ✓ / !!)
            if (s.category != MoveCategory.PREMOVE) {
                val badgeX = x2 + cell * 0.21f
                val badgeY = y2 - cell * 0.21f
                paintCircle(mask, boardSize, badgeX, badgeY, badgeRadius)
            }
        }
        return mask
    }

    private fun paintTriangle(
        mask: BooleanArray,
        size: Int,
        ax: Float, ay: Float,
        bx: Float, by: Float,
        cx: Float, cy: Float
    ) {
        val minX = max(0, min(ax, min(bx, cx)).toInt() - 1)
        val maxX = min(size - 1, max(ax, max(bx, cx)).toInt() + 1)
        val minY = max(0, min(ay, min(by, cy)).toInt() - 1)
        val maxY = min(size - 1, max(ay, max(by, cy)).toInt() + 1)

        fun edge(x1: Float, y1: Float, x2: Float, y2: Float, px: Float, py: Float): Float {
            return (px - x1) * (y2 - y1) - (py - y1) * (x2 - x1)
        }

        for (y in minY..maxY) {
            val py = y + 0.5f
            val rowOff = y * size
            for (x in minX..maxX) {
                val px = x + 0.5f
                val e1 = edge(ax, ay, bx, by, px, py)
                val e2 = edge(bx, by, cx, cy, px, py)
                val e3 = edge(cx, cy, ax, ay, px, py)
                val hasNeg = (e1 < 0f) || (e2 < 0f) || (e3 < 0f)
                val hasPos = (e1 > 0f) || (e2 > 0f) || (e3 > 0f)
                if (!(hasNeg && hasPos)) {
                    mask[rowOff + x] = true
                }
            }
        }
    }

    private fun paintCircle(mask: BooleanArray, size: Int, cx: Float, cy: Float, r: Float) {
        val r2 = r * r
        val minX = max(0, (cx - r).toInt())
        val maxX = min(size - 1, (cx + r).toInt() + 1)
        val minY = max(0, (cy - r).toInt())
        val maxY = min(size - 1, (cy + r).toInt() + 1)
        for (y in minY..maxY) {
            val dy = y - cy
            val rowOff = y * size
            for (x in minX..maxX) {
                val dx = x - cx
                if (dx * dx + dy * dy <= r2) {
                    mask[rowOff + x] = true
                }
            }
        }
    }

    private fun paintCapsule(
        mask: BooleanArray,
        size: Int,
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        r: Float
    ) {
        val dx = x2 - x1
        val dy = y2 - y1
        val lenSq = dx * dx + dy * dy
        if (lenSq < 1f) {
            paintCircle(mask, size, x1, y1, r)
            return
        }
        val r2 = r * r
        val minX = max(0, (min(x1, x2) - r).roundToInt())
        val maxX = min(size - 1, (max(x1, x2) + r).roundToInt())
        val minY = max(0, (min(y1, y2) - r).roundToInt())
        val maxY = min(size - 1, (max(y1, y2) + r).roundToInt())
        for (y in minY..maxY) {
            val rowOff = y * size
            for (x in minX..maxX) {
                val t = (((x - x1) * dx + (y - y1) * dy) / lenSq).coerceIn(0f, 1f)
                val px = x1 + t * dx
                val py = y1 + t * dy
                val ddx = x - px
                val ddy = y - py
                if (ddx * ddx + ddy * ddy <= r2) {
                    mask[rowOff + x] = true
                }
            }
        }
    }
}
