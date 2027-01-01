package com.duckchess.live.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.AlertDialog
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.AttributeSet
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.LinearLayout
import android.widget.TextView
import com.duckchess.live.chess.ChessPosition
import com.duckchess.live.model.EvalScore
import com.duckchess.live.model.MoveCategory
import com.duckchess.live.model.MoveSuggestion
import com.duckchess.live.overlay.PieceVectorRenderer
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Desktop-parity Interactive Vector Chessboard + Vertical EvalBar for Android:
 * - Supports non-interactive mirror mode AND full touch-interactive play (tap-to-move + lifted drag-and-drop)
 * - Legal move dots & capture rings, Premove red highlight & premove targets, promotion picker dialog
 * - Stockfish suggestion arrows (`!!`, `★`, `✓`, `Premove`, `=Q/=N/=R/=B` badges)
 * - Built-in animated Solved Checkmark badge & Puzzle Title banner matching Desktop `TacticsTab`.
 */
class InteractiveChessBoardView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    var showEvalBar: Boolean = true
        set(value) {
            if (field != value) {
                field = value
                requestLayout()
                invalidate()
            }
        }

    var interactive: Boolean = false
        set(value) {
            field = value
            if (!value) {
                clearSelectionState()
            }
            invalidate()
        }

    /**
     * Optional callback when user attempts a move `(fromSquare, toSquare, promotionCharOrNullChar)`.
     * `promotion` is `'q'`, `'r'`, `'b'`, `'n'`, or `'\u0000'`.
     */
    var onMoveAttempted: ((fromSq: Int, toSq: Int, promotion: Char) -> Unit)? = null

    /**
     * Optional callback to query legal target squares (`0..63`) for `fromSq` during normal turn.
     */
    var legalTargetsProvider: ((fromSq: Int) -> Set<Int>)? = null

    /**
     * Optional callback to check if `sq` holds a piece the user is currently allowed to select/drag.
     */
    var canSelectSquareProvider: ((sq: Int) -> Boolean)? = null

    /**
     * Optional callback to determine whether `(fromSq, toSq)` requires a promotion choice dialog.
     */
    var requiresPromotionProvider: ((fromSq: Int, toSq: Int) -> Boolean)? = null

    /**
     * Optional callback invoked when user taps empty area / cancels premove.
     */
    var onEmptyOrCancelTapped: (() -> Unit)? = null

    private val lightColor = Color.parseColor("#ECEED1")
    private val darkColor = Color.parseColor("#779556")
    private val selectedTint = Color.argb(165, 186, 202, 43)
    private val lastMoveTint = Color.argb(130, 246, 246, 105)
    private val checkColor = Color.argb(175, 235, 64, 52)
    private val premoveTintFrom = Color.argb(120, 246, 68, 78)
    private val premoveTintTo = Color.argb(160, 246, 68, 78)
    private val hintSquareTint = Color.argb(150, 56, 189, 248)

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val coordPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        isFakeBoldText = true
    }
    private val evalTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = dp(9.2f)
        isFakeBoldText = true
        textAlign = Paint.Align.CENTER
    }
    private val badgeStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val promoTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        isFakeBoldText = true
    }
    private val bannerTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        isFakeBoldText = true
    }

    private var board: CharArray = ChessPosition.start().board
    private var orientation: String = "white"
    private var lastMoveUci: String? = null
    private var checkSquare: String? = null
    private var premoveSquares: Pair<Int, Int>? = null
    private var hintSquare: Int = -1
    private var suggestions: List<MoveSuggestion> = emptyList()
    private var evaluation: EvalScore? = null

    private var selectedSquare: Int = -1
    private var targetSquares: Set<Int> = emptySet()
    private var draggingFromSquare: Int = -1
    private var isDraggingPiece: Boolean = false
    private var touchDownX: Float = 0f
    private var touchDownY: Float = 0f
    private var dragX: Float = 0f
    private var dragY: Float = 0f
    private var downWasAlreadySelected: Boolean = false
    private val touchSlop: Float = ViewConfiguration.get(context).scaledTouchSlop.toFloat()

    // Cached board geometry from last draw/measure
    private var boardLeft: Float = 0f
    private var boardTop: Float = 0f
    private var boardSide: Float = 0f

    // Solved checkmark animation state
    private var solvedAnimScale: Float = 0.4f
    private var solvedAnimAlpha: Float = 0f
    private var solvedAnimator: ValueAnimator? = null

    // Puzzle title banner animation state
    private var bannerTitle: String = ""
    private var bannerColor: Int = Color.parseColor("#F2F4EB")
    private var bannerScale: Float = 0.75f
    private var bannerAlpha: Float = 0f
    private var bannerAnimator: ValueAnimator? = null

    var maxHeightFractionOfScreen: Float = 0.44f

    fun renderState(
        boardFen: String,
        orientation: String,
        lastMoveUci: String? = null,
        checkSquare: String? = null,
        suggestions: List<MoveSuggestion> = emptyList(),
        evaluation: EvalScore? = null,
        premoveUci: Pair<String, String>? = null,
        hintHighlightSquare: Int = -1
    ) {
        val pos = ChessPosition.fromFen("$boardFen w - - 0 1")
        if (pos != null) {
            this.board = pos.board
        }
        val nextOri = if (orientation == "black") "black" else "white"
        if (this.orientation != nextOri) {
            clearSelectionState()
        }
        this.orientation = nextOri
        this.lastMoveUci = lastMoveUci
        this.checkSquare = checkSquare
        this.suggestions = suggestions
        this.evaluation = evaluation
        this.hintSquare = hintHighlightSquare
        this.premoveSquares = premoveUci?.let { (f, t) ->
            val fs = ChessPosition.parseSquare(f)
            val ts = ChessPosition.parseSquare(t)
            if (fs >= 0 && ts >= 0) fs to ts else null
        }
        if (selectedSquare in 0..63 && board[selectedSquare] == '.') {
            clearSelectionState()
        }
        invalidate()
    }

    fun clearSelectionState() {
        selectedSquare = -1
        targetSquares = emptySet()
        draggingFromSquare = -1
        isDraggingPiece = false
        invalidate()
    }

    fun playSolvedCheckmarkAnimation() {
        solvedAnimator?.cancel()
        solvedAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 960L
            addUpdateListener { va ->
                val p = va.animatedValue as Float
                when {
                    p < 0.28f -> {
                        val t = p / 0.28f
                        solvedAnimScale = 0.35f + 0.73f * OvershootInterpolator(2.2f).getInterpolation(t)
                        solvedAnimAlpha = (t * 1.25f).coerceIn(0f, 1f)
                    }
                    p < 0.70f -> {
                        solvedAnimScale = 1.0f
                        solvedAnimAlpha = 1.0f
                    }
                    else -> {
                        val t = (p - 0.70f) / 0.30f
                        solvedAnimScale = 1.0f + 0.06f * t
                        solvedAnimAlpha = (1f - t).coerceIn(0f, 1f)
                    }
                }
                invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    solvedAnimAlpha = 0f
                    invalidate()
                }
            })
            start()
        }
    }

    fun playPuzzleTitleBanner(title: String, difficulty: String) {
        val shortTitle = title.substringBefore(" · ").trim()
        if (shortTitle.isEmpty()) return
        bannerTitle = shortTitle
        bannerColor = Color.parseColor(
            when (difficulty) {
                "Dễ" -> "#5BCF6A"
                "Trung bình" -> "#F5C542"
                "Nâng cao" -> "#FF5C5C"
                else -> "#F2F4EB"
            }
        )
        bannerAnimator?.cancel()
        bannerAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1420L
            addUpdateListener { va ->
                val p = va.animatedValue as Float
                when {
                    p < 0.20f -> {
                        val t = p / 0.20f
                        bannerScale = 0.74f + 0.26f * DecelerateInterpolator().getInterpolation(t)
                        bannerAlpha = t.coerceIn(0f, 1f)
                    }
                    p < 0.76f -> {
                        bannerScale = 1.0f
                        bannerAlpha = 1.0f
                    }
                    else -> {
                        val t = (p - 0.76f) / 0.24f
                        bannerScale = 1.0f
                        bannerAlpha = (1f - t).coerceIn(0f, 1f)
                    }
                }
                invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    bannerAlpha = 0f
                    invalidate()
                }
            })
            start()
        }
    }

    override fun onDetachedFromWindow() {
        solvedAnimator?.cancel()
        bannerAnimator?.cancel()
        super.onDetachedFromWindow()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val evalReserve = if (showEvalBar) (dp(20f) + dp(6f)).toInt() else 0
        val maxPortraitSide = (resources.displayMetrics.heightPixels * maxHeightFractionOfScreen)
            .toInt()
            .coerceAtLeast(200)
        val computedSide = min(w - evalReserve, maxPortraitSide).coerceAtLeast(160)
        setMeasuredDimension(w, computedSide)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val evalW = if (showEvalBar) dp(19f) else 0f
        val gap = if (showEvalBar) dp(6f) else 0f
        val availW = (width - evalW - gap).coerceAtLeast(32f)
        val side = min(availW, height.toFloat())
        if (side <= 32f) return
        val totalContentW = evalW + gap + side
        val startX = ((width - totalContentW) * 0.5f).coerceAtLeast(0f)
        val bx = startX + evalW + gap
        val by = (height - side) * 0.5f
        boardLeft = bx
        boardTop = by
        boardSide = side
        val cell = side / 8f

        // 1. Vertical Eval Bar (left of board, matching Windows Desktop App)
        if (showEvalBar) {
            val whiteFrac = evaluation?.whiteFraction() ?: 0.5f
            paint.color = Color.parseColor("#262421")
            canvas.drawRoundRect(RectF(startX, by, startX + evalW, by + side), dp(4f), dp(4f), paint)
            paint.color = Color.parseColor("#F0F2EC")
            val whiteH = side * whiteFrac
            if (orientation == "white") {
                canvas.drawRoundRect(
                    RectF(startX, by + side - whiteH, startX + evalW, by + side),
                    dp(3.5f),
                    dp(3.5f),
                    paint
                )
            } else {
                canvas.drawRoundRect(
                    RectF(startX, by, startX + evalW, by + whiteH),
                    dp(3.5f),
                    dp(3.5f),
                    paint
                )
            }
            // Subtle border around eval bar
            ringPaint.color = Color.parseColor("#38422E")
            ringPaint.strokeWidth = dp(1f)
            canvas.drawRoundRect(RectF(startX, by, startX + evalW, by + side), dp(4f), dp(4f), ringPaint)

            val evalLabel = evaluation?.formatText() ?: "0.0"
            val labelAtBottom = (whiteFrac >= 0.5f) == (orientation == "white")
            evalTextPaint.color = if (whiteFrac >= 0.5f) Color.parseColor("#20241D") else Color.parseColor("#F0F2EC")
            val ty = if (labelAtBottom) by + side - dp(4.5f) else by + dp(11f)
            canvas.drawText(evalLabel, startX + evalW * 0.5f, ty, evalTextPaint)
        }

        // 2. 64 Squares + Tints + Coordinates + Static Pieces
        val lmFrom = lastMoveUci?.takeIf { it.length >= 4 }?.let { ChessPosition.parseSquare(it.substring(0, 2)) } ?: -1
        val lmTo = lastMoveUci?.takeIf { it.length >= 4 }?.let { ChessPosition.parseSquare(it.substring(2, 4)) } ?: -1
        val chkSq = checkSquare?.let { ChessPosition.parseSquare(it) } ?: -1
        val pmFrom = premoveSquares?.first ?: -1
        val pmTo = premoveSquares?.second ?: -1

        coordPaint.textSize = (cell * 0.19f).coerceIn(dp(7.5f), dp(11f))

        for (row in 0 until 8) {
            for (col in 0 until 8) {
                val visIdx = row * 8 + col
                val sq = ChessPosition.visualIndexToSquare(visIdx, orientation)
                val sx = bx + col * cell
                val sy = by + row * cell
                val isLight = ((row + col) and 1) == 0
                paint.color = if (isLight) lightColor else darkColor
                canvas.drawRect(sx, sy, sx + cell, sy + cell, paint)

                if (sq == lmFrom || sq == lmTo) {
                    paint.color = lastMoveTint
                    canvas.drawRect(sx, sy, sx + cell, sy + cell, paint)
                }
                if (sq == selectedSquare) {
                    paint.color = selectedTint
                    canvas.drawRect(sx, sy, sx + cell, sy + cell, paint)
                }
                if (sq == hintSquare) {
                    paint.color = hintSquareTint
                    canvas.drawRect(sx, sy, sx + cell, sy + cell, paint)
                }
                if (sq == pmFrom) {
                    paint.color = premoveTintFrom
                    canvas.drawRect(sx, sy, sx + cell, sy + cell, paint)
                } else if (sq == pmTo) {
                    paint.color = premoveTintTo
                    canvas.drawRect(sx, sy, sx + cell, sy + cell, paint)
                }
                if (sq == chkSq) {
                    paint.color = checkColor
                    canvas.drawRect(sx, sy, sx + cell, sy + cell, paint)
                }

                // Coordinates along left edge (ranks) and bottom edge (files)
                if (col == 0) {
                    val rankChar = ('1' + (sq shr 3))
                    coordPaint.color = if (isLight) darkColor else lightColor
                    coordPaint.textAlign = Paint.Align.LEFT
                    canvas.drawText(rankChar.toString(), sx + cell * 0.06f, sy + cell * 0.23f, coordPaint)
                }
                if (row == 7) {
                    val fileChar = ('a' + (sq and 7))
                    coordPaint.color = if (isLight) darkColor else lightColor
                    coordPaint.textAlign = Paint.Align.RIGHT
                    canvas.drawText(fileChar.toString(), sx + cell * 0.94f, sy + cell * 0.93f, coordPaint)
                }

                val ch = board[sq]
                if (ch != '.' && !(isDraggingPiece && sq == draggingFromSquare)) {
                    val pad = cell * 0.055f
                    PieceVectorRenderer.drawPiece(
                        canvas,
                        ch,
                        RectF(sx + pad, sy + pad, sx + cell - pad, sy + cell - pad)
                    )
                }

                // Legal / Premove destination dots & capture rings
                if (interactive && sq in targetSquares) {
                    val cx = sx + cell * 0.5f
                    val cy = sy + cell * 0.5f
                    if (board[sq] == '.') {
                        paint.color = Color.argb(95, 20, 26, 18)
                        canvas.drawCircle(cx, cy, cell * 0.155f, paint)
                    } else {
                        ringPaint.color = Color.argb(130, 20, 26, 18)
                        ringPaint.strokeWidth = cell * 0.085f
                        canvas.drawCircle(cx, cy, cell * 0.42f, ringPaint)
                    }
                }
            }
        }

        // Subtle outer border around 8x8 board
        ringPaint.color = Color.parseColor("#35402B")
        ringPaint.strokeWidth = dp(1.2f)
        canvas.drawRect(bx, by, bx + side, by + side, ringPaint)

        // 3. Suggestion Arrows
        drawSuggestionArrows(canvas, bx, by, cell)

        // 4. Lifted Dragged Piece on Top
        if (isDraggingPiece && draggingFromSquare in 0..63) {
            val ch = board[draggingFromSquare]
            if (ch != '.') {
                val half = cell * 0.60f
                val liftY = dragY - cell * 0.36f
                PieceVectorRenderer.drawPiece(
                    canvas,
                    ch,
                    RectF(dragX - half, liftY - half, dragX + half, liftY + half)
                )
            }
        }

        // 5. Solved Checkmark Overlay (`_SolvedBadgeOverlay` parity)
        if (solvedAnimAlpha > 0.01f) {
            drawSolvedCheckmark(canvas, bx, by, side)
        }

        // 6. Puzzle Title Banner Overlay (`_PuzzleTitleOverlay` parity)
        if (bannerAlpha > 0.01f && bannerTitle.isNotEmpty()) {
            drawTitleBanner(canvas, bx, by, side)
        }
    }

    private fun drawSuggestionArrows(canvas: Canvas, bx: Float, by: Float, cell: Float) {
        for (idx in suggestions.indices.reversed()) {
            val s = suggestions[idx]
            if (s.move.length < 4) continue
            val fromTo = s.move.substring(0, 4)
            val fSq = ChessPosition.parseSquare(s.move.substring(0, 2))
            val tSq = ChessPosition.parseSquare(s.move.substring(2, 4))
            if (fSq < 0 || tSq < 0) continue
            val promoBadge = s.promotionBadgeLabel()
            val dupRank = if (promoBadge != null) {
                (0 until idx).count {
                    suggestions[it].move.length >= 4 && suggestions[it].move.substring(0, 4) == fromTo
                }
            } else 0

            val fVis = ChessPosition.squareToVisualIndex(fSq, orientation)
            val tVis = ChessPosition.squareToVisualIndex(tSq, orientation)
            val x1 = bx + ((fVis % 8) + 0.5f) * cell
            val y1 = by + ((fVis / 8) + 0.5f) * cell
            val x2 = bx + ((tVis % 8) + 0.5f) * cell
            val y2 = by + ((tVis / 8) + 0.5f) * cell
            val dx = x2 - x1
            val dy = y2 - y1
            val len = hypot(dx.toDouble(), dy.toDouble()).toFloat()
            if (len < 1f) continue
            val ux = dx / len
            val uy = dy / len

            val perpShift = if (dupRank > 0) {
                (if (dupRank % 2 == 1) 1f else -1f) * ((dupRank + 1) / 2) * (cell * 0.055f)
            } else 0f
            val sx1 = x1 - uy * perpShift
            val sy1 = y1 + ux * perpShift
            val sx2 = x2 - uy * perpShift
            val sy2 = y2 + ux * perpShift

            val tipBack = cell * (0.13f + 0.04f * min(2, dupRank))
            val tipX = sx2 - ux * tipBack
            val tipY = sy2 - uy * tipBack
            val endX = tipX - ux * (cell * 0.23f)
            val endY = tipY - uy * (cell * 0.23f)

            val color = when (s.category) {
                MoveCategory.BRILLIANT -> Color.argb(232, 38, 194, 163)
                MoveCategory.BEST -> if (idx == 0) Color.argb(232, 217, 255, 72) else Color.argb(215, 91, 207, 106)
                MoveCategory.GOOD -> Color.argb(210, 91, 207, 106)
                MoveCategory.PREMOVE -> Color.argb(232, 255, 92, 85)
            }
            linePaint.color = color
            linePaint.strokeWidth = max(dp(3f), cell * 0.115f)
            canvas.drawLine(sx1, sy1, endX, endY, linePaint)

            val nx = -uy * (cell * 0.195f)
            val ny = ux * (cell * 0.195f)
            val head = Path().apply {
                moveTo(tipX, tipY)
                lineTo(endX + nx, endY + ny)
                lineTo(endX - nx, endY - ny)
                close()
            }
            paint.color = color
            canvas.drawPath(head, paint)

            if (promoBadge != null) {
                val shift = if (dupRank > 0) {
                    (if (dupRank % 2 == 1) -1f else 1f) * (cell * 0.045f)
                } else 0f
                val r = if (dupRank > 0) cell * 0.16f else cell * 0.195f
                val cx = x2 + cell * 0.21f + shift
                val cy = y2 - cell * 0.21f
                val accentColor = when (s.promotionPieceChar()) {
                    'n' -> Color.parseColor("#26C2A3")
                    'r' -> Color.parseColor("#64B5F6")
                    'b' -> Color.parseColor("#FFB74D")
                    else -> Color.parseColor("#FFD54F")
                }
                paint.color = Color.argb(248, 20, 25, 17)
                canvas.drawCircle(cx, cy, r, paint)

                badgeStrokePaint.color = accentColor
                badgeStrokePaint.strokeWidth = max(1.4f, cell * 0.032f)
                canvas.drawCircle(cx, cy, r, badgeStrokePaint)

                promoTextPaint.color = accentColor
                promoTextPaint.textSize = max(dp(6.5f), r * 1.04f)
                val fm = promoTextPaint.fontMetrics
                val baseline = cy - (fm.ascent + fm.descent) * 0.5f
                canvas.drawText(promoBadge, cx, baseline, promoTextPaint)
            }
        }
    }

    private fun drawSolvedCheckmark(canvas: Canvas, bx: Float, by: Float, side: Float) {
        val cx = bx + side * 0.5f
        val cy = by + side * 0.5f
        val radius = max(dp(26f), side * 0.145f) * solvedAnimScale
        val alphaInt = (solvedAnimAlpha * 255f).toInt().coerceIn(0, 255)

        paint.color = Color.argb(alphaInt, 91, 207, 106)
        canvas.drawCircle(cx, cy, radius, paint)

        ringPaint.color = Color.argb((alphaInt * 0.92f).toInt(), 255, 255, 255)
        ringPaint.strokeWidth = max(dp(2.5f), radius * 0.085f)
        canvas.drawCircle(cx, cy, radius, ringPaint)

        linePaint.color = Color.argb(alphaInt, 255, 255, 255)
        linePaint.strokeWidth = max(dp(3.8f), radius * 0.18f)
        linePaint.strokeJoin = Paint.Join.ROUND
        val checkPath = Path().apply {
            moveTo(cx - radius * 0.42f, cy + radius * 0.04f)
            lineTo(cx - radius * 0.10f, cy + radius * 0.36f)
            lineTo(cx + radius * 0.44f, cy - radius * 0.30f)
        }
        linePaint.style = Paint.Style.STROKE
        canvas.drawPath(checkPath, linePaint)
    }

    private fun drawTitleBanner(canvas: Canvas, bx: Float, by: Float, side: Float) {
        val cx = bx + side * 0.5f
        val cy = by + side * 0.5f
        val alphaInt = (bannerAlpha * 255f).toInt().coerceIn(0, 255)
        canvas.save()
        canvas.scale(bannerScale, bannerScale, cx, cy)

        bannerTextPaint.textSize = (side * 0.056f).coerceIn(dp(14f), dp(21f))
        val padX = dp(18f)
        val padY = dp(11f)
        val maxBoxW = side * 0.86f
        val ellipsized = TextUtils.ellipsize(
            bannerTitle,
            android.text.TextPaint(bannerTextPaint),
            (maxBoxW - padX * 2f).coerceAtLeast(dp(60f)),
            TextUtils.TruncateAt.END
        ).toString()

        val textW = bannerTextPaint.measureText(ellipsized)
        val fm = bannerTextPaint.fontMetrics
        val textH = fm.descent - fm.ascent
        val boxW = min(maxBoxW, textW + padX * 2f)
        val boxH = textH + padY * 2f
        val rect = RectF(cx - boxW * 0.5f, cy - boxH * 0.5f, cx + boxW * 0.5f, cy + boxH * 0.5f)

        paint.color = Color.argb((alphaInt * 0.94f).toInt(), 23, 27, 20)
        canvas.drawRoundRect(rect, dp(12f), dp(12f), paint)

        ringPaint.color = Color.argb(
            alphaInt,
            Color.red(bannerColor),
            Color.green(bannerColor),
            Color.blue(bannerColor)
        )
        ringPaint.strokeWidth = dp(1.8f)
        canvas.drawRoundRect(rect, dp(12f), dp(12f), ringPaint)

        bannerTextPaint.color = ringPaint.color
        val baseline = cy - (fm.ascent + fm.descent) * 0.5f
        canvas.drawText(ellipsized, cx, baseline, bannerTextPaint)
        canvas.restore()
    }

    private fun squareAtPoint(x: Float, y: Float): Int {
        if (boardSide <= 16f) return -1
        if (x < boardLeft || x >= boardLeft + boardSide || y < boardTop || y >= boardTop + boardSide) {
            return -1
        }
        val cell = boardSide / 8f
        val col = ((x - boardLeft) / cell).toInt().coerceIn(0, 7)
        val row = ((y - boardTop) / cell).toInt().coerceIn(0, 7)
        return ChessPosition.visualIndexToSquare(row * 8 + col, orientation)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!interactive) return super.onTouchEvent(event)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val sq = squareAtPoint(event.x, event.y)
                if (sq < 0) return false
                parent?.requestDisallowInterceptTouchEvent(true)
                touchDownX = event.x
                touchDownY = event.y
                dragX = event.x
                dragY = event.y
                isDraggingPiece = false
                draggingFromSquare = -1

                // If user already selected a piece and taps one of its target squares, handle on ACTION_UP
                if (selectedSquare in 0..63 && sq in targetSquares) {
                    downWasAlreadySelected = false
                    return true
                }

                val canSelect = canSelectSquareProvider?.invoke(sq) ?: (board[sq] != '.')
                if (canSelect && board[sq] != '.') {
                    downWasAlreadySelected = (selectedSquare == sq)
                    selectedSquare = sq
                    targetSquares = legalTargetsProvider?.invoke(sq) ?: emptySet()
                    draggingFromSquare = sq
                    invalidate()
                } else {
                    downWasAlreadySelected = false
                    clearSelectionState()
                    onEmptyOrCancelTapped?.invoke()
                }
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (draggingFromSquare in 0..63) {
                    dragX = event.x
                    dragY = event.y
                    if (!isDraggingPiece &&
                        hypot((event.x - touchDownX).toDouble(), (event.y - touchDownY).toDouble()) > touchSlop
                    ) {
                        isDraggingPiece = true
                    }
                    if (isDraggingPiece) {
                        invalidate()
                    }
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                val upSq = squareAtPoint(event.x, event.y)
                val wasDrag = isDraggingPiece
                val dragFrom = draggingFromSquare
                isDraggingPiece = false
                draggingFromSquare = -1

                if (wasDrag && dragFrom in 0..63) {
                    if (upSq in 0..63 && upSq != dragFrom && (targetSquares.isEmpty() || upSq in targetSquares)) {
                        dispatchUserMoveWithPromotionCheck(dragFrom, upSq)
                    } else {
                        invalidate()
                    }
                    return true
                }

                if (selectedSquare in 0..63 && upSq in 0..63) {
                    if (upSq == selectedSquare) {
                        if (downWasAlreadySelected) {
                            clearSelectionState()
                        } else {
                            invalidate()
                        }
                    } else if (upSq in targetSquares) {
                        dispatchUserMoveWithPromotionCheck(selectedSquare, upSq)
                    } else {
                        val canReselect = canSelectSquareProvider?.invoke(upSq) ?: (board[upSq] != '.')
                        if (canReselect && board[upSq] != '.') {
                            selectedSquare = upSq
                            targetSquares = legalTargetsProvider?.invoke(upSq) ?: emptySet()
                            invalidate()
                        } else {
                            clearSelectionState()
                            onEmptyOrCancelTapped?.invoke()
                        }
                    }
                }
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                isDraggingPiece = false
                draggingFromSquare = -1
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun dispatchUserMoveWithPromotionCheck(fromSq: Int, toSq: Int) {
        val needsPromo = requiresPromotionProvider?.invoke(fromSq, toSq) ?: isDefaultPawnPromotion(fromSq, toSq)
        clearSelectionState()
        if (!needsPromo) {
            onMoveAttempted?.invoke(fromSq, toSq, '\u0000')
            return
        }
        showPromotionDialog { chosenPromo ->
            onMoveAttempted?.invoke(fromSq, toSq, chosenPromo)
        }
    }

    private fun isDefaultPawnPromotion(fromSq: Int, toSq: Int): Boolean {
        val piece = board.getOrNull(fromSq) ?: return false
        if (piece.lowercaseChar() != 'p') return false
        val toRank = toSq shr 3
        return (piece == 'P' && toRank == 7) || (piece == 'p' && toRank == 0)
    }

    private fun showPromotionDialog(onChosen: (Char) -> Unit) {
        val choices = listOf(
            'q' to "♕ Hậu (Queen)",
            'n' to "♘ Mã (Knight)",
            'r' to "♖ Xe (Rook)",
            'b' to "♗ Tượng (Bishop)"
        )
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16f).toInt(), dp(12f).toInt(), dp(16f).toInt(), dp(12f).toInt())
            setBackgroundColor(Color.parseColor("#171B14"))
        }
        var dialogRef: AlertDialog? = null
        for ((code, label) in choices) {
            val btn = TextView(context).apply {
                text = label
                textSize = 14f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor(if (code == 'q') "#10150D" else "#E8EBE2"))
                gravity = Gravity.CENTER
                setPadding(dp(12f).toInt(), dp(11f).toInt(), dp(12f).toInt(), dp(11f).toInt())
                background = GradientDrawable().apply {
                    setColor(Color.parseColor(if (code == 'q') "#D9FF61" else "#252B20"))
                    cornerRadius = dp(9f)
                    setStroke(dp(1f).toInt(), Color.parseColor(if (code == 'q') "#D9FF61" else "#424F34"))
                }
                setOnClickListener {
                    dialogRef?.dismiss()
                    onChosen(code)
                }
            }
            container.addView(
                btn,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8f).toInt() }
            )
        }

        dialogRef = AlertDialog.Builder(context)
            .setTitle("Chọn quân phong cấp")
            .setView(container)
            .setNegativeButton("Huỷ", null)
            .create()
        dialogRef.show()
    }

    private fun dp(v: Float): Float = v * resources.displayMetrics.density
}
