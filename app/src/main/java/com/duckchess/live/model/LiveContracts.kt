package com.duckchess.live.model

import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.exp

enum class MoveCategory(val wireName: String) {
    BRILLIANT("brilliant"),
    BEST("best"),
    GOOD("good"),
    PREMOVE("premove");
}

enum class PlayedMoveQuality(
    val viLabel: String,
    val badge: String,
    val colorHex: String
) {
    BOOK("Sách khai cuộc", "📖", "#9AB37E"),
    BRILLIANT("Thiên tài", "!!", "#26C2A3"),
    GREAT("Xuất sắc", "!", "#5C8BB0"),
    BEST("Tốt nhất", "★", "#81B64C"),
    EXCELLENT("Rất tốt", "✓", "#96BC4B"),
    GOOD("Khá", "✓", "#A5B09B"),
    INACCURACY("Thiếu chính xác", "?!", "#F7C631"),
    MISTAKE("Sai lầm", "?", "#E6912C"),
    BLUNDER("Blunder", "??", "#FA412D");

    fun isError(): Boolean = this == INACCURACY || this == MISTAKE || this == BLUNDER
}

enum class EvalType {
    CP,
    MATE
}

/**
 * Score is always normalized from White's point of view (+ favors White, - favors Black).
 */
data class EvalScore(
    val type: EvalType,
    val value: Int
) {
    fun formatText(): String {
        return if (type == EvalType.MATE) {
            if (value >= 0) "M${kotlin.math.abs(value)}" else "-M${kotlin.math.abs(value)}"
        } else {
            val pawns = value / 100.0
            if (value >= 0) String.format(java.util.Locale.US, "+%.1f", pawns)
            else String.format(java.util.Locale.US, "%.1f", pawns)
        }
    }

    fun whiteFraction(): Float {
        if (type == EvalType.MATE) {
            return if (value >= 0) 0.98f else 0.02f
        }
        val clamped = value.coerceIn(-1000, 1000).toDouble()
        return (1.0 / (1.0 + exp(-clamped / 250.0))).toFloat().coerceIn(0.02f, 0.98f)
    }

    fun whitePercent(): Int = (whiteFraction() * 100f).toInt().coerceIn(2, 98)

    /**
     * Lichess-calibrated expected winning percentage for White (0..100).
     */
    fun whiteWinPercent(): Double {
        if (type == EvalType.MATE) {
            return if (value >= 0) 100.0 else 0.0
        }
        val clamped = value.coerceIn(-1500, 1500).toDouble()
        return 50.0 + 50.0 * (2.0 / (1.0 + exp(-0.00368208 * clamped)) - 1.0)
    }

    fun winPercentFor(white: Boolean): Double {
        val w = whiteWinPercent()
        return if (white) w else (100.0 - w)
    }
}

data class MoveSuggestion(
    val move: String,
    val san: String,
    val category: MoveCategory,
    val evaluation: EvalScore? = null,
    val depth: Int = 0,
    val lossCp: Int = 0,
    val reason: String? = null,
    val pvUci: List<String> = emptyList(),
    val pvSan: String = ""
)

data class EngineLine(
    val rank: Int,
    val move: String,
    val san: String,
    val evaluation: EvalScore?,
    val depth: Int,
    val pv: List<String>,
    val pvSan: String = ""
)

data class MoveRecord(
    val ply: Int,
    val moveNumber: Int,
    val whiteMoved: Boolean,
    val uci: String,
    val san: String,
    val fenBefore: String,
    val fenAfter: String,
    val evalBefore: EvalScore? = null,
    val evalAfter: EvalScore? = null,
    val quality: PlayedMoveQuality? = null,
    val cpLoss: Int = 0
)

data class AnalysisSnapshot(
    val fen: String,
    val bestMove: String?,
    val bestSan: String?,
    val evaluation: EvalScore?,
    val depth: Int,
    val suggestions: List<MoveSuggestion>,
    val isPremove: Boolean = false,
    val pvLines: List<EngineLine> = emptyList(),
    val engineBackend: String = "Stockfish"
)

