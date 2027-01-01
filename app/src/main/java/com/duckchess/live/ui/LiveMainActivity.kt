package com.duckchess.live.ui

import android.Manifest
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.duckchess.live.R
import com.duckchess.live.chess.OpeningBook
import com.duckchess.live.chess.OpeningEntry
import com.duckchess.live.config.SettingsListener
import com.duckchess.live.config.SettingsStore
import com.duckchess.live.media.CleanMediaExporter
import com.duckchess.live.model.EngineSpeedPreset
import com.duckchess.live.model.LiveSettings
import com.duckchess.live.model.LiveStateListener
import com.duckchess.live.model.LiveStateRepository
import com.duckchess.live.model.LiveStatusSnapshot
import com.duckchess.live.overlay.FloatingHudView
import com.duckchess.live.security.UrlSecurityValidator
import com.duckchess.live.security.WebSessionCleaner
import com.duckchess.live.service.LiveAnalyzerService
import com.duckchess.live.vip.Android14LivestreamWarningModalView
import com.duckchess.live.vip.ApkVipContract
import com.duckchess.live.vip.ApkVipManager
import com.duckchess.live.vip.ApkVipTier
import com.duckchess.live.vip.VipPaywallModalView
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.Socket
import java.net.URL
import java.security.KeyStore
import java.util.concurrent.Executors
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * UI/UX Pro-Max 3-Tab Control Center for Android (`duckchess` v2.6):
 * - Zero OS Emojis across main navigation & controls (100% pure Canvas vector icons via [AppVectorIconView])
 * - Tab 0 (`Trực tiếp`): Bento Quick-Launch Grid (Hero In-App CTA + 2-column Overlay & Livestream tiles) +
 *   Studio Monitor Chessboard Stage + Unified Segmented Speed / ELO / 2-Column Searchable Opening Book
 * - Tab 1 (`Chơi từ ảnh`): Interactive snapshot recognition & Stockfish sparring
 * - Tab 2 (`Học`): 8 Tactical Motif courses + 100 Progressive Puzzles
 */
class LiveMainActivity : AppCompatActivity(), LiveStateListener, SettingsListener {

    private data class TabItemHolder(
        val container: LinearLayout,
        val icon: AppVectorIconView,
        val label: TextView
    )

    private data class SpeedSegmentHolder(
        val container: LinearLayout,
        val boltIcon: AppVectorIconView?,
        val label: TextView
    )

    private lateinit var settingsStore: SettingsStore
    private lateinit var vipManager: ApkVipManager
    private lateinit var rootHostFrame: FrameLayout
    private var activeVipModal: VipPaywallModalView? = null
    private var activeLiveWarningModal: Android14LivestreamWarningModalView? = null
    private var activeOpeningPickerModal: FrameLayout? = null
    private var acceptedBelowAndroid14InSession: Boolean = false

    private lateinit var updateBanner: LinearLayout
    private lateinit var updateBannerText: TextView
    private lateinit var soundToggleCard: FrameLayout
    private lateinit var soundToggleIcon: AppVectorIconView

    // 3-Tab Segmented Navigation
    private val tabHolders = ArrayList<TabItemHolder>(3)
    private lateinit var tabContentStage: FrameLayout
    private lateinit var liveTabScroll: ScrollView
    private lateinit var snapshotPlayTabView: SnapshotPlayTabView
    private lateinit var tacticsLearnTabView: TacticsLearnTabView
    private var activeTabIndex: Int = TAB_LIVE

    // Tab 0 (`Trực tiếp`) Bento Controls
    private lateinit var overlayTileCard: LinearLayout
    private lateinit var overlayTileIconWrap: FrameLayout
    private lateinit var overlayTileIcon: AppVectorIconView
    private lateinit var overlayTileBadge: TextView
    private lateinit var overlayTileTitle: TextView
    private lateinit var overlayTileSubtitle: TextView

    private lateinit var liveStageDot: View
    private lateinit var statusLabel: TextView
    private lateinit var turnLabel: TextView
    private lateinit var evalBadge: TextView
    private lateinit var previewBoard: InteractiveChessBoardView

    private val speedSegmentHolders = LinkedHashMap<EngineSpeedPreset, SpeedSegmentHolder>(3)
    private lateinit var speedHintLabel: TextView
    private lateinit var eloLabel: TextView
    private lateinit var eloSeek: SeekBar
    private lateinit var whiteOpeningValueLabel: TextView
    private lateinit var blackOpeningValueLabel: TextView
    private var isTrackingEloSeek = false

