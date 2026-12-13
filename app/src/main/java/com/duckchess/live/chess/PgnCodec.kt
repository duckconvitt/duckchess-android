package com.duckchess.live.chess

import com.duckchess.live.model.MoveRecord
import com.duckchess.live.model.PlayedMoveQuality
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object PgnCodec {
    data class ParsedGame(
        val startingFen: String,
        val finalPosition: ChessPosition,
        val moves: List<MoveRecord>,
        val whiteName: String = "White",
        val blackName: String = "Black",
        val result: String = "*"
    )

    fun parseFenOrPgn(rawInput: String): ParsedGame? {
        val text = rawInput.trim()
        if (text.isEmpty()) return null

        // 1. Try direct FEN first (full 4-6 field FEN or board-only placement)
        if (!text.startsWith("[") && text.lines().size == 1 && text.count { it == '/' } == 7) {
            val parts = text.split(Regex("\\s+"))
            if (parts.size in 1..6) {
                val candidateFen = if (parts.size == 1) "$text w KQkq - 0 1" else text
                val fenPos = ChessPosition.fromFen(candidateFen)
                if (fenPos != null && fenPos.isValid()) {
                    return ParsedGame(
                        startingFen = fenPos.toFen(),
                        finalPosition = fenPos,
                        moves = emptyList()
                    )
                }
            }
        }

        // 2. Parse PGN headers + movetext
        val headers = LinkedHashMap<String, String>()
        val moveTextBuilder = StringBuilder()
        val tagRegex = Regex("""^\s*\[([A-Za-z0-9_]+)\s+"(.*)"\]\s*$""")
        for (line in text.lines()) {
            val match = tagRegex.matchEntire(line)
            if (match != null) {
                headers[match.groupValues[1]] = match.groupValues[2]
            } else {
                moveTextBuilder.append(' ').append(line)
            }
        }

        val startFen = headers["FEN"]?.takeIf { it.isNotBlank() } ?: ChessPosition.STARTING_FEN
        var cur = ChessPosition.fromFen(startFen) ?: return null
        if (!cur.isValid()) return null

        val tokens = tokenizeMoveText(moveTextBuilder.toString())
        val records = ArrayList<MoveRecord>()
        var ply = 0

        for (tok in tokens) {
            if (tok in RESULT_TOKENS) break
            // Skip move numbers like "1.", "12...", "..."
            if (tok.all { it.isDigit() || it == '.' }) continue
            // Skip NAG tokens like "$1"
            if (tok.startsWith("$")) continue

            val mv = cur.parseSanMove(tok) ?: return null
            val san = cur.toSan(mv)
            val beforeFen = cur.toFen()
            val whiteMoved = cur.whiteToMove
            val moveNo = cur.fullmoveNumber
            val next = cur.applyMove(mv)
            ply++
            records.add(
                MoveRecord(
                    ply = ply,
                    moveNumber = moveNo,
                    whiteMoved = whiteMoved,
                    uci = mv.uci(),
                    san = san,
                    fenBefore = beforeFen,
                    fenAfter = next.toFen()
                )
            )
            cur = next
        }

        if (records.isEmpty() && headers["FEN"].isNullOrBlank()) {
            return null
        }

        return ParsedGame(
            startingFen = startFen,
            finalPosition = cur,
            moves = records,
            whiteName = headers["White"] ?: "White",
            blackName = headers["Black"] ?: "Black",
            result = headers["Result"] ?: "*"
        )
    }

    fun exportPgn(
        startingFen: String,
        moves: List<MoveRecord>,
        includeEvalComments: Boolean = true,
        whiteName: String = "White",
        blackName: String = "Black",
        result: String = "*"
    ): String {
        val dateStr = SimpleDateFormat("yyyy.MM.dd", Locale.US).format(Date())
        val sb = StringBuilder()
        sb.append("[Event \"duckchess Live Analysis\"]\n")
        sb.append("[Site \"Android\"]\n")
        sb.append("[Date \"$dateStr\"]\n")
        sb.append("[White \"$whiteName\"]\n")
        sb.append("[Black \"$blackName\"]\n")
        sb.append("[Result \"$result\"]\n")
        if (startingFen != ChessPosition.STARTING_FEN) {
            sb.append("[SetUp \"1\"]\n")
            sb.append("[FEN \"$startingFen\"]\n")
        }
        sb.append('\n')

        var needBlackNumber = true
        for ((idx, rec) in moves.withIndex()) {
            if (idx > 0) sb.append(' ')
            if (rec.whiteMoved) {
                sb.append(rec.moveNumber).append(". ")
                needBlackNumber = false
            } else if (needBlackNumber) {
                sb.append(rec.moveNumber).append("... ")
                needBlackNumber = false
            }
            sb.append(rec.san)
            val nag = when (rec.quality) {
                PlayedMoveQuality.BRILLIANT -> "!!"
                PlayedMoveQuality.GREAT -> "!"
                PlayedMoveQuality.INACCURACY -> "?!"
                PlayedMoveQuality.MISTAKE -> "?"
                PlayedMoveQuality.BLUNDER -> "??"
                else -> ""
            }
            if (nag.isNotEmpty()) sb.append(nag)
            if (includeEvalComments && rec.evalAfter != null) {
                sb.append(" { ").append(rec.evalAfter.formatText()).append(" }")
            }
        }
        if (moves.isNotEmpty()) sb.append(' ')
        sb.append(result)
        return sb.toString()
    }

    private fun tokenizeMoveText(raw: String): List<String> {
        val cleaned = StringBuilder(raw.length)
        var i = 0
        var parenDepth = 0
        while (i < raw.length) {
            val c = raw[i]
            when {
                c == '{' -> {
                    while (i < raw.length && raw[i] != '}') i++
                }
                c == ';' -> {
                    while (i < raw.length && raw[i] != '\n' && raw[i] != '\r') i++
                }
                c == '(' -> parenDepth++
                c == ')' -> if (parenDepth > 0) parenDepth--
                parenDepth == 0 -> cleaned.append(c)
            }
            i++
        }

        val out = ArrayList<String>()
        for (rawTok in cleaned.toString().split(Regex("\\s+"))) {
            val tok = rawTok.trim()
            if (tok.isEmpty()) continue
            // Handle attached move numbers like "1.e4" or "12...Nf6"
            val dotIdx = tok.lastIndexOf('.')
            if (dotIdx >= 0 && dotIdx < tok.length - 1 && tok.substring(0, dotIdx + 1).all { it.isDigit() || it == '.' }) {
                out.add(tok.substring(dotIdx + 1))
            } else {
                out.add(tok)
            }
        }
        return out
    }

    private val RESULT_TOKENS = setOf("1-0", "0-1", "1/2-1/2", "*")
}
