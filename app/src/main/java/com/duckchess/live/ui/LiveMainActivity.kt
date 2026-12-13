package com.duckchess.live.ui

import android.Manifest
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.duckchess.live.R
import com.duckchess.live.chess.ChessPosition
import com.duckchess.live.chess.OpeningBook
import com.duckchess.live.chess.OpeningEntry
import com.duckchess.live.chess.PgnCodec
import com.duckchess.live.config.SettingsListener
import com.duckchess.live.config.SettingsStore
import com.duckchess.live.engine.MoveQualityClassifier
import com.duckchess.live.engine.StockfishUciEngine
import com.duckchess.live.engine.WittyCommentator
import com.duckchess.live.model.AnalysisSnapshot
import com.duckchess.live.model.LiveSettings
import com.duckchess.live.model.LiveStateListener
import com.duckchess.live.model.LiveStateRepository
import com.duckchess.live.model.LiveStatusSnapshot
import com.duckchess.live.model.MoveRecord
import com.duckchess.live.service.LiveAnalyzerService

/**
 * Single-screen Live & Offline Control Center for Android (v3.0).
 * Supports Multi-PV lines, FEN/PGN import & export, interactive move history playback,
 * side accuracy & Blunder/Mistake alerts.
 */
class LiveMainActivity : AppCompatActivity(), LiveStateListener, SettingsListener {
    private lateinit var settingsStore: SettingsStore
    private lateinit var offlineStockfish: StockfishUciEngine

    private lateinit var toggleBtn: Button
    private lateinit var syncBtn: Button
    private lateinit var statusLabel: TextView
    private lateinit var alertBanner: TextView
    private lateinit var wittyCard: LinearLayout
    private lateinit var wittyAvatar: ImageView
    private lateinit var wittyMoodTag: TextView
    private lateinit var wittyHeadline: TextView
    private lateinit var wittyMessage: TextView
    private lateinit var turnLabel: TextView
    private lateinit var accuracyLabel: TextView
    private lateinit var previewBoard: ChessPreviewView
    private lateinit var historyStatusLabel: TextView
    private lateinit var historyChipsRow: LinearLayout
    private lateinit var historyScroll: HorizontalScrollView
    private lateinit var pvHeaderLabel: TextView
    private lateinit var pvLinesContainer: LinearLayout
    private lateinit var eloLabel: TextView
    private lateinit var eloSeek: SeekBar
    private lateinit var whiteSpinner: Spinner
    private lateinit var blackSpinner: Spinner

