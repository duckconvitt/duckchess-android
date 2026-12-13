package com.duckchess.live.overlay

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import com.duckchess.live.R
import com.duckchess.live.chess.OpeningBook
import com.duckchess.live.chess.OpeningEntry
import com.duckchess.live.chess.PgnCodec
import com.duckchess.live.config.SettingsStore
import com.duckchess.live.model.LiveStateRepository
import com.duckchess.live.model.LiveStatusSnapshot
import com.duckchess.live.model.NormalizedRect
import kotlin.math.abs

/**
 * Minimalist, 100% auto-detecting draggable floating HUD (supports BOTH system WindowManager overlay
 * over external apps AND in-process FrameLayout container inside InAppChessActivity):
 * - Expanded Pill: 🦆 + Eval & Best Move | ↻ Sync | ⚙ Quick Settings | − Bubble | ✕ Stop
 * - Optional FLAG_SECURE rescue banner when external chess app blocks MediaProjection
 * - Collapsed Bubble: 48dp DuckChess badge logo, tap to expand
 */
class FloatingHudView(
    context: Context,
    private val windowManager: WindowManager?,
    private val windowLayoutParams: WindowManager.LayoutParams?,
    private val settingsStore: SettingsStore,
    private val callbacks: Callbacks
) : LinearLayout(context) {

    interface Callbacks {
        fun onSyncClicked()
        fun onStopClicked()
        fun onOpenInAppWebClicked() {}
    }

    private val pillRoot: LinearLayout
    private val blackScreenBanner: TextView
    private val blunderAlertBanner: TextView
    private val wittyCoachCard: LinearLayout
    private val wittyCoachAvatar: ImageView
    private val wittyCoachHeadline: TextView
    private val wittyCoachMessage: TextView
    private val bubbleRoot: LinearLayout
    private lateinit var quickPanel: LinearLayout
    private val summaryText: TextView
    private val statusText: TextView
    private val pvCompactText: TextView
    private val eloLabel: TextView
    private val eloSeek: SeekBar
    private val arrowsCb: CheckBox
    private val evalBarCb: CheckBox
    private val replyArrowCb: CheckBox
    private val wittyCb: CheckBox
    private val whiteOpeningBtn: TextView
    private val blackOpeningBtn: TextView
    private lateinit var openingDropdownScroll: ScrollView
    private lateinit var openingDropdownList: LinearLayout

    private var isCollapsed = false
    private var isQuickOpen = false
    private var activeOpeningPickerSide: String? = null // "white", "black", or null

    private val expandedBg = GradientDrawable().apply {
        setColor(Color.argb(252, 20, 24, 18))
        cornerRadius = dp(14).toFloat()
        setStroke(dp(1), Color.parseColor("#778E37"))
    }

    init {
        orientation = VERTICAL
        background = expandedBg
        setPadding(dp(8), dp(6), dp(8), dp(6))

        // 1. Expanded Pill Row
        pillRoot = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val logo = ImageView(context).apply {
            setImageResource(R.drawable.duckchess_logo)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        pillRoot.addView(logo, LayoutParams(dp(26), dp(26)).apply { marginEnd = dp(7) })

        val infoCol = LinearLayout(context).apply {
            orientation = VERTICAL
        }
        summaryText = TextView(context).apply {
            text = "0.0 · -"
            setTextColor(Color.parseColor("#D9FF61"))
            textSize = 12.5f
            paint.isFakeBoldText = true
        }
        statusText = TextView(context).apply {
            text = "Bấm ↻ để đồng bộ"
            setTextColor(Color.parseColor("#9DA893"))
            textSize = 9.5f
            maxLines = 1
        }
        infoCol.addView(summaryText)
        infoCol.addView(statusText)
        pillRoot.addView(infoCol, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
            marginEnd = dp(8)
        })

        val syncBtn = makeActionBtn("↻", "#D9FF61") { callbacks.onSyncClicked() }
        val gearBtn = makeActionBtn("⚙", "#E8EBE2") {
            isQuickOpen = !isQuickOpen
            if (!isQuickOpen) {
                activeOpeningPickerSide = null
                openingDropdownScroll.visibility = View.GONE
            }
            quickPanel.visibility = if (isQuickOpen) View.VISIBLE else View.GONE
            refreshLayoutSafe()
        }
        val minBtn = makeActionBtn("−", "#E8EBE2") { setCollapsed(true) }
        val closeBtn = makeActionBtn("✕", "#FF7A70") { callbacks.onStopClicked() }

        pillRoot.addView(syncBtn)
        pillRoot.addView(gearBtn)
        pillRoot.addView(minBtn)
        pillRoot.addView(closeBtn)
        addView(pillRoot)

        // 1b. Rescue banner when external chess app blocks screen capture via FLAG_SECURE
        blackScreenBanner = TextView(context).apply {
            text = "⚠ App cờ chặn quay màn hình · Bấm 🌐 Mở Web Cờ"
            setTextColor(Color.parseColor("#FFE082"))
            textSize = 10.5f
            paint.isFakeBoldText = true
            visibility = View.GONE
            setPadding(dp(8), dp(6), dp(8), dp(6))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#2B1D12"))
                cornerRadius = dp(8).toFloat()
                setStroke(dp(1), Color.parseColor("#FFB74D"))
            }
            setOnClickListener { callbacks.onOpenInAppWebClicked() }
        }
        addView(
            blackScreenBanner,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(5)
            }
        )

        // 1c. Blunder / Mistake Alert Banner
        blunderAlertBanner = TextView(context).apply {
            setTextColor(Color.parseColor("#FFDAD6"))
            textSize = 10.2f
            paint.isFakeBoldText = true
            visibility = View.GONE
            maxLines = 2
            setPadding(dp(8), dp(4), dp(8), dp(4))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#3B1616"))
                cornerRadius = dp(7).toFloat()
                setStroke(dp(1), Color.parseColor("#FA412D"))
            }
        }
        addView(
            blunderAlertBanner,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(4)
            }
        )

        // 1d. Witty_Alien Live Coach & Board Commentary Bubble
        wittyCoachCard = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(7), dp(5), dp(8), dp(5))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#182014"))
                cornerRadius = dp(10).toFloat()
                setStroke(dp(1), Color.parseColor("#475736"))
            }
        }
        wittyCoachAvatar = ImageView(context).apply {
            setImageResource(R.drawable.duckchess_logo)
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(dp(2), dp(2), dp(2), dp(2))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#0F120D"))
                setStroke(dp(2), Color.parseColor("#9AB37E"))
            }
        }
        wittyCoachCard.addView(wittyCoachAvatar, LayoutParams(dp(34), dp(34)).apply {
            marginEnd = dp(7)
        })
        val coachTextCol = LinearLayout(context).apply {
            orientation = VERTICAL
        }
        wittyCoachHeadline = TextView(context).apply {
            text = "👽 Witty_Alien"
            setTextColor(Color.parseColor("#D9FF61"))
            textSize = 10.2f
            paint.isFakeBoldText = true
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        wittyCoachMessage = TextView(context).apply {
            text = "Đang quan sát bàn cờ…"
            setTextColor(Color.parseColor("#E6ECE0"))
            textSize = 9.8f
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        coachTextCol.addView(wittyCoachHeadline)
        coachTextCol.addView(wittyCoachMessage)
        wittyCoachCard.addView(coachTextCol, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        addView(
            wittyCoachCard,
            LayoutParams(dp(240), LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(4)
            }
        )

        // 2. Quick Settings Popover (Elo + Toggles — 100% auto orientation & board region)
        quickPanel = LinearLayout(context).apply {
            orientation = VERTICAL
            visibility = View.GONE
            setPadding(dp(4), dp(6), dp(4), dp(2))
        }
        val eloRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val eloTitle = TextView(context).apply {
            text = "ELO: "
            setTextColor(Color.parseColor("#9DA893"))
            textSize = 11f
        }
        eloLabel = TextView(context).apply {
            setTextColor(Color.parseColor("#D9FF61"))
            textSize = 11f
            paint.isFakeBoldText = true
        }
        eloRow.addView(eloTitle)
        eloRow.addView(eloLabel)
        quickPanel.addView(eloRow)

        val initSettings = settingsStore.settings
        val initProgress = ((initSettings.elo ?: 3200) - 1320) / 50
        eloLabel.text = if (initSettings.elo == null) "Tối đa" else "${initSettings.elo}"
        eloSeek = SeekBar(context).apply {
            max = (3200 - 1320) / 50
            progress = initProgress.coerceIn(0, max)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    val v = 1320 + p * 50
                    eloLabel.text = if (v >= 3200) "Tối đa" else "$v"
                    if (fromUser) {
                        settingsStore.update { it.copy(elo = if (v >= 3200) null else v.coerceIn(1320, 3190)) }
                    }
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        quickPanel.addView(eloSeek, LayoutParams(dp(210), LayoutParams.WRAP_CONTENT))

        val togglesRow = LinearLayout(context).apply { orientation = HORIZONTAL }
        arrowsCb = CheckBox(context).apply {
            text = "Mũi tên"
            isChecked = initSettings.showOverlayArrows
            setTextColor(Color.parseColor("#E8EBE2"))
            textSize = 11f
            setOnCheckedChangeListener { _, checked ->
                settingsStore.update { it.copy(showOverlayArrows = checked) }
            }
        }
        evalBarCb = CheckBox(context).apply {
            text = "Eval Bar"
            isChecked = initSettings.showOverlayEvalBar
            setTextColor(Color.parseColor("#E8EBE2"))
            textSize = 11f
            setOnCheckedChangeListener { _, checked ->
                settingsStore.update { it.copy(showOverlayEvalBar = checked) }
            }
        }
        togglesRow.addView(arrowsCb)
        togglesRow.addView(evalBarCb)
        replyArrowCb = CheckBox(context).apply {
            text = "Đáp trả"
            isChecked = initSettings.showReplyArrow
            setTextColor(Color.parseColor("#E8EBE2"))
            textSize = 11f
            setOnCheckedChangeListener { _, checked ->
                settingsStore.update { it.copy(showReplyArrow = checked) }
            }
        }
        togglesRow.addView(replyArrowCb)
        quickPanel.addView(togglesRow)

        wittyCb = CheckBox(context).apply {
            text = "👽 Bình luận Witty_Alien"
            isChecked = initSettings.showWittyCommentary
            setTextColor(Color.parseColor("#D9FF61"))
            textSize = 11f
            setOnCheckedChangeListener { _, checked ->
                settingsStore.update { it.copy(showWittyCommentary = checked) }
            }
        }
        quickPanel.addView(wittyCb)

        pvCompactText = TextView(context).apply {
            text = "Multi-PV: -"
            setTextColor(Color.parseColor("#BAC7AE"))
            textSize = 10f
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(2), dp(2), dp(2), dp(4))
        }
        quickPanel.addView(pvCompactText, LayoutParams(dp(232), LayoutParams.WRAP_CONTENT))

        val copyRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            layoutParams = LayoutParams(dp(232), LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(4)
            }
        }
        val copyFenBtn = makeQuickChip("📋 Copy FEN") {
            copyToClipboard("FEN", LiveStateRepository.current.fen)
        }
        val copyPgnBtn = makeQuickChip("📜 Copy PGN") {
            val snap = LiveStateRepository.current
            val pgn = PgnCodec.exportPgn(snap.startingFen, snap.moveHistory)
            copyToClipboard("PGN", pgn)
        }
        copyRow.addView(copyFenBtn, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(5) })
        copyRow.addView(copyPgnBtn, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        quickPanel.addView(copyRow)

        // Compact White & Black Opening selectors (overlay-safe inline dropdown — no BadTokenException!)
        whiteOpeningBtn = makeOpeningSelectorButton()
        blackOpeningBtn = makeOpeningSelectorButton()

        quickPanel.addView(makeOpeningRow("♔ Trắng:", whiteOpeningBtn) {
            toggleOpeningDropdown("white")
        })
        quickPanel.addView(makeOpeningRow("♚ Đen:", blackOpeningBtn) {
            toggleOpeningDropdown("black")
        })

        openingDropdownList = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(dp(2), dp(2), dp(2), dp(2))
        }
        openingDropdownScroll = ScrollView(context).apply {
            visibility = View.GONE
            isVerticalScrollBarEnabled = true
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#11150E"))
                cornerRadius = dp(8).toFloat()
                setStroke(dp(1), Color.parseColor("#475736"))
            }
            setOnTouchListener { v, ev ->
                v.parent?.requestDisallowInterceptTouchEvent(true)
                false
            }
            addView(openingDropdownList)
        }
        quickPanel.addView(
            openingDropdownScroll,
            LayoutParams(dp(232), dp(146)).apply { topMargin = dp(5) }
        )
        refreshOpeningSelectorLabels()

        if (windowManager != null) {
            val openInAppBtn = TextView(context).apply {
                text = "🌐 Mở Chess.com / Lichess trong duckchess"
                gravity = Gravity.CENTER
                setTextColor(Color.parseColor("#D9FF61"))
                textSize = 10.8f
                paint.isFakeBoldText = true
                setPadding(dp(8), dp(6), dp(8), dp(6))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#1D2615"))
                    cornerRadius = dp(7).toFloat()
                    setStroke(dp(1), Color.parseColor("#637A2B"))
                }
                setOnClickListener { callbacks.onOpenInAppWebClicked() }
            }
            quickPanel.addView(
                openInAppBtn,
                LayoutParams(dp(232), LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) }
            )
        }

        addView(quickPanel)

        // 3. Collapsed Bubble -> Pure DuckChess Golden-Bordered Badge Logo (48dp)
        bubbleRoot = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        val bubbleLogo = ImageView(context).apply {
            setImageResource(R.drawable.duckchess_logo)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        bubbleRoot.addView(bubbleLogo, LayoutParams(dp(48), dp(48)))
        addView(bubbleRoot)

        setupDragBehavior()
    }

    fun render(snapshot: LiveStatusSnapshot) {
        val evalTxt = snapshot.analysis?.evaluation?.formatText() ?: "0.0"
        val bestTxt = snapshot.analysis?.bestSan ?: snapshot.analysis?.bestMove ?: "-"
        summaryText.text = if (snapshot.isProtectedBlackFrame && windowManager != null) {
            "⚠ Màn hình đen"
        } else {
            "$evalTxt · $bestTxt"
        }
        statusText.text = snapshot.statusMessage

        val shouldShowBanner = !isCollapsed && snapshot.isProtectedBlackFrame && windowManager != null
        val targetVis = if (shouldShowBanner) View.VISIBLE else View.GONE
        if (blackScreenBanner.visibility != targetVis) {
            blackScreenBanner.visibility = targetVis
            refreshLayoutSafe()
        }

        val alertMsg = snapshot.alertMessage
        val showAlert = !isCollapsed && !alertMsg.isNullOrBlank() && !shouldShowBanner
        val alertVis = if (showAlert) View.VISIBLE else View.GONE
        if (showAlert) {
            blunderAlertBanner.text = alertMsg
        }
        if (blunderAlertBanner.visibility != alertVis) {
            blunderAlertBanner.visibility = alertVis
            refreshLayoutSafe()
        }

        val cfg = settingsStore.settings
        val comment = snapshot.wittyComment
        val showCoach = !isCollapsed && cfg.showWittyCommentary && !shouldShowBanner && comment != null
        val coachVis = if (showCoach) View.VISIBLE else View.GONE
        if (showCoach && comment != null) {
            wittyCoachHeadline.text = comment.headline
            wittyCoachHeadline.setTextColor(Color.parseColor(comment.mood.accentHex))
            wittyCoachMessage.text = comment.message
            wittyCoachCard.background = GradientDrawable().apply {
                setColor(Color.parseColor(comment.mood.bgHex))
                cornerRadius = dp(10).toFloat()
                setStroke(dp(1), Color.parseColor(comment.mood.accentHex))
            }
            wittyCoachAvatar.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#0F120D"))
                setStroke(dp(2), Color.parseColor(comment.mood.accentHex))
            }
        }
        if (wittyCoachCard.visibility != coachVis) {
            wittyCoachCard.visibility = coachVis
            refreshLayoutSafe()
        }

        val pvSummary = snapshot.analysis?.pvLines?.take(3)?.joinToString(" · ") { line ->
            val sc = line.evaluation?.formatText() ?: ""
            "${line.rank}.${line.san}($sc)"
        }
        pvCompactText.text = if (!pvSummary.isNullOrBlank()) "PV: $pvSummary" else "Multi-PV: -"

        val eloVal = cfg.elo ?: 3200
        eloLabel.text = if (cfg.elo == null) "Tối đa" else "$eloVal"
        val targetProg = ((eloVal - 1320) / 50).coerceIn(0, eloSeek.max)
        if (eloSeek.progress != targetProg) eloSeek.progress = targetProg
        if (arrowsCb.isChecked != cfg.showOverlayArrows) arrowsCb.isChecked = cfg.showOverlayArrows
        if (evalBarCb.isChecked != cfg.showOverlayEvalBar) evalBarCb.isChecked = cfg.showOverlayEvalBar
        if (replyArrowCb.isChecked != cfg.showReplyArrow) replyArrowCb.isChecked = cfg.showReplyArrow
        if (wittyCb.isChecked != cfg.showWittyCommentary) wittyCb.isChecked = cfg.showWittyCommentary
        refreshOpeningSelectorLabels()
    }

    fun avoidBoardOverlap(boardNorm: NormalizedRect, screenH: Int) {
        if (isCollapsed || screenH <= 0) return
        val boardTopPx = (boardNorm.top * screenH).toInt()
        val boardBotPx = (boardNorm.bottom * screenH).toInt()
        val hudY = getHudY()
        val hudH = if (height > 0) height else dp(108)
        val overlaps = !(hudY + hudH <= boardTopPx || hudY >= boardBotPx)
        if (!overlaps) return

        val minTop = if (windowManager != null) dp(24) else dp(6)
        val newY = if (boardTopPx >= hudH + minTop + dp(8)) {
            (boardTopPx - hudH - dp(12)).coerceAtLeast(minTop)
        } else {
            (boardBotPx + dp(10)).coerceAtMost((screenH - hudH - dp(12)).coerceAtLeast(0))
        }
        setHudPosition(getHudX(), newY)
    }

    private fun setCollapsed(collapsed: Boolean) {
        isCollapsed = collapsed
        if (collapsed) {
            isQuickOpen = false
            activeOpeningPickerSide = null
            openingDropdownScroll.visibility = View.GONE
            quickPanel.visibility = View.GONE
            blackScreenBanner.visibility = View.GONE
            blunderAlertBanner.visibility = View.GONE
            wittyCoachCard.visibility = View.GONE
            pillRoot.visibility = View.GONE
            bubbleRoot.visibility = View.VISIBLE
            background = null
            setPadding(0, 0, 0, 0)
        } else {
            bubbleRoot.visibility = View.GONE
            pillRoot.visibility = View.VISIBLE
            background = expandedBg
            setPadding(dp(8), dp(6), dp(8), dp(6))
        }
        refreshLayoutSafe()
    }

    private fun makeOpeningRow(prefix: String, valueBtn: TextView, onClick: () -> Unit): LinearLayout {
        return LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LayoutParams(dp(232), LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(4)
            }
            addView(TextView(context).apply {
                text = prefix
                setTextColor(Color.parseColor("#9DA893"))
                textSize = 10.5f
                paint.isFakeBoldText = true
            }, LayoutParams(dp(54), LayoutParams.WRAP_CONTENT))

            valueBtn.setOnClickListener { onClick() }
            addView(valueBtn, LayoutParams(0, dp(28), 1f))
        }
    }

    private fun makeOpeningSelectorButton(): TextView {
        return TextView(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            textSize = 10.8f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(8), dp(2), dp(8), dp(2))
            background = selectorBtnBg(active = false)
        }
    }

    private fun selectorBtnBg(active: Boolean): GradientDrawable {
        return GradientDrawable().apply {
            setColor(Color.parseColor(if (active) "#242E1B" else "#1B2116"))
            cornerRadius = dp(7).toFloat()
            setStroke(dp(1), Color.parseColor(if (active) "#D9FF61" else "#38452D"))
        }
    }

    private fun compactOpeningName(entry: OpeningEntry): String {
        if (entry.key.isEmpty()) return "Mặc định (Tự do)"
        val idx = entry.label.indexOf(" (")
        return if (idx > 0) entry.label.substring(0, idx) else entry.label
    }

    private fun refreshOpeningSelectorLabels() {
        val cfg = settingsStore.settings
        val wEntry = OpeningBook.WHITE_OPENINGS.firstOrNull { it.key == cfg.whiteOpeningKey }
            ?: OpeningBook.WHITE_OPENINGS.first()
        val bEntry = OpeningBook.BLACK_OPENINGS.firstOrNull { it.key == cfg.blackOpeningKey }
            ?: OpeningBook.BLACK_OPENINGS.first()

        val wWarn = wEntry.key in OpeningBook.WARNING_OPENING_KEYS
        val bWarn = bEntry.key in OpeningBook.WARNING_OPENING_KEYS
        val wActive = activeOpeningPickerSide == "white"
        val bActive = activeOpeningPickerSide == "black"

        whiteOpeningBtn.text = "${compactOpeningName(wEntry)} ${if (wActive) "▴" else "▾"}"
        whiteOpeningBtn.setTextColor(
            Color.parseColor(
                when {
                    wWarn -> "#FF6B6B"
                    wEntry.key.isNotEmpty() -> "#D9FF61"
                    else -> "#E8EBE2"
                }
            )
        )
        whiteOpeningBtn.background = selectorBtnBg(wActive)

        blackOpeningBtn.text = "${compactOpeningName(bEntry)} ${if (bActive) "▴" else "▾"}"
        blackOpeningBtn.setTextColor(
            Color.parseColor(
                when {
                    bWarn -> "#FF6B6B"
                    bEntry.key.isNotEmpty() -> "#D9FF61"
                    else -> "#E8EBE2"
                }
            )
        )
        blackOpeningBtn.background = selectorBtnBg(bActive)
    }

    private fun toggleOpeningDropdown(side: String) {
        if (activeOpeningPickerSide == side) {
            activeOpeningPickerSide = null
            openingDropdownScroll.visibility = View.GONE
            refreshOpeningSelectorLabels()
            refreshLayoutSafe()
            return
        }

        activeOpeningPickerSide = side
        val entries = if (side == "white") OpeningBook.WHITE_OPENINGS else OpeningBook.BLACK_OPENINGS
        val selectedKey = if (side == "white") {
            settingsStore.settings.whiteOpeningKey
        } else {
            settingsStore.settings.blackOpeningKey
        }

        openingDropdownList.removeAllViews()
        var selectedRowView: View? = null

        for (entry in entries) {
            val isSelected = entry.key == selectedKey
            val isWarn = entry.key in OpeningBook.WARNING_OPENING_KEYS
            val row = TextView(context).apply {
                text = if (isSelected) "✓ ${entry.label}" else entry.label
                textSize = 10.8f
                setTypeface(null, if (isSelected || isWarn) Typeface.BOLD else Typeface.NORMAL)
                setTextColor(
                    Color.parseColor(
                        when {
                            isWarn -> "#FF6B6B"
                            isSelected -> "#D9FF61"
                            else -> "#E4E8DD"
                        }
                    )
                )
                setPadding(dp(8), dp(7), dp(8), dp(7))
                if (isSelected) {
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor("#222C19"))
                        cornerRadius = dp(6).toFloat()
                    }
                }
                setOnClickListener {
                    if (side == "white") {
                        settingsStore.update { it.copy(whiteOpeningKey = entry.key) }
                    } else {
                        settingsStore.update { it.copy(blackOpeningKey = entry.key) }
                    }
                    activeOpeningPickerSide = null
                    openingDropdownScroll.visibility = View.GONE
                    refreshOpeningSelectorLabels()
                    refreshLayoutSafe()
                }
            }
            if (isSelected) selectedRowView = row
            openingDropdownList.addView(
                row,
                LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
            )
        }

        openingDropdownScroll.visibility = View.VISIBLE
        refreshOpeningSelectorLabels()
        refreshLayoutSafe()
        selectedRowView?.let { target ->
            openingDropdownScroll.post {
                openingDropdownScroll.scrollTo(0, (target.top - dp(24)).coerceAtLeast(0))
            }
        }
    }

    private fun getHudX(): Int {
        if (windowLayoutParams != null) return windowLayoutParams.x
        return (layoutParams as? MarginLayoutParams)?.leftMargin ?: 0
    }

    private fun getHudY(): Int {
        if (windowLayoutParams != null) return windowLayoutParams.y
        return (layoutParams as? MarginLayoutParams)?.topMargin ?: 0
    }

    private fun setHudPosition(newX: Int, newY: Int) {
        val wm = windowManager
        val wlp = windowLayoutParams
        if (wm != null && wlp != null) {
            wlp.x = newX
            wlp.y = newY
            try {
                wm.updateViewLayout(this, wlp)
            } catch (_: Exception) {
            }
        } else {
            val mlp = layoutParams as? MarginLayoutParams ?: return
            val pView = parent as? View
            val maxX = if (pView != null && pView.width > dp(48)) {
                (pView.width - dp(48)).coerceAtLeast(0)
            } else Int.MAX_VALUE
            val maxY = if (pView != null && pView.height > dp(48)) {
                (pView.height - dp(48)).coerceAtLeast(0)
            } else Int.MAX_VALUE
            mlp.leftMargin = newX.coerceIn(0, maxX)
            mlp.topMargin = newY.coerceIn(0, maxY)
            requestLayout()
        }
    }

    private fun refreshLayoutSafe() {
        val wm = windowManager
        val wlp = windowLayoutParams
        if (wm != null && wlp != null) {
            try {
                wm.updateViewLayout(this, wlp)
            } catch (_: Exception) {
            }
        } else {
            requestLayout()
            invalidate()
        }
    }

    private fun makeQuickChip(label: String, onClick: () -> Unit): TextView {
        return TextView(context).apply {
            text = label
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#E8EBE2"))
            textSize = 10f
            paint.isFakeBoldText = true
            setPadding(dp(6), dp(5), dp(6), dp(5))
            background = selectorBtnBg(active = false)
            setOnClickListener { onClick() }
        }
    }

    private fun copyToClipboard(label: String, text: String) {
        try {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(ClipData.newPlainText(label, text))
            Toast.makeText(context, "Đã sao chép $label", Toast.LENGTH_SHORT).show()
        } catch (_: Throwable) {
        }
    }

    private fun makeActionBtn(label: String, colorHex: String, onClick: () -> Unit): TextView {
        return TextView(context).apply {
            text = label
            setTextColor(Color.parseColor(colorHex))
            textSize = 15f
            setPadding(dp(7), dp(3), dp(7), dp(3))
            setOnClickListener { onClick() }
        }
    }

    private fun setupDragBehavior() {
        var initX = 0
        var initY = 0
        var touchX = 0f
        var touchY = 0f
        var moved = false

        setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    initX = getHudX()
                    initY = getHudY()
                    touchX = event.rawX
                    touchY = event.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - touchX
                    val dy = event.rawY - touchY
                    if (abs(dx) > dp(4) || abs(dy) > dp(4)) moved = true
                    setHudPosition(initX + dx.toInt(), initY + dy.toInt())
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved && isCollapsed) {
                        setCollapsed(false)
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
