package com.duckchess.live.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Space
import android.widget.Spinner
import android.widget.TextView
import com.duckchess.live.audio.MoveSoundPlayer
import com.duckchess.live.chess.ChessPosition
import com.duckchess.live.config.SettingsStore
import com.duckchess.live.model.MoveCategory
import com.duckchess.live.model.MoveSuggestion
import com.duckchess.live.tactics.TacticPuzzle
import com.duckchess.live.tactics.TacticsCatalog

/**
 * Desktop-parity Tab 3 ("📚 Học") interactive tactics & puzzle trainer for Android:
 * - Page 0 (`Learning Hub`): expandable tactical motifs drawer (`Tất cả chủ đề` + 8 motifs) and
 *   100-puzzle progressive mode (`Dễ` -> `Nâng cao`) with live solved counters.
 * - Page 1 (`Interactive Tactics Trainer`): vector chessboard, multi-ply move validation with
 *   320ms automated opponent replies, 2-stage hints (origin highlight + `MoveCategory.BRILLIANT` arrow),
 *   synthesized wooden move sounds, and Vietnamese tactical explanations (`explainTacticMove`).
 */
class TacticsLearnTabView(
    context: Context,
    private val settingsStore: SettingsStore
) : FrameLayout(context) {

    private data class MotifRowHolder(
        val category: String,
        val container: LinearLayout,
        val labelView: TextView
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private var pendingReplyRunnable: Runnable? = null
    private var drawerAnimator: ValueAnimator? = null

    private var currentPage: Int = PAGE_HUB
    private var drawerExpanded: Boolean = false
    private var trainerMode: String = MODE_TACTICS
    private var currentCategory: String = TacticsCatalog.categories.firstOrNull() ?: ALL_CATEGORIES_LABEL

    private var filteredPuzzles: List<TacticPuzzle> = TacticsCatalog.tacticPuzzles
    private var currentPuzzle: TacticPuzzle = TacticsCatalog.tacticPuzzles.first()
    private var position: ChessPosition =
        ChessPosition.fromFen(currentPuzzle.fen) ?: ChessPosition.start()
    private var stepIndex: Int = 0
    private var lastMoveUci: String? = null
    private var solvedCurrent: Boolean = false
    private var awaitingOpponentReply: Boolean = false
    private var hintStage: Int = 0
    private var activeHintSquare: Int = -1
    private var activeHintArrows: List<MoveSuggestion> = emptyList()

    // Page 0 (Learning Hub) views
    private val hubScrollView: ScrollView
    private val tacticsSectionButton: Button
    private val tacticsDrawerContainer: LinearLayout
    private val motifRows = ArrayList<MotifRowHolder>()
    private val puzzleSectionButton: Button
    private val hubProgressLabel: TextView

    // Page 1 (Interactive Tactics Trainer) views
    private val trainerScrollView: ScrollView
    private val backToHubButton: Button
    private val categorySpinner: Spinner
    private val topBarSpacer: Space
    private val progressBadgeLabel: TextView
    private val boardView: InteractiveChessBoardView
    private val hintButton: Button
    private val retryButton: Button
    private val nextPuzzleButton: Button
    private val puzzleSpinner: Spinner
    private val puzzleSpinnerLabels = ArrayList<String>()
    private lateinit var puzzleSpinnerAdapter: ArrayAdapter<String>
    private val titleLabel: TextView
    private val statusLabel: TextView
    private val explanationLabel: TextView

    init {
        setBackgroundColor(Color.parseColor(COLOR_BG_ROOT))
        filterTouchesWhenObscured = true

        // ---------------------------------------------------------------------
        // Page 0: Learning Hub ("CHỌN CHUYÊN ĐỀ HỌC")
        // ---------------------------------------------------------------------
        hubScrollView = ScrollView(context).apply {
            isFillViewport = true
            setBackgroundColor(Color.parseColor(COLOR_BG_ROOT))
            filterTouchesWhenObscured = true
        }
        val hubColumn = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), 0, dp(16))
        }
        val hubCard = createCardLayout(paddingDp = 12)

        val hubEyebrow = TextView(context).apply {
            text = "CHỌN CHUYÊN ĐỀ HỌC"
            setTextColor(Color.parseColor(COLOR_EYEBROW))
            textSize = 11.5f
            setTypeface(null, Typeface.BOLD)
            letterSpacing = 0.06f
            setPadding(0, 0, 0, dp(8))
        }
        hubCard.addView(hubEyebrow)

        tacticsSectionButton = createStyledButton(
            label = "⚔ Đòn chiến thuật  ▸",
            bgHex = COLOR_ACCENT_LIME,
            borderHex = COLOR_ACCENT_LIME,
            textHex = COLOR_TEXT_ON_LIME,
            radiusDp = 10
        ).apply {
            textSize = 14f
            setOnClickListener {
                setDrawerExpanded(!drawerExpanded, animate = true)
            }
        }
        hubCard.addView(
            tacticsSectionButton,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(46)).apply {
                bottomMargin = dp(8)
            }
        )

        tacticsDrawerContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(0, dp(2), 0, dp(4))
        }
        for (cat in TacticsCatalog.categories) {
            val rowContainer = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = roundedDrawable(COLOR_MOTIF_ROW_BG, COLOR_MOTIF_ROW_BORDER, 9)
                setPadding(dp(12), dp(10), dp(12), dp(10))
                isClickable = true
                isFocusable = true
                filterTouchesWhenObscured = true
                setOnClickListener {
                    openTacticsCategory(cat)
                }
            }
            val rowLabel = TextView(context).apply {
                text = "▸ $cat"
                setTextColor(Color.parseColor(COLOR_TEXT_PRIMARY))
                textSize = 13f
                setTypeface(null, Typeface.BOLD)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            rowContainer.addView(
                rowLabel,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            )
            tacticsDrawerContainer.addView(
                rowContainer,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = dp(5)
                }
            )
            motifRows.add(MotifRowHolder(cat, rowContainer, rowLabel))
        }
        hubCard.addView(
            tacticsDrawerContainer,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        puzzleSectionButton = createStyledButton(
            label = "🧩 Puzzle (0/${TacticsCatalog.generalPuzzles.size} bài)  ▸",
            bgHex = "#303925",
            borderHex = "#4E5D31",
            textHex = COLOR_TEXT_PRIMARY,
            radiusDp = 10
        ).apply {
            textSize = 14f
            setOnClickListener {
                openGeneralPuzzleMode()
            }
        }
        hubCard.addView(
            puzzleSectionButton,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(46)).apply {
                topMargin = dp(2)
                bottomMargin = dp(10)
            }
        )

        hubProgressLabel = TextView(context).apply {
            text = ""
            setTextColor(Color.parseColor(COLOR_TEXT_MUTED))
            textSize = 12f
            setLineSpacing(0f, 1.15f)
        }
        hubCard.addView(hubProgressLabel)

        hubColumn.addView(
            hubCard,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )
        hubScrollView.addView(hubColumn)

        // ---------------------------------------------------------------------
        // Page 1: Interactive Tactics Trainer
        // ---------------------------------------------------------------------
        trainerScrollView = ScrollView(context).apply {
            isFillViewport = true
            visibility = View.GONE
            setBackgroundColor(Color.parseColor(COLOR_BG_ROOT))
            filterTouchesWhenObscured = true
        }
        val trainerColumn = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), 0, dp(16))
        }

        // Top Filter / Navigation Bar
        val topBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        backToHubButton = createStyledButton(
            label = "← Học",
            bgHex = COLOR_BG_CARD,
            borderHex = "#353F2C",
            textHex = COLOR_TEXT_PRIMARY,
            radiusDp = 9
        ).apply {
            textSize = 12.5f
            setPadding(dp(12), 0, dp(12), 0)
            setOnClickListener {
                goBackToHub()
            }
        }
        topBar.addView(
            backToHubButton,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(38)).apply {
                marginEnd = dp(6)
            }
        )

        categorySpinner = createCategorySpinner()
        topBar.addView(
            categorySpinner,
            LinearLayout.LayoutParams(0, dp(38), 1f).apply {
                marginEnd = dp(6)
            }
        )

        topBarSpacer = Space(context).apply {
            visibility = View.GONE
        }
        topBar.addView(topBarSpacer, LinearLayout.LayoutParams(0, dp(1), 1f))

        progressBadgeLabel = TextView(context).apply {
            text = "Đã giải 0/0"
            setTextColor(Color.parseColor(COLOR_ACCENT_LIME))
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            background = roundedDrawable("#202619", "#3B4729", 9)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            maxLines = 1
        }
        topBar.addView(
            progressBadgeLabel,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(38))
        )

        trainerColumn.addView(
            topBar,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(8)
            }
        )

        // Interactive Vector Chessboard
        boardView = InteractiveChessBoardView(context).apply {
            interactive = true
            showEvalBar = false
            maxHeightFractionOfScreen = 0.43f
            filterTouchesWhenObscured = true

            canSelectSquareProvider = { sq ->
                !solvedCurrent && !awaitingOpponentReply && sq in 0..63 && run {
                    val ch = position.pieceAt(sq)
                    ch != '.' && ch.isUpperCase() == position.whiteToMove
                }
            }

            legalTargetsProvider = { fromSq ->
                if (solvedCurrent || awaitingOpponentReply) {
                    emptySet()
                } else {
                    position.legalMoves()
                        .asSequence()
                        .filter { it.from == fromSq }
                        .map { it.to }
                        .toSet()
                }
            }

            requiresPromotionProvider = { fromSq, toSq ->
                val ch = if (fromSq in 0..63) position.pieceAt(fromSq) else '.'
                val toRank = toSq shr 3
                ch.lowercaseChar() == 'p' &&
                    ((ch == 'P' && toRank == 7) || (ch == 'p' && toRank == 0)) &&
                    position.legalMoves().any {
                        it.from == fromSq && it.to == toSq && it.promotion != '\u0000'
                    }
            }

            onMoveAttempted = { fromSq, toSq, promotion ->
                handleUserMoveAttempt(fromSq, toSq, promotion)
            }
        }
        trainerColumn.addView(
            boardView,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(8)
            }
        )

        // Controls Card (Hint / Retry / Next + Compact Puzzle Selector)
        val controlsCard = createCardLayout(paddingDp = 10)
        val actionButtonsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        hintButton = createStyledButton(
            label = "💡 Gợi ý",
            bgHex = "#22291D",
            borderHex = "#3A4630",
            textHex = COLOR_TEXT_PRIMARY,
            radiusDp = 9
        ).apply {
            textSize = 12.5f
            setOnClickListener { onHintClicked() }
        }
        retryButton = createStyledButton(
            label = "↺ Làm lại",
            bgHex = "#22291D",
            borderHex = "#3A4630",
            textHex = COLOR_TEXT_PRIMARY,
            radiusDp = 9
        ).apply {
            textSize = 12.5f
            setOnClickListener { onRetryClicked() }
        }
        nextPuzzleButton = createStyledButton(
            label = "Bài tiếp ⏭",
            bgHex = COLOR_ACCENT_LIME,
            borderHex = COLOR_ACCENT_LIME,
            textHex = COLOR_TEXT_ON_LIME,
            radiusDp = 9
        ).apply {
            textSize = 12.5f
            setOnClickListener { onNextPuzzleClicked() }
        }

        actionButtonsRow.addView(
            hintButton,
            LinearLayout.LayoutParams(0, dp(40), 1f).apply { marginEnd = dp(6) }
        )
        actionButtonsRow.addView(
            retryButton,
            LinearLayout.LayoutParams(0, dp(40), 1f).apply { marginEnd = dp(6) }
        )
        actionButtonsRow.addView(
            nextPuzzleButton,
            LinearLayout.LayoutParams(0, dp(40), 1.08f)
        )
        controlsCard.addView(
            actionButtonsRow,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(7)
            }
        )

        puzzleSpinner = createPuzzleSelectorSpinner()
        controlsCard.addView(
            puzzleSpinner,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(39))
        )
        trainerColumn.addView(
            controlsCard,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(8)
            }
        )

        // Status & Tactical Explanation Card
        val statusCard = createCardLayout(paddingDp = 11)
        titleLabel = TextView(context).apply {
            text = ""
            setTextColor(Color.parseColor("#F2F4EB"))
            textSize = 13.5f
            setTypeface(null, Typeface.BOLD)
            setPadding(0, 0, 0, dp(3))
        }
        statusLabel = TextView(context).apply {
            text = ""
            setTextColor(Color.parseColor(COLOR_TEXT_PRIMARY))
            textSize = 12.5f
            setLineSpacing(0f, 1.15f)
        }
        explanationLabel = TextView(context).apply {
            text = ""
            setTextColor(Color.parseColor(COLOR_ACCENT_LIME))
            textSize = 12f
            setLineSpacing(0f, 1.18f)
            setPadding(0, dp(6), 0, 0)
            visibility = View.GONE
        }
        statusCard.addView(titleLabel)
        statusCard.addView(statusLabel)
        statusCard.addView(explanationLabel)
        trainerColumn.addView(
            statusCard,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        trainerScrollView.addView(trainerColumn)

        addView(
            hubScrollView,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        )
        addView(
            trainerScrollView,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        )

        refreshHubProgress()
        loadPuzzle(currentPuzzle)
        refreshPuzzleSpinnerItems()
        updateProgressBadge()
    }

    /**
     * Refreshes solved puzzle progress counts whenever Tab 3 ("📚 Học") is selected.
     */
    fun onTabSelected() {
        refreshHubProgress()
        if (currentPage == PAGE_TRAINER) {
            updateProgressBadge()
            refreshPuzzleSpinnerItems()
        }
    }

    /**
     * Intercepts system Back press when user is inside Page 1 (`Trainer`), returning smoothly to
     * Page 0 (`Learning Hub`). Returns `false` when already on Page 0.
     */
    fun handleBackPressed(): Boolean {
        if (currentPage == PAGE_TRAINER) {
            goBackToHub()
            return true
        }
        return false
    }

    override fun onDetachedFromWindow() {
        cancelPendingReply()
        drawerAnimator?.cancel()
        super.onDetachedFromWindow()
    }

    private fun setDrawerExpanded(expanded: Boolean, animate: Boolean) {
        drawerExpanded = expanded
        tacticsSectionButton.text =
            if (expanded) "⚔ Đòn chiến thuật  ▾" else "⚔ Đòn chiến thuật  ▸"
        drawerAnimator?.cancel()

        if (!animate || width == 0) {
            tacticsDrawerContainer.visibility = if (expanded) View.VISIBLE else View.GONE
            tacticsDrawerContainer.layoutParams.height = ViewGroup.LayoutParams.WRAP_CONTENT
            tacticsDrawerContainer.alpha = 1f
            tacticsDrawerContainer.requestLayout()
            return
        }

        if (expanded) {
            val parentWidth = ((tacticsDrawerContainer.parent as? View)?.let {
                it.width - it.paddingLeft - it.paddingRight
            }?.takeIf { it > 0 }) ?: (resources.displayMetrics.widthPixels - dp(52))

            tacticsDrawerContainer.visibility = View.VISIBLE
            tacticsDrawerContainer.measure(
                MeasureSpec.makeMeasureSpec(parentWidth.coerceAtLeast(dp(120)), MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
            )
            val targetHeight = tacticsDrawerContainer.measuredHeight.coerceAtLeast(dp(44))
            val startHeight = if (
                tacticsDrawerContainer.height > 0 &&
                tacticsDrawerContainer.layoutParams.height != ViewGroup.LayoutParams.WRAP_CONTENT
            ) {
                tacticsDrawerContainer.height
            } else {
                0
            }
            tacticsDrawerContainer.layoutParams.height = startHeight
            tacticsDrawerContainer.requestLayout()

            drawerAnimator = ValueAnimator.ofInt(startHeight, targetHeight).apply {
                duration = 220L
                interpolator = DecelerateInterpolator()
                addUpdateListener { va ->
                    val h = va.animatedValue as Int
                    tacticsDrawerContainer.layoutParams.height = h
                    tacticsDrawerContainer.alpha =
                        (h.toFloat() / targetHeight.toFloat()).coerceIn(0f, 1f)
                    tacticsDrawerContainer.requestLayout()
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        if (drawerExpanded) {
                            tacticsDrawerContainer.layoutParams.height =
                                ViewGroup.LayoutParams.WRAP_CONTENT
                            tacticsDrawerContainer.alpha = 1f
                            tacticsDrawerContainer.requestLayout()
                        }
                    }
                })
                start()
            }
        } else {
            val startHeight = tacticsDrawerContainer.height.takeIf { it > 0 } ?: run {
                tacticsDrawerContainer.visibility = View.GONE
                return
            }
            drawerAnimator = ValueAnimator.ofInt(startHeight, 0).apply {
                duration = 190L
                interpolator = DecelerateInterpolator()
                addUpdateListener { va ->
                    val h = va.animatedValue as Int
                    tacticsDrawerContainer.layoutParams.height = h
                    tacticsDrawerContainer.alpha =
                        (h.toFloat() / startHeight.toFloat()).coerceIn(0f, 1f)
                    tacticsDrawerContainer.requestLayout()
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        if (!drawerExpanded) {
                            tacticsDrawerContainer.visibility = View.GONE
                            tacticsDrawerContainer.layoutParams.height =
                                ViewGroup.LayoutParams.WRAP_CONTENT
                            tacticsDrawerContainer.alpha = 1f
                        }
                    }
                })
                start()
            }
        }
    }

    private fun refreshHubProgress() {
        val solvedIds = settingsStore.getSolvedPuzzleIds()
        val allTactics = TacticsCatalog.tacticPuzzles
        val allGeneral = TacticsCatalog.generalPuzzles

        for (holder in motifRows) {
            val catPuzzles = TacticsCatalog.puzzlesForCategory(holder.category)
            val solvedCount = catPuzzles.count { it.id in solvedIds }
            val totalCount = catPuzzles.size
            holder.labelView.text = "▸ ${holder.category}  ($solvedCount/$totalCount bài)"
            val completedAll = totalCount > 0 && solvedCount == totalCount
            holder.labelView.setTextColor(
                Color.parseColor(if (completedAll) COLOR_ACCENT_LIME else COLOR_TEXT_PRIMARY)
            )
            holder.container.background = roundedDrawable(
                COLOR_MOTIF_ROW_BG,
                if (completedAll) "#4E612D" else COLOR_MOTIF_ROW_BORDER,
                9
            )
        }

        val solvedTactics = allTactics.count { it.id in solvedIds }
        val solvedPuzzles = allGeneral.count { it.id in solvedIds }
        puzzleSectionButton.text = "🧩 Puzzle ($solvedPuzzles/${allGeneral.size} bài)  ▸"
        hubProgressLabel.text =
            "Tiến độ tổng: $solvedTactics/${allTactics.size} đòn chiến thuật · " +
                "$solvedPuzzles/${allGeneral.size} puzzle"
    }

    private fun openTacticsCategory(category: String) {
        trainerMode = MODE_TACTICS
        currentCategory = category
        categorySpinner.visibility = View.VISIBLE
        topBarSpacer.visibility = View.GONE

        val catIndex = TacticsCatalog.categories.indexOf(category).coerceAtLeast(0)
        if (categorySpinner.selectedItemPosition != catIndex) {
            categorySpinner.setSelection(catIndex, false)
        }

        filteredPuzzles = TacticsCatalog.puzzlesForCategory(category)
            .ifEmpty { TacticsCatalog.tacticPuzzles }
        val startIndex = findFirstUnsolvedIndex(filteredPuzzles, settingsStore.getSolvedPuzzleIds())
        if (filteredPuzzles.isNotEmpty()) {
            loadPuzzle(filteredPuzzles[startIndex])
        }
        refreshPuzzleSpinnerItems()
        updateProgressBadge()
        showPage(PAGE_TRAINER)
    }

    private fun openGeneralPuzzleMode() {
        trainerMode = MODE_PUZZLE
        categorySpinner.visibility = View.GONE
        topBarSpacer.visibility = View.VISIBLE

        filteredPuzzles = TacticsCatalog.generalPuzzles
        val startIndex = findFirstUnsolvedIndex(filteredPuzzles, settingsStore.getSolvedPuzzleIds())
        if (filteredPuzzles.isNotEmpty()) {
            loadPuzzle(filteredPuzzles[startIndex])
        }
        refreshPuzzleSpinnerItems()
        updateProgressBadge()
        showPage(PAGE_TRAINER)
    }

    private fun goBackToHub() {
        cancelPendingReply()
        boardView.clearSelectionState()
        refreshHubProgress()
        showPage(PAGE_HUB)
    }

    private fun showPage(page: Int) {
        currentPage = page
        if (page == PAGE_TRAINER) {
            hubScrollView.visibility = View.GONE
            trainerScrollView.alpha = 0.25f
            trainerScrollView.visibility = View.VISIBLE
            trainerScrollView.scrollTo(0, 0)
            trainerScrollView.animate()
                .alpha(1f)
                .setDuration(180L)
                .setInterpolator(DecelerateInterpolator())
                .start()
        } else {
            trainerScrollView.animate().cancel()
            trainerScrollView.visibility = View.GONE
            hubScrollView.alpha = 1f
            hubScrollView.visibility = View.VISIBLE
        }
    }

    private fun createCategorySpinner(): Spinner {
        val categories = TacticsCatalog.categories
        val adapter = object : ArrayAdapter<String>(
            context,
            android.R.layout.simple_spinner_item,
            categories
        ) {
            override fun getView(pos: Int, convertView: View?, parent: ViewGroup): View {
                val tv = super.getView(pos, convertView, parent) as TextView
                tv.text = categories.getOrElse(pos) { "" }
                tv.setTextColor(Color.parseColor(COLOR_TEXT_PRIMARY))
                tv.textSize = 12.5f
                tv.setTypeface(null, Typeface.BOLD)
                tv.maxLines = 1
                tv.ellipsize = TextUtils.TruncateAt.END
                tv.setPadding(dp(10), 0, dp(10), 0)
                return tv
            }

            override fun getDropDownView(pos: Int, convertView: View?, parent: ViewGroup): View {
                val tv = super.getDropDownView(pos, convertView, parent) as TextView
                val label = categories.getOrElse(pos) { "" }
                val selected = label == currentCategory
                tv.text = label
                tv.setBackgroundColor(Color.parseColor(COLOR_BG_CARD))
                tv.setTextColor(
                    Color.parseColor(if (selected) COLOR_ACCENT_LIME else COLOR_TEXT_PRIMARY)
                )
                tv.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
                tv.textSize = 13f
                tv.setPadding(dp(14), dp(11), dp(14), dp(11))
                return tv
            }
        }

        return Spinner(context).apply {
            this.adapter = adapter
            background = roundedDrawable(COLOR_BG_CARD, COLOR_BORDER_CARD, 9)
            filterTouchesWhenObscured = true
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(
                    parent: AdapterView<*>?,
                    view: View?,
                    pos: Int,
                    id: Long
                ) {
                    val chosen = categories.getOrNull(pos) ?: return
                    if (trainerMode != MODE_TACTICS || chosen == currentCategory) return
                    currentCategory = chosen
                    filteredPuzzles = TacticsCatalog.puzzlesForCategory(chosen)
                        .ifEmpty { TacticsCatalog.tacticPuzzles }
                    val startIdx = findFirstUnsolvedIndex(
                        filteredPuzzles,
                        settingsStore.getSolvedPuzzleIds()
                    )
                    if (filteredPuzzles.isNotEmpty()) {
                        loadPuzzle(filteredPuzzles[startIdx])
                    }
                    refreshPuzzleSpinnerItems()
                    updateProgressBadge()
                }

                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }
        }
    }

    private fun createPuzzleSelectorSpinner(): Spinner {
        puzzleSpinnerAdapter = object : ArrayAdapter<String>(
            context,
            android.R.layout.simple_spinner_item,
            puzzleSpinnerLabels
        ) {
            override fun getView(pos: Int, convertView: View?, parent: ViewGroup): View {
                val tv = super.getView(pos, convertView, parent) as TextView
                val label = puzzleSpinnerLabels.getOrElse(pos) { "" }
                val isSolved = label.startsWith("✓ ")
                tv.text = label
                tv.setTextColor(
                    Color.parseColor(if (isSolved) COLOR_ACCENT_LIME else COLOR_TEXT_PRIMARY)
                )
                tv.textSize = 12.2f
                tv.setTypeface(null, Typeface.BOLD)
                tv.maxLines = 1
                tv.ellipsize = TextUtils.TruncateAt.END
                tv.setPadding(dp(10), 0, dp(10), 0)
                return tv
            }

            override fun getDropDownView(pos: Int, convertView: View?, parent: ViewGroup): View {
                val tv = super.getDropDownView(pos, convertView, parent) as TextView
                val label = puzzleSpinnerLabels.getOrElse(pos) { "" }
                val rowPuzzle = filteredPuzzles.getOrNull(pos)
                val isCurrent = rowPuzzle?.id == currentPuzzle.id
                val isSolved = label.startsWith("✓ ")
                tv.text = label
                tv.setBackgroundColor(
                    Color.parseColor(if (isCurrent) "#22291C" else COLOR_BG_CARD)
                )
                tv.setTextColor(
                    Color.parseColor(
                        when {
                            isCurrent -> COLOR_ACCENT_LIME
                            isSolved -> "#A9E36F"
                            else -> COLOR_TEXT_PRIMARY
                        }
                    )
                )
                tv.setTypeface(null, if (isCurrent) Typeface.BOLD else Typeface.NORMAL)
                tv.textSize = 12.5f
                tv.setPadding(dp(14), dp(10), dp(14), dp(10))
                return tv
            }
        }

        return Spinner(context).apply {
            adapter = puzzleSpinnerAdapter
            background = roundedDrawable("#1D2318", "#353F2C", 8)
            filterTouchesWhenObscured = true
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(
                    parent: AdapterView<*>?,
                    view: View?,
                    pos: Int,
                    id: Long
                ) {
                    val chosen = filteredPuzzles.getOrNull(pos) ?: return
                    if (chosen.id == currentPuzzle.id) return
                    loadPuzzle(chosen)
                    boardView.playPuzzleTitleBanner(chosen.title, chosen.difficulty)
                }

                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }
        }
    }

    private fun refreshPuzzleSpinnerItems() {
        val solvedIds = settingsStore.getSolvedPuzzleIds()
        puzzleSpinnerLabels.clear()
        for (puzzle in filteredPuzzles) {
            puzzleSpinnerLabels.add(formatPuzzleSelectorRow(puzzle, puzzle.id in solvedIds))
        }
        puzzleSpinnerAdapter.notifyDataSetChanged()
        val selectedIndex = filteredPuzzles.indexOfFirst { it.id == currentPuzzle.id }
            .coerceAtLeast(0)
        if (filteredPuzzles.isNotEmpty() && puzzleSpinner.selectedItemPosition != selectedIndex) {
            puzzleSpinner.setSelection(selectedIndex, false)
        }
    }

    private fun updateProgressBadge() {
        val solvedIds = settingsStore.getSolvedPuzzleIds()
        val pool = if (trainerMode == MODE_PUZZLE) {
            TacticsCatalog.generalPuzzles
        } else {
            filteredPuzzles
        }
        val solvedCount = pool.count { it.id in solvedIds }
        progressBadgeLabel.text = "Đã giải $solvedCount/${pool.size}"
    }

    private fun loadPuzzle(puzzle: TacticPuzzle) {
        cancelPendingReply()
        currentPuzzle = puzzle
        position = ChessPosition.fromFen(puzzle.fen) ?: ChessPosition.start()
        stepIndex = 0
        lastMoveUci = null
        solvedCurrent = false
        awaitingOpponentReply = false
        hintStage = 0
        activeHintSquare = -1
        activeHintArrows = emptyList()

        setRetryHighlighted(false)
        updateHintButtonState()
        boardView.clearSelectionState()

        titleLabel.text = "${puzzle.title}  [${puzzle.difficulty}]"
        val sideVi = if (position.whiteToMove) "Trắng" else "Đen"
        setStatusMessage(
            message = "Bạn cầm $sideVi — tìm đòn chiến thuật tốt nhất!",
            colorHex = "#B8C8AE"
        )
        explanationLabel.text = ""
        explanationLabel.visibility = View.GONE

        refreshBoard()
    }

    private fun refreshBoard() {
        val checkSqName = if (position.isInCheck(position.whiteToMove)) {
            val kSq = position.kingSquare(position.whiteToMove)
            if (kSq >= 0) ChessPosition.squareName(kSq) else null
        } else {
            null
        }
        boardView.renderState(
            boardFen = position.boardFen(),
            orientation = currentPuzzle.orientation,
            lastMoveUci = lastMoveUci,
            checkSquare = checkSqName,
            suggestions = activeHintArrows,
            evaluation = null,
            premoveUci = null,
            hintHighlightSquare = activeHintSquare
        )
    }

    private fun handleUserMoveAttempt(fromSq: Int, toSq: Int, promotion: Char) {
        if (solvedCurrent || awaitingOpponentReply || stepIndex >= currentPuzzle.solution.size) {
            return
        }
        val legalMatch = position.legalMoves().firstOrNull { mv ->
            mv.from == fromSq && mv.to == toSq &&
                (mv.promotion == '\u0000' || mv.promotion == promotion.lowercaseChar())
        }
        if (legalMatch == null) {
            refreshBoard()
            return
        }

        val isSolutionMove = evaluateTrainerMove(position, currentPuzzle, stepIndex, legalMatch)
        if (!isSolutionMove) {
            val playedSan = position.toSan(legalMatch)
            setRetryHighlighted(true)
            setStatusMessage(
                message = "✗ Nước $playedSan chưa phải đòn tối ưu — thử lại hoặc bấm 💡 Gợi ý!",
                colorHex = COLOR_ERROR_RED
            )
            refreshBoard()
            return
        }

        setRetryHighlighted(false)
        val before = position
        val after = before.applyMove(legalMatch)
        position = after
        lastMoveUci = legalMatch.uci()
        MoveSoundPlayer.play(
            MoveSoundPlayer.classifyMoveSound(before, legalMatch, after),
            settingsStore.settings.soundEnabled
        )

        val playedStepIndex = stepIndex
        stepIndex += 1
        hintStage = 0
        activeHintSquare = -1
        activeHintArrows = emptyList()
        updateHintButtonState()

        val moveWhy = TacticsCatalog.explainTacticMove(currentPuzzle, playedStepIndex)
        explanationLabel.text = moveWhy
        explanationLabel.visibility = View.VISIBLE
        refreshBoard()

        if (stepIndex >= currentPuzzle.solution.size || position.isCheckmate()) {
            completeCurrentPuzzle(moveWhy)
            return
        }

        awaitingOpponentReply = true
        setStatusMessage(
            message = "✓ Nước chuẩn! Đang chờ đối thủ đáp trả…",
            colorHex = COLOR_TEXT_PRIMARY
        )
        val replyTask = Runnable {
            pendingReplyRunnable = null
            playScheduledOpponentReply()
        }
        pendingReplyRunnable = replyTask
        mainHandler.postDelayed(replyTask, OPPONENT_REPLY_DELAY_MS)
    }

    private fun playScheduledOpponentReply() {
        if (solvedCurrent || stepIndex >= currentPuzzle.solution.size) {
            awaitingOpponentReply = false
            return
        }
        val replyUci = currentPuzzle.solution[stepIndex]
        val replyMove = position.parseUciMove(replyUci)
        if (replyMove == null) {
            awaitingOpponentReply = false
            completeCurrentPuzzle(TacticsCatalog.explainTacticMove(currentPuzzle, 0))
            return
        }

        val before = position
        val after = before.applyMove(replyMove)
        position = after
        lastMoveUci = replyMove.uci()
        MoveSoundPlayer.play(
            MoveSoundPlayer.classifyMoveSound(before, replyMove, after),
            settingsStore.settings.soundEnabled
        )
        stepIndex += 1
        awaitingOpponentReply = false
        updateHintButtonState()
        refreshBoard()

        if (stepIndex >= currentPuzzle.solution.size || position.isCheckmate()) {
            completeCurrentPuzzle(
                TacticsCatalog.explainTacticMove(
                    currentPuzzle,
                    (stepIndex - 1).coerceAtLeast(0)
                )
            )
        } else {
            setStatusMessage(
                message = "Đối thủ vừa đáp trả — hãy tung đòn tiếp theo!",
                colorHex = COLOR_ACCENT_LIME
            )
        }
    }

    private fun completeCurrentPuzzle(latestMoveExplanation: String) {
        solvedCurrent = true
        awaitingOpponentReply = false
        settingsStore.markPuzzleSolved(currentPuzzle.id)
        updateHintButtonState()
        updateProgressBadge()
        refreshHubProgress()
        refreshPuzzleSpinnerItems()

        setStatusMessage(
            message = "✓ Chính xác! Đã hoàn thành bài tập — bấm Bài tiếp ⏭",
            colorHex = COLOR_SUCCESS_GREEN
        )
        val summaryLine = currentPuzzle.explanation.trim()
        explanationLabel.text = if (
            summaryLine.isNotEmpty() && !latestMoveExplanation.contains(summaryLine)
        ) {
            "$latestMoveExplanation\n$summaryLine"
        } else {
            latestMoveExplanation
        }
        explanationLabel.visibility = View.VISIBLE
        boardView.playSolvedCheckmarkAnimation()
    }

    private fun onHintClicked() {
        if (solvedCurrent || awaitingOpponentReply || stepIndex >= currentPuzzle.solution.size) {
            return
        }
        setRetryHighlighted(false)
        val expectedUci = currentPuzzle.solution[stepIndex]
        val fromSq = if (expectedUci.length >= 2) {
            ChessPosition.parseSquare(expectedUci.substring(0, 2))
        } else {
            -1
        }

        if (hintStage == 0) {
            hintStage = 1
            activeHintSquare = fromSq
            activeHintArrows = emptyList()
            setStatusMessage(
                message = "💡 Gợi ý: ${currentPuzzle.hint}",
                colorHex = "#7DD3FC"
            )
            refreshBoard()
        } else {
            hintStage = 2
            activeHintSquare = fromSq
            val parsed = position.parseUciMove(expectedUci)
            val san = if (parsed != null) position.toSan(parsed) else expectedUci
            activeHintArrows = listOf(
                MoveSuggestion(
                    move = expectedUci,
                    san = san,
                    category = MoveCategory.BRILLIANT
                )
            )
            setStatusMessage(
                message = "💡 Đòn tối ưu: $san — kéo quân theo mũi tên gợi ý!",
                colorHex = "#26C2A3"
            )
            explanationLabel.text = TacticsCatalog.explainTacticMove(currentPuzzle, stepIndex)
            explanationLabel.visibility = View.VISIBLE
            refreshBoard()
        }
    }

    private fun onRetryClicked() {
        loadPuzzle(currentPuzzle)
    }

    private fun onNextPuzzleClicked() {
        if (filteredPuzzles.isEmpty()) return
        val currentIdx = filteredPuzzles.indexOfFirst { it.id == currentPuzzle.id }
            .coerceAtLeast(0)
        val nextIdx = (currentIdx + 1) % filteredPuzzles.size
        val nextPuzzle = filteredPuzzles[nextIdx]
        loadPuzzle(nextPuzzle)
        refreshPuzzleSpinnerItems()
        boardView.playPuzzleTitleBanner(nextPuzzle.title, nextPuzzle.difficulty)
    }

    private fun updateHintButtonState() {
        val enabled = !solvedCurrent && !awaitingOpponentReply
        hintButton.isEnabled = enabled
        hintButton.alpha = if (enabled) 1f else 0.55f
    }

    private fun setRetryHighlighted(highlighted: Boolean) {
        retryButton.background = roundedDrawable(
            bgHex = if (highlighted) "#2E1E1D" else "#22291D",
            borderHex = if (highlighted) COLOR_ERROR_RED else "#3A4630",
            radiusDp = 9
        )
    }

    private fun setStatusMessage(message: String, colorHex: String) {
        statusLabel.text = message
        statusLabel.setTextColor(Color.parseColor(colorHex))
    }

    private fun cancelPendingReply() {
        pendingReplyRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingReplyRunnable = null
        awaitingOpponentReply = false
    }

    private fun createCardLayout(paddingDp: Int): LinearLayout {
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedDrawable(COLOR_BG_CARD, COLOR_BORDER_CARD, 12)
            val p = dp(paddingDp)
            setPadding(p, p, p, p)
        }
    }

    private fun createStyledButton(
        label: String,
        bgHex: String,
        borderHex: String,
        textHex: String,
        radiusDp: Int
    ): Button {
        return Button(context).apply {
            text = label
            isAllCaps = false
            minHeight = 0
            minimumHeight = 0
            minWidth = 0
            minimumWidth = 0
            stateListAnimator = null
            setPadding(dp(8), 0, dp(8), 0)
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor(textHex))
            background = roundedDrawable(bgHex, borderHex, radiusDp)
            filterTouchesWhenObscured = true
        }
    }

    private fun roundedDrawable(bgHex: String, borderHex: String, radiusDp: Int): GradientDrawable {
        return GradientDrawable().apply {
            setColor(Color.parseColor(bgHex))
            cornerRadius = dp(radiusDp).toFloat()
            setStroke(dp(1).coerceAtLeast(1), Color.parseColor(borderHex))
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        private const val PAGE_HUB = 0
        private const val PAGE_TRAINER = 1
        private const val MODE_TACTICS = "tactics"
        private const val MODE_PUZZLE = "puzzle"
        private const val ALL_CATEGORIES_LABEL = "Tất cả chủ đề"
        private const val OPPONENT_REPLY_DELAY_MS = 320L

        private const val COLOR_BG_ROOT = "#0D100C"
        private const val COLOR_BG_CARD = "#171B14"
        private const val COLOR_BORDER_CARD = "#2A3025"
        private const val COLOR_MOTIF_ROW_BG = "#171C13"
        private const val COLOR_MOTIF_ROW_BORDER = "#353F2C"
        private const val COLOR_ACCENT_LIME = "#D9FF61"
        private const val COLOR_TEXT_ON_LIME = "#12150D"
        private const val COLOR_EYEBROW = "#A9CA42"
        private const val COLOR_TEXT_PRIMARY = "#E8EBE2"
        private const val COLOR_TEXT_MUTED = "#929B89"
        private const val COLOR_ERROR_RED = "#FF837A"
        private const val COLOR_SUCCESS_GREEN = "#5BCF6A"

        internal fun findFirstUnsolvedIndex(
            puzzles: List<TacticPuzzle>,
            solvedIds: Set<String>
        ): Int {
            if (puzzles.isEmpty()) return 0
            val idx = puzzles.indexOfFirst { it.id !in solvedIds }
            return if (idx >= 0) idx else 0
        }

        internal fun evaluateTrainerMove(
            position: ChessPosition,
            puzzle: TacticPuzzle,
            stepIndex: Int,
            attemptedMove: ChessPosition.Move
        ): Boolean {
            if (stepIndex !in puzzle.solution.indices) return false
            if (attemptedMove.uci() == puzzle.solution[stepIndex]) return true
            return stepIndex == puzzle.solution.lastIndex &&
                position.applyMove(attemptedMove).isCheckmate()
        }

        internal fun formatPuzzleSelectorRow(puzzle: TacticPuzzle, isSolved: Boolean): String {
            val prefix = if (isSolved) "✓ " else ""
            return "$prefix[${puzzle.difficulty}] ${puzzle.title}"
        }
    }
}