    // null = live / latest move; >= 0 = inspecting specific ply (0 = startingFen, 1..N = moveHistory[ply-1])
    private var inspectPly: Int? = null
    private var inspectedAnalysis: AnalysisSnapshot? = null
    private var previewFlipOverride: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settingsStore = SettingsStore.get(this)
        offlineStockfish = StockfishUciEngine(this)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1001)
            }
        }

        val rootScroll = buildContentView()
        ViewCompat.setOnApplyWindowInsetsListener(rootScroll) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        setContentView(rootScroll)
        LiveStateRepository.addListener(this)
        settingsStore.addListener(this)
    }

    override fun onResume() {
        super.onResume()
        LiveStateRepository.setMainActivityVisible(true)
        syncControlsFromSettings()
        onStateChanged(LiveStateRepository.current)
    }

    private fun syncControlsFromSettings() {
        val cur = settingsStore.settings
        val eloVal = cur.elo ?: 3200
        eloLabel.text = if (cur.elo == null) "Tối đa" else "$eloVal"
        val targetProg = ((eloVal - 1320) / 50).coerceIn(0, eloSeek.max)
        if (eloSeek.progress != targetProg) eloSeek.progress = targetProg

        val wIdx = OpeningBook.WHITE_OPENINGS.indexOfFirst { it.key == cur.whiteOpeningKey }.coerceAtLeast(0)
        if (whiteSpinner.selectedItemPosition != wIdx) whiteSpinner.setSelection(wIdx, false)

        val bIdx = OpeningBook.BLACK_OPENINGS.indexOfFirst { it.key == cur.blackOpeningKey }.coerceAtLeast(0)
        if (blackSpinner.selectedItemPosition != bIdx) blackSpinner.setSelection(bIdx, false)
    }

    override fun onPause() {
        LiveStateRepository.setMainActivityVisible(false)
        super.onPause()
    }

    override fun onDestroy() {
        LiveStateRepository.removeListener(this)
        settingsStore.removeListener(this)
        offlineStockfish.shutdown()
        super.onDestroy()
    }

    override fun onSettingsChanged(settings: LiveSettings) {
        val snap = LiveStateRepository.current
        if (!snap.serviceRunning && !snap.inAppModeActive) {
            analyzeCurrentTargetAsync(snap)
        }
    }

    private fun buildContentView(): View {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0F120D"))
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(22))
        }
        scroll.addView(root)

        // Header
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(10))
        }
        val logo = ImageView(this).apply {
            setImageResource(R.drawable.duckchess_logo)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        header.addView(logo, LinearLayout.LayoutParams(dp(40), dp(40)).apply { marginEnd = dp(10) })

        val titleCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titleCol.addView(TextView(this).apply {
            text = "duckchess"
            setTextColor(Color.parseColor("#F2F4EB"))
            textSize = 20f
            setTypeface(null, Typeface.BOLD)
        })
        titleCol.addView(TextView(this).apply {
            text = "ANDROID LIVE ANALYZER · v3.1"
            setTextColor(Color.parseColor("#8FA17D"))
            textSize = 10.5f
            letterSpacing = 0.08f
        })
        header.addView(titleCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        val gearBtn = Button(this).apply {
            text = "⚙"
            textSize = 18f
            setTextColor(Color.parseColor("#E8EBE2"))
            background = cardBg("#1A2016", "#313C28", 10)
            setOnClickListener { openSettingsDialog() }
        }
        header.addView(gearBtn, LinearLayout.LayoutParams(dp(42), dp(42)))
        root.addView(header)

        // Action & Status Card
        val actionCard = makeCard()

        val inAppWebBtn = Button(this).apply {
            text = "🌐 Chơi Ngay Trong App (Chess.com / Lichess)"
            setTextColor(Color.parseColor("#0F120D"))
            textSize = 13.5f
            setTypeface(null, Typeface.BOLD)
            background = solidBg("#D9FF61", 10)
            setOnClickListener {
                InAppChessActivity.launch(this@LiveMainActivity)
            }
        }
        actionCard.addView(
            inAppWebBtn,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(46)).apply {
                bottomMargin = dp(4)
            }
        )
        actionCard.addView(TextView(this).apply {
            text = "Khuyên dùng: Không cần cấp quyền quay màn hình · Không lo màn hình đen trên app Chess.com"
            setTextColor(Color.parseColor("#9AB37E"))
            textSize = 11f
            setPadding(dp(2), 0, dp(2), dp(10))
        })

        val btnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        toggleBtn = Button(this).apply {
            text = "▶ Bật Khung Nổi Ngoài App"
            setTextColor(Color.parseColor("#E8EBE2"))
            setTypeface(null, Typeface.BOLD)
            background = cardBg("#222B1B", "#5E7429", 10)
            setOnClickListener { onPrimaryActionClicked() }
        }
        syncBtn = Button(this).apply {
            text = "↻ Đồng bộ"
            setTextColor(Color.parseColor("#E8EBE2"))
            background = cardBg("#22291D", "#3A4630", 10)
            setOnClickListener {
                startService(Intent(this@LiveMainActivity, LiveAnalyzerService::class.java).apply {
                    action = LiveAnalyzerService.ACTION_SYNC_NOW
                })
            }
        }
        btnRow.addView(toggleBtn, LinearLayout.LayoutParams(0, dp(42), 1.7f).apply { marginEnd = dp(8) })
        btnRow.addView(syncBtn, LinearLayout.LayoutParams(0, dp(42), 1f))
        actionCard.addView(btnRow)

        statusLabel = TextView(this).apply {
            text = "Mở Web Cờ trong app hoặc bật Khung nổi để phân tích trực tiếp"
            setTextColor(Color.parseColor("#A5B09B"))
            textSize = 12f
            setPadding(0, dp(8), 0, 0)
        }
        actionCard.addView(statusLabel)

        alertBanner = TextView(this).apply {
            visibility = View.GONE
            setTextColor(Color.parseColor("#FFDAD6"))
            textSize = 11.5f
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(10), dp(7), dp(10), dp(7))
            background = cardBg("#3B1616", "#FA412D", 8)
        }
        actionCard.addView(
            alertBanner,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8)
            }
        )
        root.addView(actionCard)

        // Witty_Alien Live Commentary & Board Review Card
        wittyCard = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = cardBg("#182014", "#475736", 14)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        wittyAvatar = ImageView(this).apply {
            setImageResource(R.drawable.duckchess_logo)
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(dp(2), dp(2), dp(2), dp(2))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#0F120D"))
                setStroke(dp(2), Color.parseColor("#9AB37E"))
            }
        }
        wittyCard.addView(wittyAvatar, LinearLayout.LayoutParams(dp(52), dp(52)).apply {
            marginEnd = dp(10)
        })
        val wittyTextCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val wittyTopRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        wittyMoodTag = TextView(this).apply {
            text = "🧠 NHẬN XÉT"
            textSize = 9.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#0F120D"))
            background = solidBg("#9AB37E", 5)
            setPadding(dp(6), dp(2), dp(6), dp(2))
        }
        wittyTopRow.addView(wittyMoodTag, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { marginEnd = dp(6) })
        wittyTopRow.addView(TextView(this).apply {
            text = "Witty_Alien"
            setTextColor(Color.parseColor("#8FA17D"))
            textSize = 10.5f
            setTypeface(null, Typeface.BOLD)
        })
        wittyTextCol.addView(wittyTopRow)

        wittyHeadline = TextView(this).apply {
            text = "👽 Witty_Alien sẵn sàng!"
            setTextColor(Color.parseColor("#D9FF61"))
            textSize = 12.5f
            setTypeface(null, Typeface.BOLD)
            setPadding(0, dp(3), 0, dp(2))
        }
        wittyMessage = TextView(this).apply {
            text = "Mở bàn cờ hoặc dán FEN/PGN để tôi soi thế cờ & gợi ý thí quân chuẩn Alien Gambit!"
            setTextColor(Color.parseColor("#E8EBE2"))
            textSize = 11.5f
        }
        wittyTextCol.addView(wittyHeadline)
        wittyTextCol.addView(wittyMessage)
        wittyCard.addView(wittyTextCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(wittyCard)

        // Preview + Move History + FEN/PGN Card
        val boardCard = makeCard()
        val turnRow = LinearLayout(this).apply {
            orientation = HORIZONTAL_OR_VERTICAL_ROW
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(6))
        }
        turnLabel = TextView(this).apply {
            text = "Trắng đến lượt · Nước 1"
            setTextColor(Color.parseColor("#D9FF61"))
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
        }
        turnRow.addView(turnLabel, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        accuracyLabel = TextView(this).apply {
            text = ""
            setTextColor(Color.parseColor("#B8C5AC"))
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            setPadding(0, 0, dp(8), 0)
        }
        turnRow.addView(accuracyLabel)

        val flipBtn = TextView(this).apply {
            text = "⇅ Xoay"
            setTextColor(Color.parseColor("#E8EBE2"))
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(8), dp(4), dp(8), dp(4))
            background = cardBg("#20261C", "#38452D", 7)
            setOnClickListener {
                previewFlipOverride = !previewFlipOverride
                onStateChanged(LiveStateRepository.current)
            }
        }
        turnRow.addView(flipBtn)
        boardCard.addView(turnRow)

        previewBoard = ChessPreviewView(this)
        boardCard.addView(previewBoard, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ))

        // History Navigation Bar
        val navRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, dp(4))
        }
        historyStatusLabel = TextView(this).apply {
            text = "Trực tiếp"
            setTextColor(Color.parseColor("#9AB37E"))
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
        }
        navRow.addView(historyStatusLabel, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        navRow.addView(makeSmallNavBtn("|◀") { jumpToPly(0) })
        navRow.addView(makeSmallNavBtn("◀") { stepPly(-1) })
        navRow.addView(makeSmallNavBtn("▶") { stepPly(1) })
        navRow.addView(makeSmallNavBtn("Live ▶|") { jumpToLive() })
        boardCard.addView(navRow)

        historyChipsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        historyScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setPadding(0, dp(2), 0, dp(8))
            addView(historyChipsRow)
        }
        boardCard.addView(historyScroll)

        // FEN / PGN Toolbar
        val ioRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(2), 0, 0)
        }
        ioRow.addView(makeIoButton("📋 Copy FEN") {
            val fen = currentDisplayedFen(LiveStateRepository.current)
            copyToClipboard("FEN", fen)
        }, LinearLayout.LayoutParams(0, dp(36), 1f).apply { marginEnd = dp(6) })

        ioRow.addView(makeIoButton("📥 Nhập FEN/PGN") {
            openImportDialog()
        }, LinearLayout.LayoutParams(0, dp(36), 1.15f).apply { marginEnd = dp(6) })

        ioRow.addView(makeIoButton("📤 Xuất PGN") {
            openExportPgnDialog()
        }, LinearLayout.LayoutParams(0, dp(36), 1f))
        boardCard.addView(ioRow)
        root.addView(boardCard)

        // Multi-PV Analysis Card
        val pvCard = makeCard()
        pvHeaderLabel = TextView(this).apply {
            text = "PHÂN TÍCH MULTI-PV"
            setTextColor(Color.parseColor("#8FA17D"))
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            setPadding(0, 0, 0, dp(6))
        }
        pvCard.addView(pvHeaderLabel)
        pvLinesContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        pvCard.addView(pvLinesContainer)
        root.addView(pvCard)

        // Teaching Elo & Opening Card
        val teachCard = makeCard()
        val eloHeader = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        eloHeader.addView(TextView(this).apply {
            text = "MỨC ELO GIẢNG DẠY"
            setTextColor(Color.parseColor("#8FA17D"))
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        eloLabel = TextView(this).apply {
            setTextColor(Color.parseColor("#D9FF61"))
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
        }
        eloHeader.addView(eloLabel)
        teachCard.addView(eloHeader)

        val cur = settingsStore.settings
        val initElo = cur.elo ?: 3200
        eloLabel.text = if (cur.elo == null) "Tối đa" else "$initElo"
        eloSeek = SeekBar(this).apply {
            max = (3200 - 1320) / 50
            progress = ((initElo - 1320) / 50).coerceIn(0, max)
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
        teachCard.addView(eloSeek)

        teachCard.addView(makeLabel("KHAI CUỘC TRẮNG"))
        whiteSpinner = createOpeningSpinner(OpeningBook.WHITE_OPENINGS, cur.whiteOpeningKey) { key ->
            settingsStore.update { it.copy(whiteOpeningKey = key) }
        }
        teachCard.addView(whiteSpinner)

        teachCard.addView(makeLabel("KHAI CUỘC ĐEN"))
        blackSpinner = createOpeningSpinner(OpeningBook.BLACK_OPENINGS, cur.blackOpeningKey) { key ->
            settingsStore.update { it.copy(blackOpeningKey = key) }
        }
        teachCard.addView(blackSpinner)
        root.addView(teachCard)

        return scroll
    }

    private fun jumpToPly(ply: Int) {
        val snap = LiveStateRepository.current
        val maxPly = snap.moveHistory.size
        val clamped = ply.coerceIn(0, maxPly)
        inspectPly = if (clamped == maxPly && (snap.serviceRunning || snap.inAppModeActive)) null else clamped
        inspectedAnalysis = null
        onStateChanged(snap)
        analyzeCurrentTargetAsync(snap)
    }

    private fun stepPly(delta: Int) {
        val snap = LiveStateRepository.current
        val maxPly = snap.moveHistory.size
        if (maxPly == 0) return
        val cur = inspectPly ?: maxPly
        jumpToPly((cur + delta).coerceIn(0, maxPly))
    }

    private fun jumpToLive() {
        inspectPly = null
        inspectedAnalysis = null
        onStateChanged(LiveStateRepository.current)
    }

    private fun currentDisplayedFen(snap: LiveStatusSnapshot): String {
        val ply = inspectPly
        if (ply == null || snap.moveHistory.isEmpty()) return snap.fen
        return if (ply <= 0) snap.startingFen else snap.moveHistory[(ply - 1).coerceIn(0, snap.moveHistory.lastIndex)].fenAfter
    }

    private fun analyzeCurrentTargetAsync(snap: LiveStatusSnapshot) {
        val targetFen = currentDisplayedFen(snap)
        val pos = ChessPosition.fromFen(targetFen) ?: return
        val cfg = settingsStore.settings
        val openingKey = if (pos.whiteToMove) cfg.whiteOpeningKey else cfg.blackOpeningKey

        offlineStockfish.analyzeAsync(pos, cfg.movetimeMs, cfg.moveCount, cfg.elo) { raw ->
            val adjusted = if (openingKey.isNotEmpty()) {
                val withOpening = OpeningBook.applyOpeningPreference(pos, raw.suggestions, openingKey).take(cfg.moveCount)
                raw.copy(
                    bestMove = withOpening.firstOrNull()?.move ?: raw.bestMove,
                    bestSan = withOpening.firstOrNull()?.san ?: raw.bestSan,
                    suggestions = withOpening
                )
            } else {
                raw
            }
            runOnUiThread {
                val latest = LiveStateRepository.current
                if (currentDisplayedFen(latest) != targetFen) return@runOnUiThread
                if (inspectPly != null) {
                    inspectedAnalysis = adjusted
                    onStateChanged(latest)
                } else if (!latest.serviceRunning && !latest.inAppModeActive) {
                    val wc = WittyCommentator.comment(
                        pos = pos,
                        orientation = latest.orientation,
                        analysis = adjusted,
                        lastMove = latest.moveHistory.lastOrNull()
                    )
                    LiveStateRepository.update { it.copy(analysis = adjusted, wittyComment = wc) }
                }
            }
        }
    }

    private fun openImportDialog() {
        val input = EditText(this).apply {
            hint = "Dán chuỗi FEN hoặc PGN tại đây…"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 4
            maxLines = 8
            setTextColor(Color.parseColor("#F2F4EB"))
            setHintTextColor(Color.parseColor("#76826C"))
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        val wrap = FrameLayout(this).apply {
            setPadding(dp(16), dp(8), dp(16), dp(4))
            addView(input)
        }
        AlertDialog.Builder(this)
            .setTitle("📥 Nhập FEN hoặc PGN")
            .setView(wrap)
            .setPositiveButton("Phân tích") { _, _ ->
                val raw = input.text?.toString().orEmpty()
                val parsed = PgnCodec.parseFenOrPgn(raw)
                if (parsed == null) {
                    Toast.makeText(this, "FEN hoặc PGN không hợp lệ", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                inspectPly = if (parsed.moves.isNotEmpty()) parsed.moves.size else null
                inspectedAnalysis = null
                val pos = parsed.finalPosition
                val checkSq = if (pos.isInCheck(pos.whiteToMove)) {
                    val k = pos.kingSquare(pos.whiteToMove)
                    if (k >= 0) ChessPosition.squareName(k) else null
                } else null
                val lastRec = parsed.moves.lastOrNull()
                LiveStateRepository.update {
                    it.copy(
                        fen = pos.toFen(),
                        boardFen = pos.boardFen(),
                        startingFen = parsed.startingFen,
                        whiteToMove = pos.whiteToMove,
                        fullmoveNumber = pos.fullmoveNumber,
                        lastMoveUci = lastRec?.uci,
                        lastMoveSan = lastRec?.san,
                        lastMoveQuality = null,
                        lastMoveCpLoss = 0,
                        checkSquare = checkSq,
                        alertMessage = null,
                        analysis = null,
                        moveHistory = parsed.moves,
                        whiteAccuracy = null,
                        blackAccuracy = null,
                        statusMessage = if (parsed.moves.isEmpty()) {
                            "Đang phân tích FEN thủ công"
                        } else {
                            "Đã nạp PGN (${parsed.moves.size} nước)"
                        }
                    )
                }
                analyzeCurrentTargetAsync(LiveStateRepository.current)
            }
            .setNegativeButton("Huỷ", null)
            .show()
    }

    private fun openExportPgnDialog() {
        val snap = LiveStateRepository.current
        val pgn = PgnCodec.exportPgn(snap.startingFen, snap.moveHistory)
        val preview = TextView(this).apply {
            text = pgn
            setTextColor(Color.parseColor("#E8EBE2"))
            textSize = 11.5f
            setTextIsSelectable(true)
            setPadding(dp(16), dp(10), dp(16), dp(10))
        }
        val scroll = ScrollView(this).apply { addView(preview) }
        AlertDialog.Builder(this)
            .setTitle("📤 Xuất PGN (${snap.moveHistory.size} nước)")
            .setView(scroll)
            .setPositiveButton("Sao chép") { _, _ ->
                copyToClipboard("PGN", pgn)
            }
            .setNeutralButton("Chia sẻ") { _, _ ->
                val share = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_SUBJECT, "duckchess PGN")
                    putExtra(Intent.EXTRA_TEXT, pgn)
                }
                startActivity(Intent.createChooser(share, "Chia sẻ PGN"))
            }
            .setNegativeButton("Đóng", null)
            .show()
    }

    private fun copyToClipboard(label: String, text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText(label, text))
        Toast.makeText(this, "Đã sao chép $label", Toast.LENGTH_SHORT).show()
    }

    private fun createOpeningSpinner(
        entries: List<OpeningEntry>,
        selectedKey: String,
        onSelected: (String) -> Unit
    ): Spinner {
        val adapter = object : ArrayAdapter<OpeningEntry>(this, android.R.layout.simple_spinner_item, entries) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val tv = super.getView(position, convertView, parent) as TextView
                val item = entries[position]
                tv.text = item.label
                val warn = item.key in OpeningBook.WARNING_OPENING_KEYS
                tv.setTextColor(Color.parseColor(if (warn) "#FF6B6B" else "#E8EBE2"))
                tv.setTypeface(null, if (warn) Typeface.BOLD else Typeface.NORMAL)
                tv.textSize = 13f
                return tv
            }

            override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View {
                val tv = super.getDropDownView(position, convertView, parent) as TextView
                val item = entries[position]
                tv.text = item.label
                tv.setBackgroundColor(Color.parseColor("#171B14"))
                val warn = item.key in OpeningBook.WARNING_OPENING_KEYS
                tv.setTextColor(Color.parseColor(if (warn) "#FF6B6B" else "#E8EBE2"))
                tv.setTypeface(null, if (warn) Typeface.BOLD else Typeface.NORMAL)
                tv.setPadding(dp(12), dp(10), dp(12), dp(10))
                return tv
            }
        }
        return Spinner(this).apply {
            this.adapter = adapter
            background = cardBg("#20261C", "#313C28", 8)
            val idx = entries.indexOfFirst { it.key == selectedKey }.coerceAtLeast(0)
            setSelection(idx, false)
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                    onSelected(entries[pos].key)
                }
                override fun onNothingSelected(p: AdapterView<*>?) {}
            }
        }
    }

    private fun onPrimaryActionClicked() {
        if (!Settings.canDrawOverlays(this)) {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            return
        }
        if (LiveAnalyzerService.isRunning()) {
            startService(Intent(this, LiveAnalyzerService::class.java).apply {
                action = LiveAnalyzerService.ACTION_STOP
            })
            return
        }
        val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val captureIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            mgr.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            mgr.createScreenCaptureIntent()
        }
        @Suppress("DEPRECATION")
        startActivityForResult(captureIntent, REQ_MEDIA_PROJECTION)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_MEDIA_PROJECTION && resultCode == RESULT_OK && data != null) {
            val svc = Intent(this, LiveAnalyzerService::class.java).apply {
                action = LiveAnalyzerService.ACTION_START_PROJECTION
                putExtra(LiveAnalyzerService.EXTRA_RESULT_CODE, resultCode)
                putExtra(LiveAnalyzerService.EXTRA_RESULT_DATA, data)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(svc)
            } else {
                startService(svc)
            }
        }
    }

    private fun openSettingsDialog() {
        val cfg = settingsStore.settings
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(14), dp(18), dp(8))
            setBackgroundColor(Color.parseColor("#171B14"))
        }

        val timeOptions = listOf("0.2 giây (Siêu nhanh)" to 200, "0.4 giây (Mặc định)" to 400, "1 giây (Cân bằng)" to 1000, "2.5 giây (Sâu)" to 2500)
        box.addView(makeLabel("THỜI GIAN SUY NGHĨ STOCKFISH"))
        val timeSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@LiveMainActivity, android.R.layout.simple_spinner_dropdown_item, timeOptions.map { it.first })
            setSelection(timeOptions.indexOfFirst { it.second == cfg.movetimeMs }.coerceAtLeast(1))
        }
        box.addView(timeSpinner)

        box.addView(makeLabel("SỐ MŨI TÊN GỢI Ý (MULTI-PV)"))
        val countOptions = listOf("1 nước" to 1, "2 nước" to 2, "3 nước" to 3, "4 nước" to 4)
        val countSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@LiveMainActivity, android.R.layout.simple_spinner_dropdown_item, countOptions.map { it.first })
            setSelection((cfg.moveCount - 1).coerceIn(0, 3))
        }
        box.addView(countSpinner)

        val arrowsCb = CheckBox(this).apply {
            text = "Hiện mũi tên trực tiếp trên bàn cờ thật"
            isChecked = cfg.showOverlayArrows
            setTextColor(Color.parseColor("#E8EBE2"))
        }
        val evalCb = CheckBox(this).apply {
            text = "Hiện thanh đánh giá (Eval Bar)"
            isChecked = cfg.showOverlayEvalBar
            setTextColor(Color.parseColor("#E8EBE2"))
        }
        val replyCb = CheckBox(this).apply {
            text = "Hiện mũi tên đáp trả dự kiến (PV[1])"
            isChecked = cfg.showReplyArrow
            setTextColor(Color.parseColor("#E8EBE2"))
        }
        val blunderCb = CheckBox(this).apply {
            text = "Cảnh báo Blunder / Sai lầm trực tiếp"
            isChecked = cfg.showBlunderAlerts
            setTextColor(Color.parseColor("#E8EBE2"))
        }
        val wittyCb = CheckBox(this).apply {
            text = "Hiện Witty_Alien bình luận & nhận xét bàn cờ"
            isChecked = cfg.showWittyCommentary
            setTextColor(Color.parseColor("#D9FF61"))
        }
        box.addView(arrowsCb)
        box.addView(evalCb)
        box.addView(replyCb)
        box.addView(blunderCb)
        box.addView(wittyCb)

        box.addView(makeLabel("ĐỘ ĐẬM MŨI TÊN (${cfg.arrowOpacityPercent}%)"))
        val alphaSeek = SeekBar(this).apply {
            max = 80
            progress = (cfg.arrowOpacityPercent - 20).coerceIn(0, 80)
        }
        box.addView(alphaSeek)

        val clearThemesBtn = Button(this).apply {
            val count = LiveStateRepository.current.learnedThemeCount
            text = "Xoá bộ nhớ bộ cờ đã học ($count/12)"
            setTextColor(Color.parseColor("#FF7A70"))
            background = cardBg("#231A1A", "#523232", 8)
            setOnClickListener {
                startService(Intent(this@LiveMainActivity, LiveAnalyzerService::class.java).apply {
                    action = LiveAnalyzerService.ACTION_CLEAR_THEMES
                })
                text = "Đã xoá bộ nhớ giao diện (0/12)"
            }
        }
        box.addView(clearThemesBtn, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(40)
        ).apply { topMargin = dp(10) })

        AlertDialog.Builder(this)
            .setTitle("⚙ Cài đặt phân tích & hiển thị")
            .setView(box)
            .setPositiveButton("Lưu") { _, _ ->
                settingsStore.update {
                    it.copy(
                        movetimeMs = timeOptions[timeSpinner.selectedItemPosition].second,
                        moveCount = countOptions[countSpinner.selectedItemPosition].second,
                        showOverlayArrows = arrowsCb.isChecked,
                        showOverlayEvalBar = evalCb.isChecked,
                        showReplyArrow = replyCb.isChecked,
                        showBlunderAlerts = blunderCb.isChecked,
                        showWittyCommentary = wittyCb.isChecked,
                        arrowOpacityPercent = 20 + alphaSeek.progress
                    )
                }
            }
            .setNegativeButton("Đóng", null)
            .show()
    }

    override fun onStateChanged(snapshot: LiveStatusSnapshot) {
        runOnUiThread {
            val hasOverlay = Settings.canDrawOverlays(this)
            if (!hasOverlay) {
                toggleBtn.text = "🔓 Cấp quyền Khung nổi"
                toggleBtn.setTextColor(Color.parseColor("#0F120D"))
                toggleBtn.background = solidBg("#FFB74D", 10)
                syncBtn.isEnabled = false
            } else if (snapshot.serviceRunning) {
                toggleBtn.text = "⏹ Dừng Khung Nổi"
                toggleBtn.setTextColor(Color.parseColor("#0F120D"))
                toggleBtn.background = solidBg("#FF6B6B", 10)
                syncBtn.isEnabled = true
            } else {
                toggleBtn.text = "▶ Bật Khung Nổi Ngoài App"
                toggleBtn.setTextColor(Color.parseColor("#E8EBE2"))
                toggleBtn.background = cardBg("#222B1B", "#5E7429", 10)
                syncBtn.isEnabled = false
            }

            statusLabel.text = snapshot.statusMessage
            val alert = snapshot.alertMessage
            if (!alert.isNullOrBlank()) {
                alertBanner.text = alert
                alertBanner.visibility = View.VISIBLE
            } else {
                alertBanner.visibility = View.GONE
            }

            val accParts = ArrayList<String>(2)
            snapshot.whiteAccuracy?.let { accParts.add("♔ $it%") }
            snapshot.blackAccuracy?.let { accParts.add("♚ $it%") }
            accuracyLabel.text = accParts.joinToString(" · ")

            val activePly = inspectPly
            val displayFen = currentDisplayedFen(snapshot)
            val displayPos = ChessPosition.fromFen(displayFen) ?: ChessPosition.start()
            val displayRecord = if (activePly != null && activePly > 0) {
                snapshot.moveHistory.getOrNull(activePly - 1)
            } else {
                snapshot.moveHistory.lastOrNull()
            }
            val displayAnalysis = if (activePly != null) inspectedAnalysis else snapshot.analysis

            val baseOri = if (snapshot.orientation == "black") "black" else "white"
            val effectiveOri = if (previewFlipOverride) {
                if (baseOri == "white") "black" else "white"
            } else {
                baseOri
            }

            val side = if (displayPos.whiteToMove) "Trắng" else "Đen"
            turnLabel.text = "$side đến lượt · Nước ${displayPos.fullmoveNumber}"
            historyStatusLabel.text = if (activePly == null) {
                "Trực tiếp (${snapshot.moveHistory.size} nước)"
            } else if (activePly == 0) {
                "Đang xem vị trí ban đầu"
            } else {
                val r = displayRecord
                val qTag = r?.quality?.badge?.let { " $it" } ?: ""
                "Đang xem nước #${activePly}/${snapshot.moveHistory.size}: ${r?.san ?: ""}$qTag"
            }

            val checkSq = if (displayPos.isInCheck(displayPos.whiteToMove)) {
                val k = displayPos.kingSquare(displayPos.whiteToMove)
                if (k >= 0) ChessPosition.squareName(k) else null
            } else null

            previewBoard.render(
                boardFen = displayPos.boardFen(),
                orientation = effectiveOri,
                lastMoveUci = if (activePly == 0) null else (displayRecord?.uci ?: snapshot.lastMoveUci),
                checkSquare = checkSq,
                suggestions = displayAnalysis?.suggestions ?: emptyList(),
                evaluation = displayAnalysis?.evaluation
            )

            renderMoveHistoryChips(snapshot.moveHistory, activePly ?: snapshot.moveHistory.size)
            renderMultiPvLines(displayAnalysis)

            val showWitty = settingsStore.settings.showWittyCommentary
            wittyCard.visibility = if (showWitty) View.VISIBLE else View.GONE
            if (showWitty) {
                val activeComment = if (activePly != null) {
                    WittyCommentator.comment(
                        pos = displayPos,
                        orientation = effectiveOri,
                        analysis = displayAnalysis,
                        lastMove = if (activePly == 0) null else displayRecord
                    )
                } else {
                    snapshot.wittyComment ?: WittyCommentator.comment(
                        pos = displayPos,
                        orientation = effectiveOri,
                        analysis = displayAnalysis,
                        lastMove = displayRecord
                    )
                }
                wittyCard.background = cardBg(activeComment.mood.bgHex, activeComment.mood.accentHex, 14)
                wittyAvatar.background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.parseColor("#0F120D"))
                    setStroke(dp(2), Color.parseColor(activeComment.mood.accentHex))
                }
                wittyMoodTag.text = activeComment.mood.tag
                wittyMoodTag.background = solidBg(activeComment.mood.accentHex, 5)
                wittyHeadline.text = activeComment.headline
                wittyHeadline.setTextColor(Color.parseColor(activeComment.mood.accentHex))
                wittyMessage.text = activeComment.message
            }
        }
    }

    private fun renderMoveHistoryChips(history: List<MoveRecord>, selectedPly: Int) {
        historyChipsRow.removeAllViews()
        if (history.isEmpty()) {
            historyChipsRow.addView(TextView(this).apply {
                text = "Chưa có nước đi nào được ghi nhận"
                setTextColor(Color.parseColor("#738069"))
                textSize = 11f
            })
            return
        }
        var selectedView: View? = null
        for (rec in history) {
            val isSelected = rec.ply == selectedPly
            val prefix = if (rec.whiteMoved) "${rec.moveNumber}." else if (rec.ply == 1) "${rec.moveNumber}..." else ""
            val badge = rec.quality?.badge ?: ""
            val label = "$prefix${rec.san}$badge".trim()
            val textColor = when {
                isSelected -> "#0F120D"
                rec.quality != null -> rec.quality.colorHex
                else -> "#E8EBE2"
            }
            val chip = TextView(this).apply {
                text = label
                textSize = 11.5f
                setTypeface(null, if (isSelected || rec.quality?.isError() == true) Typeface.BOLD else Typeface.NORMAL)
                setTextColor(Color.parseColor(textColor))
                setPadding(dp(8), dp(4), dp(8), dp(4))
                background = if (isSelected) {
                    solidBg("#D9FF61", 6)
                } else {
                    cardBg("#1C2217", "#313C28", 6)
                }
                setOnClickListener { jumpToPly(rec.ply) }
            }
            if (isSelected) selectedView = chip
            historyChipsRow.addView(chip, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(5) })
        }
        selectedView?.let { target ->
            historyScroll.post {
                historyScroll.smoothScrollTo((target.left - dp(40)).coerceAtLeast(0), 0)
            }
        }
    }

    private fun renderMultiPvLines(analysis: AnalysisSnapshot?) {
        pvLinesContainer.removeAllViews()
        if (analysis == null) {
            pvHeaderLabel.text = "PHÂN TÍCH MULTI-PV"
            pvLinesContainer.addView(TextView(this).apply {
                text = "Đang chờ thế cờ để phân tích…"
                setTextColor(Color.parseColor("#7E8A74"))
                textSize = 11.5f
            })
            return
        }
        pvHeaderLabel.text = "MULTI-PV · ${analysis.engineBackend.uppercase()} · DEPTH ${analysis.depth}"
        val lines = analysis.pvLines
        if (lines.isEmpty()) {
            val fallbackText = analysis.bestSan ?: analysis.bestMove ?: "Không có nước đi hợp lệ"
            pvLinesContainer.addView(TextView(this).apply {
                text = fallbackText
                setTextColor(Color.parseColor("#D9FF61"))
                textSize = 12f
            })
            return
        }
        for (line in lines.take(4)) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(8), dp(6), dp(8), dp(6))
                background = cardBg(
                    if (line.rank == 1) "#1D2616" else "#151A12",
                    if (line.rank == 1) "#566D28" else "#2A3123",
                    8
                )
            }
            val scoreBadge = TextView(this).apply {
                text = line.evaluation?.formatText() ?: "0.0"
                textSize = 11.5f
                setTypeface(null, Typeface.BOLD)
                gravity = Gravity.CENTER
                val whiteAdv = (line.evaluation?.whiteFraction() ?: 0.5f) >= 0.5f
                setTextColor(Color.parseColor(if (whiteAdv) "#0F120D" else "#F2F4EB"))
                background = solidBg(if (whiteAdv) "#E8EBE2" else "#2E332B", 6)
                setPadding(dp(7), dp(3), dp(7), dp(3))
            }
            row.addView(scoreBadge, LinearLayout.LayoutParams(dp(56), LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(8)
            })

            val pvText = TextView(this).apply {
                text = "${line.rank}. ${line.pvSan.ifEmpty { line.san }}"
                textSize = 12f
                setTypeface(null, if (line.rank == 1) Typeface.BOLD else Typeface.NORMAL)
                setTextColor(Color.parseColor(if (line.rank == 1) "#D9FF61" else "#DCE2D5"))
            }
            row.addView(pvText, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            pvLinesContainer.addView(row, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(5) })
        }
    }

    private fun makeSmallNavBtn(label: String, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#E8EBE2"))
            gravity = Gravity.CENTER
            background = cardBg("#20261C", "#38452D", 7)
            setPadding(dp(9), dp(5), dp(9), dp(5))
            setOnClickListener { onClick() }
        }.also { tv ->
            tv.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(4) }
        }
    }

    private fun makeIoButton(label: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#E8EBE2"))
            background = cardBg("#20261C", "#3A4630", 8)
            setPadding(dp(6), 0, dp(6), 0)
            setOnClickListener { onClick() }
        }
    }

    private fun makeCard(): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg("#171B14", "#2A3123", 14)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
    }

    private fun makeLabel(txt: String): TextView {
        return TextView(this).apply {
            text = txt
            setTextColor(Color.parseColor("#8FA17D"))
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            setPadding(0, dp(8), 0, dp(4))
        }
    }

    private fun cardBg(fillHex: String, strokeHex: String, radiusDp: Int): GradientDrawable {
        return GradientDrawable().apply {
            setColor(Color.parseColor(fillHex))
            cornerRadius = dp(radiusDp).toFloat()
            setStroke(dp(1), Color.parseColor(strokeHex))
        }
    }

    private fun solidBg(fillHex: String, radiusDp: Int): GradientDrawable {
        return GradientDrawable().apply {
            setColor(Color.parseColor(fillHex))
            cornerRadius = dp(radiusDp).toFloat()
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    companion object {
        private const val REQ_MEDIA_PROJECTION = 4101
        private const val HORIZONTAL_OR_VERTICAL_ROW = LinearLayout.HORIZONTAL
    }
}
