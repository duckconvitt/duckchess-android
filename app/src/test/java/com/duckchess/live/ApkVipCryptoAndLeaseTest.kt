package com.duckchess.live

import android.content.SharedPreferences
import com.duckchess.live.model.LiveStateRepository
import com.duckchess.live.vip.ApkVipContract
import com.duckchess.live.vip.ApkVipManager
import com.duckchess.live.vip.ApkVipTier
import com.duckchess.live.vip.VipPaywallModalView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.util.Base64

class ApkVipCryptoAndLeaseTest {

    private fun generateP256KeyPair(): KeyPair {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"))
        return kpg.generateKeyPair()
    }

    private fun signCanonicalDerBase64(canonicalMessage: String, privateKey: PrivateKey): String {
        val signer = Signature.getInstance("SHA256withECDSA")
        signer.initSign(privateKey)
        signer.update(canonicalMessage.toByteArray(Charsets.UTF_8))
        val derBytes = signer.sign()
        return Base64.getEncoder().encodeToString(derBytes)
    }

    @Test
    fun `production ECDSA_P256_PUBLIC_SPKI_B64 parses as valid 256-bit ECPublicKey and rejects forged v1 and v2 signatures`() {
        val prodKey = ApkVipManager.parsePublicKeyFromSpkiBase64(ApkVipContract.ECDSA_P256_PUBLIC_SPKI_B64)
        assertNotNull("Production SPKI public key must parse cleanly", prodKey)
        assertTrue(prodKey is ECPublicKey)
        val ecKey = prodKey as ECPublicKey
        assertEquals("EC", ecKey.algorithm)
        assertEquals(256, ecKey.params.curve.field.fieldSize)

        val attackerKp = generateP256KeyPair()
        val msgV1 = ApkVipContract.buildCanonicalLeaseMessage(
            deviceIdHash = "a".repeat(64),
            payCode = "DCV482915",
            vipUntilMs = 1_800_000_000_000L,
            serverNowMs = 1_797_500_000_000L,
            leaseExpMs = 1_798_100_000_000L
        )
        val forgedSigV1 = signCanonicalDerBase64(msgV1, attackerKp.private)
        assertFalse(
            "Attacker v1 signature must fail verification against production SPKI public key",
            ApkVipManager.verifyLeaseSignature(msgV1, forgedSigV1, ApkVipContract.ECDSA_P256_PUBLIC_SPKI_B64)
        )

        val msgV2 = ApkVipContract.buildCanonicalLeaseMessageV2(
            deviceIdHash = "a".repeat(64),
            payCode = "DCV482915",
            vipUntilMs = 1_800_000_000_000L,
            livePayCode = "DCL654321",
            liveVipUntilMs = 1_800_000_000_000L,
            serverNowMs = 1_797_500_000_000L,
            leaseExpMs = 1_798_100_000_000L
        )
        val forgedSigV2 = signCanonicalDerBase64(msgV2, attackerKp.private)
        assertFalse(
            "Attacker v2 signature must fail verification against production SPKI public key",
            ApkVipManager.verifyLeaseSignature(msgV2, forgedSigV2, ApkVipContract.ECDSA_P256_PUBLIC_SPKI_B64)
        )
    }

