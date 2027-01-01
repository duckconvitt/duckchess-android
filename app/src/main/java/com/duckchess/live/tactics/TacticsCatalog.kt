package com.duckchess.live.tactics

import com.duckchess.live.chess.ChessPosition
import java.io.BufferedReader
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets

data class TacticPuzzle(
    val id: String,
    val title: String,
    val category: String,
    val difficulty: String,
    val fen: String,
    val orientation: String,
    val solution: List<String>,
    val hint: String,
    val explanation: String
)

/**
 * Loads the embedded Desktop-parity tactics & general puzzle database (`duckchess_tactics_puzzles.json`)
 * and builds Vietnamese tactical move explanations (`explainTacticMove`) 1:1 with Desktop `tactics_data.py`.
 */
object TacticsCatalog {
    private const val RESOURCE_NAME = "duckchess_tactics_puzzles.json"
    private const val MAX_JSON_DEPTH = 16

    internal fun parseJsonValueForTest(rawJson: String): Any? {
        return SimpleJsonReader(rawJson).readValue()
    }

    internal data class CatalogBundle(
        val categories: List<String>,
        val tacticPuzzles: List<TacticPuzzle>,
        val generalPuzzles: List<TacticPuzzle>
    )

    private val bundle: CatalogBundle by lazy { loadFromResource() }

    val categories: List<String>
        get() = bundle.categories

    val tacticPuzzles: List<TacticPuzzle>
        get() = bundle.tacticPuzzles

    val generalPuzzles: List<TacticPuzzle>
        get() = bundle.generalPuzzles

    fun puzzlesForCategory(category: String): List<TacticPuzzle> {
        if (category.isBlank() || category == "Tất cả chủ đề") {
            return tacticPuzzles
        }
        return tacticPuzzles.filter { it.category == category }
    }

    private fun loadFromResource(): CatalogBundle {
        val stream = TacticsCatalog::class.java.classLoader?.getResourceAsStream(RESOURCE_NAME)
            ?: Thread.currentThread().contextClassLoader?.getResourceAsStream(RESOURCE_NAME)
            ?: return fallbackBundle()

        val rawJson = stream.use { input ->
            BufferedReader(InputStreamReader(input, StandardCharsets.UTF_8)).readText()
        }
        return parseBundleJson(rawJson)
    }

    internal fun parseBundleJson(rawJson: String): CatalogBundle {
        return try {
            val parser = SimpleJsonReader(rawJson)
            val root = parser.readValue() as? Map<*, *> ?: return fallbackBundle()
            val rawCats = root["categories"] as? List<*> ?: emptyList<Any?>()
            val cats = rawCats.mapNotNull { (it as? String)?.trim()?.takeIf { s -> s.isNotEmpty() } }
            val tactics = parsePuzzleList(root["tacticPuzzles"] as? List<*>)
            val generals = parsePuzzleList(root["generalPuzzles"] as? List<*>)
            if (tactics.isEmpty() && generals.isEmpty()) {
                fallbackBundle()
            } else {
                CatalogBundle(
                    categories = if (cats.isEmpty()) listOf("Tất cả chủ đề") else cats,
                    tacticPuzzles = tactics,
                    generalPuzzles = generals
                )
            }
        } catch (_: Throwable) {
            fallbackBundle()
        }
    }

    private fun parsePuzzleList(arr: List<*>?): List<TacticPuzzle> {
        if (arr == null) return emptyList()
        val list = ArrayList<TacticPuzzle>(arr.size)
        for ((i, item) in arr.withIndex()) {
            val obj = item as? Map<*, *> ?: continue
            val solArr = obj["solution"] as? List<*> ?: continue
            val sol = solArr.mapNotNull { (it as? String)?.trim()?.takeIf { s -> s.isNotEmpty() } }
            if (sol.isEmpty()) continue
            val fen = (obj["fen"] as? String)?.trim().orEmpty()
            if (fen.isEmpty()) continue
            list.add(
                TacticPuzzle(
                    id = (obj["id"] as? String)?.takeIf { it.isNotEmpty() } ?: "puzzle_$i",
                    title = (obj["title"] as? String)?.takeIf { it.isNotEmpty() } ?: "Bài tập #${i + 1}",
                    category = (obj["category"] as? String)?.takeIf { it.isNotEmpty() } ?: "Puzzle",
                    difficulty = (obj["difficulty"] as? String)?.takeIf { it.isNotEmpty() } ?: "Cơ bản",
                    fen = fen,
                    orientation = if (obj["orientation"] == "black") "black" else "white",
                    solution = sol,
                    hint = (obj["hint"] as? String)?.takeIf { it.isNotEmpty() } ?: "Tìm nước đi chiến thuật tốt nhất!",
                    explanation = (obj["explanation"] as? String).orEmpty()
                )
            )
        }
        return list
    }

