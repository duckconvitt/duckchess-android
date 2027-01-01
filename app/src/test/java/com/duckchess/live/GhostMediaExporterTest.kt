package com.duckchess.live

import com.duckchess.live.media.CleanMediaExporter
import com.duckchess.live.media.GhostWebViewVideoRecorder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Calendar
import java.util.TimeZone
import kotlin.math.abs

class GhostMediaExporterTest {

    @Test
    fun alignVideoDimensions_enforcesMacroblock16AlignmentMin256AndPreservesAspectRatio() {
        // Common portrait phone: 1080x2400 -> 720x1600 (exact 16x45 and 16x100)
        val p1080 = GhostWebViewVideoRecorder.alignVideoDimensions(1080, 2400)
        assertEquals(720 to 1600, p1080)
        assertEquals(0, p1080.first % 16)
        assertEquals(0, p1080.second % 16)

        // Landscape counterpart: 2400x1080 -> 1600x720
        val l1080 = GhostWebViewVideoRecorder.alignVideoDimensions(2400, 1080)
        assertEquals(1600 to 720, l1080)

        // QHD+ portrait: 1440x3120 -> 720x1552 (1560 rounded down to multiple of 16 = 1552)
        val qhd = GhostWebViewVideoRecorder.alignVideoDimensions(1440, 3120)
        assertEquals(720 to 1552, qhd)
        assertEquals(0, qhd.first % 16)
        assertEquals(0, qhd.second % 16)

        // Odd non-multiple-of-16 dimensions below 720: 719x1281 -> 704x1280
        val odd = GhostWebViewVideoRecorder.alignVideoDimensions(719, 1281)
        assertEquals(704 to 1280, odd)
        assertEquals(0, odd.first % 16)
        assertEquals(0, odd.second % 16)

        // Sweep across diverse portrait, landscape, tablet, and odd WebView dimensions
        val resolutions = listOf(
            1080 to 1920,
            1080 to 2340,
            1080 to 2400,
            1220 to 2712,
            1440 to 3088,
            1440 to 3120,
            1920 to 1080,
            2560 to 1600,
            719 to 1281,
            541 to 963,
            393 to 851
        )
        for ((rawW, rawH) in resolutions) {
            val (outW, outH) = GhostWebViewVideoRecorder.alignVideoDimensions(rawW, rawH, 720)
            assertTrue("Width $outW must be >= 256 for ${rawW}x$rawH", outW >= 256)
            assertTrue("Height $outH must be >= 256 for ${rawW}x$rawH", outH >= 256)
            assertEquals("Width $outW must be multiple of 16", 0, outW % 16)
            assertEquals("Height $outH must be multiple of 16", 0, outH % 16)
            assertTrue("Shorter side must be <= 720", minOf(outW, outH) <= 720)

            val rawAspect = rawW.toDouble() / rawH.toDouble()
            val outAspect = outW.toDouble() / outH.toDouble()
            val relativeError = abs(outAspect - rawAspect) / rawAspect
            assertTrue(
                "Aspect ratio drift $relativeError too large for ${rawW}x$rawH -> ${outW}x$outH",
                relativeError < 0.03
            )
        }

        // Sub-minimum and invalid dimensions must clamp safely to >= 256 and multiple of 16
        val tiny = GhostWebViewVideoRecorder.alignVideoDimensions(96, 120)
        assertEquals(256 to 256, tiny)
        val nonPositive = GhostWebViewVideoRecorder.alignVideoDimensions(0, -50)
        assertEquals(256 to 256, nonPositive)
    }

    @Test
    fun cleanFileNames_followAndroidSystemFormatWithZeroDuckChessFootprint() {
        val cal = Calendar.getInstance(TimeZone.getDefault()).apply {
            set(Calendar.YEAR, 2027)
            set(Calendar.MONTH, Calendar.JANUARY)
            set(Calendar.DAY_OF_MONTH, 1)
            set(Calendar.HOUR_OF_DAY, 2)
            set(Calendar.MINUTE, 15)
            set(Calendar.SECOND, 30)
            set(Calendar.MILLISECOND, 0)
        }
        val fixedMillis = cal.timeInMillis

        val screenshotName = CleanMediaExporter.buildCleanScreenshotFileName(fixedMillis)
        val videoName = CleanMediaExporter.buildCleanVideoFileName(fixedMillis)

        assertEquals("Screenshot_20270101_021530.png", screenshotName)
        assertEquals("Screen_Recording_20270101_021530.mp4", videoName)

        assertTrue(screenshotName.matches(Regex("^Screenshot_\\d{8}_\\d{6}\\.png$")))
        assertTrue(videoName.matches(Regex("^Screen_Recording_\\d{8}_\\d{6}\\.mp4$")))

        assertFalse(screenshotName.lowercase().contains("duck"))
        assertFalse(screenshotName.lowercase().contains("duckchess"))
        assertFalse(videoName.lowercase().contains("duck"))
        assertFalse(videoName.lowercase().contains("duckchess"))

        // Default current-time invocation must also obey format & zero-footprint invariant
        val liveShot = CleanMediaExporter.buildCleanScreenshotFileName()
        val liveVid = CleanMediaExporter.buildCleanVideoFileName()
        assertTrue(liveShot.matches(Regex("^Screenshot_\\d{8}_\\d{6}\\.png$")))
        assertTrue(liveVid.matches(Regex("^Screen_Recording_\\d{8}_\\d{6}\\.mp4$")))
        assertFalse(liveShot.lowercase().contains("duck"))
        assertFalse(liveVid.lowercase().contains("duck"))
    }

