package com.duckchess.live

import com.duckchess.live.chess.OpeningBook
import com.duckchess.live.model.EngineSpeedPreset
import com.duckchess.live.model.LiveSettings
import com.duckchess.live.overlay.FloatingHudView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class FloatingHudSpeedPresetTest {

    @Test
    fun engineSpeedPreset_fromMovetime_mapsCanonicalAndBoundaryValues() {
        // Canonical presets
        assertEquals(EngineSpeedPreset.FAST, EngineSpeedPreset.fromMovetime(180))
        assertEquals(EngineSpeedPreset.NORMAL, EngineSpeedPreset.fromMovetime(400))
        assertEquals(EngineSpeedPreset.SLOW, EngineSpeedPreset.fromMovetime(1100))

        // Lower & upper boundaries (<= 260 -> FAST, 261..849 -> NORMAL, >= 850 -> SLOW)
        assertEquals(EngineSpeedPreset.FAST, EngineSpeedPreset.fromMovetime(100))
        assertEquals(EngineSpeedPreset.FAST, EngineSpeedPreset.fromMovetime(260))
        assertEquals(EngineSpeedPreset.NORMAL, EngineSpeedPreset.fromMovetime(261))
        assertEquals(EngineSpeedPreset.NORMAL, EngineSpeedPreset.fromMovetime(849))
        assertEquals(EngineSpeedPreset.SLOW, EngineSpeedPreset.fromMovetime(850))
        assertEquals(EngineSpeedPreset.SLOW, EngineSpeedPreset.fromMovetime(3000))

        // Round-trip & cycle FAST -> NORMAL -> SLOW -> FAST
        for (preset in EngineSpeedPreset.values()) {
            assertEquals(preset, EngineSpeedPreset.fromMovetime(preset.movetimeMs))
        }
        assertEquals(EngineSpeedPreset.NORMAL, FloatingHudView.nextSpeedPreset(EngineSpeedPreset.FAST))
        assertEquals(EngineSpeedPreset.SLOW, FloatingHudView.nextSpeedPreset(EngineSpeedPreset.NORMAL))
        assertEquals(EngineSpeedPreset.FAST, FloatingHudView.nextSpeedPreset(EngineSpeedPreset.SLOW))
    }

    @Test
    fun liveSettings_requiresEngineReanalysis_detectsMovetimePremoveEloAndOpeningChanges() {
        val base = LiveSettings(
            elo = null,
            movetimeMs = EngineSpeedPreset.NORMAL.movetimeMs,
            showOverlayArrows = true,
            showOverlayEvalBar = true,
            showOverlayPremove = true
        )

        assertTrue("Null previous settings must trigger initial analysis", base.requiresEngineReanalysis(null))
        assertFalse("Identical settings must not trigger redundant reanalysis", base.requiresEngineReanalysis(base))

        assertTrue(
            "Changing movetimeMs (speed preset) must trigger engine reanalysis",
            base.copy(movetimeMs = EngineSpeedPreset.FAST.movetimeMs).requiresEngineReanalysis(base)
        )
        assertTrue(
            "Switching movetimeMs to SLOW must trigger engine reanalysis",
            base.copy(movetimeMs = EngineSpeedPreset.SLOW.movetimeMs).requiresEngineReanalysis(base)
        )
        assertTrue(
            "Toggling showOverlayPremove must trigger engine reanalysis",
            base.copy(showOverlayPremove = false).requiresEngineReanalysis(base)
        )
        assertTrue(
            "Changing ELO strength must trigger engine reanalysis",
            base.copy(elo = 2000).requiresEngineReanalysis(base)
        )
        assertTrue(
            "Changing White or Black opening key must trigger engine reanalysis",
            base.copy(whiteOpeningKey = "london").requiresEngineReanalysis(base)
        )

        // Purely visual HUD toggles must not waste CPU re-running Stockfish
        assertFalse(
            "Toggling showOverlayArrows alone must not restart engine search",
            base.copy(showOverlayArrows = false).requiresEngineReanalysis(base)
        )
        assertFalse(
            "Toggling showOverlayEvalBar alone must not restart engine search",
            base.copy(showOverlayEvalBar = false).requiresEngineReanalysis(base)
        )
    }

    @Test
    fun floatingHudOpeningFilter_andEloFormatting_workAcrossQuickChipsAndQueries() {
        assertEquals("3200 - Tối đa", FloatingHudView.formatEloLabel(null))
        assertEquals("3200 - Tối đa", FloatingHudView.formatEloLabel(3200))
        assertEquals("1850", FloatingHudView.formatEloLabel(1850))

        val maxSteps = 38
        assertNull(FloatingHudView.progressToElo(maxSteps, maxSteps))
        assertEquals(maxSteps, FloatingHudView.eloToProgress(null, maxSteps))
        assertEquals(1320, FloatingHudView.progressToElo(0, maxSteps))

        val londonMatches = FloatingHudView.filterOpenings(OpeningBook.WHITE_OPENINGS, "london", "white")
        assertTrue(londonMatches.any { it.key == "london" })
        assertTrue(londonMatches.any { it.key == "jobava_london" })

        val alienMatches = FloatingHudView.filterOpenings(OpeningBook.WHITE_OPENINGS, "ALIEN", "white")
        assertEquals(listOf("alien_gambit"), alienMatches.map { it.key })

        val sicilianBlack = FloatingHudView.filterOpenings(OpeningBook.BLACK_OPENINGS, "sicilian", "black")
        assertTrue(sicilianBlack.any { it.key == "sicilian" })
        assertTrue(sicilianBlack.any { it.key == "sicilian_najdorf" })

        val e4White = FloatingHudView.filterOpenings(OpeningBook.WHITE_OPENINGS, "e4", "white")
        assertTrue("1.e4 filter must include Italian & Alien Gambit", e4White.any { it.key == "italian" })
        assertTrue("1.e4 filter must include Alien Gambit via book line", e4White.any { it.key == "alien_gambit" })
    }

    @Test
    fun floatingHudSource_remainsCompatibleWithAndroidTicketsV25RegressionTest() {
        val candidates = listOf(
            File("src/main/java/com/duckchess/live/overlay/FloatingHudView.kt"),
            File("app/src/main/java/com/duckchess/live/overlay/FloatingHudView.kt"),
            File("android/app/src/main/java/com/duckchess/live/overlay/FloatingHudView.kt")
        )
        val hudFile = candidates.firstOrNull { it.exists() }
        assertNotNull("FloatingHudView.kt must exist", hudFile)
        val src = hudFile!!.readText()

        // Exact assertions from AndroidTicketsV25RegressionTest.ticket16a
        assertTrue(
            "Both summaryText and statusText must use TextUtils.TruncateAt.END",
            Regex("ellipsize\\s*=\\s*TextUtils\\.TruncateAt\\.END").findAll(src).count() >= 2
        )
        assertTrue(
            "infoCol must use weighted horizontal layout LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)",
            src.contains("LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)")
        )
        assertTrue(
            "FloatingHudView must dynamically clamp maxWidth via computeMaxInfoColWidthPx()",
            src.contains("computeMaxInfoColWidthPx")
        )

        // Pro-Max Dark-Moss HUD contract checks (no default CheckBox, 3 toggle pills, overlay focus guard)
        assertFalse("Legacy CheckBox must be replaced by sleek toggle pills", src.contains("import android.widget.CheckBox"))
        assertTrue("Must support showOverlayPremove toggle pill", src.contains("showOverlayPremove"))
        assertTrue("Must guard WindowManager FLAG_NOT_FOCUSABLE for external overlay search", src.contains("FLAG_NOT_FOCUSABLE"))

        // Clean Screenshot + Clean Video Recorder + Livestream Stealth + 100% Canvas vector header icons checks
        assertFalse("eyeBtn must be completely removed from FloatingHudView", src.contains("eyeBtn"))
        assertFalse("syncBtn must be completely removed from FloatingHudView", src.contains("syncBtn"))
        assertFalse("Legacy sync prompt must be replaced", src.contains("Bấm ↻ để đồng bộ"))
        assertTrue("Default status must say Đang tự tìm bàn cờ…", src.contains("Đang tự tìm bàn cờ…"))
        assertTrue("Header buttons must use custom Canvas HudIconButtonView", src.contains("HudIconButtonView"))
        assertTrue("FloatingHudView must include IconKind.LIVESTREAM vector button", src.contains("IconKind.LIVESTREAM"))
        assertTrue("FloatingHudView must draw pure Canvas drawLivestreamIcon vector", src.contains("drawLivestreamIcon"))
        assertTrue("FloatingHudView Callbacks must expose onLivestreamClicked", src.contains("onLivestreamClicked"))
        assertTrue("FloatingHudView Callbacks must expose onOpenLiveVipModalClicked", src.contains("onOpenLiveVipModalClicked"))
        assertFalse("Redundant vipStatusBtn pill must be removed from FloatingHudView quickPanel", src.contains("vipStatusBtn"))
        assertFalse("Redundant liveVipStatusBtn pill must be removed from FloatingHudView quickPanel", src.contains("liveVipStatusBtn"))
    }

    @Test
    fun formatRecordingTimer_formatsMinutesAndSecondsIncludingOverOneHour() {
        assertEquals("00:00", FloatingHudView.formatRecordingTimer(-5))
        assertEquals("00:00", FloatingHudView.formatRecordingTimer(0))
        assertEquals("00:09", FloatingHudView.formatRecordingTimer(9))
        assertEquals("01:05", FloatingHudView.formatRecordingTimer(65))
        assertEquals("14:59", FloatingHudView.formatRecordingTimer(899))
        assertEquals("60:05", FloatingHudView.formatRecordingTimer(3605))
    }

    @Test
    fun computeMaxInfoColWidthPx_clampsSafelyAcross320dpToTabletFor6ButtonsRecordingAndLivestream() {
        // 1. Narrow 320dp phone at 2.0x density (640px wide), 6 compact buttons (6 * 25 + 5 * 2 = 160dp -> 227dp reserve)
        val density2x = 2.0f
        val normal320 = FloatingHudView.computeMaxInfoColWidthPx(
            availableWidthPx = 640,
            density = density2x
        )
        val rec320 = FloatingHudView.computeMaxInfoColWidthPx(
            availableWidthPx = 640,
            density = density2x,
            isRecordingCleanVideo = true
        )
        val live320 = FloatingHudView.computeMaxInfoColWidthPx(
            availableWidthPx = 640,
            density = density2x,
            isLivestreamStealthActive = true
        )
        val both320 = FloatingHudView.computeMaxInfoColWidthPx(
            availableWidthPx = 640,
            density = density2x,
            isRecordingCleanVideo = true,
            isLivestreamStealthActive = true
        )
        assertEquals(186, normal320) // (320 - 227) * 2 = 93dp * 2 = 186px
        assertEquals(114, rec320)    // (93 - 36) * 2 = 57dp * 2 = 114px
        assertEquals(142, live320)   // (93 - 22) * 2 = 71dp * 2 = 142px
        assertEquals(96, both320)    // max(48dp, 93 - 58 = 35dp) * 2 = 96px
        assertEquals((36 * density2x).toInt(), normal320 - rec320)
        assertEquals((22 * density2x).toInt(), normal320 - live320)

        // Verify total HUD width on 320dp in normal, REC, LIVE, and combined REC+LIVE states never overflows 640px
        val totalHudRecordingPxOn320 = ((14 + 34 + 5 + 196) * density2x).toInt() + rec320
        val totalHudLivePxOn320 = ((14 + 34 + 5 + 181) * density2x).toInt() + live320
        val totalHudBothPxOn320 = ((14 + 34 + 5 + 217) * density2x).toInt() + both320
        assertTrue(
            "Recording HUD total width ($totalHudRecordingPxOn320 px) must never overflow 640px (320dp) phone",
            totalHudRecordingPxOn320 <= 640
        )
        assertTrue(
            "Livestream HUD total width ($totalHudLivePxOn320 px) must never overflow 640px (320dp) phone",
            totalHudLivePxOn320 <= 640
        )
        assertTrue(
            "Combined REC+LIVE HUD total width ($totalHudBothPxOn320 px) must never overflow 640px (320dp) phone",
            totalHudBothPxOn320 <= 640
        )

        // 2. Standard 360dp phone at 3.0x density (1080px wide)
        val density3x = 3.0f
        val normal360 = FloatingHudView.computeMaxInfoColWidthPx(
            availableWidthPx = 1080,
            density = density3x,
            isRecordingCleanVideo = false
        )
        val rec360 = FloatingHudView.computeMaxInfoColWidthPx(
            availableWidthPx = 1080,
            density = density3x,
            isRecordingCleanVideo = true
        )
        val live360 = FloatingHudView.computeMaxInfoColWidthPx(
            availableWidthPx = 1080,
            density = density3x,
            isLivestreamStealthActive = true
        )
        assertEquals(399, normal360) // (360 - 227) * 3 = 133dp * 3
        assertEquals(291, rec360)    // (133 - 36)dp * 3 = 97dp * 3
        assertEquals(333, live360)   // (133 - 22)dp * 3 = 111dp * 3
        assertEquals((36 * density3x).toInt(), normal360 - rec360)
        assertEquals((22 * density3x).toInt(), normal360 - live360)

        // 3. Wide tablet (800dp at 2.0x = 1600px) clamps at upper bound 228dp (normal), 192dp (REC), 206dp (LIVE)
        val normalTablet = FloatingHudView.computeMaxInfoColWidthPx(1600, density2x, isRecordingCleanVideo = false)
        val recTablet = FloatingHudView.computeMaxInfoColWidthPx(1600, density2x, isRecordingCleanVideo = true)
        val liveTablet = FloatingHudView.computeMaxInfoColWidthPx(1600, density2x, isLivestreamStealthActive = true)
        assertEquals(456, normalTablet) // 228dp * 2
        assertEquals(384, recTablet)    // (228 - 36)dp * 2
        assertEquals(412, liveTablet)   // (228 - 22)dp * 2
    }
}