    /**
     * Minimal, zero-dependency RFC-8259 JSON reader so `TacticsCatalog` works identically
     * on Android devices and host JVM unit tests without `org.json` mockable-jar stubs.
     */
    private class SimpleJsonReader(private val src: String) {
        private var pos = 0
        private val len = src.length

        fun readValue(depth: Int = 0): Any? {
            if (depth > MAX_JSON_DEPTH) {
                throw IllegalArgumentException("JSON nesting exceeds MAX_JSON_DEPTH")
            }
            skipWs()
            if (pos >= len) return null
            return when (src[pos]) {
                '{' -> readObject(depth + 1)
                '[' -> readArray(depth + 1)
                '"' -> readString()
                't', 'f' -> readBoolean()
                'n' -> {
                    pos += 4
                    null
                }
                else -> readNumber()
            }
        }

        private fun skipWs() {
            while (pos < len && src[pos].isWhitespace()) pos++
        }

        private fun readObject(depth: Int): Map<String, Any?> {
            if (depth > MAX_JSON_DEPTH) {
                throw IllegalArgumentException("JSON nesting exceeds MAX_JSON_DEPTH")
            }
            val map = LinkedHashMap<String, Any?>()
            pos++ // '{'
            skipWs()
            if (pos < len && src[pos] == '}') {
                pos++
                return map
            }
            while (pos < len) {
                skipWs()
                val key = readString()
                skipWs()
                if (pos < len && src[pos] == ':') pos++
                val value = readValue(depth)
                map[key] = value
                skipWs()
                if (pos < len && src[pos] == ',') {
                    pos++
                } else if (pos < len && src[pos] == '}') {
                    pos++
                    break
                } else {
                    break
                }
            }
            return map
        }

        private fun readArray(depth: Int): List<Any?> {
            if (depth > MAX_JSON_DEPTH) {
                throw IllegalArgumentException("JSON nesting exceeds MAX_JSON_DEPTH")
            }
            val list = ArrayList<Any?>()
            pos++ // '['
            skipWs()
            if (pos < len && src[pos] == ']') {
                pos++
                return list
            }
            while (pos < len) {
                list.add(readValue(depth))
                skipWs()
                if (pos < len && src[pos] == ',') {
                    pos++
                } else if (pos < len && src[pos] == ']') {
                    pos++
                    break
                } else {
                    break
                }
            }
            return list
        }

        private fun readString(): String {
            if (pos < len && src[pos] == '"') pos++
            val sb = StringBuilder()
            while (pos < len) {
                val c = src[pos++]
                if (c == '"') break
                if (c == '\\' && pos < len) {
                    when (val esc = src[pos++]) {
                        '"', '\\', '/' -> sb.append(esc)
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'u' -> {
                            if (pos + 4 <= len) {
                                sb.append(src.substring(pos, pos + 4).toInt(16).toChar())
                                pos += 4
                            }
                        }
                        else -> sb.append(esc)
                    }
                } else {
                    sb.append(c)
                }
            }
            return sb.toString()
        }

        private fun readBoolean(): Boolean {
            return if (src.startsWith("true", pos)) {
                pos += 4
                true
            } else {
                pos += 5
                false
            }
        }

        private fun readNumber(): Number {
            val start = pos
            while (pos < len && src[pos] in "0123456789+-.eE") pos++
            val token = src.substring(start, pos)
            return token.toLongOrNull() ?: token.toDoubleOrNull() ?: 0
        }
    }

    private fun fallbackBundle(): CatalogBundle {
        val sample = TacticPuzzle(
            id = "lichess_yHzk0",
            title = "Đòn đôi #1 · Elo 966 (Lichess)",
            category = "Đòn đôi (Fork)",
            difficulty = "Cơ bản",
            fen = "4r2r/1pp3k1/p5q1/3PppN1/3n4/3P2Q1/PPB3PP/R4RK1 b - - 2 25",
            orientation = "black",
            solution = listOf("d4e2", "g1f2", "e2g3"),
            hint = "Chú ý nước đi của Mã ở ô d4!",
            explanation = "Chuỗi chuẩn (Đòn đôi): Ne2+ Kf2 Nxg3 (Nguồn Lichess #yHzk0)."
        )
        return CatalogBundle(
            categories = listOf("Tất cả chủ đề", "Đòn đôi (Fork)"),
            tacticPuzzles = listOf(sample),
            generalPuzzles = listOf(sample)
        )
    }

