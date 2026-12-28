package com.duckchess.live.ui

import android.Manifest
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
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
import com.duckchess.live.R
import com.duckchess.live.chess.OpeningBook
import com.duckchess.live.chess.OpeningEntry
import com.duckchess.live.config.SettingsStore
import com.duckchess.live.model.LiveStateListener
import com.duckchess.live.model.LiveStateRepository
import com.duckchess.live.model.LiveStatusSnapshot
import com.duckchess.live.security.UrlSecurityValidator
import com.duckchess.live.security.WebSessionCleaner
import com.duckchess.live.service.LiveAnalyzerService
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.Socket
import java.net.URL
import java.security.KeyStore
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Single-screen Live-Only Control Center for Android.
 */
class LiveMainActivity : AppCompatActivity(), LiveStateListener {
    private lateinit var settingsStore: SettingsStore
    private lateinit var updateBanner: LinearLayout
    private lateinit var updateBannerText: TextView
    private lateinit var toggleBtn: Button
    private lateinit var syncBtn: Button
    private lateinit var statusLabel: TextView
    private lateinit var turnLabel: TextView
    private lateinit var previewBoard: ChessPreviewView
    private lateinit var eloLabel: TextView
    private lateinit var eloSeek: SeekBar
    private lateinit var whiteSpinner: Spinner
    private lateinit var blackSpinner: Spinner
    private var isTrackingEloSeek = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settingsStore = SettingsStore.get(this)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1001)
            }
        }

        setContentView(buildContentView())
        applyWindowOverlayProtection(window)
        LiveStateRepository.addListener(this)
        checkForGitHubUpdateOnce(currentAppVersionName())
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if ((ev.flags and MotionEvent.FLAG_WINDOW_IS_OBSCURED) != 0) {
            return false
        }
        return super.dispatchTouchEvent(ev)
    }

    private fun applyWindowOverlayProtection(targetWindow: Window?) {
        if (targetWindow == null) return
        targetWindow.decorView.filterTouchesWhenObscured = true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                targetWindow.setHideOverlayWindows(true)
            } catch (_: SecurityException) {
            }
        }
    }

    private fun currentAppVersionName(): String {
        return try {
            @Suppress("DEPRECATION")
            val raw = packageManager.getPackageInfo(packageName, 0).versionName
            raw?.trim()?.removePrefix("v")?.removePrefix("V")?.takeIf { it.isNotEmpty() } ?: "2.3"
        } catch (_: Throwable) {
            "2.3"
        }
    }

    override fun onResume() {
        super.onResume()
        if (settingsStore.isPendingOAuthCookiePurge()) {
            val pendingHosts = settingsStore.getPendingOAuthHosts()
            WebSessionCleaner.purgeExternalOAuthProviderCookiesOnly(pendingHosts)
            settingsStore.clearPendingOAuthCookiePurge()
        }
        LiveStateRepository.setMainActivityVisible(true)
        syncControlsFromSettings()
        onStateChanged(LiveStateRepository.current)
    }

    private fun syncControlsFromSettings() {
        val cur = settingsStore.settings
        if (!isTrackingEloSeek) {
            val eloVal = cur.elo ?: 3200
            eloLabel.text = if (cur.elo == null) "Tối đa" else "$eloVal"
            val targetProg = ((eloVal - 1320) / 50).coerceIn(0, eloSeek.max)
            if (eloSeek.progress != targetProg) eloSeek.progress = targetProg
        }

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
        super.onDestroy()
    }

    private fun buildContentView(): View {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0F120D"))
            filterTouchesWhenObscured = true
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(22))
            filterTouchesWhenObscured = true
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
        val verName = currentAppVersionName()
        titleCol.addView(TextView(this).apply {
            text = "ANDROID LIVE ANALYZER · v$verName (AUTO)"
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

        // GitHub Release Update Notification Banner (default GONE, shown only when newer release exists)
        updateBanner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            background = cardBg("#1F2A14", "#A4CC42", 12)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        updateBannerText = TextView(this).apply {
            text = ""
            setTextColor(Color.parseColor("#D9FF61"))
            textSize = 12.5f
            setTypeface(null, Typeface.BOLD)
        }
        updateBanner.addView(
            updateBannerText,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        )
        root.addView(updateBanner)
        cachedUpdateInfo?.let { bindUpdateBanner(it) }

        // Action & Status Card
        val actionCard = makeCard()

        val inAppWebBtn = Button(this).apply {
            text = "🌐 Chơi Ngay Trong App (Chess.com / Lichess)"
            setTextColor(Color.parseColor("#0F120D"))
            textSize = 13.5f
            setTypeface(null, Typeface.BOLD)
            background = solidBg("#D9FF61", 10)
            filterTouchesWhenObscured = true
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
            filterTouchesWhenObscured = true
            setOnClickListener { onPrimaryActionClicked() }
        }
        syncBtn = Button(this).apply {
            text = "↻ Đồng bộ"
            setTextColor(Color.parseColor("#E8EBE2"))
            background = cardBg("#22291D", "#3A4630", 10)
            setOnClickListener {
                if (LiveAnalyzerService.isRunning()) {
                    startService(Intent(this@LiveMainActivity, LiveAnalyzerService::class.java).apply {
                        action = LiveAnalyzerService.ACTION_SYNC_NOW
                    })
                }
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
        root.addView(actionCard)

        // Preview Card
        val boardCard = makeCard()
        turnLabel = TextView(this).apply {
            text = "Trắng đến lượt · Nước 1"
            setTextColor(Color.parseColor("#D9FF61"))
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setPadding(0, 0, 0, dp(6))
        }
        boardCard.addView(turnLabel)
        previewBoard = ChessPreviewView(this)
        boardCard.addView(previewBoard, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ))
        root.addView(boardCard)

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
                }

                override fun onStartTrackingTouch(sb: SeekBar?) {
                    isTrackingEloSeek = true
                }

                override fun onStopTrackingTouch(sb: SeekBar?) {
                    isTrackingEloSeek = false
                    val p = sb?.progress ?: return
                    val v = 1320 + p * 50
                    val nextElo = if (v >= 3200) null else v.coerceIn(1320, 3190)
                    eloLabel.text = if (nextElo == null) "Tối đa" else "$nextElo"
                    if (settingsStore.settings.elo != nextElo) {
                        settingsStore.update { it.copy(elo = nextElo) }
                    }
                }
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
        // Preserve Android 14+ single-app vs entire-screen user privacy choice
        val captureIntent = mgr.createScreenCaptureIntent()
        @Suppress("DEPRECATION")
        startActivityForResult(captureIntent, REQ_MEDIA_PROJECTION)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_MEDIA_PROJECTION && resultCode == RESULT_OK && data != null) {
            if (!Settings.canDrawOverlays(this)) return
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

        box.addView(makeLabel("SỐ MŨI TÊN GỢI Ý"))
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
        box.addView(arrowsCb)
        box.addView(evalCb)

        val opacityLabel = makeLabel("ĐỘ ĐẬM MŨI TÊN (${cfg.arrowOpacityPercent}%)")
        box.addView(opacityLabel)
        val alphaSeek = SeekBar(this).apply {
            max = 80
            progress = (cfg.arrowOpacityPercent - 20).coerceIn(0, 80)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    opacityLabel.text = "ĐỘ ĐẬM MŨI TÊN (${20 + p}%)"
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        box.addView(alphaSeek)

        val clearThemesBtn = Button(this).apply {
            val count = LiveStateRepository.current.learnedThemeCount
            text = "Xoá bộ nhớ bộ cờ đã học ($count/12)"
            setTextColor(Color.parseColor("#FF7A70"))
            background = cardBg("#231A1A", "#523232", 8)
            isAllCaps = false
            filterTouchesWhenObscured = true
            setOnClickListener {
                SettingsStore.clearLearnedThemesOnDisk(this@LiveMainActivity)
                text = "Đã xoá bộ nhớ giao diện (0/12)"
            }
        }
        box.addView(clearThemesBtn, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(40)
        ).apply { topMargin = dp(10) })

        val clearWebSessionBtn = Button(this).apply {
            text = "🔒 Xoá phiên đăng nhập Web Cờ"
            setTextColor(Color.parseColor("#FFD29D"))
            background = cardBg("#231E16", "#5A4628", 8)
            isAllCaps = false
            filterTouchesWhenObscured = true
            setOnClickListener {
                isEnabled = false
                WebSessionCleaner.clearAllWebSessionData(
                    context = this@LiveMainActivity,
                    settingsStore = settingsStore,
                    activeWebView = null
                ) {
                    if (!isFinishing && !isDestroyed) {
                        isEnabled = true
                        Toast.makeText(
                            this@LiveMainActivity,
                            "Đã xoá sạch phiên đăng nhập & cookie Web",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
        }
        box.addView(clearWebSessionBtn, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(40)
        ).apply { topMargin = dp(8) })

        val dialogScroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#171B14"))
            filterTouchesWhenObscured = true
            addView(box)
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle("⚙ Cài đặt phân tích & hiển thị")
            .setView(dialogScroll)
            .setPositiveButton("Lưu") { _, _ ->
                settingsStore.update {
                    it.copy(
                        movetimeMs = timeOptions[timeSpinner.selectedItemPosition].second,
                        moveCount = countOptions[countSpinner.selectedItemPosition].second,
                        showOverlayArrows = arrowsCb.isChecked,
                        showOverlayEvalBar = evalCb.isChecked,
                        arrowOpacityPercent = 20 + alphaSeek.progress
                    )
                }
            }
            .setNegativeButton("Đóng", null)
            .create()
        dialog.show()
        applyWindowOverlayProtection(dialog.window)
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
            val side = if (snapshot.whiteToMove) "Trắng" else "Đen"
            turnLabel.text = "$side đến lượt · Nước ${snapshot.fullmoveNumber}"
            previewBoard.render(
                boardFen = snapshot.boardFen,
                orientation = snapshot.orientation,
                lastMoveUci = snapshot.lastMoveUci,
                checkSquare = snapshot.checkSquare,
                suggestions = snapshot.analysis?.suggestions ?: emptyList(),
                evaluation = snapshot.analysis?.evaluation
            )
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

    private fun hasUserInstalledCaCertificates(): Boolean {
        return try {
            val ks = KeyStore.getInstance("AndroidCAStore")
            ks.load(null, null)
            val aliases = ks.aliases()
            while (aliases.hasMoreElements()) {
                val alias = aliases.nextElement() ?: continue
                if (alias.startsWith("user:", ignoreCase = true)) {
                    return true
                }
            }
            false
        } catch (_: Throwable) {
            false
        }
    }

    private fun bindUpdateBanner(info: ReleaseUpdateInfo) {
        if (!this::updateBanner.isInitialized) return
        updateBannerText.text = "🔔 Đã có bản mới v${info.cleanVersion} · Bấm tải cập nhật"
        updateBanner.setOnClickListener {
            if (hasUserInstalledCaCertificates()) {
                val warnDialog = AlertDialog.Builder(this)
                    .setTitle("⚠ Cảnh báo chứng chỉ Proxy / User CA")
                    .setMessage(
                        "Thiết bị đang cài đặt Chứng chỉ CA tự tạo (Proxy / VPN giải mã HTTPS). " +
                            "Trình duyệt ngoài có thể bị can thiệp file tải về.\n\n" +
                            "Khuyến nghị tắt Proxy/CA lạ trước khi tải và chỉ cài đè bản cập nhật khớp chữ ký gói com.duckchess.live."
                    )
                    .setNegativeButton("Huỷ", null)
                    .setPositiveButton("Mở trang GitHub Release") { _, _ ->
                        try {
                            val releasePageUrl = "https://github.com/duckconvitt/duckchess-android/releases/tag/v${info.cleanVersion}"
                            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(releasePageUrl)))
                        } catch (_: Throwable) {
                        }
                    }
                    .create()
                warnDialog.show()
                applyWindowOverlayProtection(warnDialog.window)
                return@setOnClickListener
            }
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(info.downloadUrl)))
            } catch (_: Throwable) {
            }
        }
        updateBanner.visibility = View.VISIBLE
    }

    private fun checkForGitHubUpdateOnce(localVer: String) {
        cachedUpdateInfo?.let {
            bindUpdateBanner(it)
            return
        }
        synchronized(LiveMainActivity::class.java) {
            if (updateCheckStarted) return
            updateCheckStarted = true
        }
        Thread({
            var conn: HttpsURLConnection? = null
            try {
                conn = (URL(GITHUB_LATEST_RELEASE_API).openConnection() as HttpsURLConnection).apply {
                    instanceFollowRedirects = false
                    hostnameVerifier = HttpsURLConnection.getDefaultHostnameVerifier()
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                        val baseFactory = sslSocketFactory
                            ?: (SSLSocketFactory.getDefault() as SSLSocketFactory)
                        sslSocketFactory = Tls12OnlySocketFactory(baseFactory)
                    }
                    requestMethod = "GET"
                    connectTimeout = 4000
                    readTimeout = 4000
                    useCaches = false
                    setRequestProperty("Accept", "application/vnd.github+json")
                    setRequestProperty("User-Agent", "duckchess-android/$localVer")
                }
                if (conn.responseCode == HttpsURLConnection.HTTP_OK &&
                    conn.contentLengthLong <= MAX_UPDATE_JSON_BYTES
                ) {
                    val body = conn.inputStream.use { readBoundedUtf8Body(it, MAX_UPDATE_JSON_BYTES) }
                    if (body != null) {
                        val json = JSONObject(body)
                        val tagName = json.optString("tag_name", "").trim()
                        val rawHtmlUrl = json.optString("html_url", "").trim()
                        var validatedApkUrl: String? = null
                        val assets = json.optJSONArray("assets")
                        if (assets != null) {
                            val maxAssets = minOf(assets.length(), 32)
                            for (i in 0 until maxAssets) {
                                val asset = assets.optJSONObject(i) ?: continue
                                val name = asset.optString("name", "")
                                val dl = asset.optString("browser_download_url", "").trim()
                                if (dl.isNotEmpty() &&
                                    (name.endsWith(".apk", ignoreCase = true) || dl.endsWith(".apk", ignoreCase = true))
                                ) {
                                    val candidate = UrlSecurityValidator.validateTrustedGitHubReleaseUrl(
                                        dl,
                                        requireApkAsset = true
                                    )
                                    if (candidate != null) {
                                        validatedApkUrl = candidate
                                        break
                                    }
                                }
                            }
                        }
                        val validatedHtmlUrl = UrlSecurityValidator.validateTrustedGitHubReleaseUrl(
                            rawHtmlUrl,
                            requireApkAsset = false
                        )
                        val targetUrl = validatedApkUrl ?: validatedHtmlUrl
                        if (tagName.isNotEmpty() &&
                            targetUrl != null &&
                            isRemoteVersionNewer(tagName, localVer)
                        ) {
                            val cleanVer = extractCleanVersion(tagName).ifEmpty {
                                tagName.removePrefix("v").removePrefix("V")
                            }
                            val info = ReleaseUpdateInfo(cleanVer, targetUrl)
                            cachedUpdateInfo = info
                            runOnUiThread {
                                if (!isFinishing && !isDestroyed) {
                                    bindUpdateBanner(info)
                                }
                            }
                        }
                    }
                }
            } catch (_: Throwable) {
            } finally {
                try {
                    conn?.disconnect()
                } catch (_: Throwable) {
                }
            }
        }, "duckchess-github-update").apply {
            isDaemon = true
            start()
        }
    }

    private class Tls12OnlySocketFactory(
        private val delegate: SSLSocketFactory
    ) : SSLSocketFactory() {
        override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites

        override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites

        override fun createSocket(): Socket = harden(delegate.createSocket())

        override fun createSocket(s: Socket?, host: String?, port: Int, autoClose: Boolean): Socket =
            harden(delegate.createSocket(s, host, port, autoClose))

        override fun createSocket(host: String?, port: Int): Socket =
            harden(delegate.createSocket(host, port))

        override fun createSocket(
            host: String?,
            port: Int,
            localHost: InetAddress?,
            localPort: Int
        ): Socket = harden(delegate.createSocket(host, port, localHost, localPort))

        override fun createSocket(host: InetAddress?, port: Int): Socket =
            harden(delegate.createSocket(host, port))

        override fun createSocket(
            address: InetAddress?,
            port: Int,
            localAddress: InetAddress?,
            localPort: Int
        ): Socket = harden(delegate.createSocket(address, port, localAddress, localPort))

        private fun harden(socket: Socket): Socket {
            if (socket is SSLSocket) {
                val supported = socket.supportedProtocols ?: emptyArray()
                val modern = supported.filter { it == "TLSv1.3" || it == "TLSv1.2" }
                socket.enabledProtocols = if (modern.isNotEmpty()) {
                    modern.toTypedArray()
                } else {
                    arrayOf("TLSv1.2")
                }
            }
            return socket
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
    private fun dp(v: Float): Float = v * resources.displayMetrics.density

    private data class ReleaseUpdateInfo(
        val cleanVersion: String,
        val downloadUrl: String
    )

    companion object {
        private const val REQ_MEDIA_PROJECTION = 4101
        private const val MAX_UPDATE_JSON_BYTES = 256 * 1024
        private const val GITHUB_LATEST_RELEASE_API =
            "https://api.github.com/repos/duckconvitt/duckchess-android/releases/latest"

        private fun readBoundedUtf8Body(stream: InputStream, maxBytes: Int): String? {
            val out = ByteArrayOutputStream(minOf(maxBytes, 16 * 1024))
            val buffer = ByteArray(8192)
            var total = 0
            while (true) {
                val read = stream.read(buffer)
                if (read < 0) break
                total += read
                if (total > maxBytes) {
                    return null
                }
                out.write(buffer, 0, read)
            }
            return out.toString(Charsets.UTF_8.name())
        }

        @Volatile
        private var updateCheckStarted = false

        @Volatile
        private var cachedUpdateInfo: ReleaseUpdateInfo? = null

        private fun extractCleanVersion(raw: String): String {
            val trimmed = raw.trim().removePrefix("v").removePrefix("V")
            return Regex("\\d+(?:\\.\\d+)*").find(trimmed)?.value ?: ""
        }

        internal fun parseSemVerTuple(raw: String): List<Int> {
            val cleaned = extractCleanVersion(raw)
            if (cleaned.isEmpty()) return emptyList()
            return cleaned.split('.').mapNotNull { it.toIntOrNull() }
        }

        internal fun isRemoteVersionNewer(remoteRaw: String, localRaw: String): Boolean {
            val remote = parseSemVerTuple(remoteRaw)
            val local = parseSemVerTuple(localRaw)
            if (remote.isEmpty() || local.isEmpty()) return false
            val len = maxOf(remote.size, local.size)
            for (i in 0 until len) {
                val r = remote.getOrElse(i) { 0 }
                val l = local.getOrElse(i) { 0 }
                if (r != l) return r > l
            }
            return false
        }
    }
}
