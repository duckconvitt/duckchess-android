package com.duckchess.live.engine

import com.duckchess.live.chess.ChessPosition
import com.duckchess.live.model.AnalysisSnapshot
import com.duckchess.live.model.EvalScore
import com.duckchess.live.model.EvalType
import com.duckchess.live.model.MoveCategory
import com.duckchess.live.model.MoveRecord
import com.duckchess.live.model.PlayedMoveQuality
import com.duckchess.live.model.WittyComment
import com.duckchess.live.model.WittyMood
import java.util.Locale
import kotlin.math.abs

/**
 * Generates live Witty_Alien persona commentary & board reviews based on
 * position phase, engine evaluation, move quality, and Alien Gambit tactics.
 */
object WittyCommentator {
    fun comment(
        pos: ChessPosition,
        orientation: String,
        analysis: AnalysisSnapshot?,
        lastMove: MoveRecord? = null
    ): WittyComment {
        val playerIsWhite = orientation != "black"
        val isPlayerTurn = pos.whiteToMove == playerIsWhite
        val eval = analysis?.evaluation
        val bestMove = analysis?.bestSan ?: analysis?.bestMove
        val topSuggestion = analysis?.suggestions?.firstOrNull()
        val playerScoreCp = MoveQualityClassifier.scoreForPerspective(playerIsWhite, eval)
        val evalTxt = eval?.formatText() ?: "0.0"

        // 1. Game over states
        if (pos.legalMoves().isEmpty()) {
            return if (pos.isInCheck()) {
                val playerWon = pos.whiteToMove != playerIsWhite
                if (playerWon) {
                    WittyComment(
                        mood = WittyMood.HYPE,
                        headline = "👽 CHIẾU HẾT! GG EZ!",
                        message = "Tàu vũ trụ hạ cánh thành công — đối thủ không còn đường chạy!"
                    )
                } else {
                    WittyComment(
                        mood = WittyMood.ROAST,
                        headline = "💀 Bị chiếu hết mất rồi!",
                        message = "Trận này hơi căng, tua lại nước sai bằng thanh lịch sử để rút kinh nghiệm nhé!"
                    )
                }
            } else {
                WittyComment(
                    mood = WittyMood.WARNING,
                    headline = "🤝 Hòa cờ (Stalemate)!",
                    message = "Hết nước đi hợp lệ rồi — nhớ kiểm tra kỹ trước khi siết vòng vây ở tàn cuộc!"
                )
            }
        }

        // 2. Alien Gambit or Sacrificial Brilliant suggestion on player's turn
        if (isPlayerTurn && topSuggestion != null) {
            val reason = topSuggestion.reason.orEmpty()
            val moveSan = topSuggestion.san.ifEmpty { topSuggestion.move }
            if (reason.contains("Alien Gambit", ignoreCase = true)) {
                return WittyComment(
                    mood = WittyMood.HYPE,
                    headline = "🛸 ALIEN GAMBIT KÍCH HOẠT!!",
                    message = "Đúng giáo án! Mạnh dạn thí quân với $moveSan — đừng cho đối thủ thở!"
                )
            }
            if (topSuggestion.category == MoveCategory.BRILLIANT) {
                return WittyComment(
                    mood = WittyMood.HYPE,
                    headline = "👽 NƯỚC THIÊN TÀI ($moveSan!!)",
                    message = "$reason · Đánh $moveSan ngay, đánh giá $evalTxt!"
                )
            }
        }

        // 3. Forced Mate detection
        if (eval != null && eval.type == EvalType.MATE) {
            val mateIn = abs(eval.value)
            val mateForPlayer = (eval.value > 0) == playerIsWhite
            return if (mateForPlayer) {
                val hint = if (isPlayerTurn && !bestMove.isNullOrBlank()) " Đi ngay $bestMove!" else ""
                WittyComment(
                    mood = WittyMood.HYPE,
                    headline = "🚀 CHIẾU HẾT TRONG $mateIn NƯỚC!",
                    message = "Đích thị sát cục từ hành tinh khác!$hint"
                )
            } else {
                val hint = if (isPlayerTurn && !bestMove.isNullOrBlank()) " Bắt buộc chống đỡ bằng $bestMove." else ""
                WittyComment(
                    mood = WittyMood.ROAST,
                    headline = "🆘 ĐỊCH CÓ CHIẾU HẾT TRONG $mateIn NƯỚC!",
                    message = "Nguy hiểm cực độ!$hint"
                )
            }
        }

        // 4. React to the latest graded move (Blunders, Mistakes, Brilliants, Greats)
        if (lastMove != null && lastMove.quality != null) {
            val moverIsPlayer = lastMove.whiteMoved == playerIsWhite
            val lossStr = String.format(Locale.US, "%.1f", lastMove.cpLoss / 100.0)
            val bestTip = if (isPlayerTurn && !bestMove.isNullOrBlank()) " Gợi ý trừng phạt: $bestMove." else ""

            when (lastMove.quality) {
                PlayedMoveQuality.BLUNDER -> {
                    return if (!moverIsPlayer) {
                        WittyComment(
                            mood = WittyMood.WINNING,
                            headline = "👽 HAHAHA! ĐỐI THỦ TỰ HỦY (${lastMove.san}??)",
                            message = "Quà tặng từ trên trời rơi xuống (-$lossStr)!$bestTip"
                        )
                    } else {
                        WittyComment(
                            mood = WittyMood.ROAST,
                            headline = "💀 ÔI BRO ƠI! ${lastMove.san}?? LÀ BLUNDER!",
                            message = "Mất toi $lossStr điểm rồi — nhớ soi kỹ ô bị tấn công trước khi thả quân!"
                        )
                    }
                }
                PlayedMoveQuality.MISTAKE -> {
                    return if (!moverIsPlayer) {
                        WittyComment(
                            mood = WittyMood.WINNING,
                            headline = "🛸 Đối thủ mắc sai lầm (${lastMove.san}?)",
                            message = "Hở sườn rồi (-$lossStr)!$bestTip"
                        )
                    } else {
                        WittyComment(
                            mood = WittyMood.WARNING,
                            headline = "😬 Nước ${lastMove.san}? hơi run tay!",
                            message = "Mất $lossStr điểm ưu thế — cố giữ chắc cấu trúc ở các nước sau nhé."
                        )
                    }
                }
                PlayedMoveQuality.INACCURACY -> {
                    if (!moverIsPlayer) {
                        return WittyComment(
                            mood = WittyMood.ANALYZE,
                            headline = "👀 Đối thủ hơi chệch nhịp (${lastMove.san}?!)",
                            message = "Cơ hội chiếm trung tâm!$bestTip"
                        )
                    }
                }
                PlayedMoveQuality.BRILLIANT -> {
                    return WittyComment(
                        mood = WittyMood.HYPE,
                        headline = if (moverIsPlayer) "🔥 ĐỈNH CỦA CHÓP! ${lastMove.san}!!" else "😱 Đối thủ tung đòn ${lastMove.san}!!",
                        message = if (moverIsPlayer) "Pha thí quân chuẩn thương hiệu Witty_Alien!" else "Cẩn thận đòn thí chiến thuật, tính kỹ trước khi ăn!"
                    )
                }
                PlayedMoveQuality.GREAT -> {
                    if (moverIsPlayer) {
                        return WittyComment(
                            mood = WittyMood.HYPE,
                            headline = "⚡ Nước xuất sắc (${lastMove.san}!)!",
                            message = "Tìm đúng nước duy nhất giữ mạch tấn công — quá bén!"
                        )
                    }
                }
                else -> Unit
            }
        }

        // 5. Premove ready on opponent's turn
        if (!isPlayerTurn && analysis?.isPremove == true) {
            val pre = topSuggestion?.reason ?: "Premove sẵn sàng"
            return WittyComment(
                mood = WittyMood.HYPE,
                headline = "⚡ Premove đã lên nòng!",
                message = pre
            )
        }

        // 6. Positional & Phase-aware Board Review
        val totalPieces = java.lang.Long.bitCount(pos.occupiedBitboard)
        val inCheck = pos.isInCheck(pos.whiteToMove)
        if (inCheck && isPlayerTurn) {
            val evade = bestMove ?: "nước đỡ chiếu"
            return WittyComment(
                mood = WittyMood.WARNING,
                headline = "⚠ ĐANG BỊ CHIẾU TƯỚNG!",
                message = "Thoát chiếu ngay bằng $evade, kiểm tra xem có thể phản chiếu lại không."
            )
        }

        val matDiff = materialBalanceFor(pos, playerIsWhite)
        val moveHint = if (isPlayerTurn && !bestMove.isNullOrBlank()) " · Thử $bestMove" else ""

        return when {
            playerScoreCp != null && playerScoreCp >= 400 -> WittyComment(
                mood = WittyMood.WINNING,
                headline = "🛸 Áp đảo hoàn toàn ($evalTxt)!",
                message = "Ưu thế quá lớn$moveHint — đổi bớt quân mạnh của địch để kết liễu an toàn."
            )
            playerScoreCp != null && playerScoreCp >= 140 -> WittyComment(
                mood = WittyMood.WINNING,
                headline = "👽 Thế trận rất sáng ($evalTxt)",
                message = if (matDiff > 0) "Đang lời chất ($evalTxt)$moveHint, tiếp tục siết chặt không gian."
                else "Thế quân chủ động hơn hẳn$moveHint — đừng vội đổi quân nếu địch đang bí."
            )
            playerScoreCp != null && playerScoreCp <= -350 -> WittyComment(
                mood = WittyMood.ROAST,
                headline = "🚨 Thế cờ đang báo động ($evalTxt)",
                message = "Đang lép nặng — đừng đầu hàng sớm! Tạo thế phức tạp và bẫy chiến thuật$moveHint."
            )
            playerScoreCp != null && playerScoreCp <= -130 -> WittyComment(
                mood = WittyMood.WARNING,
                headline = "⚡ Hơi bất lợi ($evalTxt)",
                message = "Giữ chặt các ô yếu và tìm cơ hội phản công vào vua địch$moveHint."
            )
            totalPieces <= 10 -> WittyComment(
                mood = WittyMood.ANALYZE,
                headline = "🏁 Vào tàn cuộc ($evalTxt)",
                message = "Ít quân rồi — kích hoạt Vua lên trung tâm và đẩy tốt thông$moveHint!"
            )
            pos.fullmoveNumber <= 6 -> WittyComment(
                mood = WittyMood.ANALYZE,
                headline = "📖 Khai cuộc ($evalTxt)",
                message = "Phát triển Mã Tượng, chiếm trung tâm và chuẩn bị nhập thành an toàn$moveHint."
            )
            else -> WittyComment(
                mood = WittyMood.ANALYZE,
                headline = "🧠 Trung cuộc cân não ($evalTxt)",
                message = if (isPlayerTurn) "Tới lượt bạn! Soi các quân chưa bảo vệ và tính kỹ trước khi đi$moveHint."
                else "Đang chờ đối thủ — quan sát trước các ô chiến thuật có thể phản đòn."
            )
        }
    }

    private fun materialBalanceFor(pos: ChessPosition, white: Boolean): Int {
        var score = 0
        for (sq in 0 until 64) {
            val ch = pos.board[sq]
            if (ch == '.') continue
            val v = when (ch.lowercaseChar()) {
                'p' -> 1
                'n', 'b' -> 3
                'r' -> 5
                'q' -> 9
                else -> 0
            }
            score += if (ch.isUpperCase()) v else -v
        }
        return if (white) score else -score
    }
}
