package com.duckchess.live.chess

import kotlin.math.abs

/**
 * Fast, allocation-light, 100% legal chess position & bitboard representation.
 * Square indexing: sq = rank * 8 + file (a1=0, b1=1, ..., h8=63).
 */
class ChessPosition private constructor(
    val board: CharArray,
    val whiteToMove: Boolean,
    val castlingMask: Int, // bit 0: K, bit 1: Q, bit 2: k, bit 3: q
    val epSquare: Int,     // -1 if none, else 0..63
    val halfmoveClock: Int,
    val fullmoveNumber: Int
) {
    data class Move(
        val from: Int,
        val to: Int,
        val promotion: Char = '\u0000'
    ) {
        fun uci(): String {
            val base = "${squareName(from)}${squareName(to)}"
            return if (promotion != '\u0000') "$base$promotion" else base
        }
    }

    val whiteBitboard: Long
    val blackBitboard: Long
    val occupiedBitboard: Long
    val pawnsBitboard: Long
    val knightsBitboard: Long
    val bishopsBitboard: Long
    val rooksBitboard: Long
    val queensBitboard: Long
    val kingsBitboard: Long

    init {
        var w = 0L
        var b = 0L
        var p = 0L
        var n = 0L
        var bi = 0L
        var r = 0L
        var q = 0L
        var k = 0L
        for (sq in 0 until 64) {
            val ch = board[sq]
            if (ch == '.') continue
            val bit = 1L shl sq
            if (ch.isUpperCase()) w = w or bit else b = b or bit
            when (ch.lowercaseChar()) {
                'p' -> p = p or bit
                'n' -> n = n or bit
                'b' -> bi = bi or bit
                'r' -> r = r or bit
                'q' -> q = q or bit
                'k' -> k = k or bit
            }
        }
        whiteBitboard = w
        blackBitboard = b
        occupiedBitboard = w or b
        pawnsBitboard = p
        knightsBitboard = n
        bishopsBitboard = bi
        rooksBitboard = r
        queensBitboard = q
        kingsBitboard = k
    }

    fun copy(): ChessPosition = ChessPosition(
        board.copyOf(),
        whiteToMove,
        castlingMask,
        epSquare,
        halfmoveClock,
        fullmoveNumber
    )

    fun withTurn(newWhiteToMove: Boolean): ChessPosition {
        if (newWhiteToMove == whiteToMove) return this
        return ChessPosition(
            board.copyOf(),
            newWhiteToMove,
            castlingMask,
            -1,
            halfmoveClock,
            fullmoveNumber
        )
    }

    fun isPlausiblePieceCounts(): Boolean {
        var wk = 0
        var bk = 0
        var wp = 0
        var bp = 0
        var wTotal = 0
        var bTotal = 0
        for (sq in 0 until 64) {
            val ch = board[sq]
            if (ch == '.') continue
            if (ch.isUpperCase()) wTotal++ else bTotal++
            when (ch) {
                'K' -> wk++
                'k' -> bk++
                'P' -> {
                    val rank = sq shr 3
                    if (rank == 0 || rank == 7) return false
                    wp++
                }
                'p' -> {
                    val rank = sq shr 3
                    if (rank == 0 || rank == 7) return false
                    bp++
                }
            }
        }
        return wk == 1 && bk == 1 && wp <= 8 && bp <= 8 && wTotal <= 16 && bTotal <= 16
    }

    /**
     * Returns a copy whose castlingMask includes any home-square King+Rook rights
     * physically present on the board (so castling seen on a real chess app is always legal
     * even after a mid-game resync).
     */
    fun withInferredHomeCastlingRights(): ChessPosition {
        val inferred = castlingMask or inferHomeCastlingMask(board)
        if (inferred == castlingMask) return this
        return ChessPosition(board.copyOf(), whiteToMove, inferred, epSquare, halfmoveClock, fullmoveNumber)
    }

    fun pieceAt(sq: Int): Char = board[sq]

    fun boardFen(): String {
        val sb = StringBuilder(72)
        for (rank in 7 downTo 0) {
            var empty = 0
            for (file in 0 until 8) {
                val ch = board[rank * 8 + file]
                if (ch == '.') {
                    empty++
                } else {
                    if (empty > 0) {
                        sb.append(empty)
                        empty = 0
                    }
                    sb.append(ch)
                }
            }
            if (empty > 0) sb.append(empty)
            if (rank > 0) sb.append('/')
        }
        return sb.toString()
    }

    fun toFen(): String {
        val turn = if (whiteToMove) "w" else "b"
        val castle = buildString {
            if ((castlingMask and CASTLE_WK) != 0) append('K')
            if ((castlingMask and CASTLE_WQ) != 0) append('Q')
            if ((castlingMask and CASTLE_BK) != 0) append('k')
            if ((castlingMask and CASTLE_BQ) != 0) append('q')
            if (isEmpty()) append('-')
        }
        val ep = if (epSquare in 0..63) squareName(epSquare) else "-"
        return "${boardFen()} $turn $castle $ep $halfmoveClock $fullmoveNumber"
    }

    fun posKey(): String = "${boardFen()} ${if (whiteToMove) 'w' else 'b'}"

    fun kingSquare(white: Boolean): Int {
        val target = if (white) 'K' else 'k'
        for (sq in 0 until 64) {
            if (board[sq] == target) return sq
        }
        return -1
    }

    fun isAttackedBy(sq: Int, byWhite: Boolean): Boolean {
        val targetRank = sq shr 3
        val targetFile = sq and 7

        // Pawn attacks
        val enemyPawn = if (byWhite) 'P' else 'p'
        val pawnSourceRank = if (byWhite) targetRank - 1 else targetRank + 1
        if (pawnSourceRank in 0..7) {
            if (targetFile - 1 >= 0 && board[pawnSourceRank * 8 + targetFile - 1] == enemyPawn) return true
            if (targetFile + 1 < 8 && board[pawnSourceRank * 8 + targetFile + 1] == enemyPawn) return true
        }

        // Knight attacks
        val enemyKnight = if (byWhite) 'N' else 'n'
        for (d in KNIGHT_DELTAS) {
            val nr = targetRank + d[0]
            val nf = targetFile + d[1]
            if (nr in 0..7 && nf in 0..7 && board[nr * 8 + nf] == enemyKnight) return true
        }

        // King attacks
        val enemyKing = if (byWhite) 'K' else 'k'
        for (dr in -1..1) {
            for (df in -1..1) {
                if (dr == 0 && df == 0) continue
                val nr = targetRank + dr
                val nf = targetFile + df
                if (nr in 0..7 && nf in 0..7 && board[nr * 8 + nf] == enemyKing) return true
            }
        }

        // Rook / Queen orthogonal rays
        val enemyRook = if (byWhite) 'R' else 'r'
        val enemyQueen = if (byWhite) 'Q' else 'q'
        for (dir in ORTHO_DIRS) {
            var nr = targetRank + dir[0]
            var nf = targetFile + dir[1]
            while (nr in 0..7 && nf in 0..7) {
                val ch = board[nr * 8 + nf]
                if (ch != '.') {
                    if (ch == enemyRook || ch == enemyQueen) return true
                    break
                }
                nr += dir[0]
                nf += dir[1]
            }
        }

        // Bishop / Queen diagonal rays
        val enemyBishop = if (byWhite) 'B' else 'b'
        for (dir in DIAG_DIRS) {
            var nr = targetRank + dir[0]
            var nf = targetFile + dir[1]
            while (nr in 0..7 && nf in 0..7) {
                val ch = board[nr * 8 + nf]
                if (ch != '.') {
                    if (ch == enemyBishop || ch == enemyQueen) return true
                    break
                }
                nr += dir[0]
                nf += dir[1]
            }
        }
        return false
    }

    fun isInCheck(white: Boolean = whiteToMove): Boolean {
        val kSq = kingSquare(white)
        return kSq >= 0 && isAttackedBy(kSq, !white)
    }

    fun isValid(): Boolean {
        var wk = 0
        var bk = 0
        for (sq in 0 until 64) {
            val ch = board[sq]
            if (ch == 'K') wk++
            else if (ch == 'k') bk++
            else if (ch == 'P' || ch == 'p') {
                val rank = sq shr 3
                if (rank == 0 || rank == 7) return false
            }
        }
        if (wk != 1 || bk != 1) return false
        // Opponent king must not be left in check
        if (isInCheck(!whiteToMove)) return false
        return true
    }

    fun legalMoves(): List<Move> {
        val pseudo = ArrayList<Move>(48)
        for (sq in 0 until 64) {
            val ch = board[sq]
            if (ch == '.') continue
            val isW = ch.isUpperCase()
            if (isW != whiteToMove) continue
            val rank = sq shr 3
            val file = sq and 7
            when (ch.lowercaseChar()) {
                'p' -> {
                    val dir = if (isW) 1 else -1
                    val startRank = if (isW) 1 else 6
                    val promoRank = if (isW) 7 else 0
                    val r1 = rank + dir
                    if (r1 in 0..7) {
                        val fSq = r1 * 8 + file
                        if (board[fSq] == '.') {
                            if (r1 == promoRank) {
                                addPromotions(pseudo, sq, fSq)
                            } else {
                                pseudo.add(Move(sq, fSq))
                                if (rank == startRank) {
                                    val r2 = rank + 2 * dir
                                    val fSq2 = r2 * 8 + file
                                    if (board[fSq2] == '.') {
                                        pseudo.add(Move(sq, fSq2))
                                    }
                                }
                            }
                        }
                        for (df in intArrayOf(-1, 1)) {
                            val nf = file + df
                            if (nf !in 0..7) continue
                            val cSq = r1 * 8 + nf
                            val target = board[cSq]
                            if (target != '.' && target.isUpperCase() != isW) {
                                if (r1 == promoRank) {
                                    addPromotions(pseudo, sq, cSq)
                                } else {
                                    pseudo.add(Move(sq, cSq))
                                }
                            } else if (cSq == epSquare) {
                                pseudo.add(Move(sq, cSq))
                            }
                        }
                    }
                }
                'n' -> {
                    for (d in KNIGHT_DELTAS) {
                        val nr = rank + d[0]
                        val nf = file + d[1]
                        if (nr in 0..7 && nf in 0..7) {
                            val tSq = nr * 8 + nf
                            val target = board[tSq]
                            if (target == '.' || target.isUpperCase() != isW) {
                                pseudo.add(Move(sq, tSq))
                            }
                        }
                    }
                }
                'b' -> addSliding(pseudo, sq, rank, file, isW, DIAG_DIRS)
                'r' -> addSliding(pseudo, sq, rank, file, isW, ORTHO_DIRS)
                'q' -> {
                    addSliding(pseudo, sq, rank, file, isW, DIAG_DIRS)
                    addSliding(pseudo, sq, rank, file, isW, ORTHO_DIRS)
                }
                'k' -> {
                    for (dr in -1..1) {
                        for (df in -1..1) {
                            if (dr == 0 && df == 0) continue
                            val nr = rank + dr
                            val nf = file + df
                            if (nr in 0..7 && nf in 0..7) {
                                val tSq = nr * 8 + nf
                                val target = board[tSq]
                                if (target == '.' || target.isUpperCase() != isW) {
                                    pseudo.add(Move(sq, tSq))
                                }
                            }
                        }
                    }
                    // Castling
                    if (isW && sq == 4) {
                        if ((castlingMask and CASTLE_WK) != 0 &&
                            board[5] == '.' && board[6] == '.' && board[7] == 'R' &&
                            !isAttackedBy(4, false) && !isAttackedBy(5, false) && !isAttackedBy(6, false)
                        ) {
                            pseudo.add(Move(4, 6))
                        }
                        if ((castlingMask and CASTLE_WQ) != 0 &&
                            board[3] == '.' && board[2] == '.' && board[1] == '.' && board[0] == 'R' &&
                            !isAttackedBy(4, false) && !isAttackedBy(3, false) && !isAttackedBy(2, false)
                        ) {
                            pseudo.add(Move(4, 2))
                        }
                    } else if (!isW && sq == 60) {
                        if ((castlingMask and CASTLE_BK) != 0 &&
                            board[61] == '.' && board[62] == '.' && board[63] == 'r' &&
                            !isAttackedBy(60, true) && !isAttackedBy(61, true) && !isAttackedBy(62, true)
                        ) {
                            pseudo.add(Move(60, 62))
                        }
                        if ((castlingMask and CASTLE_BQ) != 0 &&
                            board[59] == '.' && board[58] == '.' && board[57] == '.' && board[56] == 'r' &&
                            !isAttackedBy(60, true) && !isAttackedBy(59, true) && !isAttackedBy(58, true)
                        ) {
                            pseudo.add(Move(60, 58))
                        }
                    }
                }
            }
        }

        val legal = ArrayList<Move>(pseudo.size)
        for (m in pseudo) {
            val next = applyMoveUnchecked(m)
            if (!next.isInCheck(whiteToMove)) {
                legal.add(m)
            }
        }
        return legal
    }

    private fun addPromotions(list: MutableList<Move>, from: Int, to: Int) {
        list.add(Move(from, to, 'q'))
        list.add(Move(from, to, 'r'))
        list.add(Move(from, to, 'b'))
        list.add(Move(from, to, 'n'))
    }

    private fun addSliding(
        list: MutableList<Move>,
        sq: Int,
        rank: Int,
        file: Int,
        isW: Boolean,
        dirs: Array<IntArray>
    ) {
        for (dir in dirs) {
            var nr = rank + dir[0]
            var nf = file + dir[1]
            while (nr in 0..7 && nf in 0..7) {
                val tSq = nr * 8 + nf
                val target = board[tSq]
                if (target == '.') {
                    list.add(Move(sq, tSq))
                } else {
                    if (target.isUpperCase() != isW) {
                        list.add(Move(sq, tSq))
                    }
                    break
                }
                nr += dir[0]
                nf += dir[1]
            }
        }
    }

    fun parseUciMove(uci: String): Move? {
        if (uci.length < 4) return null
        val from = parseSquare(uci.substring(0, 2))
        val to = parseSquare(uci.substring(2, 4))
        if (from < 0 || to < 0) return null
        val promo = if (uci.length >= 5) uci[4].lowercaseChar() else '\u0000'
        val candidate = Move(from, to, promo)
        return legalMoves().firstOrNull { it == candidate }
    }

    fun isLegal(move: Move): Boolean = legalMoves().any { it == move }

    fun isCapture(move: Move): Boolean {
        if (board[move.to] != '.') return true
        val moving = board[move.from]
        return moving.lowercaseChar() == 'p' && move.to == epSquare
    }

    fun givesCheck(move: Move): Boolean = applyMoveUnchecked(move).isInCheck(!whiteToMove)

    fun isCheckmate(): Boolean = isInCheck(whiteToMove) && legalMoves().isEmpty()

    fun isStalemate(): Boolean = !isInCheck(whiteToMove) && legalMoves().isEmpty()

    fun isGameOver(): Boolean = legalMoves().isEmpty()

    fun applyMove(move: Move): ChessPosition = applyMoveUnchecked(move)

    fun applyUci(uci: String): ChessPosition? {
        val m = parseUciMove(uci) ?: return null
        return applyMoveUnchecked(m)
    }

    fun applyMoveUnchecked(move: Move): ChessPosition {
        val nextBoard = board.copyOf()
        val moving = nextBoard[move.from]
        val captured = nextBoard[move.to]
        var nextCastle = castlingMask
        var nextEp = -1

        // En passant capture
        if (moving.lowercaseChar() == 'p' && move.to == epSquare && captured == '.') {
            val capSq = if (whiteToMove) move.to - 8 else move.to + 8
            nextBoard[capSq] = '.'
        }

        // Castling rook move
        if (moving == 'K' && move.from == 4) {
            if (move.to == 6) {
                nextBoard[7] = '.'
                nextBoard[5] = 'R'
            } else if (move.to == 2) {
                nextBoard[0] = '.'
                nextBoard[3] = 'R'
            }
        } else if (moving == 'k' && move.from == 60) {
            if (move.to == 62) {
                nextBoard[63] = '.'
                nextBoard[61] = 'r'
            } else if (move.to == 58) {
                nextBoard[56] = '.'
                nextBoard[59] = 'r'
            }
        }

        // Double pawn push sets epSquare
        if (moving.lowercaseChar() == 'p' && abs(move.to - move.from) == 16) {
            nextEp = (move.from + move.to) ushr 1
        }

        nextBoard[move.from] = '.'
        nextBoard[move.to] = if (move.promotion != '\u0000') {
            if (whiteToMove) move.promotion.uppercaseChar() else move.promotion.lowercaseChar()
        } else {
            moving
        }

        // Update castling rights
        if (moving == 'K') nextCastle = nextCastle and (CASTLE_WK or CASTLE_WQ).inv()
        if (moving == 'k') nextCastle = nextCastle and (CASTLE_BK or CASTLE_BQ).inv()
        if (move.from == 0 || move.to == 0) nextCastle = nextCastle and CASTLE_WQ.inv()
        if (move.from == 7 || move.to == 7) nextCastle = nextCastle and CASTLE_WK.inv()
        if (move.from == 56 || move.to == 56) nextCastle = nextCastle and CASTLE_BQ.inv()
        if (move.from == 63 || move.to == 63) nextCastle = nextCastle and CASTLE_BK.inv()

        val resetClock = moving.lowercaseChar() == 'p' || captured != '.' || (moving.lowercaseChar() == 'p' && move.to == epSquare)
        val nextHalf = if (resetClock) 0 else halfmoveClock + 1
        val nextFull = if (whiteToMove) fullmoveNumber else fullmoveNumber + 1

        return ChessPosition(
            board = nextBoard,
            whiteToMove = !whiteToMove,
            castlingMask = nextCastle,
            epSquare = nextEp,
            halfmoveClock = nextHalf,
            fullmoveNumber = nextFull
        )
    }

    fun toSan(move: Move): String {
        val moving = board[move.from]
        if (moving == '.') return move.uci()
        val kind = moving.lowercaseChar()
        if (kind == 'k' && abs((move.to and 7) - (move.from and 7)) == 2) {
            val base = if ((move.to and 7) == 6) "O-O" else "O-O-O"
            val after = applyMoveUnchecked(move)
            return base + checkSuffix(after)
        }

        val sb = StringBuilder()
        val isCap = isCapture(move)
        if (kind == 'p') {
            if (isCap) {
                sb.append(('a' + (move.from and 7)))
                sb.append('x')
            }
            sb.append(squareName(move.to))
            if (move.promotion != '\u0000') {
                sb.append('=').append(move.promotion.uppercaseChar())
            }
        } else {
            sb.append(kind.uppercaseChar())
            val samePiecePeers = legalMoves().filter {
                it.to == move.to && it.from != move.from && board[it.from] == moving
            }
            if (samePiecePeers.isNotEmpty()) {
                val fromFile = move.from and 7
                val fromRank = move.from shr 3
                val sameFile = samePiecePeers.any { (it.from and 7) == fromFile }
                val sameRank = samePiecePeers.any { (it.from shr 3) == fromRank }
                if (!sameFile) {
                    sb.append(('a' + fromFile))
                } else if (!sameRank) {
                    sb.append(('1' + fromRank))
                } else {
                    sb.append(('a' + fromFile)).append(('1' + fromRank))
                }
            }
            if (isCap) sb.append('x')
            sb.append(squareName(move.to))
        }

        val after = applyMoveUnchecked(move)
        sb.append(checkSuffix(after))
        return sb.toString()
    }

    /**
     * Parses a SAN token (e.g., "Nf3", "O-O", "exd5", "e8=Q+", "Nbd7") against legal moves.
     */
    fun parseSanMove(rawSan: String): Move? {
        var s = rawSan.trim()
            .replace("0-0-0", "O-O-O")
            .replace("0-0", "O-O")
        while (s.isNotEmpty() && s.last() in "+#!?") {
            s = s.dropLast(1)
        }
        if (s.isEmpty()) return null

        val legal = legalMoves()
        if (s == "O-O" || s == "O-O-O") {
            val targetFile = if (s == "O-O") 6 else 2
            return legal.firstOrNull { mv ->
                board[mv.from].lowercaseChar() == 'k' &&
                    abs((mv.to and 7) - (mv.from and 7)) == 2 &&
                    (mv.to and 7) == targetFile
            }
        }

        // Exact UCI fallback if someone passed "e2e4"
        if (s.length in 4..5 && s[0] in 'a'..'h' && s[1] in '1'..'8' && s[2] in 'a'..'h' && s[3] in '1'..'8') {
            parseUciMove(s)?.let { return it }
        }

        var promo = '\u0000'
        val eqIdx = s.indexOf('=')
        if (eqIdx >= 0 && eqIdx + 1 < s.length) {
            promo = s[eqIdx + 1].lowercaseChar()
            s = s.substring(0, eqIdx)
        } else if (s.length >= 3 && s.last().lowercaseChar() in "qrbn" && s[s.length - 2] in '1'..'8') {
            promo = s.last().lowercaseChar()
            s = s.dropLast(1)
        }

        if (s.length < 2) return null
        val pieceKind = if (s[0] in "KQRBN") {
            val k = s[0].lowercaseChar()
            s = s.substring(1)
            k
        } else {
            'p'
        }

        s = s.replace("x", "")
        if (s.length < 2) return null
        val destStr = s.takeLast(2)
        val destSq = parseSquare(destStr)
        if (destSq < 0) return null

        val disambig = s.dropLast(2)
        var reqFile = -1
        var reqRank = -1
        for (ch in disambig) {
            when (ch) {
                in 'a'..'h' -> reqFile = ch - 'a'
                in '1'..'8' -> reqRank = ch - '1'
            }
        }

        return legal.firstOrNull { mv ->
            board[mv.from].lowercaseChar() == pieceKind &&
                mv.to == destSq &&
                mv.promotion == promo &&
                (reqFile < 0 || (mv.from and 7) == reqFile) &&
                (reqRank < 0 || (mv.from shr 3) == reqRank)
        }
    }

    /**
     * Converts a UCI PV list into a compact numbered SAN preview string (e.g. "1. Nf3 Nc6 2. Bb5").
     */
    fun formatPvSan(pvUci: List<String>, maxPlies: Int = 6): String {
        if (pvUci.isEmpty()) return ""
        val sb = StringBuilder()
        var cur = this
        var count = 0
        for (uci in pvUci) {
            if (count >= maxPlies) break
            val mv = cur.parseUciMove(uci) ?: break
            val san = cur.toSan(mv)
            if (sb.isNotEmpty()) sb.append(' ')
            if (cur.whiteToMove) {
                sb.append(cur.fullmoveNumber).append(". ").append(san)
            } else if (count == 0) {
                sb.append(cur.fullmoveNumber).append("... ").append(san)
            } else {
                sb.append(san)
            }
            cur = cur.applyMove(mv)
            count++
        }
        return sb.toString()
    }

    private fun checkSuffix(after: ChessPosition): String {
        if (!after.isInCheck(after.whiteToMove)) return ""
        return if (after.legalMoves().isEmpty()) "#" else "+"
    }

    companion object {
        const val STARTING_FEN = "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1"
        const val STARTING_BOARD_FEN = "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR"

        const val CASTLE_WK = 1
        const val CASTLE_WQ = 2
        const val CASTLE_BK = 4
        const val CASTLE_BQ = 8

        private val KNIGHT_DELTAS = arrayOf(
            intArrayOf(-2, -1), intArrayOf(-2, 1),
            intArrayOf(-1, -2), intArrayOf(-1, 2),
            intArrayOf(1, -2), intArrayOf(1, 2),
            intArrayOf(2, -1), intArrayOf(2, 1)
        )
        private val ORTHO_DIRS = arrayOf(
            intArrayOf(-1, 0), intArrayOf(1, 0), intArrayOf(0, -1), intArrayOf(0, 1)
        )
        private val DIAG_DIRS = arrayOf(
            intArrayOf(-1, -1), intArrayOf(-1, 1), intArrayOf(1, -1), intArrayOf(1, 1)
        )

        fun start(): ChessPosition = fromFen(STARTING_FEN)!!

        fun inferHomeCastlingMask(board: CharArray): Int {
            var mask = 0
            if (board[4] == 'K') {
                if (board[7] == 'R') mask = mask or CASTLE_WK
                if (board[0] == 'R') mask = mask or CASTLE_WQ
            }
            if (board[60] == 'k') {
                if (board[63] == 'r') mask = mask or CASTLE_BK
                if (board[56] == 'r') mask = mask or CASTLE_BQ
            }
            return mask
        }

        fun inferHomeCastlingFen(board: CharArray): String {
            val mask = inferHomeCastlingMask(board)
            if (mask == 0) return "-"
            val sb = StringBuilder(4)
            if ((mask and CASTLE_WK) != 0) sb.append('K')
            if ((mask and CASTLE_WQ) != 0) sb.append('Q')
            if ((mask and CASTLE_BK) != 0) sb.append('k')
            if ((mask and CASTLE_BQ) != 0) sb.append('q')
            return sb.toString()
        }

        fun fromFen(fen: String): ChessPosition? {
            val parts = fen.trim().split(Regex("\\s+"))
            if (parts.isEmpty()) return null
            val board = CharArray(64) { '.' }
            val ranks = parts[0].split('/')
            if (ranks.size != 8) return null
            for (rIdx in 0 until 8) {
                val rank = 7 - rIdx
                var file = 0
                for (ch in ranks[rIdx]) {
                    if (ch in '1'..'8') {
                        file += (ch - '0')
                    } else if (ch in "PNBRQKpnbrqk") {
                        if (file >= 8) return null
                        board[rank * 8 + file] = ch
                        file++
                    } else {
                        return null
                    }
                }
                if (file != 8) return null
            }

            val whiteToMove = if (parts.size >= 2) parts[1] != "b" else true
            var castle = 0
            if (parts.size >= 3 && parts[2] != "-") {
                for (c in parts[2]) {
                    when (c) {
                        'K' -> castle = castle or CASTLE_WK
                        'Q' -> castle = castle or CASTLE_WQ
                        'k' -> castle = castle or CASTLE_BK
                        'q' -> castle = castle or CASTLE_BQ
                    }
                }
            }
            val ep = if (parts.size >= 4 && parts[3] != "-") parseSquare(parts[3]) else -1
            val half = if (parts.size >= 5) parts[4].toIntOrNull() ?: 0 else 0
            val full = if (parts.size >= 6) (parts[5].toIntOrNull() ?: 1).coerceAtLeast(1) else 1

            return ChessPosition(board, whiteToMove, castle, ep, half, full)
        }

        fun squareName(sq: Int): String {
            val file = 'a' + (sq and 7)
            val rank = '1' + (sq shr 3)
            return "$file$rank"
        }

        fun parseSquare(name: String): Int {
            if (name.length != 2) return -1
            val f = name[0] - 'a'
            val r = name[1] - '1'
            if (f !in 0..7 || r !in 0..7) return -1
            return r * 8 + f
        }

        fun visualIndexToSquare(visIdx: Int, orientation: String): Int {
            val vRow = visIdx / 8
            val vCol = visIdx % 8
            return if (orientation == "black") {
                val rank = vRow
                val file = 7 - vCol
                rank * 8 + file
            } else {
                val rank = 7 - vRow
                val file = vCol
                rank * 8 + file
            }
        }

        fun squareToVisualIndex(sq: Int, orientation: String): Int {
            val rank = sq shr 3
            val file = sq and 7
            return if (orientation == "black") {
                rank * 8 + (7 - file)
            } else {
                (7 - rank) * 8 + file
            }
        }

        fun matchesMoveGeometry(piece: Char, from: Int, to: Int): Boolean {
            if (piece == '.' || from !in 0..63 || to !in 0..63 || from == to) return false
            val srcFile = from and 7
            val srcRank = from shr 3
            val dstFile = to and 7
            val dstRank = to shr 3
            val fileDelta = abs(dstFile - srcFile)
            val rankDelta = dstRank - srcRank
            val absRankDelta = abs(rankDelta)
            val isWhite = piece.isUpperCase()

            return when (piece.lowercaseChar()) {
                'p' -> {
                    val dir = if (isWhite) 1 else -1
                    (rankDelta == dir && fileDelta <= 1) || (rankDelta == 2 * dir && fileDelta == 0)
                }
                'n' -> (fileDelta == 1 && absRankDelta == 2) || (fileDelta == 2 && absRankDelta == 1)
                'b' -> fileDelta == absRankDelta && fileDelta > 0
                'r' -> (fileDelta == 0) != (absRankDelta == 0)
                'q' -> (fileDelta == absRankDelta && fileDelta > 0) || ((fileDelta == 0) != (absRankDelta == 0))
                'k' -> maxOf(fileDelta, absRankDelta) == 1 || (fileDelta == 2 && absRankDelta == 0)
                else -> false
            }
        }
    }
}