    @Test
    fun `ECDSA P-256 SHA256withECDSA accepts valid v1 and v2 DER signatures and rejects 1-char tamper on any field`() {
        val kp = generateP256KeyPair()
        val pubSpkiB64 = Base64.getEncoder().encodeToString(kp.public.encoded)

        val deviceHash = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        val payCode = "DCV482915"
        val livePayCode = "DCL654321"
        val vipUntilMs = 1_790_000_000_000L
        val liveVipUntilMs = 1_792_000_000_000L
        val serverNowMs = 1_787_408_000_000L
        val leaseExpMs = 1_788_012_800_000L

        val canonicalV2 = ApkVipContract.buildCanonicalLeaseMessageV2(
            deviceIdHash = deviceHash,
            payCode = payCode,
            vipUntilMs = vipUntilMs,
            livePayCode = livePayCode,
            liveVipUntilMs = liveVipUntilMs,
            serverNowMs = serverNowMs,
            leaseExpMs = leaseExpMs
        )
        val sigDerB64 = signCanonicalDerBase64(canonicalV2, kp.private)

        // 1. Valid DER signature passes (both standard and URL-safe unpadded Base64)
        assertTrue(ApkVipManager.verifyLeaseSignature(canonicalV2, sigDerB64, pubSpkiB64))
        val sigDerUrlSafe = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(Base64.getDecoder().decode(sigDerB64))
        assertTrue(ApkVipManager.verifyLeaseSignature(canonicalV2, sigDerUrlSafe, pubSpkiB64))

        // 2. Tampering with vipUntilMs OR liveVipUntilMs by 1ms MUST fail
        val tamperedVipUntil = ApkVipContract.buildCanonicalLeaseMessageV2(
            deviceIdHash = deviceHash,
            payCode = payCode,
            vipUntilMs = vipUntilMs + 1L,
            livePayCode = livePayCode,
            liveVipUntilMs = liveVipUntilMs,
            serverNowMs = serverNowMs,
            leaseExpMs = leaseExpMs
        )
        assertFalse(ApkVipManager.verifyLeaseSignature(tamperedVipUntil, sigDerB64, pubSpkiB64))

        val tamperedLiveVipUntil = ApkVipContract.buildCanonicalLeaseMessageV2(
            deviceIdHash = deviceHash,
            payCode = payCode,
            vipUntilMs = vipUntilMs,
            livePayCode = livePayCode,
            liveVipUntilMs = liveVipUntilMs + 1L,
            serverNowMs = serverNowMs,
            leaseExpMs = leaseExpMs
        )
        assertFalse(ApkVipManager.verifyLeaseSignature(tamperedLiveVipUntil, sigDerB64, pubSpkiB64))

        // 3. Tampering with deviceIdHash, payCode, livePayCode, or leaseExpMs MUST fail
        val tamperedLivePayCode = ApkVipContract.buildCanonicalLeaseMessageV2(
            deviceIdHash = deviceHash,
            payCode = payCode,
            vipUntilMs = vipUntilMs,
            livePayCode = "DCL654322",
            liveVipUntilMs = liveVipUntilMs,
            serverNowMs = serverNowMs,
            leaseExpMs = leaseExpMs
        )
        assertFalse(ApkVipManager.verifyLeaseSignature(tamperedLivePayCode, sigDerB64, pubSpkiB64))

        val tamperedLeaseExp = ApkVipContract.buildCanonicalLeaseMessageV2(
            deviceIdHash = deviceHash,
            payCode = payCode,
            vipUntilMs = vipUntilMs,
            livePayCode = livePayCode,
            liveVipUntilMs = liveVipUntilMs,
            serverNowMs = serverNowMs,
            leaseExpMs = leaseExpMs + 1L
        )
        assertFalse(ApkVipManager.verifyLeaseSignature(tamperedLeaseExp, sigDerB64, pubSpkiB64))

        // 4. Malformed / corrupted signature strings MUST fail safely without throwing
        assertFalse(ApkVipManager.verifyLeaseSignature(canonicalV2, "", pubSpkiB64))
        assertFalse(ApkVipManager.verifyLeaseSignature(canonicalV2, "not-valid-base64!!!", pubSpkiB64))
        val flippedBytes = Base64.getDecoder().decode(sigDerB64).also {
            it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0x01).toByte()
        }
        assertFalse(
            ApkVipManager.verifyLeaseSignature(
                canonicalV2,
                Base64.getEncoder().encodeToString(flippedBytes),
                pubSpkiB64
            )
        )
    }

    @Test
    fun `pure-Kotlin Base64 codec round-trips arbitrary binary lengths 0 to 128 identically to java Base64`() {
        for (len in 0..128) {
            val raw = ByteArray(len) { idx -> ((idx * 73 + 19) and 0xFF).toByte() }
            val javaB64 = Base64.getEncoder().encodeToString(raw)
            val kotlinB64 = ApkVipManager.encodeBase64(raw)
            assertEquals(javaB64, kotlinB64)

            val decodedStd = ApkVipManager.decodeBase64Flexible(javaB64)
            assertNotNull(decodedStd)
            assertTrue(raw.contentEquals(decodedStd!!))

            val javaUrlUnpadded = Base64.getUrlEncoder().withoutPadding().encodeToString(raw)
            val decodedUrl = ApkVipManager.decodeBase64Flexible(javaUrlUnpadded)
            assertNotNull(decodedUrl)
            assertTrue(raw.contentEquals(decodedUrl!!))
        }
    }

    @Test
    fun `zero-login device identity restores deterministically on reinstall and avoids buggy emulator ID`() {
        val prefsInstall1 = InMemorySharedPreferences()
        val seed1 = ApkVipManager.resolveRawDeviceSeed("A1B2C3D4E5F60718", prefsInstall1)
        assertEquals("ssaid:a1b2c3d4e5f60718", seed1)

        val prefsInstall2 = InMemorySharedPreferences()
        val seed2 = ApkVipManager.resolveRawDeviceSeed("a1b2c3d4e5f60718", prefsInstall2)
        assertEquals(seed1, seed2)

        val (idHash1, tok1) = ApkVipManager.deriveDeviceCredentials("com.duckchess.live", seed1)
        val (idHash2, tok2) = ApkVipManager.deriveDeviceCredentials("com.duckchess.live", seed2)
        assertEquals(64, idHash1.length)
        assertEquals(64, tok1.length)
        assertEquals(idHash1, idHash2)
        assertEquals(tok1, tok2)
        assertNotEquals("deviceIdHash and deviceToken must be domain-separated", idHash1, tok1)

        val emulatorPrefs = InMemorySharedPreferences()
        val fallbackSeedA = ApkVipManager.resolveRawDeviceSeed("9774d56d682e549c", emulatorPrefs)
        assertTrue(fallbackSeedA.startsWith("uuid:"))
        val fallbackSeedB = ApkVipManager.resolveRawDeviceSeed("", emulatorPrefs)
        assertEquals("Fallback UUID must persist across sessions", fallbackSeedA, fallbackSeedB)
    }

    @Test
    fun `backward-compatible v1 lease sets isVip true and isLiveVip false and blocks v1 liveVip escalation`() {
        val kp = generateP256KeyPair()
        val pubSpkiB64 = Base64.getEncoder().encodeToString(kp.public.encoded)
        val prefs = InMemorySharedPreferences()

        val serverNowMs = 1_780_000_000_000L
        val vipUntilMs = serverNowMs + 30L * 86_400_000L
        val leaseExpMs = serverNowMs + 7L * 86_400_000L

        val manager = ApkVipManager(
            prefs = prefs,
            packageName = "com.duckchess.live",
            androidIdProvider = { "a1b2c3d4e5f60718" },
            wallClockProvider = { serverNowMs },
            elapsedRealtimeProvider = { 100_000L },
            bootCountProvider = { 5 },
            publicSpkiBase64 = pubSpkiB64,
            mainThreadDispatcher = { _, block -> block() }
        )

        val payCode = "DCV482915"
        val canonicalV1 = ApkVipContract.buildCanonicalLeaseMessage(
            deviceIdHash = manager.deviceIdHash,
            payCode = payCode,
            vipUntilMs = vipUntilMs,
            serverNowMs = serverNowMs,
            leaseExpMs = leaseExpMs
        )
        val sigV1 = signCanonicalDerBase64(canonicalV1, kp.private)

        val legacyV1Json = """
            {
              "ok": true,
              "deviceIdHash": "${manager.deviceIdHash}",
              "isVip": true,
              "payCode": "$payCode",
              "recoveryCode": "DCV-482915-K9M4P7Q2",
              "vipUntilMs": $vipUntilMs,
              "serverNowMs": $serverNowMs,
              "leaseExpMs": $leaseExpMs,
              "leaseSigDerB64": "$sigV1",
              "priceVnd": 10000
            }
        """.trimIndent()

        val state = manager.applyVerifiedServerJsonForTest(legacyV1Json)
        assertTrue(state.isVip)
        assertFalse(state.isLiveVip)
        assertTrue(manager.isVipCurrentlyActive())
        assertFalse(manager.isLiveVipCurrentlyActive())
        assertTrue(manager.isTierCurrentlyActive(ApkVipTier.VIDEO_10K))
        assertFalse(manager.isTierCurrentlyActive(ApkVipTier.LIVESTREAM_50K))
        assertTrue(LiveStateRepository.current.isVipActive)
        assertFalse(LiveStateRepository.current.isLiveVipActive)
        assertEquals("Còn 30 ngày", manager.remainingDaysText(ApkVipTier.VIDEO_10K))
        assertEquals("Chưa kích hoạt VIP", manager.remainingDaysText(ApkVipTier.LIVESTREAM_50K))

        // Injecting liveVipUntilMs > 0 onto a v1 signature MUST be rejected with SecurityException
        val escalatedV1Json = """
            {
              "ok": true,
              "deviceIdHash": "${manager.deviceIdHash}",
              "isVip": true,
              "isLiveVip": true,
              "payCode": "$payCode",
              "vipUntilMs": $vipUntilMs,
              "liveVipUntilMs": $vipUntilMs,
              "serverNowMs": ${serverNowMs + 1000L},
              "leaseExpMs": $leaseExpMs,
              "leaseSigDerB64": "$sigV1"
            }
        """.trimIndent()
        try {
            manager.applyVerifiedServerJsonForTest(escalatedV1Json)
            fail("Expected SecurityException when v1 lease signature claims liveVipUntilMs > 0")
        } catch (_: SecurityException) {
            // Expected
        }
    }

    @Test
    fun `v2 ECDSA P-256 lease independently activates VIDEO_10K only, LIVESTREAM_50K only, and both tiers together`() {
        val kp = generateP256KeyPair()
        val pubSpkiB64 = Base64.getEncoder().encodeToString(kp.public.encoded)
        val prefs = InMemorySharedPreferences()

        var nowMs = 1_785_000_000_000L
        var elapsedMs = 200_000L

        val manager = ApkVipManager(
            prefs = prefs,
            packageName = "com.duckchess.live",
            androidIdProvider = { "1122334455667788" },
            wallClockProvider = { nowMs },
            elapsedRealtimeProvider = { elapsedMs },
            bootCountProvider = { 9 },
            publicSpkiBase64 = pubSpkiB64,
            mainThreadDispatcher = { _, block -> block() }
        )

        val payCode = "DCV123456"
        val livePayCode = "DCL654321"
        val leaseExpMs = nowMs + 7L * 86_400_000L

        fun buildSignedV2Json(
            vipUntil: Long,
            liveVipUntil: Long,
            serverNow: Long
        ): String {
            val canonical = ApkVipContract.buildCanonicalLeaseMessageV2(
                deviceIdHash = manager.deviceIdHash,
                payCode = payCode,
                vipUntilMs = vipUntil,
                livePayCode = livePayCode,
                liveVipUntilMs = liveVipUntil,
                serverNowMs = serverNow,
                leaseExpMs = leaseExpMs
            )
            val sig = signCanonicalDerBase64(canonical, kp.private)
            return """
                {
                  "ok": true,
                  "leaseVersion": "${ApkVipContract.LEASE_VERSION_PREFIX_V2}",
                  "deviceIdHash": "${manager.deviceIdHash}",
                  "isVip": ${vipUntil > serverNow},
                  "isLiveVip": ${liveVipUntil > serverNow},
                  "payCode": "$payCode",
                  "recoveryCode": "DCV-123456-K9M4P7Q2",
                  "vipUntilMs": $vipUntil,
                  "priceVnd": 10000,
                  "livePayCode": "$livePayCode",
                  "liveRecoveryCode": "DCL-654321-WXYZ2345",
                  "liveVipUntilMs": $liveVipUntil,
                  "livePriceVnd": 50000,
                  "serverNowMs": $serverNow,
                  "leaseExpMs": $leaseExpMs,
                  "leaseSigDerB64": "$sig",
                  "bankInfo": {
                    "bankId": "MB",
                    "bankName": "MBBank",
                    "accountNo": "0123456789",
                    "accountName": "DUCKCHESS",
                    "transferContent": "$payCode",
                    "qrUrl": "https://duckchess.chesstutor.workers.dev/api/ext/apk-vip/qr.png?code=$payCode",
                    "amountVnd": 10000
                  },
                  "liveBankInfo": {
                    "bankId": "MB",
                    "bankName": "MBBank",
                    "accountNo": "0123456789",
                    "accountName": "DUCKCHESS",
                    "transferContent": "$livePayCode",
                    "qrUrl": "https://duckchess.chesstutor.workers.dev/api/ext/apk-vip/qr.png?code=$livePayCode",
                    "amountVnd": 50000
                  }
                }
            """.trimIndent()
        }

        // Case 1: VIDEO_10K active, LIVESTREAM_50K inactive
        val stateVideoOnly = manager.applyVerifiedServerJsonForTest(
            buildSignedV2Json(
                vipUntil = nowMs + 30L * 86_400_000L,
                liveVipUntil = 0L,
                serverNow = nowMs
            )
        )
        assertTrue(stateVideoOnly.isVip)
        assertFalse(stateVideoOnly.isLiveVip)
        assertTrue(manager.isVipCurrentlyActive())
        assertFalse(manager.isLiveVipCurrentlyActive())
        assertTrue(manager.isTierCurrentlyActive(ApkVipTier.VIDEO_10K))
        assertFalse(manager.isTierCurrentlyActive(ApkVipTier.LIVESTREAM_50K))
        assertTrue(LiveStateRepository.current.isVipActive)
        assertFalse(LiveStateRepository.current.isLiveVipActive)
        assertEquals("Còn 30 ngày", manager.remainingDaysText(ApkVipTier.VIDEO_10K))
        assertEquals("Chưa kích hoạt VIP", manager.remainingDaysText(ApkVipTier.LIVESTREAM_50K))

        // Case 2: VIDEO_10K inactive, LIVESTREAM_50K active
        nowMs += 5_000L
        elapsedMs += 5_000L
        val stateLiveOnly = manager.applyVerifiedServerJsonForTest(
            buildSignedV2Json(
                vipUntil = 0L,
                liveVipUntil = nowMs + 30L * 86_400_000L,
                serverNow = nowMs
            )
        )
        assertFalse(stateLiveOnly.isVip)
        assertTrue(stateLiveOnly.isLiveVip)
        assertFalse(manager.isVipCurrentlyActive())
        assertTrue(manager.isLiveVipCurrentlyActive())
        assertFalse(manager.isTierCurrentlyActive(ApkVipTier.VIDEO_10K))
        assertTrue(manager.isTierCurrentlyActive(ApkVipTier.LIVESTREAM_50K))
        assertFalse(LiveStateRepository.current.isVipActive)
        assertTrue(LiveStateRepository.current.isLiveVipActive)
        assertEquals("Chưa kích hoạt VIP", manager.remainingDaysText(ApkVipTier.VIDEO_10K))
        assertEquals("Còn 30 ngày", manager.remainingDaysText(ApkVipTier.LIVESTREAM_50K))

        // Case 3: BOTH VIDEO_10K (15 days) and LIVESTREAM_50K (30 days) active simultaneously
        nowMs += 5_000L
        elapsedMs += 5_000L
        val stateBoth = manager.applyVerifiedServerJsonForTest(
            buildSignedV2Json(
                vipUntil = nowMs + 15L * 86_400_000L,
                liveVipUntil = nowMs + 30L * 86_400_000L,
                serverNow = nowMs
            )
        )
        assertTrue(stateBoth.isVip)
        assertTrue(stateBoth.isLiveVip)
        assertTrue(manager.isVipCurrentlyActive())
        assertTrue(manager.isLiveVipCurrentlyActive())
        assertTrue(LiveStateRepository.current.isVipActive)
        assertTrue(LiveStateRepository.current.isLiveVipActive)
        assertEquals("Còn 15 ngày", manager.remainingDaysText(ApkVipTier.VIDEO_10K))
        assertEquals("Còn 30 ngày", manager.remainingDaysText(ApkVipTier.LIVESTREAM_50K))
        assertEquals(10_000, stateBoth.priceFor(ApkVipTier.VIDEO_10K))
        assertEquals(50_000, stateBoth.priceFor(ApkVipTier.LIVESTREAM_50K))
        assertEquals("DCV-123456-K9M4P7Q2", stateBoth.recoveryCodeFor(ApkVipTier.VIDEO_10K))
        assertEquals("DCL-654321-WXYZ2345", stateBoth.recoveryCodeFor(ApkVipTier.LIVESTREAM_50K))
        assertEquals(payCode, stateBoth.bankInfoFor(ApkVipTier.VIDEO_10K)?.transferContent)
        assertEquals(livePayCode, stateBoth.bankInfoFor(ApkVipTier.LIVESTREAM_50K)?.transferContent)

        // Verify cached QR bytes of VIDEO_10K are preserved when a subsequent response delivers LIVESTREAM_50K QR
        val fakePngVideo = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x11
        )
        val fakePngLive = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x09, 0x0A, 0x0B, 0x0C, 0x0D, 0x0E, 0x0F, 0x10, 0x22
        )
        nowMs += 5_000L
        val canonicalQr1 = ApkVipContract.buildCanonicalLeaseMessageV2(
            deviceIdHash = manager.deviceIdHash,
            payCode = payCode,
            vipUntilMs = nowMs + 15L * 86_400_000L,
            livePayCode = livePayCode,
            liveVipUntilMs = nowMs + 30L * 86_400_000L,
            serverNowMs = nowMs,
            leaseExpMs = leaseExpMs
        )
        val sigQr1 = signCanonicalDerBase64(canonicalQr1, kp.private)
        val afterVideoQr = manager.applyVerifiedServerJsonForTest(
            """
            {
              "ok": true,
              "leaseVersion": "${ApkVipContract.LEASE_VERSION_PREFIX_V2}",
              "deviceIdHash": "${manager.deviceIdHash}",
              "payCode": "$payCode",
              "vipUntilMs": ${nowMs + 15L * 86_400_000L},
              "livePayCode": "$livePayCode",
              "liveVipUntilMs": ${nowMs + 30L * 86_400_000L},
              "serverNowMs": $nowMs,
              "leaseExpMs": $leaseExpMs,
              "leaseSigDerB64": "$sigQr1",
              "qrPngBase64": "${Base64.getEncoder().encodeToString(fakePngVideo)}"
            }
            """.trimIndent()
        )
        assertTrue(fakePngVideo.contentEquals(afterVideoQr.qrPngBytesFor(ApkVipTier.VIDEO_10K)!!))
        assertNull(afterVideoQr.qrPngBytesFor(ApkVipTier.LIVESTREAM_50K))

        nowMs += 5_000L
        val canonicalQr2 = ApkVipContract.buildCanonicalLeaseMessageV2(
            deviceIdHash = manager.deviceIdHash,
            payCode = payCode,
            vipUntilMs = nowMs + 15L * 86_400_000L,
            livePayCode = livePayCode,
            liveVipUntilMs = nowMs + 30L * 86_400_000L,
            serverNowMs = nowMs,
            leaseExpMs = leaseExpMs
        )
        val sigQr2 = signCanonicalDerBase64(canonicalQr2, kp.private)
        val afterLiveQr = manager.applyVerifiedServerJsonForTest(
            """
            {
              "ok": true,
              "leaseVersion": "${ApkVipContract.LEASE_VERSION_PREFIX_V2}",
              "deviceIdHash": "${manager.deviceIdHash}",
              "payCode": "$payCode",
              "vipUntilMs": ${nowMs + 15L * 86_400_000L},
              "livePayCode": "$livePayCode",
              "liveVipUntilMs": ${nowMs + 30L * 86_400_000L},
              "serverNowMs": $nowMs,
              "leaseExpMs": $leaseExpMs,
              "leaseSigDerB64": "$sigQr2",
              "liveQrPngBase64": "${Base64.getEncoder().encodeToString(fakePngLive)}"
            }
            """.trimIndent()
        )
        assertTrue(
            "Cached VIDEO_10K QR bytes must be preserved when LIVESTREAM_50K QR is fetched",
            fakePngVideo.contentEquals(afterLiveQr.qrPngBytesFor(ApkVipTier.VIDEO_10K)!!)
        )
        assertTrue(
            "LIVESTREAM_50K QR bytes must be stored cleanly",
            fakePngLive.contentEquals(afterLiveQr.qrPngBytesFor(ApkVipTier.LIVESTREAM_50K)!!)
        )
    }

    @Test
    fun `anti-clock-rollback guard and rooted SharedPreferences tamper rejection enforce across both tiers`() {
        val kp = generateP256KeyPair()
        val pubSpkiB64 = Base64.getEncoder().encodeToString(kp.public.encoded)
        val prefs = InMemorySharedPreferences()

        var fakeWallMs = 1_780_000_000_000L
        var fakeElapsedMs = 500_000L
        var fakeBootCount = 12

        val manager = ApkVipManager(
            prefs = prefs,
            packageName = "com.duckchess.live",
            androidIdProvider = { "f0e1d2c3b4a59687" },
            wallClockProvider = { fakeWallMs },
            elapsedRealtimeProvider = { fakeElapsedMs },
            bootCountProvider = { fakeBootCount },
            publicSpkiBase64 = pubSpkiB64,
            mainThreadDispatcher = { _, block -> block() }
        )
        assertFalse(manager.isVipCurrentlyActive())
        assertFalse(manager.isLiveVipCurrentlyActive())

        val payCode = "DCV482915"
        val livePayCode = "DCL654321"
        val serverNowMs = 1_780_000_000_000L
        val vipUntilMs = serverNowMs + 30L * 86_400_000L
        val liveVipUntilMs = serverNowMs + 30L * 86_400_000L
        val leaseExpMs = serverNowMs + 7L * 86_400_000L

        val canonicalV2 = ApkVipContract.buildCanonicalLeaseMessageV2(
            deviceIdHash = manager.deviceIdHash,
            payCode = payCode,
            vipUntilMs = vipUntilMs,
            livePayCode = livePayCode,
            liveVipUntilMs = liveVipUntilMs,
            serverNowMs = serverNowMs,
            leaseExpMs = leaseExpMs
        )
        val sigB64 = signCanonicalDerBase64(canonicalV2, kp.private)

        val serverJson = """
            {
              "ok": true,
              "leaseVersion": "${ApkVipContract.LEASE_VERSION_PREFIX_V2}",
              "deviceIdHash": "${manager.deviceIdHash}",
              "isVip": true,
              "isLiveVip": true,
              "payCode": "$payCode",
              "recoveryCode": "DCV-482915-K9M4P7Q2",
              "vipUntilMs": $vipUntilMs,
              "livePayCode": "$livePayCode",
              "liveRecoveryCode": "DCL-654321-WXYZ2345",
              "liveVipUntilMs": $liveVipUntilMs,
              "serverNowMs": $serverNowMs,
              "leaseExpMs": $leaseExpMs,
              "leaseSigDerB64": "$sigB64",
              "priceVnd": 10000,
              "livePriceVnd": 50000
            }
        """.trimIndent()

        val applied = manager.applyVerifiedServerJsonForTest(serverJson)
        assertTrue(applied.isVip)
        assertTrue(applied.isLiveVip)
        assertTrue(manager.isVipCurrentlyActive())
        assertTrue(manager.isLiveVipCurrentlyActive())
        assertTrue(LiveStateRepository.current.isVipActive)
        assertTrue(LiveStateRepository.current.isLiveVipActive)

        // Advance 12 hours in SAME boot while user rolls wall clock back 20 days
        fakeElapsedMs += 12L * 3_600_000L
        fakeWallMs = serverNowMs - 20L * 86_400_000L
        assertTrue(manager.isVipCurrentlyActive())
        assertTrue(manager.isLiveVipCurrentlyActive())
        assertEquals("Còn 29 ngày", manager.remainingDaysText(ApkVipTier.VIDEO_10K))
        assertEquals("Còn 29 ngày", manager.remainingDaysText(ApkVipTier.LIVESTREAM_50K))

        // Simulate legitimate device REBOOT at Day 2 (forward from T0 + 12h watermark, valid within 7-day lease)
        fakeBootCount = 13
        fakeElapsedMs = 45_000L
        fakeWallMs = serverNowMs + 2L * 86_400_000L

        val managerAfterReboot = ApkVipManager(
            prefs = prefs,
            packageName = "com.duckchess.live",
            androidIdProvider = { "f0e1d2c3b4a59687" },
            wallClockProvider = { fakeWallMs },
            elapsedRealtimeProvider = { fakeElapsedMs },
            bootCountProvider = { fakeBootCount },
            publicSpkiBase64 = pubSpkiB64,
            mainThreadDispatcher = { _, block -> block() }
        )
        assertTrue(managerAfterReboot.isVipCurrentlyActive())
        assertTrue(managerAfterReboot.isLiveVipCurrentlyActive())
        assertEquals("Còn 28 ngày", managerAfterReboot.remainingDaysText(ApkVipTier.VIDEO_10K))
        assertEquals("Còn 28 ngày", managerAfterReboot.remainingDaysText(ApkVipTier.LIVESTREAM_50K))

        // Minor 2-minute NTP drift (< 5 min tolerance) after another reboot remains valid for both tiers
        fakeBootCount = 14
        fakeWallMs -= 120_000L
        assertTrue(managerAfterReboot.isVipCurrentlyActive())
        assertTrue(managerAfterReboot.isLiveVipCurrentlyActive())

        // Roll phone clock backward > 5 minutes (-6 minutes below maxSeenWallClockMs) -> BOTH tiers MUST invalidate!
        fakeWallMs = (serverNowMs + 2L * 86_400_000L) - 360_000L
        assertFalse(managerAfterReboot.isVipCurrentlyActive())
        assertFalse(managerAfterReboot.isLiveVipCurrentlyActive())
        assertEquals("Cần kết nối mạng để xác thực giờ", managerAfterReboot.remainingDaysText(ApkVipTier.VIDEO_10K))
        assertEquals("Cần kết nối mạng để xác thực giờ", managerAfterReboot.remainingDaysText(ApkVipTier.LIVESTREAM_50K))

        // Restore genuine wall clock at Day 2 -> active again, then simulate ROOTED SharedPreferences tamper on live tier!
        fakeWallMs = serverNowMs + 2L * 86_400_000L
        assertTrue(managerAfterReboot.isVipCurrentlyActive())
        assertTrue(managerAfterReboot.isLiveVipCurrentlyActive())

        prefs.edit().putLong("vip_live_until_ms", liveVipUntilMs + 365L * 86_400_000L).commit()
        assertFalse(
            "Editing vip_live_until_ms in SharedPreferences must fail v2 ECDSA verification immediately",
            managerAfterReboot.isLiveVipCurrentlyActive()
        )
        assertFalse(
            "Tampered v2 lease record must also fail video tier verification",
            managerAfterReboot.isVipCurrentlyActive()
        )

        // Also verify same-boot monotonic clock advancing past 7-day offline leaseExpMs expires BOTH tiers
        val sameBootPrefs = InMemorySharedPreferences()
        var sameBootWallMs = serverNowMs
        var sameBootElapsedMs = 500_000L
        val sameBootManager = ApkVipManager(
            prefs = sameBootPrefs,
            packageName = "com.duckchess.live",
            androidIdProvider = { "f0e1d2c3b4a59687" },
            wallClockProvider = { sameBootWallMs },
            elapsedRealtimeProvider = { sameBootElapsedMs },
            bootCountProvider = { 20 },
            publicSpkiBase64 = pubSpkiB64,
            mainThreadDispatcher = { _, block -> block() }
        )
        sameBootManager.applyVerifiedServerJsonForTest(serverJson)
        sameBootWallMs = serverNowMs - 20L * 86_400_000L
        sameBootElapsedMs = 500_000L + 8L * 86_400_000L
        assertFalse(sameBootManager.isVipCurrentlyActive())
        assertFalse(sameBootManager.isLiveVipCurrentlyActive())
        assertFalse(LiveStateRepository.current.isVipActive)
        assertFalse(LiveStateRepository.current.isLiveVipActive)
    }

    @Test
    fun `HIGH-05 syncing while device wall-clock is rolled back 20 days does not downgrade KEY_MAX_SEEN_WALL_MS`() {
        val kp = generateP256KeyPair()
        val pubSpkiB64 = Base64.getEncoder().encodeToString(kp.public.encoded)
        val prefs = InMemorySharedPreferences()

        val serverNowMs = 1_785_000_000_000L
        val vipUntilMs = serverNowMs + 30L * 86_400_000L
        val liveVipUntilMs = serverNowMs + 30L * 86_400_000L
        val leaseExpMs = serverNowMs + 7L * 86_400_000L

        // Device wall clock is rolled back 20 days behind serverNowMs during sync!
        var fakeWallMs = serverNowMs - 20L * 86_400_000L
        var fakeElapsedMs = 300_000L
        var fakeBootCount = 7

        val manager = ApkVipManager(
            prefs = prefs,
            packageName = "com.duckchess.live",
            androidIdProvider = { "2233445566778899" },
            wallClockProvider = { fakeWallMs },
            elapsedRealtimeProvider = { fakeElapsedMs },
            bootCountProvider = { fakeBootCount },
            publicSpkiBase64 = pubSpkiB64,
            mainThreadDispatcher = { _, block -> block() }
        )

        val canonicalV2 = ApkVipContract.buildCanonicalLeaseMessageV2(
            deviceIdHash = manager.deviceIdHash,
            payCode = "DCV111222",
            vipUntilMs = vipUntilMs,
            livePayCode = "DCL333444",
            liveVipUntilMs = liveVipUntilMs,
            serverNowMs = serverNowMs,
            leaseExpMs = leaseExpMs
        )
        val sigB64 = signCanonicalDerBase64(canonicalV2, kp.private)
        val syncJson = """
            {
              "ok": true,
              "leaseVersion": "${ApkVipContract.LEASE_VERSION_PREFIX_V2}",
              "deviceIdHash": "${manager.deviceIdHash}",
              "isVip": true,
              "isLiveVip": true,
              "payCode": "DCV111222",
              "recoveryCode": "DCV-111222-ABCD2345",
              "vipUntilMs": $vipUntilMs,
              "livePayCode": "DCL333444",
              "liveRecoveryCode": "DCL-333444-WXYZ2345",
              "liveVipUntilMs": $liveVipUntilMs,
              "serverNowMs": $serverNowMs,
              "leaseExpMs": $leaseExpMs,
              "leaseSigDerB64": "$sigB64"
            }
        """.trimIndent()

        val syncedState = manager.applyVerifiedServerJsonForTest(syncJson)
        assertTrue(syncedState.isVip)
        assertTrue(syncedState.isLiveVip)
        assertEquals(
            "KEY_MAX_SEEN_WALL_MS must never be dragged below serverNowMs when device clock is rolled back",
            serverNowMs,
            prefs.getLong("vip_max_seen_wall_ms", 0L)
        )

        // Pre-seeding an even higher watermark and syncing with a rolled-back clock must never lower the existing watermark
        val higherWatermark = serverNowMs + 3L * 86_400_000L
        prefs.edit().putLong("vip_max_seen_wall_ms", higherWatermark).commit()
        val canonicalV2Next = ApkVipContract.buildCanonicalLeaseMessageV2(
            deviceIdHash = manager.deviceIdHash,
            payCode = "DCV111222",
            vipUntilMs = vipUntilMs,
            livePayCode = "DCL333444",
            liveVipUntilMs = liveVipUntilMs,
            serverNowMs = serverNowMs + 10_000L,
            leaseExpMs = leaseExpMs
        )
        val sigNext = signCanonicalDerBase64(canonicalV2Next, kp.private)
        manager.applyVerifiedServerJsonForTest(
            syncJson
                .replace("\"serverNowMs\": $serverNowMs", "\"serverNowMs\": ${serverNowMs + 10_000L}")
                .replace("\"leaseSigDerB64\": \"$sigB64\"", "\"leaseSigDerB64\": \"$sigNext\"")
        )
        assertEquals(
            "Sync must preserve higher existing KEY_MAX_SEEN_WALL_MS watermark",
            higherWatermark,
            prefs.getLong("vip_max_seen_wall_ms", 0L)
        )

        // Rebooting while device wall-clock remains rolled back MUST fail closed across both tiers
        fakeBootCount = 8
        fakeElapsedMs = 20_000L
        val rebootedWithRolledBackClock = ApkVipManager(
            prefs = prefs,
            packageName = "com.duckchess.live",
            androidIdProvider = { "2233445566778899" },
            wallClockProvider = { fakeWallMs },
            elapsedRealtimeProvider = { fakeElapsedMs },
            bootCountProvider = { fakeBootCount },
            publicSpkiBase64 = pubSpkiB64,
            mainThreadDispatcher = { _, block -> block() }
        )
        assertFalse(rebootedWithRolledBackClock.isVipCurrentlyActive())
        assertFalse(rebootedWithRolledBackClock.isLiveVipCurrentlyActive())
        assertEquals(
            "Cần kết nối mạng để xác thực giờ",
            rebootedWithRolledBackClock.remainingDaysText(ApkVipTier.VIDEO_10K)
        )
    }

    @Test
    fun `HIGH-05 monotonic consumption advances watermark and blocks reboot rollback for bootCount 1 to 2 and -1 to -1`() {
        val kp = generateP256KeyPair()
        val pubSpkiB64 = Base64.getEncoder().encodeToString(kp.public.encoded)

        fun assertRebootRollbackBlocked(initialBootCount: Int, postRebootBootCount: Int) {
            val prefs = InMemorySharedPreferences()
            val t0 = 1_788_000_000_000L
            val vipUntilMs = t0 + 30L * 86_400_000L
            val liveVipUntilMs = t0 + 30L * 86_400_000L
            val leaseExpMs = t0 + 7L * 86_400_000L

            var fakeWallMs = t0
            var fakeElapsedMs = 60_000L
            var fakeBootCount = initialBootCount

            val managerBoot1 = ApkVipManager(
                prefs = prefs,
                packageName = "com.duckchess.live",
                androidIdProvider = { "9988776655443322" },
                wallClockProvider = { fakeWallMs },
                elapsedRealtimeProvider = { fakeElapsedMs },
                bootCountProvider = { fakeBootCount },
                publicSpkiBase64 = pubSpkiB64,
                mainThreadDispatcher = { _, block -> block() }
            )

            val canonical = ApkVipContract.buildCanonicalLeaseMessageV2(
                deviceIdHash = managerBoot1.deviceIdHash,
                payCode = "DCV777888",
                vipUntilMs = vipUntilMs,
                livePayCode = "DCL888999",
                liveVipUntilMs = liveVipUntilMs,
                serverNowMs = t0,
                leaseExpMs = leaseExpMs
            )
            val sigB64 = signCanonicalDerBase64(canonical, kp.private)
            managerBoot1.applyVerifiedServerJsonForTest(
                """
                {
                  "ok": true,
                  "leaseVersion": "${ApkVipContract.LEASE_VERSION_PREFIX_V2}",
                  "deviceIdHash": "${managerBoot1.deviceIdHash}",
                  "isVip": true,
                  "isLiveVip": true,
                  "payCode": "DCV777888",
                  "recoveryCode": "DCV-777888-ABCD2345",
                  "vipUntilMs": $vipUntilMs,
                  "livePayCode": "DCL888999",
                  "liveRecoveryCode": "DCL-888999-WXYZ2345",
                  "liveVipUntilMs": $liveVipUntilMs,
                  "serverNowMs": $t0,
                  "leaseExpMs": $leaseExpMs,
                  "leaseSigDerB64": "$sigB64"
                }
                """.trimIndent()
            )

            // User rolls wall-clock back 20 days and consumes 6 days + 12 hours on monotonic clock
            val consumedMs = 6L * 86_400_000L + 12L * 3_600_000L
            fakeWallMs = t0 - 20L * 86_400_000L
            fakeElapsedMs += consumedMs
            assertTrue(managerBoot1.isVipCurrentlyActive())
            assertTrue(managerBoot1.isLiveVipCurrentlyActive())
            assertEquals(
                "Monotonic consumption must advance persisted KEY_MAX_SEEN_WALL_MS to T0 + 6.5d",
                t0 + consumedMs,
                prefs.getLong("vip_max_seen_wall_ms", 0L)
            )

            // User nudges wall-clock slightly above T0 (+15 minutes) and REBOOTS (even waiting past syncedElapsedMs!)
            fakeBootCount = postRebootBootCount
            fakeWallMs = t0 + 15L * 60_000L
            fakeElapsedMs = 95_000L // deliberately >= initial syncedElapsedMs (60_000L) to test -1 == -1 trap!

            val managerBoot2 = ApkVipManager(
                prefs = prefs,
                packageName = "com.duckchess.live",
                androidIdProvider = { "9988776655443322" },
                wallClockProvider = { fakeWallMs },
                elapsedRealtimeProvider = { fakeElapsedMs },
                bootCountProvider = { fakeBootCount },
                publicSpkiBase64 = pubSpkiB64,
                mainThreadDispatcher = { _, block -> block() }
            )

            assertFalse(
                "Reboot rollback attack (boot $initialBootCount -> $postRebootBootCount) MUST fail closed for VIDEO_10K",
                managerBoot2.isVipCurrentlyActive()
            )
            assertFalse(
                "Reboot rollback attack (boot $initialBootCount -> $postRebootBootCount) MUST fail closed for LIVESTREAM_50K",
                managerBoot2.isLiveVipCurrentlyActive()
            )
            assertEquals(
                "Cần kết nối mạng để xác thực giờ",
                managerBoot2.remainingDaysText(ApkVipTier.VIDEO_10K)
            )

            // If user restores genuine wall-clock at T0 + 6d + 14h (within remaining 10h of 7-day lease), offline grace works
            fakeWallMs = t0 + consumedMs + 2L * 3_600_000L
            assertTrue(managerBoot2.isVipCurrentlyActive())
            assertTrue(managerBoot2.isLiveVipCurrentlyActive())

            // Once wall-clock passes T0 + 7d leaseExpMs, offline lease expires cleanly
            fakeWallMs = t0 + 7L * 86_400_000L + 60_000L
            assertFalse(managerBoot2.isVipCurrentlyActive())
            assertFalse(managerBoot2.isLiveVipCurrentlyActive())
        }

        // Case A: Readable BOOT_COUNT incrementing 1 -> 2
        assertRebootRollbackBlocked(initialBootCount = 1, postRebootBootCount = 2)

        // Case B: Unreadable BOOT_COUNT (-1 -> -1) across reboot / process restart
        assertRebootRollbackBlocked(initialBootCount = -1, postRebootBootCount = -1)
    }

    @Test
    fun `LOW-02 HTTPS URL validator pins port 443 and rejects custom ports untrusted hosts and userInfo`() {
        assertTrue(
            ApkVipManager.isTrustedQrHttpsUrl(
                "https://duckchess.chesstutor.workers.dev/api/ext/apk-vip/qr.png?code=DCV123456"
            )
        )
        assertTrue(
            ApkVipManager.isTrustedQrHttpsUrl(
                "https://duckchess.chesstutor.workers.dev:443/api/ext/apk-vip/qr.png?code=DCV123456"
            )
        )
        assertTrue(
            ApkVipManager.isTrustedQrHttpsUrl(
                "https://img.vietqr.io/image/MB-0123456789-compact2.png"
            )
        )
        assertTrue(ApkVipManager.isTrustedApiHttpsUrl(ApkVipContract.INIT_ENDPOINT))
        assertTrue(ApkVipManager.isTrustedApiHttpsUrl(ApkVipContract.RECOVER_ENDPOINT))

        // Reject custom ports on trusted HTTPS hosts
        assertFalse(
            ApkVipManager.isTrustedQrHttpsUrl(
                "https://duckchess.chesstutor.workers.dev:8443/api/ext/apk-vip/qr.png?code=DCV123456"
            )
        )
        assertFalse(
            ApkVipManager.isTrustedApiHttpsUrl(
                "https://duckchess.chesstutor.workers.dev:8443/api/ext/apk-vip/init"
            )
        )
        assertFalse(
            ApkVipManager.isTrustedQrHttpsUrl(
                "https://img.vietqr.io:8080/image/MB-0123456789-compact2.png"
            )
        )
        assertFalse(
            ApkVipManager.isTrustedQrHttpsUrl(
                "https://duckchess.chesstutor.workers.dev:/api/ext/apk-vip/qr.png?code=DCV123456"
            )
        )

        // Reject cleartext HTTP, userInfo spoofing, and untrusted hosts
        assertFalse(
            ApkVipManager.isTrustedQrHttpsUrl(
                "http://duckchess.chesstutor.workers.dev/api/ext/apk-vip/qr.png?code=DCV123456"
            )
        )
        assertFalse(
            ApkVipManager.isTrustedQrHttpsUrl(
                "https://attacker@duckchess.chesstutor.workers.dev/api/ext/apk-vip/qr.png?code=DCV123456"
            )
        )
        assertFalse(
            ApkVipManager.isTrustedQrHttpsUrl(
                "https://duckchess.chesstutor.workers.dev.evil.tld/api/ext/apk-vip/qr.png"
            )
        )
        assertFalse(
            ApkVipManager.isTrustedApiHttpsUrl(
                "https://img.vietqr.io/api/ext/apk-vip/init"
            )
        )
    }

    @Test
    fun `recovery code normalization enforces 8-char 40-bit suffix across DCV and DCL tiers and rejects 4-char legacy codes`() {
        // Video 10k (DCV) — 8-char unambiguous Base32 suffix
        assertEquals("DCV-123456-K9M4P7Q2", ApkVipManager.normalizeRecoveryCode("DCV-123456-K9M4P7Q2"))
        assertEquals("DCV-482915-K9M4P7Q2", ApkVipManager.normalizeRecoveryCode("  dcv-482915-k9m4p7q2  "))
        assertEquals("DCV-482915-K9M4P7Q2", ApkVipManager.normalizeRecoveryCode("dcv 482915 k9m4p7q2"))
        assertEquals("DCV-482915-K9M4P7Q2", ApkVipManager.normalizeRecoveryCode("dcv482915k9m4p7q2"))
        assertEquals("DCV-123456-ABCD2345", ApkVipManager.normalizeRecoveryCode("dcv_123456—abcd2345"))
        assertEquals("DCV-123456-ABCD2345", ApkVipContract.normalizeRecoveryCodeOrNull("  dcv-123456-abcd2345  "))

        // Livestream 50k (DCL) — 8-char unambiguous Base32 suffix
        assertEquals("DCL-654321-WXYZ2345", ApkVipManager.normalizeRecoveryCode("dcl 654321 wxyz2345"))
        assertEquals("DCL-654321-WXYZ2345", ApkVipManager.normalizeRecoveryCode("  DCL-654321-WXYZ2345  "))
        assertEquals("DCL-654321-WXYZ2345", ApkVipManager.normalizeRecoveryCode("dcl654321wxyz2345"))
        assertEquals("DCL-123456-ABCD2345", ApkVipManager.normalizeRecoveryCode("dcl_123456—abcd2345"))
        assertEquals("DCL-123456-ABCD2345", ApkVipContract.normalizeRecoveryCodeOrNull("dcl 123456 abcd2345"))

        // Reject legacy 4-char recovery codes (20-bit) and wrong suffix lengths
        assertNull(ApkVipManager.normalizeRecoveryCode("DCV-123456-K9M4"))
        assertNull(ApkVipManager.normalizeRecoveryCode("DCL-654321-WXYZ"))
        assertNull(ApkVipContract.normalizeRecoveryCodeOrNull("DCV-123456-K9M4"))
        assertNull(ApkVipContract.normalizeRecoveryCodeOrNull("DCL-654321-WXYZ"))
        assertNull(ApkVipManager.normalizeRecoveryCode("DCV-123456-ABCD234"))
        assertNull(ApkVipManager.normalizeRecoveryCode("DCV-123456-ABCD23456"))

        // Reject malformed / wrong prefix / ambiguous chars / injection strings
        assertNull(ApkVipManager.normalizeRecoveryCode(""))
        assertNull(ApkVipManager.normalizeRecoveryCode("   "))
        assertNull(ApkVipManager.normalizeRecoveryCode("123"))
        assertNull(ApkVipManager.normalizeRecoveryCode("DCX-123456-ABCD2345"))
        assertNull(ApkVipManager.normalizeRecoveryCode("DCV-123456-01IOABCD"))
        assertNull(ApkVipManager.normalizeRecoveryCode("DCV-482915-<script>"))

        assertTrue(
            "Paywall recovery input max length must comfortably fit 8-char codes with hyphens/spaces",
            VipPaywallModalView.RECOVERY_INPUT_MAX_LENGTH >= 24
        )
        assertEquals("10.000đ", VipPaywallModalView.formatVnd(10_000))
        assertEquals("50.000đ", VipPaywallModalView.formatVnd(50_000))
    }

    private class InMemorySharedPreferences : SharedPreferences {
        private val data = LinkedHashMap<String, Any?>()

        override fun getAll(): MutableMap<String, *> = LinkedHashMap(data)
        override fun getString(key: String?, defValue: String?): String? = (data[key] as? String) ?: defValue

        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (data[key] as? Set<String>)?.toMutableSet() ?: defValues

        override fun getInt(key: String?, defValue: Int): Int = (data[key] as? Int) ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = (data[key] as? Long) ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = (data[key] as? Float) ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = (data[key] as? Boolean) ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)
        override fun edit(): SharedPreferences.Editor = EditorImpl()
        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?
        ) {}
        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?
        ) {}

        private inner class EditorImpl : SharedPreferences.Editor {
            private val staged = LinkedHashMap<String, Any?>()
            private val removals = HashSet<String>()
            private var clearAll = false

            override fun putString(key: String, value: String?): SharedPreferences.Editor =
                apply { staged[key] = value }
            override fun putStringSet(key: String, values: MutableSet<String>?): SharedPreferences.Editor =
                apply { staged[key] = values?.toSet() }
            override fun putInt(key: String, value: Int): SharedPreferences.Editor =
                apply { staged[key] = value }
            override fun putLong(key: String, value: Long): SharedPreferences.Editor =
                apply { staged[key] = value }
            override fun putFloat(key: String, value: Float): SharedPreferences.Editor =
                apply { staged[key] = value }
            override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor =
                apply { staged[key] = value }
            override fun remove(key: String): SharedPreferences.Editor =
                apply { removals.add(key) }
            override fun clear(): SharedPreferences.Editor =
                apply { clearAll = true }
            override fun commit(): Boolean {
                apply()
                return true
            }
            override fun apply() {
                if (clearAll) data.clear()
                for (k in removals) data.remove(k)
                for ((k, v) in staged) {
                    if (v == null) data.remove(k) else data[k] = v
                }
            }
        }
    }
}