    private fun pieceNameVi(ch: Char): String = when (ch.lowercaseChar()) {
        'p' -> "Tốt"
        'n' -> "Mã"
        'b' -> "Tượng"
        'r' -> "Xe"
        'q' -> "Hậu"
        'k' -> "Vua"
        else -> "Quân"
    }

    private fun pieceValue(ch: Char): Int = when (ch.lowercaseChar()) {
        'p' -> 1
        'n', 'b' -> 3
        'r' -> 5
        'q' -> 9
        'k' -> 100
        else -> 0
    }

    fun explainTacticMove(puzzle: TacticPuzzle, stepIndex: Int = 0): String {
        if (stepIndex < 0 || stepIndex >= puzzle.solution.size) {
            return puzzle.explanation
        }
        var pos = ChessPosition.fromFen(puzzle.fen) ?: return puzzle.explanation
        for (i in 0 until stepIndex) {
            val next = pos.applyUci(puzzle.solution[i]) ?: return puzzle.explanation
            pos = next
        }
        val move = pos.parseUciMove(puzzle.solution[stepIndex]) ?: return puzzle.explanation
        val san = pos.toSan(move)
        val moverChar = pos.pieceAt(move.from)
        val moverName = pieceNameVi(moverChar)
        val toSqName = ChessPosition.squareName(move.to)

        val directTarget = pos.pieceAt(move.to)
        val capturedName: String? = when {
            directTarget != '.' -> pieceNameVi(directTarget)
            pos.isCapture(move) -> "Tốt"
            else -> null
        }

        val after = pos.applyMove(move)
        val reasons = ArrayList<String>(4)
        if (capturedName != null) {
            reasons.add("ăn $capturedName tại $toSqName")
        } else {
            reasons.add("đưa $moverName tới $toSqName")
        }
        if (move.promotion != '\u0000') {
            reasons.add("phong cấp ${pieceNameVi(move.promotion)}")
        }

        if (after.isCheckmate()) {
            reasons.add("chiếu hết ngay lập tức vì Vua đối thủ không còn ô thoát")
        } else {
            if (after.isInCheck()) {
                reasons.add("chiếu Vua buộc đối thủ phải xử lý")
            }

            // Detect fork / multi-target threat from the moved square
            val moverIsWhite = moverChar.isUpperCase()
            val attackedTargets = ArrayList<String>()
            for (sq in 0 until 64) {
                val target = after.pieceAt(sq)
                if (target == '.' || target.isUpperCase() == moverIsWhite) continue
                if (after.matchesMoveGeometry(after.pieceAt(move.to), move.to, sq)) {
                    val undefended = !after.isAttackedBy(sq, after.whiteToMove)
                    if (pieceValue(target) >= 3 || undefended) {
                        attackedTargets.add("${pieceNameVi(target)} ${ChessPosition.squareName(sq)}")
                    }
                }
            }
            if (attackedTargets.size >= 2) {
                reasons.add("tấn công cùng lúc ${attackedTargets[0]} và ${attackedTargets[1]}")
            }

            val catHint = when (puzzle.category) {
                "Đòn đôi (Fork)" -> "tạo đòn đôi khiến đối thủ chỉ cứu được một quân"
                "Ghim quân (Pin)" -> "khai thác quân bị ghim không thể di chuyển"
                "Xiên quân (Skewer)" -> "xiên quân đứng sau khi quân phía trước buộc phải né"
                "Chiếu mở (Discovered)" -> "mở đường cho quân phía sau tung đòn bất ngờ"
                "Đánh lạc hướng (Deflection)" -> "kéo quân phòng thủ rời khỏi vị trí then chốt"
                "Chiếu hết kinh điển (Mate)" -> "khép kín mọi đường thoát của Vua đối thủ"
                "Hy sinh phá thành (Sacrifice)" -> "hy sinh có tính toán để phá vỡ hệ thống phòng thủ"
                "Tàn cuộc chiến thuật (Endgame)" -> "tạo lợi thế quyết định trong tàn cuộc"
                "Puzzle" -> "giành ưu thế chiến thuật quyết định"
                else -> null
            }
            if (catHint != null) {
                reasons.add(catHint)
            }
        }
        return "Vì sao đi $san: " + reasons.joinToString(", ") + "."
    }
}