    @Test
    fun mediaPipelineSources_enforceZeroBrandMetadataAndSafeEglTexturePipeline() {
        val exporterFile = locateMainSource("com/duckchess/live/media/CleanMediaExporter.kt")
        val recorderFile = locateMainSource("com/duckchess/live/media/GhostWebViewVideoRecorder.kt")
        assertNotNull("CleanMediaExporter.kt must exist", exporterFile)
        assertNotNull("GhostWebViewVideoRecorder.kt must exist", recorderFile)

        val exporterBody = stripPackageAndImports(exporterFile!!.readText())
        val recorderBody = stripPackageAndImports(recorderFile!!.readText())

        assertFalse(
            "CleanMediaExporter body must contain zero 'duck' footprint strings",
            exporterBody.lowercase().contains("duck")
        )
        assertFalse(
            "GhostWebViewVideoRecorder body must contain zero 'duck' footprint strings",
            recorderBody.lowercase().contains("duck")
        )
        assertFalse(
            "Recorder must NOT call Surface.lockHardwareCanvas() on MediaCodec input surface",
            recorderBody.contains("lockHardwareCanvas")
        )
        assertTrue(
            "Recorder must configure EGL_RECORDABLE_ANDROID (0x3142)",
            recorderBody.contains("0x3142")
        )
        assertTrue(
            "Recorder must present timestamps via EGLExt.eglPresentationTimeANDROID",
            recorderBody.contains("eglPresentationTimeANDROID")
        )
    }

    @Test
    fun ghostRecorder_protectsInFlightStoppingExportAndRendersBlackFrameWhilePaused() {
        // HIGH-06: abortAndCleanup() must NEVER kill an in-flight STOPPING MediaStore export
        assertTrue(
            GhostWebViewVideoRecorder.shouldPreserveInFlightExportOnAbort(
                GhostWebViewVideoRecorder.RecorderState.STOPPING
            )
        )
        assertFalse(
            GhostWebViewVideoRecorder.shouldPreserveInFlightExportOnAbort(
                GhostWebViewVideoRecorder.RecorderState.IDLE
            )
        )
        assertFalse(
            GhostWebViewVideoRecorder.shouldPreserveInFlightExportOnAbort(
                GhostWebViewVideoRecorder.RecorderState.STARTING
            )
        )
        assertFalse(
            GhostWebViewVideoRecorder.shouldPreserveInFlightExportOnAbort(
                GhostWebViewVideoRecorder.RecorderState.RECORDING
            )
        )

        // MEDIUM-01: When paused for sensitive auth/OAuth, GL loop must NOT draw stale glTextureId quad,
        // and upon unpausing must wait until a fresh post-auth gameplay frame is uploaded.
        assertTrue(
            GhostWebViewVideoRecorder.shouldDrawEncodedTextureQuad(
                isPaused = false,
                textureInitialized = true,
                awaitingFreshFrameAfterPause = false
            )
        )
        assertFalse(
            GhostWebViewVideoRecorder.shouldDrawEncodedTextureQuad(
                isPaused = true,
                textureInitialized = true,
                awaitingFreshFrameAfterPause = false
            )
        )
        assertFalse(
            GhostWebViewVideoRecorder.shouldDrawEncodedTextureQuad(
                isPaused = false,
                textureInitialized = true,
                awaitingFreshFrameAfterPause = true
            )
        )
        assertFalse(
            GhostWebViewVideoRecorder.shouldDrawEncodedTextureQuad(
                isPaused = false,
                textureInitialized = false,
                awaitingFreshFrameAfterPause = false
            )
        )
    }

    @Test
    fun androidManifest_hardensInAppChessActivityAgainstStrandHoggWithEmptyTaskAffinity() {
        val manifestCandidates = listOf(
            File("src/main/AndroidManifest.xml"),
            File("app/src/main/AndroidManifest.xml"),
            File("android/app/src/main/AndroidManifest.xml")
        )
        val manifestFile = manifestCandidates.firstOrNull { it.exists() }
        assertNotNull("AndroidManifest.xml must exist", manifestFile)
        val manifestXml = manifestFile!!.readText()
        assertFalse(
            "Static non-empty taskAffinity com.chessweb.workspace must be removed to defeat StrandHogg",
            manifestXml.contains("com.chessweb.workspace")
        )
        assertTrue(
            "InAppChessActivity must isolate document task via documentLaunchMode=\"intoExisting\"",
            manifestXml.contains("android:documentLaunchMode=\"intoExisting\"")
        )
    }

    private fun locateMainSource(relKotlinPath: String): File? {
        val candidates = listOf(
            File("src/main/java/$relKotlinPath"),
            File("app/src/main/java/$relKotlinPath"),
            File("android/app/src/main/java/$relKotlinPath")
        )
        return candidates.firstOrNull { it.exists() }
    }

    private fun stripPackageAndImports(src: String): String {
        return src.lineSequence()
            .filterNot { line ->
                val trimmed = line.trimStart()
                trimmed.startsWith("package ") || trimmed.startsWith("import ")
            }
            .joinToString("\n")
    }
}