    private val imageDecodeExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "duckchess-gallery-decode").apply { isDaemon = true }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settingsStore = SettingsStore.get(this)
        vipManager = ApkVipManager.get(this)
        vipManager.refreshAsync(includeQr = false)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1001)
            }
        }

        setContentView(buildContentView())
        applyWindowOverlayProtection(window)
        registerBackNavigationHandler()
        settingsStore.addListener(this)
        LiveStateRepository.addListener(this)
        checkForGitHubUpdateOnce(currentAppVersionName())
    }

    private fun registerBackNavigationHandler() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (activeOpeningPickerModal != null) {
                    dismissOpeningPickerModal()
                    return
                }
                if (activeLiveWarningModal != null) {
                    dismissMainLiveWarningModal()
                    return
                }
                if (activeVipModal != null) {
                    dismissMainVipPaywallModal()
                    return
                }
                if (activeTabIndex == TAB_LEARN && tacticsLearnTabView.handleBackPressed()) {
                    return
                }
                if (activeTabIndex != TAB_LIVE) {
                    selectTab(TAB_LIVE)
                    return
                }
                isEnabled = false
                onBackPressedDispatcher.onBackPressed()
                isEnabled = true
            }
        })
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
            raw?.trim()?.removePrefix("v")?.removePrefix("V")?.takeIf { it.isNotEmpty() } ?: "2.6"
        } catch (_: Throwable) {
            "2.6"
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
        syncControlsFromSettings(settingsStore.settings)
        onStateChanged(LiveStateRepository.current)
        if (activeTabIndex == TAB_LEARN) {
            tacticsLearnTabView.onTabSelected()
        }
    }

    override fun onSettingsChanged(settings: LiveSettings) {
        runOnUiThread {
            if (!isFinishing && !isDestroyed && this::eloSeek.isInitialized) {
                syncControlsFromSettings(settings)
            }
        }
    }

    private fun syncControlsFromSettings(cur: LiveSettings = settingsStore.settings) {
        if (this::soundToggleIcon.isInitialized && this::soundToggleCard.isInitialized) {
            soundToggleIcon.iconKind = if (cur.soundEnabled) {
                AppVectorIconView.Kind.VOLUME_ON
            } else {
                AppVectorIconView.Kind.VOLUME_OFF
            }
            soundToggleIcon.iconTint = Color.parseColor(if (cur.soundEnabled) "#D9FF61" else "#7F8E77")
            soundToggleCard.contentDescription = if (cur.soundEnabled) "Tắt âm thanh cờ" else "Bật âm thanh cờ"
            soundToggleCard.background = rippleCardBg(
                fillHex = if (cur.soundEnabled) "#1A2315" else "#141912",
                strokeHex = if (cur.soundEnabled) "#425828" else "#283224",
                radiusDp = 11
            )
        }

        val activePreset = EngineSpeedPreset.fromMovetime(cur.movetimeMs)
        if (this::speedHintLabel.isInitialized) {
            speedHintLabel.text = activePreset.hintVi
        }
        for ((preset, holder) in speedSegmentHolders) {
            val selected = preset == activePreset
            val textColor = Color.parseColor(if (selected) "#D9FF61" else "#97A78D")
            holder.label.setTextColor(textColor)
            holder.label.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
            holder.boltIcon?.iconTint = textColor
            holder.container.background = if (selected) {
                cardBg("#233219", "#7FA934", 8)
            } else {
                null
            }
        }

        if (!isTrackingEloSeek && this::eloSeek.isInitialized) {
            val eloVal = cur.elo ?: 3200
            eloLabel.text = if (cur.elo == null) "3200 · Tối đa" else "$eloVal"
            val targetProg = ((eloVal - 1320) / 50).coerceIn(0, eloSeek.max)
            if (eloSeek.progress != targetProg) eloSeek.progress = targetProg
        }

        if (this::whiteOpeningValueLabel.isInitialized) {
            val entry = OpeningBook.WHITE_OPENINGS.firstOrNull { it.key == cur.whiteOpeningKey }
                ?: OpeningBook.WHITE_OPENINGS.first()
            bindOpeningCardValue(whiteOpeningValueLabel, entry)
        }
        if (this::blackOpeningValueLabel.isInitialized) {
            val entry = OpeningBook.BLACK_OPENINGS.firstOrNull { it.key == cur.blackOpeningKey }
                ?: OpeningBook.BLACK_OPENINGS.first()
            bindOpeningCardValue(blackOpeningValueLabel, entry)
        }
    }

    private fun bindOpeningCardValue(target: TextView, entry: OpeningEntry) {
        val isDefault = entry.key.isEmpty()
        val isWarn = entry.key in OpeningBook.WARNING_OPENING_KEYS
        target.text = if (isDefault) "Tự động (Mặc định)" else entry.label
        target.setTextColor(
            Color.parseColor(
                when {
                    isWarn -> "#FCA5A5"
                    isDefault -> "#9EB093"
                    else -> "#D9FF61"
                }
            )
        )
        target.setTypeface(null, if (isDefault) Typeface.NORMAL else Typeface.BOLD)
    }

    override fun onPause() {
        LiveStateRepository.setMainActivityVisible(false)
        if (this::snapshotPlayTabView.isInitialized) {
            snapshotPlayTabView.onTabUnselected()
        }
        super.onPause()
    }

    override fun onDestroy() {
        LiveStateRepository.removeListener(this)
        settingsStore.removeListener(this)
        if (this::snapshotPlayTabView.isInitialized) {
            snapshotPlayTabView.shutdown()
        }
        imageDecodeExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun buildContentView(): View {
        rootHostFrame = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#0B0F0A"))
            filterTouchesWhenObscured = true
        }

        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0B0F0A"))
            setPadding(dp(12), dp(10), dp(12), dp(8))
            filterTouchesWhenObscured = true
        }

        // 1. Pro-Max Top Brand Bar (Badge Logo + Title & Version Pill + Vector Sound & Gear Actions)
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(10))
        }

        val logoFrame = FrameLayout(this).apply {
            background = cardBg("#151E13", "#3B5226", 11)
            setPadding(dp(5), dp(5), dp(5), dp(5))
            val logo = ImageView(this@LiveMainActivity).apply {
                setImageResource(R.drawable.duckchess_logo)
                scaleType = ImageView.ScaleType.FIT_CENTER
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            addView(logo, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        }
        header.addView(logoFrame, LinearLayout.LayoutParams(dp(40), dp(40)).apply { marginEnd = dp(10) })

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleRow.addView(TextView(this).apply {
            text = "duckchess"
            setTextColor(Color.parseColor("#F4F8EE"))
            textSize = 19.5f
            setTypeface(null, Typeface.BOLD)
            includeFontPadding = false
        })
        val verName = currentAppVersionName()
        titleRow.addView(
            TextView(this).apply {
                text = "v$verName"
                setTextColor(Color.parseColor("#C7EB63"))
                textSize = 10f
                setTypeface(null, Typeface.BOLD)
                includeFontPadding = false
                setPadding(dp(7), dp(2), dp(7), dp(2))
                background = cardBg("#1E2A16", "#4F6B28", 6)
            },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(8)
            }
        )
        titleCol.addView(titleRow)
        titleCol.addView(TextView(this).apply {
            text = "Phân tích trực tiếp & Luyện chiến thuật AI"
            setTextColor(Color.parseColor("#93A489"))
            textSize = 11.2f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(2), 0, 0)
        })
        header.addView(titleCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        soundToggleIcon = AppVectorIconView(
            context = this,
            kind = if (settingsStore.settings.soundEnabled) AppVectorIconView.Kind.VOLUME_ON else AppVectorIconView.Kind.VOLUME_OFF,
            tintColor = Color.parseColor(if (settingsStore.settings.soundEnabled) "#D9FF61" else "#7F8E77")
        )
        soundToggleCard = makeHeaderIconButton(
            iconView = soundToggleIcon,
            contentDesc = "Âm thanh bàn cờ"
        ) {
            val next = !settingsStore.settings.soundEnabled
            settingsStore.update { it.copy(soundEnabled = next) }
            Toast.makeText(
                this@LiveMainActivity,
                if (next) "Đã bật âm thanh bàn cờ" else "Đã tắt âm thanh bàn cờ",
                Toast.LENGTH_SHORT
            ).show()
        }
        header.addView(soundToggleCard, LinearLayout.LayoutParams(dp(42), dp(42)).apply { marginEnd = dp(8) })

        val gearIcon = AppVectorIconView(
            context = this,
            kind = AppVectorIconView.Kind.SETTINGS,
            tintColor = Color.parseColor("#DCE8D2")
        )
        val gearCard = makeHeaderIconButton(
            iconView = gearIcon,
            contentDesc = "Cài đặt nâng cao"
        ) {
            openSettingsDialog()
        }
        header.addView(gearCard, LinearLayout.LayoutParams(dp(42), dp(42)))
        outer.addView(header)

        // 2. GitHub Release Update Banner (shown only when a newer release tag exists)
        updateBanner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            background = rippleCardBg("#1E2818", "#58722D", 11)
            setPadding(dp(12), dp(9), dp(12), dp(9))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        updateBannerText = TextView(this).apply {
            text = ""
            setTextColor(Color.parseColor("#E8F4C4"))
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
        }
        updateBanner.addView(
            updateBannerText,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        )
        outer.addView(updateBanner)
        cachedUpdateInfo?.let { bindUpdateBanner(it) }

        // 3. Unified Recessed 3-Tab Segmented Track (100% Vector Icons — Zero Emojis)
        val tabTrack = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = cardBg("#11160F", "#232E1F", 12)
            setPadding(dp(4), dp(4), dp(4), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }

        val tabSpecs = listOf(
            AppVectorIconView.Kind.TAB_LIVE to "Trực tiếp",
            AppVectorIconView.Kind.TAB_PHOTO to "Chơi từ ảnh",
            AppVectorIconView.Kind.TAB_LEARN to "Học"
        )
        tabHolders.clear()
        for ((idx, spec) in tabSpecs.withIndex()) {
            val iconView = AppVectorIconView(this, spec.first, Color.parseColor("#95A58C"))
            val labelView = TextView(this).apply {
                text = spec.second
                textSize = 12.5f
                maxLines = 1
                includeFontPadding = false
                ellipsize = TextUtils.TruncateAt.END
            }
            val itemBox = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                minimumHeight = dp(40)
                isClickable = true
                isFocusable = true
                contentDescription = spec.second
                filterTouchesWhenObscured = true
                setPadding(dp(8), dp(8), dp(8), dp(8))
                addView(iconView, LinearLayout.LayoutParams(dp(15), dp(15)).apply { marginEnd = dp(6) })
                addView(labelView)
                setOnClickListener { selectTab(idx) }
            }
            tabHolders.add(TabItemHolder(itemBox, iconView, labelView))
            tabTrack.addView(
                itemBox,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx < tabSpecs.lastIndex) marginEnd = dp(4)
                }
            )
        }
        outer.addView(tabTrack)

        // 4. Tab Content Stage (`FrameLayout` preserving state across all 3 tabs)
        tabContentStage = FrameLayout(this).apply {
            filterTouchesWhenObscured = true
        }
        liveTabScroll = buildLiveAnalyzerTab()
        snapshotPlayTabView = SnapshotPlayTabView(this, settingsStore) {
            launchSnapshotImagePicker()
        }
        tacticsLearnTabView = TacticsLearnTabView(this, settingsStore)

        val matchParent = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        )
        tabContentStage.addView(liveTabScroll, matchParent)
        tabContentStage.addView(snapshotPlayTabView, FrameLayout.LayoutParams(matchParent))
        tabContentStage.addView(tacticsLearnTabView, FrameLayout.LayoutParams(matchParent))

        outer.addView(
            tabContentStage,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        )

        selectTab(TAB_LIVE)
        syncControlsFromSettings(settingsStore.settings)
        rootHostFrame.addView(
            outer,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        return rootHostFrame
    }

    private fun makeHeaderIconButton(
        iconView: AppVectorIconView,
        contentDesc: String,
        onClick: () -> Unit
    ): FrameLayout {
        return FrameLayout(this).apply {
            contentDescription = contentDesc
            isClickable = true
            isFocusable = true
            filterTouchesWhenObscured = true
            background = rippleCardBg("#151C13", "#2A3724", 11)
            addView(
                iconView,
                FrameLayout.LayoutParams(dp(19), dp(19), Gravity.CENTER)
            )
            setOnClickListener { onClick() }
        }
    }

    private fun selectTab(nextIndex: Int) {
        val clamped = nextIndex.coerceIn(TAB_LIVE, TAB_LEARN)
        val prevIndex = activeTabIndex
        activeTabIndex = clamped

        for ((idx, holder) in tabHolders.withIndex()) {
            val selected = idx == clamped
            val fg = Color.parseColor(if (selected) "#D9FF61" else "#96A58D")
            holder.icon.iconTint = fg
            holder.label.setTextColor(fg)
            holder.label.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
            holder.container.isSelected = selected
            holder.container.background = if (selected) {
                cardBg("#212E18", "#7BA333", 9)
            } else {
                rippleTransparentBg(9)
            }
        }

        liveTabScroll.visibility = if (clamped == TAB_LIVE) View.VISIBLE else View.GONE
        snapshotPlayTabView.visibility = if (clamped == TAB_SNAPSHOT) View.VISIBLE else View.GONE
        tacticsLearnTabView.visibility = if (clamped == TAB_LEARN) View.VISIBLE else View.GONE

        if (prevIndex == TAB_SNAPSHOT && clamped != TAB_SNAPSHOT) {
            snapshotPlayTabView.onTabUnselected()
        }
        if (clamped == TAB_SNAPSHOT) {
            snapshotPlayTabView.onTabSelected()
        } else if (clamped == TAB_LEARN) {
            tacticsLearnTabView.onTabSelected()
        }
    }

    private fun buildLiveAnalyzerTab(): ScrollView {
        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            filterTouchesWhenObscured = true
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(18))
            filterTouchesWhenObscured = true
        }
        scroll.addView(root)

        // =========================================================================
        // SECTION 1: Pro-Max Bento Quick-Launch Grid
        //   Row 1: Hero Primary CTA (`Chơi Ngay Trong App`)
        //   Row 2: 2-Column Bento Tiles (`Khung Nổi` | `Livestream`)
        // =========================================================================
        val heroCtaCard = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(60)
            isClickable = true
            isFocusable = true
            filterTouchesWhenObscured = true
            background = rippleSolidBg("#D9FF61", "#9AB832", 13)
            setPadding(dp(12), dp(11), dp(12), dp(11))
            setOnClickListener {
                InAppChessActivity.launch(this@LiveMainActivity)
            }
        }

        val heroIconWrap = FrameLayout(this).apply {
            background = solidBg("#121A0E", 10)
            addView(
                AppVectorIconView(this@LiveMainActivity, AppVectorIconView.Kind.PLAY_GLOBE, Color.parseColor("#D9FF61")),
                FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER)
            )
        }
        heroCtaCard.addView(heroIconWrap, LinearLayout.LayoutParams(dp(38), dp(38)).apply { marginEnd = dp(11) })

        val heroTextCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        heroTextCol.addView(TextView(this).apply {
            text = "Chơi Ngay Trong App"
            setTextColor(Color.parseColor("#0D1309"))
            textSize = 14.5f
            setTypeface(null, Typeface.BOLD)
            includeFontPadding = false
        })
        heroTextCol.addView(TextView(this).apply {
            text = "Chess.com · Lichess · Không lo màn hình đen"
            setTextColor(Color.parseColor("#2A391B"))
            textSize = 11.2f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(2), 0, 0)
        })
        heroCtaCard.addView(heroTextCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        heroCtaCard.addView(
            AppVectorIconView(this, AppVectorIconView.Kind.ARROW_RIGHT, Color.parseColor("#121A0E")),
            LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginStart = dp(8) }
        )
        root.addView(
            heroCtaCard,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            }
        )

        // 2-Column Bento Secondary Tiles (`Khung Nổi` | `Livestream`)
        val bentoRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }

        // Left Tile: Khung Nổi Ngoài App
        overlayTileCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            minimumHeight = dp(76)
            isClickable = true
            isFocusable = true
            filterTouchesWhenObscured = true
            background = rippleCardBg("#141B12", "#293723", 13)
            setPadding(dp(11), dp(10), dp(11), dp(10))
            setOnClickListener { onPrimaryActionClicked() }
        }
        val overlayTopRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        overlayTileIcon = AppVectorIconView(this, AppVectorIconView.Kind.FLOATING_WINDOW, Color.parseColor("#C7EB63"))
        overlayTileIconWrap = FrameLayout(this).apply {
            background = cardBg("#1D2818", "#354929", 8)
            addView(overlayTileIcon, FrameLayout.LayoutParams(dp(16), dp(16), Gravity.CENTER))
        }
        overlayTopRow.addView(overlayTileIconWrap, LinearLayout.LayoutParams(dp(28), dp(28)))
        overlayTopRow.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        overlayTileBadge = TextView(this).apply {
            text = "Sẵn sàng"
            textSize = 9.8f
            setTypeface(null, Typeface.BOLD)
            includeFontPadding = false
            setPadding(dp(7), dp(3), dp(7), dp(3))
            setTextColor(Color.parseColor("#A8BA9C"))
            background = cardBg("#1A2217", "#2F3D29", 6)
        }
        overlayTopRow.addView(overlayTileBadge)
        overlayTileCard.addView(overlayTopRow)

        overlayTileTitle = TextView(this).apply {
            text = "Khung Nổi"
            setTextColor(Color.parseColor("#F1F6EC"))
            textSize = 13.2f
            setTypeface(null, Typeface.BOLD)
            includeFontPadding = false
            setPadding(0, dp(8), 0, 0)
        }
        overlayTileCard.addView(overlayTileTitle)

        overlayTileSubtitle = TextView(this).apply {
            text = "Đè lên Chrome / App cờ"
            setTextColor(Color.parseColor("#92A388"))
            textSize = 11f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(2), 0, 0)
        }
        overlayTileCard.addView(overlayTileSubtitle)

        // Right Tile: Chế Độ Livestream Ẩn Tool
        val liveTileCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            minimumHeight = dp(76)
            isClickable = true
            isFocusable = true
            filterTouchesWhenObscured = true
            background = rippleCardBg("#141B12", "#2F4127", 13)
            setPadding(dp(11), dp(10), dp(11), dp(10))
            setOnClickListener { onMainLivestreamLauncherClicked() }
        }
        val liveTopRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val liveIconWrap = FrameLayout(this).apply {
            background = cardBg("#1E2A17", "#435C28", 8)
            addView(
                AppVectorIconView(this@LiveMainActivity, AppVectorIconView.Kind.BROADCAST, Color.parseColor("#D9FF61")),
                FrameLayout.LayoutParams(dp(16), dp(16), Gravity.CENTER)
            )
        }
        liveTopRow.addView(liveIconWrap, LinearLayout.LayoutParams(dp(28), dp(28)))
        liveTopRow.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        val liveBadge = TextView(this).apply {
            text = "Android 14+"
            textSize = 9.8f
            setTypeface(null, Typeface.BOLD)
            includeFontPadding = false
            setPadding(dp(7), dp(3), dp(7), dp(3))
            setTextColor(Color.parseColor("#CBEF63"))
            background = cardBg("#1E2A16", "#4B6728", 6)
        }
        liveTopRow.addView(liveBadge)
        liveTileCard.addView(liveTopRow)

        liveTileCard.addView(TextView(this).apply {
            text = "Livestream"
            setTextColor(Color.parseColor("#F1F6EC"))
            textSize = 13.2f
            setTypeface(null, Typeface.BOLD)
            includeFontPadding = false
            setPadding(0, dp(8), 0, 0)
        })
        liveTileCard.addView(TextView(this).apply {
            text = "Ẩn 100% giao diện"
            setTextColor(Color.parseColor("#92A388"))
            textSize = 11f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(2), 0, 0)
        })

        bentoRow.addView(
            overlayTileCard,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) }
        )
        bentoRow.addView(
            liveTileCard,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        root.addView(bentoRow)

        // =========================================================================
        // SECTION 2: Studio Monitor Chessboard & Live Eval Stage
        // =========================================================================
        val boardCard = makeCard()
        val boardHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(8))
        }
        liveStageDot = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#546649"))
            }
        }
        boardHeader.addView(liveStageDot, LinearLayout.LayoutParams(dp(8), dp(8)).apply { marginEnd = dp(8) })

        turnLabel = TextView(this).apply {
            text = "Trắng đến lượt · Nước 1"
            setTextColor(Color.parseColor("#EFF5E9"))
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            includeFontPadding = false
        }
        evalBadge = TextView(this).apply {
            text = "+0.0"
            setTextColor(Color.parseColor("#D9FF61"))
            textSize = 11.5f
            setTypeface(null, Typeface.BOLD)
            fontFeatureSettings = "tnum"
            includeFontPadding = false
            setPadding(dp(9), dp(4), dp(9), dp(4))
            background = cardBg("#1F2B17", "#486329", 7)
        }
        boardHeader.addView(turnLabel, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        boardHeader.addView(evalBadge)
        boardCard.addView(boardHeader)

        val boardWell = FrameLayout(this).apply {
            background = cardBg("#0D120C", "#1E281B", 11)
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        previewBoard = InteractiveChessBoardView(this).apply {
            interactive = false
            showEvalBar = true
            maxHeightFractionOfScreen = 0.34f
        }
        boardWell.addView(
            previewBoard,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        )
        boardCard.addView(
            boardWell,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        )

        val statusStrip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = cardBg("#0F140D", "#202A1C", 8)
            setPadding(dp(10), dp(7), dp(10), dp(7))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        statusLabel = TextView(this).apply {
            text = "Mở Web Cờ trong app hoặc bật Khung nổi để phân tích trực tiếp"
            setTextColor(Color.parseColor("#A3B499"))
            textSize = 11.3f
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        statusStrip.addView(
            statusLabel,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        )
        boardCard.addView(statusStrip)
        root.addView(boardCard)

        // =========================================================================
        // SECTION 3: Engine & Opening Bento Configuration Card
        // =========================================================================
        val teachCard = makeCard()

        // Block 3A: Unified 3-Segment Speed Control
        val speedHeaderRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        speedHeaderRow.addView(TextView(this).apply {
            text = "Tốc độ đi cờ"
            setTextColor(Color.parseColor("#EFF5E9"))
            textSize = 12.8f
            setTypeface(null, Typeface.BOLD)
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        speedHintLabel = TextView(this).apply {
            text = EngineSpeedPreset.fromMovetime(settingsStore.settings.movetimeMs).hintVi
            setTextColor(Color.parseColor("#95A78B"))
            textSize = 11f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        speedHeaderRow.addView(speedHintLabel)
        teachCard.addView(speedHeaderRow)

        val speedTrack = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = cardBg("#0D120C", "#232F1F", 10)
            setPadding(dp(3), dp(3), dp(3), dp(3))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(8)
            }
        }
        speedSegmentHolders.clear()
        val allPresets = EngineSpeedPreset.values()
        for ((idx, preset) in allPresets.withIndex()) {
            val bolt = if (preset == EngineSpeedPreset.FAST) {
                AppVectorIconView(this, AppVectorIconView.Kind.BOLT, Color.parseColor("#D9FF61"))
            } else {
                null
            }
            val lbl = TextView(this).apply {
                text = preset.labelVi
                textSize = 12f
                maxLines = 1
                includeFontPadding = false
            }
            val segBox = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                minimumHeight = dp(38)
                isClickable = true
                isFocusable = true
                filterTouchesWhenObscured = true
                setPadding(dp(6), dp(7), dp(6), dp(7))
                if (bolt != null) {
                    addView(bolt, LinearLayout.LayoutParams(dp(12), dp(12)).apply { marginEnd = dp(4) })
                }
                addView(lbl)
                setOnClickListener {
                    settingsStore.update { it.copy(movetimeMs = preset.movetimeMs) }
                }
            }
            speedSegmentHolders[preset] = SpeedSegmentHolder(segBox, bolt, lbl)
            speedTrack.addView(
                segBox,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx < allPresets.lastIndex) marginEnd = dp(3)
                }
            )
        }
        teachCard.addView(speedTrack)

        teachCard.addView(makeSectionDivider())

        // Block 3B: ELO Strength Control
        val cur = settingsStore.settings
        val initElo = cur.elo ?: 3200
        val eloHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        eloHeader.addView(TextView(this).apply {
            text = "Giới hạn sức mạnh (ELO)"
            setTextColor(Color.parseColor("#EFF5E9"))
            textSize = 12.8f
            setTypeface(null, Typeface.BOLD)
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        eloLabel = TextView(this).apply {
            text = if (cur.elo == null) "3200 · Tối đa" else "$initElo"
            setTextColor(Color.parseColor("#D9FF61"))
            textSize = 11.5f
            setTypeface(null, Typeface.BOLD)
            fontFeatureSettings = "tnum"
            includeFontPadding = false
            setPadding(dp(8), dp(3), dp(8), dp(3))
            background = cardBg("#1F2B17", "#486329", 6)
        }
        eloHeader.addView(eloLabel)
        teachCard.addView(eloHeader)

        eloSeek = SeekBar(this).apply {
            max = (3200 - 1320) / 50
            progress = ((initElo - 1320) / 50).coerceIn(0, max)
            minimumHeight = dp(36)
            progressTintList = ColorStateList.valueOf(Color.parseColor("#A9CA42"))
            thumbTintList = ColorStateList.valueOf(Color.parseColor("#D9FF61"))
            progressBackgroundTintList = ColorStateList.valueOf(Color.parseColor("#253121"))
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    val v = 1320 + p * 50
                    eloLabel.text = if (v >= 3200) "3200 · Tối đa" else "$v"
                }

                override fun onStartTrackingTouch(sb: SeekBar?) {
                    isTrackingEloSeek = true
                }

                override fun onStopTrackingTouch(sb: SeekBar?) {
                    isTrackingEloSeek = false
                    val p = sb?.progress ?: return
                    val v = 1320 + p * 50
                    val nextElo = if (v >= 3200) null else v.coerceIn(1320, 3190)
                    eloLabel.text = if (nextElo == null) "3200 · Tối đa" else "$nextElo"
                    if (settingsStore.settings.elo != nextElo) {
                        settingsStore.update { it.copy(elo = nextElo) }
                    }
                }
            })
        }
        teachCard.addView(
            eloSeek,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(4)
            }
        )

        val eloScaleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(makeScaleHintText("1320 · Nhập môn", Gravity.START), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(makeScaleHintText("2200 · Cao thủ", Gravity.CENTER), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(makeScaleHintText("3200 · Tối đa", Gravity.END), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        teachCard.addView(eloScaleRow)

        teachCard.addView(makeSectionDivider())

        // Block 3C: 2-Column Side-by-Side Searchable Opening Book Cards (`Phe Trắng` | `Phe Đen`)
        teachCard.addView(TextView(this).apply {
            text = "Tủ sách khai cuộc"
            setTextColor(Color.parseColor("#EFF5E9"))
            textSize = 12.8f
            setTypeface(null, Typeface.BOLD)
            setPadding(0, 0, 0, dp(8))
        })

        val openingRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        whiteOpeningValueLabel = TextView(this)
        val whiteCard = makeOpeningSelectorBentoCard(
            isWhiteSide = true,
            valueView = whiteOpeningValueLabel
        ) {
            showSearchableOpeningPickerModal(isWhiteSide = true)
        }

        blackOpeningValueLabel = TextView(this)
        val blackCard = makeOpeningSelectorBentoCard(
            isWhiteSide = false,
            valueView = blackOpeningValueLabel
        ) {
            showSearchableOpeningPickerModal(isWhiteSide = false)
        }

        openingRow.addView(
            whiteCard,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) }
        )
        openingRow.addView(
            blackCard,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        teachCard.addView(openingRow)

        root.addView(teachCard)
        return scroll
    }

    private fun makeScaleHintText(text: String, gravityFlag: Int): TextView {
        return TextView(this).apply {
            this.text = text
            this.gravity = gravityFlag
            setTextColor(Color.parseColor("#7D8E74"))
            textSize = 10f
            includeFontPadding = false
        }
    }

    private fun makeSectionDivider(): View {
        return View(this).apply {
            setBackgroundColor(Color.parseColor("#202B1C"))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, max(1, dp(1))).apply {
                topMargin = dp(12)
                bottomMargin = dp(11)
            }
        }
    }

    private fun makeOpeningSelectorBentoCard(
        isWhiteSide: Boolean,
        valueView: TextView,
        onClick: () -> Unit
    ): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            minimumHeight = dp(60)
            isClickable = true
            isFocusable = true
            filterTouchesWhenObscured = true
            background = rippleCardBg("#0F150E", "#283622", 10)
            setPadding(dp(10), dp(9), dp(10), dp(9))
            setOnClickListener { onClick() }

            val topRow = LinearLayout(this@LiveMainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val crownKind = if (isWhiteSide) AppVectorIconView.Kind.KING_WHITE else AppVectorIconView.Kind.KING_BLACK
            topRow.addView(
                AppVectorIconView(this@LiveMainActivity, crownKind),
                LinearLayout.LayoutParams(dp(15), dp(15)).apply { marginEnd = dp(6) }
            )
            topRow.addView(
                TextView(this@LiveMainActivity).apply {
                    text = if (isWhiteSide) "Phe Trắng" else "Phe Đen"
                    setTextColor(Color.parseColor(if (isWhiteSide) "#F1F5F9" else "#BAC8B0"))
                    textSize = 11.2f
                    setTypeface(null, Typeface.BOLD)
                    includeFontPadding = false
                },
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            )
            topRow.addView(
                AppVectorIconView(this@LiveMainActivity, AppVectorIconView.Kind.CHEVRON_DOWN, Color.parseColor("#889B7E")),
                LinearLayout.LayoutParams(dp(13), dp(13))
            )
            addView(topRow)

            valueView.apply {
                textSize = 12f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                includeFontPadding = false
                setPadding(0, dp(6), 0, 0)
            }
            addView(valueView)
        }
    }

    private fun showSearchableOpeningPickerModal(isWhiteSide: Boolean) {
        if (activeOpeningPickerModal != null || isFinishing || isDestroyed) return
        val entries = if (isWhiteSide) OpeningBook.WHITE_OPENINGS else OpeningBook.BLACK_OPENINGS
        val sideCode = if (isWhiteSide) "white" else "black"
        val currentKey = if (isWhiteSide) {
            settingsStore.settings.whiteOpeningKey
        } else {
            settingsStore.settings.blackOpeningKey
        }

        val scrim = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#D9080C07"))
            isClickable = true
            isFocusable = true
            filterTouchesWhenObscured = true
            setPadding(dp(16), dp(24), dp(16), dp(24))
            setOnClickListener { dismissOpeningPickerModal() }
        }

        val dm = resources.displayMetrics
        val cardWidth = min(dp(380), (dm.widthPixels - dp(32)).coerceAtLeast(dp(270)))
        val maxListHeight = (dm.heightPixels * 0.52f).roundToInt().coerceAtLeast(dp(220))

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            background = cardBg("#131A11", "#4A6629", 16)
            setPadding(dp(14), dp(14), dp(14), dp(14))
        }

        // Modal Header
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(10))
        }
        headerRow.addView(
            AppVectorIconView(
                this,
                if (isWhiteSide) AppVectorIconView.Kind.KING_WHITE else AppVectorIconView.Kind.KING_BLACK
            ),
            LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(8) }
        )
        headerRow.addView(
            TextView(this).apply {
                text = if (isWhiteSide) "Chọn khai cuộc Phe Trắng" else "Chọn khai cuộc Phe Đen"
                setTextColor(Color.parseColor("#F4F8EE"))
                textSize = 15f
                setTypeface(null, Typeface.BOLD)
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        val closeBtn = FrameLayout(this).apply {
            background = rippleCardBg("#1B2418", "#31412A", 8)
            contentDescription = "Đóng"
            isClickable = true
            isFocusable = true
            addView(
                AppVectorIconView(this@LiveMainActivity, AppVectorIconView.Kind.CLOSE, Color.parseColor("#C2D1B8")),
                FrameLayout.LayoutParams(dp(15), dp(15), Gravity.CENTER)
            )
            setOnClickListener { dismissOpeningPickerModal() }
        }
        headerRow.addView(closeBtn, LinearLayout.LayoutParams(dp(34), dp(34)))
        card.addView(headerRow)

        // Search Box
        val searchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = cardBg("#0D120C", "#33452B", 10)
            setPadding(dp(10), 0, dp(10), 0)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(40)
            ).apply { bottomMargin = dp(10) }
        }
        searchRow.addView(
            AppVectorIconView(this, AppVectorIconView.Kind.SEARCH, Color.parseColor("#8BA17E")),
            LinearLayout.LayoutParams(dp(15), dp(15)).apply { marginEnd = dp(8) }
        )
        val searchInput = EditText(this).apply {
            hint = if (isWhiteSide) "Tìm: London, Italian, Alien, Gambit..." else "Tìm: Sicilian, Caro-Kann, Pháp..."
            setHintTextColor(Color.parseColor("#6B7E62"))
            setTextColor(Color.parseColor("#F1F7E9"))
            textSize = 13f
            background = null
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setPadding(0, 0, 0, 0)
        }
        searchRow.addView(searchInput, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f))
        card.addView(searchRow)

        // Scrollable Filtered List
        val listContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val listScroll = object : ScrollView(this) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val capped = MeasureSpec.makeMeasureSpec(maxListHeight, MeasureSpec.AT_MOST)
                super.onMeasure(widthMeasureSpec, capped)
            }
        }.apply {
            isVerticalScrollBarEnabled = true
            addView(listContainer)
        }
        card.addView(listScroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        fun renderFilteredEntries(rawQuery: String) {
            listContainer.removeAllViews()
            val q = rawQuery.trim()
            val filtered = if (q.isEmpty()) {
                entries
            } else {
                FloatingHudView.filterOpenings(entries, q, sideCode)
            }
            if (filtered.isEmpty()) {
                listContainer.addView(TextView(this).apply {
                    text = "Không tìm thấy khai cuộc phù hợp"
                    setTextColor(Color.parseColor("#8A9B80"))
                    textSize = 12.5f
                    gravity = Gravity.CENTER
                    setPadding(dp(12), dp(20), dp(12), dp(20))
                })
                return
            }
            for ((idx, item) in filtered.withIndex()) {
                val selected = item.key == currentKey
                val isWarn = item.key in OpeningBook.WARNING_OPENING_KEYS
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = dp(44)
                    isClickable = true
                    isFocusable = true
                    background = if (selected) {
                        cardBg("#213018", "#7AA332", 9)
                    } else {
                        rippleCardBg("#10160E", "#1F2A1C", 9)
                    }
                    setPadding(dp(11), dp(9), dp(11), dp(9))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        if (idx > 0) topMargin = dp(5)
                    }
                    setOnClickListener {
                        if (isWhiteSide) {
                            settingsStore.update { it.copy(whiteOpeningKey = item.key) }
                        } else {
                            settingsStore.update { it.copy(blackOpeningKey = item.key) }
                        }
                        dismissOpeningPickerModal()
                    }
                }
                row.addView(
                    TextView(this).apply {
                        text = if (item.key.isEmpty()) "Tự động (Mặc định · Stockfish tối ưu)" else item.label
                        setTextColor(
                            Color.parseColor(
                                when {
                                    isWarn -> "#FCA5A5"
                                    selected -> "#D9FF61"
                                    else -> "#E8EFE2"
                                }
                            )
                        )
                        textSize = 13f
                        setTypeface(null, if (selected || isWarn) Typeface.BOLD else Typeface.NORMAL)
                    },
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                )
                if (selected) {
                    row.addView(
                        AppVectorIconView(this, AppVectorIconView.Kind.CHECK, Color.parseColor("#D9FF61")),
                        LinearLayout.LayoutParams(dp(16), dp(16)).apply { marginStart = dp(8) }
                    )
                }
                listContainer.addView(row)
            }
        }

        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                renderFilteredEntries(s?.toString().orEmpty())
            }
        })
        searchInput.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                dismissOpeningPickerModal()
                true
            } else {
                false
            }
        }

        renderFilteredEntries("")
        scrim.addView(
            card,
            FrameLayout.LayoutParams(cardWidth, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER)
        )
        activeOpeningPickerModal = scrim
        rootHostFrame.addView(
            scrim,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
    }

    private fun dismissOpeningPickerModal() {
        val modal = activeOpeningPickerModal ?: return
        activeOpeningPickerModal = null
        try {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(modal.windowToken, 0)
        } catch (_: Throwable) {
        }
        try {
            rootHostFrame.removeView(modal)
        } catch (_: Throwable) {
        }
    }

    private fun launchSnapshotImagePicker() {
        try {
            val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                type = "image/*"
                addCategory(Intent.CATEGORY_OPENABLE)
            }
            @Suppress("DEPRECATION")
            startActivityForResult(Intent.createChooser(intent, "Chọn ảnh bàn cờ"), REQ_PICK_SNAPSHOT_IMAGE)
        } catch (_: Throwable) {
            Toast.makeText(this, "Không mở được trình chọn ảnh trên thiết bị", Toast.LENGTH_SHORT).show()
        }
    }

    private fun decodeSampledSoftwareBitmap(uri: Uri, maxDim: Int = 1440): Bitmap? {
        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, boundsOpts)
        }
        if (boundsOpts.outWidth <= 0 || boundsOpts.outHeight <= 0) return null

        var sampleSize = 1
        while (max(boundsOpts.outWidth, boundsOpts.outHeight) / sampleSize > maxDim) {
            sampleSize *= 2
        }

        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                inMutable = false
            }
        }
        val raw = contentResolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, decodeOpts)
        } ?: return null

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && raw.config == Bitmap.Config.HARDWARE) {
            val sw = raw.copy(Bitmap.Config.ARGB_8888, false)
            raw.recycle()
            sw
        } else {
            raw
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
            return
        }

        if (requestCode == REQ_PICK_SNAPSHOT_IMAGE && resultCode == RESULT_OK) {
            val pickedUri = data?.data ?: return
            imageDecodeExecutor.execute {
                val bmp = try {
                    decodeSampledSoftwareBitmap(pickedUri)
                } catch (_: Throwable) {
                    null
                }
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (bmp != null) {
                        selectTab(TAB_SNAPSHOT)
                        snapshotPlayTabView.loadFromBitmap(bmp)
                    } else {
                        Toast.makeText(
                            this@LiveMainActivity,
                            "Không đọc được ảnh bàn cờ đã chọn",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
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

        val timeOptions = listOf(
            "Nhanh · 0.18 giây (Siêu chớp)" to 180,
            "Bình thường · 0.4 giây (Cờ chớp)" to 400,
            "Chậm · 1.1 giây (Cờ tiêu chuẩn)" to 1100,
            "Rất sâu · 2.5 giây (Phân tích sâu)" to 2500
        )
        box.addView(makeLabel("ĐỘ SUY NGHĨ STOCKFISH"))
        val initialTimeIdx = when {
            cfg.movetimeMs <= 260 -> 0
            cfg.movetimeMs <= 700 -> 1
            cfg.movetimeMs <= 1800 -> 2
            else -> 3
        }
        val timeSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@LiveMainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                timeOptions.map { it.first }
            )
            setSelection(initialTimeIdx)
        }
        box.addView(timeSpinner)

        box.addView(makeLabel("SỐ NƯỚC HIỂN THỊ"))
        val countOptions = listOf("1 nước" to 1, "2 nước" to 2, "3 nước" to 3, "4 nước" to 4)
        val countSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@LiveMainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                countOptions.map { it.first }
            )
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
        val premoveCb = CheckBox(this).apply {
            text = "Gợi ý nước đi trước (Premove đỏ khi chờ đối thủ)"
            isChecked = cfg.showOverlayPremove
            setTextColor(Color.parseColor("#E8EBE2"))
        }
        val soundCb = CheckBox(this).apply {
            text = "Âm thanh quân cờ gỗ (Tab Chơi từ ảnh & Học)"
            isChecked = cfg.soundEnabled
            setTextColor(Color.parseColor("#E8EBE2"))
        }
        box.addView(arrowsCb)
        box.addView(evalCb)
        box.addView(premoveCb)
        box.addView(soundCb)

        val opacityLabel = makeLabel("ĐỘ ĐẬM MŨI TÊN (${cfg.arrowOpacityPercent}%)")
        box.addView(opacityLabel)
        val alphaSeek = SeekBar(this).apply {
            max = 80
            progress = (cfg.arrowOpacityPercent - 20).coerceIn(0, 80)
            progressTintList = ColorStateList.valueOf(Color.parseColor("#A9CA42"))
            thumbTintList = ColorStateList.valueOf(Color.parseColor("#D9FF61"))
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    opacityLabel.text = "ĐỘ ĐẬM MŨI TÊN (${20 + p}%)"
                }

                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        box.addView(alphaSeek)

        var settingsDialogRef: AlertDialog? = null

        val vipManageBtn = Button(this).apply {
            val isVip = vipManager.isVipCurrentlyActive()
            text = if (isVip) {
                "VIP Quay Video (${vipManager.remainingDaysText(ApkVipTier.VIDEO_10K)}) · Xem mã khôi phục"
            } else {
                "Mở khoá VIP Quay Video Ẩn Tool (10.000đ / 30 ngày)"
            }
            setTextColor(Color.parseColor("#D9FF61"))
            background = cardBg("#1F2A16", "#6D8F30", 8)
            isAllCaps = false
            filterTouchesWhenObscured = true
            setOnClickListener {
                settingsDialogRef?.dismiss()
                showMainVipPaywallModal(ApkVipTier.VIDEO_10K)
            }
        }
        box.addView(
            vipManageBtn,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(44)).apply {
                topMargin = dp(10)
            }
        )

        val liveVipManageBtn = Button(this).apply {
            val isLiveVip = vipManager.isLiveVipCurrentlyActive()
            text = if (isLiveVip) {
                "VIP Livestream (${vipManager.remainingDaysText(ApkVipTier.LIVESTREAM_50K)}) · Xem mã khôi phục"
            } else {
                "Mở khoá VIP Livestream Ẩn Tool (50.000đ · Android 14+)"
            }
            setTextColor(Color.parseColor("#CBEF63"))
            background = cardBg("#1A2616", "#4F702C", 8)
            isAllCaps = false
            filterTouchesWhenObscured = true
            setOnClickListener {
                settingsDialogRef?.dismiss()
                onMainLivestreamVipManageClicked()
            }
        }
        box.addView(
            liveVipManageBtn,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(44)).apply {
                topMargin = dp(8)
            }
        )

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
        box.addView(
            clearThemesBtn,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(42)).apply {
                topMargin = dp(10)
            }
        )

        val clearWebSessionBtn = Button(this).apply {
            text = "Xoá phiên đăng nhập Web Cờ"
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
        box.addView(
            clearWebSessionBtn,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(42)).apply {
                topMargin = dp(8)
            }
        )

        val dialogScroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#171B14"))
            filterTouchesWhenObscured = true
            addView(box)
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle("Cài đặt phân tích & hiển thị")
            .setView(dialogScroll)
            .setPositiveButton("Lưu") { _, _ ->
                settingsStore.update {
                    it.copy(
                        movetimeMs = timeOptions[timeSpinner.selectedItemPosition].second,
                        moveCount = countOptions[countSpinner.selectedItemPosition].second,
                        showOverlayArrows = arrowsCb.isChecked,
                        showOverlayEvalBar = evalCb.isChecked,
                        showOverlayPremove = premoveCb.isChecked,
                        soundEnabled = soundCb.isChecked,
                        arrowOpacityPercent = 20 + alphaSeek.progress
                    )
                }
            }
            .setNegativeButton("Đóng", null)
            .create()
        settingsDialogRef = dialog
        dialog.show()
        applyWindowOverlayProtection(dialog.window)
    }

    private fun onMainLivestreamVipManageClicked() {
        if (!ApkVipContract.isDeviceAndroid14OrAbove() && !acceptedBelowAndroid14InSession) {
            showMainBelowAndroid14Disclaimer {
                acceptedBelowAndroid14InSession = true
                showMainVipPaywallModal(ApkVipTier.LIVESTREAM_50K)
            }
            return
        }
        showMainVipPaywallModal(ApkVipTier.LIVESTREAM_50K)
    }

    private fun onMainLivestreamLauncherClicked() {
        val proceedAfterVersionGate = {
            if (!vipManager.isLiveVipCurrentlyActive()) {
                showMainVipPaywallModal(
                    tier = ApkVipTier.LIVESTREAM_50K,
                    autoLaunchLivestreamOnUnlock = true
                )
            } else if (!Settings.canDrawOverlays(this)) {
                Toast.makeText(
                    this,
                    "Hãy cấp quyền Hiển thị trên ứng dụng khác để bật Livestream ẩn giao diện",
                    Toast.LENGTH_LONG
                ).show()
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            } else {
                InAppChessActivity.launch(this, autoStartLivestream = true)
            }
        }
        if (!ApkVipContract.isDeviceAndroid14OrAbove() && !acceptedBelowAndroid14InSession) {
            showMainBelowAndroid14Disclaimer {
                acceptedBelowAndroid14InSession = true
                proceedAfterVersionGate()
            }
        } else {
            proceedAfterVersionGate()
        }
    }

    private fun showMainBelowAndroid14Disclaimer(onAccepted: () -> Unit) {
        if (activeLiveWarningModal != null || isFinishing || isDestroyed) return
        val modal = Android14LivestreamWarningModalView(
            context = this,
            mode = Android14LivestreamWarningModalView.Mode.ANDROID_BELOW_14_DISCLAIMER,
            onConfirm = {
                dismissMainLiveWarningModal()
                onAccepted()
            },
            onCancel = {
                dismissMainLiveWarningModal()
            }
        )
        activeLiveWarningModal = modal
        rootHostFrame.addView(
            modal,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        modal.requestFocus()
    }

    private fun dismissMainLiveWarningModal() {
        val modal = activeLiveWarningModal ?: return
        activeLiveWarningModal = null
        try {
            rootHostFrame.removeView(modal)
        } catch (_: Throwable) {
        }
    }

    private fun showMainVipPaywallModal(
        tier: ApkVipTier = ApkVipTier.VIDEO_10K,
        autoLaunchLivestreamOnUnlock: Boolean = false
    ) {
        if (activeVipModal != null || isFinishing || isDestroyed) return
        val modal = VipPaywallModalView(
            context = this,
            vipManager = vipManager,
            tier = tier,
            onSaveQrBitmap = { qrBmp, code ->
                val copyBmp = qrBmp.copy(Bitmap.Config.ARGB_8888, false)
                val appCtx = applicationContext
                imageDecodeExecutor.execute {
                    val saved = CleanMediaExporter.exportQrImageToGallery(appCtx, copyBmp, code)
                    try {
                        copyBmp.recycle()
                    } catch (_: Throwable) {
                    }
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            Toast.makeText(
                                this@LiveMainActivity,
                                saved.fold(
                                    onSuccess = { "Đã lưu ảnh mã VietQR vào Thư viện ảnh" },
                                    onFailure = { "Không lưu được ảnh QR: ${it.message}" }
                                ),
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                }
            },
            onVipActivated = {
                dismissMainVipPaywallModal()
                val msg = if (tier == ApkVipTier.LIVESTREAM_50K) {
                    "Đã kích hoạt VIP Livestream Ẩn Tool thành công!"
                } else {
                    "Đã kích hoạt VIP Quay Video Ẩn Tool thành công!"
                }
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                if (autoLaunchLivestreamOnUnlock) {
                    InAppChessActivity.launch(this, autoStartLivestream = true)
                }
            },
            onDismissRequest = {
                dismissMainVipPaywallModal()
            }
        )
        activeVipModal = modal
        rootHostFrame.addView(
            modal,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        modal.requestFocus()
    }

    private fun dismissMainVipPaywallModal() {
        val modal = activeVipModal ?: return
        activeVipModal = null
        try {
            rootHostFrame.removeView(modal)
        } catch (_: Throwable) {
        }
    }

    override fun onStateChanged(snapshot: LiveStatusSnapshot) {
        runOnUiThread {
            if (!this::overlayTileCard.isInitialized) return@runOnUiThread
            val hasOverlay = Settings.canDrawOverlays(this)
            when {
                !hasOverlay -> {
                    overlayTileCard.background = rippleCardBg("#231D11", "#856224", 13)
                    overlayTileIconWrap.background = cardBg("#2E2514", "#9E7428", 8)
                    overlayTileIcon.iconTint = Color.parseColor("#FFD54F")
                    overlayTileBadge.text = "Cấp quyền"
                    overlayTileBadge.setTextColor(Color.parseColor("#FFD54F"))
                    overlayTileBadge.background = cardBg("#2D2412", "#8C6826", 6)
                    overlayTileTitle.text = "Khung Nổi"
                    overlayTileSubtitle.text = "Chạm để mở quyền nổi"
                }
                snapshot.serviceRunning -> {
                    overlayTileCard.background = rippleCardBg("#261615", "#7B3F3A", 13)
                    overlayTileIconWrap.background = cardBg("#361D1B", "#944A44", 8)
                    overlayTileIcon.iconTint = Color.parseColor("#FF8A80")
                    overlayTileBadge.text = "Đang chạy"
                    overlayTileBadge.setTextColor(Color.parseColor("#FF8A80"))
                    overlayTileBadge.background = cardBg("#351B19", "#87423D", 6)
                    overlayTileTitle.text = "Dừng Khung Nổi"
                    overlayTileSubtitle.text = "Đang quét màn hình ngoài"
                }
                else -> {
                    overlayTileCard.background = rippleCardBg("#141B12", "#293723", 13)
                    overlayTileIconWrap.background = cardBg("#1D2818", "#354929", 8)
                    overlayTileIcon.iconTint = Color.parseColor("#C7EB63")
                    overlayTileBadge.text = "Sẵn sàng"
                    overlayTileBadge.setTextColor(Color.parseColor("#A8BA9C"))
                    overlayTileBadge.background = cardBg("#1A2217", "#2F3D29", 6)
                    overlayTileTitle.text = "Khung Nổi"
                    overlayTileSubtitle.text = "Đè lên Chrome / App cờ"
                }
            }

            val isLiveActive = snapshot.serviceRunning || snapshot.inAppModeActive
            liveStageDot.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor(if (isLiveActive) "#84CC16" else "#546649"))
            }

            statusLabel.text = snapshot.statusMessage
            val side = if (snapshot.whiteToMove) "Trắng" else "Đen"
            turnLabel.text = "$side đến lượt · Nước ${snapshot.fullmoveNumber}"

            val evalScore = snapshot.analysis?.evaluation
            evalBadge.text = evalScore?.formatText() ?: "+0.0"
            val isNeg = (evalScore?.value ?: 0) < 0
            evalBadge.setTextColor(Color.parseColor(if (isNeg) "#FCA5A5" else "#D9FF61"))
            evalBadge.background = cardBg(
                if (isNeg) "#2B1818" else "#1F2B17",
                if (isNeg) "#5B2F2F" else "#486329",
                7
            )

            previewBoard.renderState(
                boardFen = snapshot.boardFen,
                orientation = snapshot.orientation,
                lastMoveUci = snapshot.lastMoveUci,
                checkSquare = snapshot.checkSquare,
                suggestions = snapshot.analysis?.suggestions ?: emptyList(),
                evaluation = evalScore
            )
        }
    }

    private fun makeCard(): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg("#141A12", "#253220", 14)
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
            setTextColor(Color.parseColor("#A9CA42"))
            textSize = 10.5f
            setTypeface(null, Typeface.BOLD)
            setPadding(0, dp(8), 0, dp(4))
        }
    }

    private fun cardBg(fillHex: String, strokeHex: String, radiusDp: Int): GradientDrawable {
        return GradientDrawable().apply {
            setColor(Color.parseColor(fillHex))
            cornerRadius = dp(radiusDp.toFloat())
            setStroke(max(1, dp(1)), Color.parseColor(strokeHex))
        }
    }

    private fun solidBg(fillHex: String, radiusDp: Int): GradientDrawable {
        return GradientDrawable().apply {
            setColor(Color.parseColor(fillHex))
            cornerRadius = dp(radiusDp.toFloat())
        }
    }

    private fun rippleCardBg(
        fillHex: String,
        strokeHex: String,
        radiusDp: Int,
        rippleHex: String = "#33D9FF61"
    ): RippleDrawable {
        val content = cardBg(fillHex, strokeHex, radiusDp)
        val mask = solidBg("#FFFFFF", radiusDp)
        return RippleDrawable(ColorStateList.valueOf(Color.parseColor(rippleHex)), content, mask)
    }

    private fun rippleSolidBg(
        fillHex: String,
        rippleHex: String,
        radiusDp: Int
    ): RippleDrawable {
        val content = solidBg(fillHex, radiusDp)
        val mask = solidBg("#FFFFFF", radiusDp)
        return RippleDrawable(ColorStateList.valueOf(Color.parseColor(rippleHex)), content, mask)
    }

    private fun rippleTransparentBg(
        radiusDp: Int,
        rippleHex: String = "#26D9FF61"
    ): RippleDrawable {
        val mask = solidBg("#FFFFFF", radiusDp)
        return RippleDrawable(ColorStateList.valueOf(Color.parseColor(rippleHex)), null, mask)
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
        updateBannerText.text = "Đã có bản cập nhật mới v${info.cleanVersion} · Chạm để tải về"
        updateBanner.setOnClickListener {
            if (hasUserInstalledCaCertificates()) {
                val warnDialog = AlertDialog.Builder(this)
                    .setTitle("Cảnh báo chứng chỉ Proxy / User CA")
                    .setMessage(
                        "Thiết bị đang cài đặt Chứng chỉ CA tự tạo (Proxy / VPN giải mã HTTPS). " +
                            "Trình duyệt ngoài có thể bị can thiệp file tải về.\n\n" +
                            "Khuyến nghị tắt Proxy/CA lạ trước khi tải và chỉ cài đè bản cập nhật khớp chữ ký gói com.duckchess.live."
                    )
                    .setNegativeButton("Huỷ", null)
                    .setPositiveButton("Mở trang GitHub Release") { _, _ ->
                        try {
                            val releasePageUrl =
                                "https://github.com/duckconvitt/duckchess-android/releases/tag/v${info.cleanVersion}"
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
                    sslSocketFactory = Tls12OnlySocketFactory(sslSocketFactory)
                    requestMethod = "GET"
                    connectTimeout = 5000
                    readTimeout = 5000
                    setRequestProperty("Accept", "application/vnd.github+json")
                    setRequestProperty("User-Agent", "DuckChess-Android/$localVer")
                }
                if (conn.responseCode == 200) {
                    val rawJson = conn.inputStream.use { readBoundedUtf8Body(it, MAX_UPDATE_JSON_BYTES) }
                    if (!rawJson.isNullOrBlank()) {
                        val root = JSONObject(rawJson)
                        val isDraft = root.optBoolean("draft", false)
                        val isPrerelease = root.optBoolean("prerelease", false)
                        val tag = root.optString("tag_name", "")
                        if (!isDraft && !isPrerelease && isRemoteVersionNewer(tag, localVer)) {
                            val cleanVer = extractCleanVersion(tag)
                            var validAssetUrl: String? = null
                            val assets = root.optJSONArray("assets")
                            if (assets != null) {
                                for (i in 0 until assets.length()) {
                                    val asset = assets.optJSONObject(i) ?: continue
                                    val dl = asset.optString("browser_download_url", "")
                                    val validated = UrlSecurityValidator.validateTrustedGitHubReleaseUrl(
                                        dl,
                                        requireApkAsset = true
                                    )
                                    if (validated != null) {
                                        validAssetUrl = validated
                                        break
                                    }
                                }
                            }
                            val fallbackTagUrl = UrlSecurityValidator.validateTrustedGitHubReleaseUrl(
                                root.optString("html_url", ""),
                                requireApkAsset = false
                            )
                            val safeUrl = validAssetUrl ?: fallbackTagUrl
                            if (cleanVer.isNotEmpty() && safeUrl != null) {
                                val info = ReleaseUpdateInfo(cleanVer, safeUrl)
                                cachedUpdateInfo = info
                                runOnUiThread {
                                    if (!isFinishing && !isDestroyed) {
                                        bindUpdateBanner(info)
                                    }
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
        private const val TAB_LIVE = 0
        private const val TAB_SNAPSHOT = 1
        private const val TAB_LEARN = 2

        private const val REQ_MEDIA_PROJECTION = 4101
        private const val REQ_PICK_SNAPSHOT_IMAGE = 4102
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