data class NormalizedRect(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
) {
    fun width(): Float = (right - left).coerceAtLeast(0f)
    fun height(): Float = (bottom - top).coerceAtLeast(0f)
}

enum class WittyMood(val tag: String, val accentHex: String, val bgHex: String) {
    HYPE("👽 ALIEN HYPE", "#26C2A3", "#102822"),
    WINNING("🛸 ÁP ĐẢO", "#D9FF61", "#1E2912"),
    ROAST("💀 TOANG RỒI", "#FA412D", "#331515"),
    WARNING("😬 CẨN THẬN", "#F7C631", "#2B2412"),
    ANALYZE("🧠 NHẬN XÉT", "#9AB37E", "#182014");
}

data class WittyComment(
    val mood: WittyMood,
    val headline: String,
    val message: String
)

data class LiveSettings(
    val elo: Int? = null, // null = Max strength, else 1320..3190
    val movetimeMs: Int = 400,
    val moveCount: Int = 3,
    val whiteOpeningKey: String = "",
    val blackOpeningKey: String = "",
    val arrowOpacityPercent: Int = 88,
    val showOverlayArrows: Boolean = true,
    val showOverlayEvalBar: Boolean = true,
    val showReplyArrow: Boolean = true,
    val showBlunderAlerts: Boolean = true,
    val showWittyCommentary: Boolean = true,
    val inAppChessUrl: String = "https://www.chess.com/play/online"
)

data class LiveStatusSnapshot(
    val serviceRunning: Boolean = false,
    val hasProjection: Boolean = false,
    val inAppModeActive: Boolean = false,
    val isProtectedBlackFrame: Boolean = false,
    val fen: String = "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1",
    val boardFen: String = "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR",
    val startingFen: String = "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1",
    val orientation: String = "white",
    val whiteToMove: Boolean = true,
    val fullmoveNumber: Int = 1,
    val lastMoveUci: String? = null,
    val lastMoveSan: String? = null,
    val lastMoveQuality: PlayedMoveQuality? = null,
    val lastMoveCpLoss: Int = 0,
    val checkSquare: String? = null,
    val statusMessage: String = "Mở Web Cờ trong app hoặc bật Khung nổi để phân tích trực tiếp",
    val alertMessage: String? = null,
    val wittyComment: WittyComment? = WittyComment(
        mood = WittyMood.ANALYZE,
        headline = "👽 Witty_Alien sẵn sàng!",
        message = "Mở bàn cờ hoặc dán FEN/PGN để tôi soi thế cờ & gợi ý thí quân chuẩn Alien Gambit!"
    ),
    val analysis: AnalysisSnapshot? = null,
    val moveHistory: List<MoveRecord> = emptyList(),
    val whiteAccuracy: Int? = null,
    val blackAccuracy: Int? = null,
    val learnedThemeCount: Int = 0,
    val boardNormRect: NormalizedRect? = null
)

interface LiveStateListener {
    fun onStateChanged(snapshot: LiveStatusSnapshot)
}

object LiveStateRepository {
    @Volatile
    var current: LiveStatusSnapshot = LiveStatusSnapshot()
        private set

    @Volatile
    var isMainActivityVisible: Boolean = false
        private set

    @Volatile
    var onMainActivityVisibilityChanged: ((Boolean) -> Unit)? = null

    private val listeners = CopyOnWriteArrayList<LiveStateListener>()

    fun setMainActivityVisible(visible: Boolean) {
        if (isMainActivityVisible != visible) {
            isMainActivityVisible = visible
            onMainActivityVisibilityChanged?.invoke(visible)
        }
    }

    fun addListener(listener: LiveStateListener) {
        listeners.addIfAbsent(listener)
        listener.onStateChanged(current)
    }

    fun removeListener(listener: LiveStateListener) {
        listeners.remove(listener)
    }

    fun update(transform: (LiveStatusSnapshot) -> LiveStatusSnapshot) {
        val next = transform(current)
        current = next
        for (listener in listeners) {
            listener.onStateChanged(next)
        }
    }
}
