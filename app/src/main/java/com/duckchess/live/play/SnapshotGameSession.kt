package com.duckchess.live.play

import com.duckchess.live.chess.ChessPosition
import kotlin.math.abs
import kotlin.math.max

/**
 * Pure Kotlin chess session & history state machine for Tab 2 ("♟ Chơi từ ảnh chụp").
 * Zero Android UI dependencies so JVM unit tests run fast and deterministically.
 */
class SnapshotGameSession(
    initialFen: String = ChessPosition.STARTING_FEN,
    initialOrientation: String = "white"
) {
    enum class PlayMode(
        val code: String,
        val labelVi: String,
        val elo: Int?
    ) {
        AI_1700("ai_1700", "Đấu với máy · Vừa (1700)", 1700),
        AI_1350("ai_1350", "Đấu với máy · Dễ (1350)", 1350),
        AI_2200("ai_2200", "Đấu với máy · Khó (2200)", 2200),
        AI_MAX("ai_max", "Đấu với máy · Tối đa", null),
        AI_BOTH("ai_both", "Máy tự đánh 2 bên", null);

        companion object {
            val PLAY_MODE_OPTIONS: List<PlayMode> = values().toList()

            fun fromCode(code: String?): PlayMode =
                values().firstOrNull { it.code == code } ?: AI_1700
        }
    }

    data class QueuedPremove(
        val fromSq: Int,
        val toSq: Int,
        val promotion: Char = '\u0000'
    ) {
        fun toSquareNamePair(): Pair<String, String> =
            ChessPosition.squareName(fromSq) to ChessPosition.squareName(toSq)
    }

    val positions: MutableList<ChessPosition> = ArrayList()
    val movesUci: MutableList<String> = ArrayList()

    var cursor: Int = 0
        private set

    var orientation: String = normalizeOrientation(initialOrientation)
        private set

    var playMode: PlayMode = PlayMode.AI_1700

    var aiPlayEnabled: Boolean = false

    var queuedPremove: QueuedPremove? = null
        private set

    private var snapshotPosition: ChessPosition = ChessPosition.start()
    private var snapshotLastMoveUci: String? = null

    val currentPosition: ChessPosition
        get() = positions[cursor]

    val lastMoveUci: String?
        get() = if (cursor > 0) movesUci[cursor - 1] else snapshotLastMoveUci

    init {
        if (!loadPosition(initialFen, initialOrientation, null)) {
            val start = ChessPosition.start()
            snapshotPosition = start
            snapshotLastMoveUci = null
            orientation = normalizeOrientation(initialOrientation)
            positions.clear()
            positions.add(start)
            movesUci.clear()
            cursor = 0
        }
    }

    fun loadPosition(
        fen: String,
        orientation: String = this.orientation,
        initialLastMoveUci: String? = null
    ): Boolean {
        val trimmed = fen.trim()
        if (trimmed.isEmpty()) return false
        val tokens = trimmed.split(Regex("\\s+"))
        if (tokens.isEmpty()) return false

        val resolvedPos: ChessPosition = if (tokens.size == 1) {
            val bare = ChessPosition.fromFen(tokens[0]) ?: return false
            val inferredCastling = ChessPosition.inferHomeCastlingFen(bare.board)
            val whiteCand = ChessPosition.fromFen("${bare.boardFen()} w $inferredCastling - 0 1")
                ?: return false
            if (whiteCand.isValid()) {
                whiteCand
            } else {
                val blackCand = whiteCand.withTurn(false)
                if (blackCand.isValid()) blackCand else return false
            }
        } else {
            val parsed = ChessPosition.fromFen(trimmed) ?: return false
            if (!parsed.isValid()) return false
            parsed
        }

        this.orientation = normalizeOrientation(orientation)
        this.snapshotPosition = resolvedPos
        this.snapshotLastMoveUci = initialLastMoveUci?.trim()?.takeIf { it.isNotEmpty() }
        positions.clear()
        positions.add(resolvedPos)
        movesUci.clear()
        cursor = 0
        queuedPremove = null
        return true
    }

    fun playerIsWhite(): Boolean = orientation != "black"

    fun legalTargetsFor(fromSq: Int): Set<Int> {
        if (fromSq !in 0..63 || isGameEnded()) return emptySet()
        val out = LinkedHashSet<Int>(16)
        for (m in currentPosition.legalMoves()) {
            if (m.from == fromSq) {
                out.add(m.to)
            }
        }
        return out
    }

    fun requiresPromotion(fromSq: Int, toSq: Int): Boolean {
        if (fromSq !in 0..63 || toSq !in 0..63) return false
        if (canPremove()) {
            val piece = currentPosition.pieceAt(fromSq)
            if (piece.lowercaseChar() != 'p' || piece.isUpperCase() != playerIsWhite()) return false
            if (!premoveGeometryMatches(piece, fromSq, toSq)) return false
            val toRank = toSq shr 3
            return (piece == 'P' && toRank == 7) || (piece == 'p' && toRank == 0)
        }
        return currentPosition.legalMoves().any {
            it.from == fromSq && it.to == toSq && it.promotion != '\u0000'
        }
    }

    fun makeMove(fromSq: Int, toSq: Int, promotion: Char = '\u0000'): ChessPosition.Move? {
        if (fromSq !in 0..63 || toSq !in 0..63 || isGameEnded()) return null
        val cur = currentPosition
        val matching = cur.legalMoves().filter { it.from == fromSq && it.to == toSq }
        if (matching.isEmpty()) return null

        val chosen: ChessPosition.Move = if (matching[0].promotion != '\u0000') {
            val wantedPromo = if (promotion == '\u0000') 'q' else promotion.lowercaseChar()
            matching.firstOrNull { it.promotion == wantedPromo } ?: return null
        } else {
            if (promotion != '\u0000') return null
            matching[0]
        }

        val movingSideIsWhite = cur.whiteToMove
        val nextPos = cur.applyMove(chosen)

        while (movesUci.size > cursor) {
            movesUci.removeAt(movesUci.lastIndex)
        }
        while (positions.size > cursor + 1) {
            positions.removeAt(positions.lastIndex)
        }

        movesUci.add(chosen.uci())
        positions.add(nextPos)
        cursor++

        // Clear queued premove when the player themselves moves (or in AI_BOTH);
        // preserve across the opponent's reply so tryExecutePremove() can run immediately after.
        if (playMode == PlayMode.AI_BOTH || movingSideIsWhite == playerIsWhite()) {
            queuedPremove = null
        }
        return chosen
    }

    fun makeUciMove(uci: String): ChessPosition.Move? {
        val trimmed = uci.trim().lowercase()
        val parsed = currentPosition.parseUciMove(trimmed) ?: return null
        return makeMove(parsed.from, parsed.to, parsed.promotion)
    }

    fun canStepBack(): Boolean = cursor > 0

    fun canStepForward(): Boolean = cursor < movesUci.size

    fun stepFirst(): Boolean {
        if (cursor <= 0) return false
        cursor = 0
        queuedPremove = null
        return true
    }

    fun stepPrevious(): Boolean {
        if (cursor <= 0) return false
        cursor--
        queuedPremove = null
        return true
    }

    fun stepNext(): Boolean {
        if (cursor >= movesUci.size) return false
        cursor++
        queuedPremove = null
        return true
    }

    fun stepLast(): Boolean {
        if (cursor >= movesUci.size) return false
        cursor = movesUci.size
        queuedPremove = null
        return true
    }

    fun toggleTurn(): Result<String> {
        val flipped = currentPosition.withTurn(!currentPosition.whiteToMove)
        if (!flipped.isValid()) {
            return Result.failure(IllegalStateException(TURN_FLIP_CHECK_ERROR_VI))
        }
        val wasAtInitialRoot = (cursor == 0)
        if (wasAtInitialRoot) {
            snapshotPosition = flipped
        }
        positions.clear()
        positions.add(flipped)
        movesUci.clear()
        cursor = 0
        queuedPremove = null
        return Result.success(flipped.toFen())
    }

    fun flipOrientation(): String {
        orientation = if (orientation == "white") "black" else "white"
        queuedPremove = null
        return orientation
    }

    fun resetToSnapshot() {
        positions.clear()
        positions.add(snapshotPosition)
        movesUci.clear()
        cursor = 0
        queuedPremove = null
    }

    fun canPremove(): Boolean {
        return playMode != PlayMode.AI_BOTH &&
            !isGameEnded() &&
            currentPosition.whiteToMove != playerIsWhite()
    }

    fun premoveTargetsFor(sq: Int): Set<Int> {
        if (sq !in 0..63) return emptySet()
        val piece = currentPosition.pieceAt(sq)
        if (piece == '.' || piece.isUpperCase() != playerIsWhite()) return emptySet()
        val out = LinkedHashSet<Int>(28)
        for (target in 0 until 64) {
            if (premoveGeometryMatches(piece, sq, target)) {
                out.add(target)
            }
        }
        return out
    }

    fun queuePremove(fromSq: Int, toSq: Int, promotion: Char = '\u0000'): Boolean {
        if (!canPremove() || fromSq !in 0..63 || toSq !in 0..63) return false
        val piece = currentPosition.pieceAt(fromSq)
        if (piece == '.' || piece.isUpperCase() != playerIsWhite()) return false
        if (!premoveGeometryMatches(piece, fromSq, toSq)) return false

        val toRank = toSq shr 3
        val resolvedPromo = when {
            promotion != '\u0000' -> {
                val p = promotion.lowercaseChar()
                if (p == 'q' || p == 'r' || p == 'b' || p == 'n') p else return false
            }
            piece.lowercaseChar() == 'p' && (toRank == 0 || toRank == 7) -> 'q'
            else -> '\u0000'
        }
        queuedPremove = QueuedPremove(fromSq, toSq, resolvedPromo)
        return true
    }

    fun clearPremove(): Boolean {
        val had = queuedPremove != null
        queuedPremove = null
        return had
    }

    fun tryExecutePremove(): ChessPosition.Move? {
        val pm = queuedPremove ?: return null
        queuedPremove = null
        if (isGameEnded() || currentPosition.whiteToMove != playerIsWhite()) return null

        val direct = makeMove(pm.fromSq, pm.toSq, pm.promotion)
        if (direct != null) return direct
        if (pm.promotion == '\u0000') {
            return makeMove(pm.fromSq, pm.toSq, 'q')
        }
        return null
    }

    fun isAiTurn(): Boolean {
        if (isGameEnded()) return false
        if (playMode == PlayMode.AI_BOTH) return aiPlayEnabled
        return currentPosition.whiteToMove != playerIsWhite()
    }

    fun checkedKingSquare(): String? {
        val pos = currentPosition
        if (!pos.isInCheck(pos.whiteToMove)) return null
        val kSq = pos.kingSquare(pos.whiteToMove)
        return if (kSq in 0..63) ChessPosition.squareName(kSq) else null
    }

    fun isGameEnded(): Boolean = outcomeTextVi() != null

    fun outcomeTextVi(): String? {
        val pos = currentPosition
        if (pos.isCheckmate()) {
            val winner = if (pos.whiteToMove) "Đen" else "Trắng"
            return "Chiếu hết · $winner thắng"
        }
        if (pos.isStalemate()) {
            return "Hòa cờ (hết nước đi)"
        }
        if (pos.halfmoveClock >= 100 || isInsufficientMaterial(pos) || isThreefoldRepetition()) {
            return "Hòa cờ (1/2-1/2)"
        }
        return null
    }

    fun turnLabelTextVi(): String {
        outcomeTextVi()?.let { return it }
        val side = if (currentPosition.whiteToMove) "Trắng" else "Đen"
        return "$side đến lượt · Nước ${currentPosition.fullmoveNumber}"
    }

    private fun isThreefoldRepetition(): Boolean {
        val key = currentPosition.posKey()
        var count = 0
        for (i in 0..cursor) {
            if (positions[i].posKey() == key) {
                count++
                if (count >= 3) return true
            }
        }
        return false
    }

    companion object {
        const val TURN_FLIP_CHECK_ERROR_VI = "Không thể đổi lượt vì bên kia đang bị chiếu"

        private fun normalizeOrientation(ori: String?): String =
            if (ori == "black") "black" else "white"

        internal fun premoveGeometryMatches(piece: Char, fromSq: Int, toSq: Int): Boolean {
            if (piece == '.' || fromSq !in 0..63 || toSq !in 0..63 || fromSq == toSq) return false
            val df = abs((toSq and 7) - (fromSq and 7))
            val dr = (toSq shr 3) - (fromSq shr 3)
            val adr = abs(dr)
            val isWhite = piece.isUpperCase()

            return when (piece.lowercaseChar()) {
                'p' -> {
                    val direction = if (isWhite) 1 else -1
                    val startRank = if (isWhite) 1 else 6
                    when {
                        df == 0 && dr == direction -> true
                        df == 0 && dr == 2 * direction && (fromSq shr 3) == startRank -> true
                        else -> df == 1 && dr == direction
                    }
                }
                'n' -> (df == 1 && adr == 2) || (df == 2 && adr == 1)
                'b' -> df == adr && df > 0
                'r' -> (df == 0) != (adr == 0)
                'q' -> (df == adr && df > 0) || ((df == 0) != (adr == 0))
                'k' -> max(df, adr) == 1 || (df == 2 && adr == 0)
                else -> false
            }
        }

        internal fun isInsufficientMaterial(pos: ChessPosition): Boolean {
            if (pos.pawnsBitboard != 0L || pos.rooksBitboard != 0L || pos.queensBitboard != 0L) {
                return false
            }
            val totalPieces = java.lang.Long.bitCount(pos.occupiedBitboard)
            if (totalPieces <= 2) return true
            if (totalPieces == 3 && (pos.knightsBitboard != 0L || pos.bishopsBitboard != 0L)) {
                return true
            }
            return false
        }
    }
}
