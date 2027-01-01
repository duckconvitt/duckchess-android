package com.duckchess.live.vip

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import com.duckchess.live.model.LiveStateRepository
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.Socket
import java.net.URI
import java.net.URL
import java.net.URLEncoder
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PublicKey
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.X509EncodedKeySpec
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlin.math.max

/**
 * Dual-Tier Zero-Login VIP Client Manager:
 * - `VIDEO_10K` (`10.000đ / 30 ngày`, prefix `DCV`): Clean 60fps Video Recording VIP
 * - `LIVESTREAM_50K` (`50.000đ / 30 ngày`, prefix `DCL`): Single-Phone Clean Livestream VIP (Android 14+)
 * - Deterministic per-app-signing-key device identity (`ANDROID_ID` -> SHA-256 domain-separated credentials)
 *   so uninstalling & reinstalling the APK restores VIP in 0 taps without login.
 * - Offline ECDSA P-256 (`SHA256withECDSA` ASN.1 DER) `v2` + backward-compatible `v1` lease verification
 *   with anti-clock-rollback guard across both tiers.
 * - Background Worker sync (`/api/ext/apk-vip/init` & `/api/ext/apk-vip/recover`) with main-thread callbacks
 *   and automatic `LiveStateRepository` synchronization (`isVipActive` & `isLiveVipActive`).
 */
class ApkVipManager internal constructor(
    private val prefs: SharedPreferences,
    packageName: String,
    androidIdProvider: () -> String?,
    private val wallClockProvider: () -> Long = { System.currentTimeMillis() },
    private val elapsedRealtimeProvider: () -> Long = { SystemClock.elapsedRealtime() },
    private val bootCountProvider: () -> Int = { -1 },
    private val publicSpkiBase64: String = ApkVipContract.ECDSA_P256_PUBLIC_SPKI_B64,
    private val mainThreadDispatcher: (Boolean, () -> Unit) -> Unit = ::defaultMainDispatcher
) {
    private val stateLock = Any()
    private val listeners = CopyOnWriteArrayList<(ApkVipState) -> Unit>()

    val deviceIdHash: String
    internal val deviceToken: String

    @Volatile
    private var syncedInCurrentProcess: Boolean = false

    @Volatile
    private var cachedState: ApkVipState

    private val networkExecutor = Executors.newFixedThreadPool(2) { runnable ->
        Thread(runnable, "duckchess-apk-vip").apply { isDaemon = true }
    }

    init {
        val rawSeed = resolveRawDeviceSeed(androidIdProvider(), prefs)
        val (idHash, token) = deriveDeviceCredentials(packageName, rawSeed)
        deviceIdHash = idHash
        deviceToken = token
        cachedState = loadInitialStateLocked()
        syncLiveRepository(cachedState.isVip, cachedState.isLiveVip)
    }

    val currentState: ApkVipState
        get() {
            evaluateCurrentTiersActive()
            return cachedState
        }

    val state: ApkVipState
        get() = currentState

    fun addListener(listener: (ApkVipState) -> Unit) {
        listeners.addIfAbsent(listener)
        val snapshot = currentState
        mainThreadDispatcher(false) {
            listener(snapshot)
        }
    }

    fun removeListener(listener: (ApkVipState) -> Unit) {
        listeners.remove(listener)
    }

    /**
     * Video `10.000đ` tier (`vipUntilMs > effectiveNow && leaseExpMs > effectiveNow`)
     * verified under ECDSA P-256 `v2` or backward-compatible `v1` lease.
     */
    fun isVipCurrentlyActive(): Boolean {
        return evaluateCurrentTiersActive().first
    }

    /**
     * Livestream `50.000đ` tier (`liveVipUntilMs > effectiveNow && leaseExpMs > effectiveNow`)
     * verified under ECDSA P-256 `v2` lease (`false` on legacy `v1` leases).
     */
    fun isLiveVipCurrentlyActive(): Boolean {
        return evaluateCurrentTiersActive().second
    }

    fun isTierCurrentlyActive(tier: ApkVipTier): Boolean {
        val (videoActive, liveActive) = evaluateCurrentTiersActive()
        return when (tier) {
            ApkVipTier.VIDEO_10K -> videoActive
            ApkVipTier.LIVESTREAM_50K -> liveActive
        }
    }

    private fun evaluateCurrentTiersActive(): Pair<Boolean, Boolean> {
        val nowWall = wallClockProvider()
        val nowElapsed = elapsedRealtimeProvider()
        val nowBootCount = bootCountProvider()

        val videoActive: Boolean
        val liveActive: Boolean
        var stateTransition: ApkVipState? = null

        synchronized(stateLock) {
            val record = readStoredLeaseRecordLocked()
            val prevMaxWall = prefs.getLong(KEY_MAX_SEEN_WALL_MS, 0L)
            val eval = evaluateOfflineLeaseTiers(
                record = record,
                nowWallClockMs = nowWall,
                elapsedNowMs = nowElapsed,
                currentBootCount = nowBootCount,
                syncedInThisProcess = syncedInCurrentProcess,
                publicSpkiBase64 = publicSpkiBase64
            )
            val candidateWatermark = maxOf(prevMaxWall, nowWall, eval.effectiveNowMs ?: 0L)
            if (candidateWatermark > prevMaxWall + WALL_WATERMARK_PERSIST_STEP_MS) {
                prefs.edit().putLong(KEY_MAX_SEEN_WALL_MS, candidateWatermark).apply()
            }
            videoActive = eval.isVideoActive
            liveActive = eval.isLiveActive

            if (cachedState.isVip != videoActive || cachedState.isLiveVip != liveActive) {
                val next = cachedState.copy(
                    isVip = videoActive,
                    isLiveVip = liveActive
                )
                cachedState = next
                stateTransition = next
            }
        }

        syncLiveRepository(videoActive, liveActive)
        stateTransition?.let { updated ->
            notifyListeners(updated)
        }
        return videoActive to liveActive
    }

    fun remainingDaysText(tier: ApkVipTier = ApkVipTier.VIDEO_10K): String {
        val nowWall = wallClockProvider()
        val nowElapsed = elapsedRealtimeProvider()
        val nowBootCount = bootCountProvider()

        val tierUntilMs: Long
        val eval: LeaseTierEvaluation
        synchronized(stateLock) {
            val record = readStoredLeaseRecordLocked()
            val prevMaxWall = prefs.getLong(KEY_MAX_SEEN_WALL_MS, 0L)
            tierUntilMs = when (tier) {
                ApkVipTier.VIDEO_10K -> record.vipUntilMs
                ApkVipTier.LIVESTREAM_50K -> record.liveVipUntilMs
            }
            eval = evaluateOfflineLeaseTiers(
                record = record,
                nowWallClockMs = nowWall,
                elapsedNowMs = nowElapsed,
                currentBootCount = nowBootCount,
                syncedInThisProcess = syncedInCurrentProcess,
                publicSpkiBase64 = publicSpkiBase64
            )
            val candidateWatermark = maxOf(prevMaxWall, nowWall, eval.effectiveNowMs ?: 0L)
            if (candidateWatermark > prevMaxWall + WALL_WATERMARK_PERSIST_STEP_MS) {
                prefs.edit().putLong(KEY_MAX_SEEN_WALL_MS, candidateWatermark).apply()
            }
        }

        if (eval.isSignatureValid && eval.effectiveNowMs == null) {
            val tierAllowedByLeaseVersion = tier == ApkVipTier.VIDEO_10K || eval.isV2Signature
            return if (tierAllowedByLeaseVersion && tierUntilMs > 0L) {
                "Cần kết nối mạng để xác thực giờ"
            } else {
                "Chưa kích hoạt VIP"
            }
        }

        val effectiveNow = eval.effectiveNowMs
        val isActiveForTier = eval.isTierActive(tier)
        if (!isActiveForTier || effectiveNow == null) {
            val hadValidTierTimestamp = eval.isSignatureValid &&
                (tier == ApkVipTier.VIDEO_10K || eval.isV2Signature) &&
                tierUntilMs > 0L
            return if (hadValidTierTimestamp) "Đã hết hạn VIP" else "Chưa kích hoạt VIP"
        }

        val remainingMs = (tierUntilMs - effectiveNow).coerceAtLeast(0L)
        val days = remainingMs / DAY_MS
        return if (days >= 1L) {
            "Còn $days ngày"
        } else {
            val hours = max(1L, remainingMs / HOUR_MS)
            "Còn $hours giờ"
        }
    }

    fun refreshAsync(
        includeQr: Boolean = false,
        qrTier: ApkVipTier = ApkVipTier.VIDEO_10K,
        onComplete: ((Result<ApkVipState>) -> Unit)? = null
    ) {
        networkExecutor.execute {
            val result = runCatching {
                val payload = SimpleJson.encodeObject(
                    listOf(
                        "deviceIdHash" to deviceIdHash,
                        "deviceToken" to deviceToken,
                        "includeQr" to includeQr,
                        "qrTier" to qrTier.wireKey
                    )
                )
                val httpResp = executeJsonPost(ApkVipContract.INIT_ENDPOINT, payload)
                if (httpResp.statusCode !in 200..299) {
                    val serverErr = extractServerError(httpResp.body)
                    throw ApkVipException(
                        mapHttpErrorToVietnamese(httpResp.statusCode, serverErr),
                        httpResp.statusCode
                    )
                }
                val parsed = parseAndVerifyServerResponse(
                    rawJson = httpResp.body,
                    expectedDeviceIdHash = deviceIdHash,
                    publicSpkiBase64 = publicSpkiBase64,
                    requestedQrTier = qrTier
                )
                val (videoQrBytes, liveQrBytes) = resolveQrPngBytesForTiers(
                    includeQr = includeQr,
                    qrTier = qrTier,
                    parsed = parsed
                )
                applyVerifiedResponse(parsed, videoQrBytes, liveQrBytes)
            }
            val normalizedResult = result.recoverCatching { err ->
                throw toFriendlyException(err)
            }
            if (onComplete != null) {
                mainThreadDispatcher(true) {
                    onComplete(normalizedResult)
                }
            }
        }
    }

    fun recoverAsync(
        rawRecoveryCode: String,
        onComplete: (Result<ApkVipState>) -> Unit
    ) {
        val normalizedCode = normalizeRecoveryCode(rawRecoveryCode)
        if (normalizedCode == null) {
            val err = ApkVipException(
                "Vui lòng nhập đúng mã khôi phục (VD: ${ApkVipContract.RECOVERY_CODE_EXAMPLE_VIDEO} hoặc ${ApkVipContract.RECOVERY_CODE_EXAMPLE_LIVE}).",
                400
            )
            mainThreadDispatcher(true) {
                onComplete(Result.failure(err))
            }
            return
        }

        networkExecutor.execute {
            val result = runCatching {
                val payload = SimpleJson.encodeObject(
                    listOf(
                        "deviceIdHash" to deviceIdHash,
                        "deviceToken" to deviceToken,
                        "recoveryCode" to normalizedCode
                    )
                )
                val httpResp = executeJsonPost(ApkVipContract.RECOVER_ENDPOINT, payload)
                if (httpResp.statusCode !in 200..299) {
                    val serverErr = extractServerError(httpResp.body)
                    throw ApkVipException(
                        mapHttpErrorToVietnamese(httpResp.statusCode, serverErr, isRecover = true),
                        httpResp.statusCode
                    )
                }
                val parsed = parseAndVerifyServerResponse(
                    rawJson = httpResp.body,
                    expectedDeviceIdHash = deviceIdHash,
                    publicSpkiBase64 = publicSpkiBase64
                )
                val (videoQrBytes, liveQrBytes) = resolveQrPngBytesForTiers(
                    includeQr = false,
                    qrTier = ApkVipTier.VIDEO_10K,
                    parsed = parsed
                )
                applyVerifiedResponse(parsed, videoQrBytes, liveQrBytes)
            }
            val normalizedResult = result.recoverCatching { err ->
                throw toFriendlyException(err)
            }
            mainThreadDispatcher(true) {
                onComplete(normalizedResult)
            }
        }
    }

    private fun resolveQrPngBytesForTiers(
        includeQr: Boolean,
        qrTier: ApkVipTier,
        parsed: VerifiedServerResponse
    ): Pair<ByteArray?, ByteArray?> {
        val existing = cachedState
        val videoQr = resolveSingleTierQrPngBytes(
            shouldDownloadIfMissing = includeQr && qrTier == ApkVipTier.VIDEO_10K,
            inlineBytes = parsed.qrPngBytes,
            payCode = parsed.payCode,
            bankInfo = parsed.bankInfo,
            existingPayCode = existing.payCode,
            existingQrBytes = existing.qrPngBytes
        )
        val liveQr = resolveSingleTierQrPngBytes(
            shouldDownloadIfMissing = includeQr && qrTier == ApkVipTier.LIVESTREAM_50K,
            inlineBytes = parsed.liveQrPngBytes,
            payCode = parsed.livePayCode,
            bankInfo = parsed.liveBankInfo,
            existingPayCode = existing.livePayCode,
            existingQrBytes = existing.liveQrPngBytes
        )
        return videoQr to liveQr
    }

    private fun resolveSingleTierQrPngBytes(
        shouldDownloadIfMissing: Boolean,
        inlineBytes: ByteArray?,
        payCode: String,
        bankInfo: ApkVipBankInfo?,
        existingPayCode: String,
        existingQrBytes: ByteArray?
    ): ByteArray? {
        if (inlineBytes != null && isValidImageBytes(inlineBytes)) {
            return inlineBytes
        }
        if (payCode.isNotBlank() &&
            payCode == existingPayCode &&
            existingQrBytes != null &&
            isValidImageBytes(existingQrBytes)
        ) {
            return existingQrBytes
        }
        if (payCode.isBlank() &&
            existingQrBytes != null &&
            isValidImageBytes(existingQrBytes) &&
            !shouldDownloadIfMissing
        ) {
            return existingQrBytes
        }
        if (!shouldDownloadIfMissing) {
            return null
        }

        val candidateUrls = ArrayList<String>(2)
        val bankQrUrl = bankInfo?.qrUrl?.trim().orEmpty()
        if (isTrustedQrHttpsUrl(bankQrUrl)) {
            candidateUrls.add(bankQrUrl)
        }
        if (payCode.isNotBlank()) {
            val encodedCode = URLEncoder.encode(payCode, Charsets.UTF_8.name())
            val fallbackWorkerQr = ApkVipContract.QR_ENDPOINT_PREFIX + encodedCode
            if (fallbackWorkerQr !in candidateUrls) {
                candidateUrls.add(fallbackWorkerQr)
            }
        }

        for (qrUrl in candidateUrls) {
            val downloaded = try {
                executeBoundedImageGet(qrUrl)
            } catch (_: Throwable) {
                null
            }
            if (downloaded != null && isValidImageBytes(downloaded)) {
                return downloaded
            }
        }
        return null
    }

    internal fun applyVerifiedServerJsonForTest(rawJson: String): ApkVipState {
        val parsed = parseAndVerifyServerResponse(
            rawJson = rawJson,
            expectedDeviceIdHash = deviceIdHash,
            publicSpkiBase64 = publicSpkiBase64
        )
        return applyVerifiedResponse(parsed, parsed.qrPngBytes, parsed.liveQrPngBytes)
    }

    private fun applyVerifiedResponse(
        parsed: VerifiedServerResponse,
        resolvedVideoQrBytes: ByteArray?,
        resolvedLiveQrBytes: ByteArray?
    ): ApkVipState {
        val nowWall = wallClockProvider()
        val nowElapsed = elapsedRealtimeProvider()
        val nowBootCount = bootCountProvider()

        val nextState: ApkVipState
        synchronized(stateLock) {
            val prevRecord = readStoredLeaseRecordLocked()
            val prevEval = evaluateOfflineLeaseTiers(
                record = prevRecord,
                nowWallClockMs = nowWall,
                elapsedNowMs = nowElapsed,
                currentBootCount = nowBootCount,
                syncedInThisProcess = syncedInCurrentProcess,
                publicSpkiBase64 = publicSpkiBase64
            )
            val prevHasAnyActiveSignedVip = prevEval.isVideoActive || prevEval.isLiveActive

            // Guard against stale replay of an older signed response
            if (parsed.hasVerifiedSignature &&
                prevRecord.serverNowMs > 0L &&
                parsed.serverNowMs + STALE_REPLAY_TOLERANCE_MS < prevRecord.serverNowMs
            ) {
                throw SecurityException("Phản hồi máy chủ cũ hơn phiên VIP hiện tại.")
            }

            // Never allow an unsigned free-init response to wipe any active verified VIP lease
            if (!parsed.hasVerifiedSignature && prevHasAnyActiveSignedVip) {
                return cachedState
            }

            val prevState = cachedState

            val effectivePayCode = if (parsed.hasVerifiedSignature) {
                parsed.payCode
            } else {
                parsed.payCode.ifBlank { prevState.payCode }
            }
            val samePayCode = effectivePayCode.isNotBlank() && effectivePayCode == prevState.payCode
            val effectiveBankInfo = parsed.bankInfo ?: if (samePayCode) prevState.bankInfo else null
            val effectiveRecoveryCode = parsed.recoveryCode.ifBlank {
                if (samePayCode) prevState.recoveryCode else ""
            }
            val effectiveQrBytes = resolvedVideoQrBytes ?: if (samePayCode) prevState.qrPngBytes else null

            val effectiveLivePayCode = if (parsed.hasVerifiedSignature) {
                parsed.livePayCode
            } else {
                parsed.livePayCode.ifBlank { prevState.livePayCode }
            }
            val sameLivePayCode = effectiveLivePayCode.isNotBlank() &&
                effectiveLivePayCode == prevState.livePayCode
            val effectiveLiveBankInfo = parsed.liveBankInfo
                ?: if (sameLivePayCode) prevState.liveBankInfo else null
            val effectiveLiveRecoveryCode = parsed.liveRecoveryCode.ifBlank {
                if (sameLivePayCode) prevState.liveRecoveryCode else ""
            }
            val effectiveLiveQrBytes = resolvedLiveQrBytes
                ?: if (sameLivePayCode) prevState.liveQrPngBytes else null

            val editor = prefs.edit()
                .putString(KEY_PAY_CODE, effectivePayCode)
                .putString(KEY_RECOVERY_CODE, effectiveRecoveryCode)
                .putInt(KEY_PRICE_VND, parsed.priceVnd)
                .putString(KEY_LIVE_PAY_CODE, effectiveLivePayCode)
                .putString(KEY_LIVE_RECOVERY_CODE, effectiveLiveRecoveryCode)
                .putInt(KEY_LIVE_PRICE_VND, parsed.livePriceVnd)

            if (effectiveBankInfo != null) {
                editor.putString(KEY_BANK_ID, effectiveBankInfo.bankId)
                    .putString(KEY_BANK_NAME, effectiveBankInfo.bankName)
                    .putString(KEY_BANK_ACCOUNT_NO, effectiveBankInfo.accountNo)
                    .putString(KEY_BANK_ACCOUNT_NAME, effectiveBankInfo.accountName)
                    .putString(KEY_BANK_TRANSFER_CONTENT, effectiveBankInfo.transferContent)
                    .putString(KEY_BANK_QR_URL, effectiveBankInfo.qrUrl)
                    .putInt(KEY_BANK_AMOUNT_VND, effectiveBankInfo.amountVnd)
            }

            if (effectiveLiveBankInfo != null) {
                editor.putString(KEY_LIVE_BANK_ID, effectiveLiveBankInfo.bankId)
                    .putString(KEY_LIVE_BANK_NAME, effectiveLiveBankInfo.bankName)
                    .putString(KEY_LIVE_BANK_ACCOUNT_NO, effectiveLiveBankInfo.accountNo)
                    .putString(KEY_LIVE_BANK_ACCOUNT_NAME, effectiveLiveBankInfo.accountName)
                    .putString(KEY_LIVE_BANK_TRANSFER_CONTENT, effectiveLiveBankInfo.transferContent)
                    .putString(KEY_LIVE_BANK_QR_URL, effectiveLiveBankInfo.qrUrl)
                    .putInt(KEY_LIVE_BANK_AMOUNT_VND, effectiveLiveBankInfo.amountVnd)
            }

            val isV2Signed = parsed.hasVerifiedSignature &&
                parsed.leaseVersion == ApkVipContract.LEASE_VERSION_PREFIX_V2
            val prevMaxSeenWall = prefs.getLong(KEY_MAX_SEEN_WALL_MS, 0L)
            val nextMaxWall = maxOf(prevMaxSeenWall, nowWall, parsed.serverNowMs)

            if (parsed.hasVerifiedSignature) {
                syncedInCurrentProcess = true
                editor.putString(KEY_LEASE_VERSION, parsed.leaseVersion)
                    .putLong(KEY_VIP_UNTIL_MS, parsed.vipUntilMs)
                    .putLong(KEY_LIVE_VIP_UNTIL_MS, if (isV2Signed) parsed.liveVipUntilMs else 0L)
                    .putLong(KEY_SERVER_NOW_MS, parsed.serverNowMs)
                    .putLong(KEY_LEASE_EXP_MS, parsed.leaseExpMs)
                    .putString(KEY_LEASE_SIG_DER_B64, parsed.leaseSigDerB64)
                    .putLong(KEY_SYNCED_WALL_MS, nowWall)
                    .putLong(KEY_SYNCED_ELAPSED_MS, nowElapsed)
                    .putLong(KEY_MAX_SEEN_WALL_MS, nextMaxWall)
                    .putInt(KEY_SYNCED_BOOT_COUNT, nowBootCount)
            } else if (nextMaxWall > prevMaxSeenWall) {
                editor.putLong(KEY_MAX_SEEN_WALL_MS, nextMaxWall)
            }

            editor.commit()

            val postSyncEval = if (parsed.hasVerifiedSignature) {
                val updatedRecord = readStoredLeaseRecordLocked()
                evaluateOfflineLeaseTiers(
                    record = updatedRecord,
                    nowWallClockMs = nowWall,
                    elapsedNowMs = nowElapsed,
                    currentBootCount = nowBootCount,
                    syncedInThisProcess = syncedInCurrentProcess,
                    publicSpkiBase64 = publicSpkiBase64
                )
            } else {
                LeaseTierEvaluation.INACTIVE
            }

            val isVideoActiveNow = postSyncEval.isVideoActive
            val isLiveActiveNow = postSyncEval.isLiveActive

            nextState = ApkVipState(
                isVip = isVideoActiveNow,
                vipUntilMs = if (parsed.hasVerifiedSignature) parsed.vipUntilMs else 0L,
                payCode = effectivePayCode,
                recoveryCode = effectiveRecoveryCode,
                priceVnd = parsed.priceVnd,
                bankInfo = effectiveBankInfo,
                qrPngBytes = effectiveQrBytes,
                isLiveVip = isLiveActiveNow,
                liveVipUntilMs = if (isV2Signed) parsed.liveVipUntilMs else 0L,
                livePayCode = effectiveLivePayCode,
                liveRecoveryCode = effectiveLiveRecoveryCode,
                livePriceVnd = parsed.livePriceVnd,
                liveBankInfo = effectiveLiveBankInfo,
                liveQrPngBytes = effectiveLiveQrBytes,
                lastSyncedServerMs = parsed.serverNowMs
            )
            cachedState = nextState
        }

        syncLiveRepository(nextState.isVip, nextState.isLiveVip)
        notifyListeners(nextState)
        return nextState
    }

    private fun loadInitialStateLocked(): ApkVipState {
        val nowWall = wallClockProvider()
        val nowElapsed = elapsedRealtimeProvider()
        val nowBootCount = bootCountProvider()
        val record = readStoredLeaseRecordLocked()
        val prevMax = prefs.getLong(KEY_MAX_SEEN_WALL_MS, 0L)

        val eval = evaluateOfflineLeaseTiers(
            record = record,
            nowWallClockMs = nowWall,
            elapsedNowMs = nowElapsed,
            currentBootCount = nowBootCount,
            syncedInThisProcess = false,
            publicSpkiBase64 = publicSpkiBase64
        )

        val candidateWatermark = maxOf(prevMax, nowWall, eval.effectiveNowMs ?: 0L)
        if (candidateWatermark > prevMax) {
            prefs.edit().putLong(KEY_MAX_SEEN_WALL_MS, candidateWatermark).apply()
        }

        val storedPrice = prefs.getInt(KEY_PRICE_VND, ApkVipContract.VIP_PRICE_VND)
            .takeIf { it > 0 } ?: ApkVipContract.VIP_PRICE_VND
        val storedLivePrice = prefs.getInt(KEY_LIVE_PRICE_VND, ApkVipContract.LIVE_VIP_PRICE_VND)
            .takeIf { it > 0 } ?: ApkVipContract.LIVE_VIP_PRICE_VND

        val storedBank = readStoredBankInfoLocked(record.payCode, storedPrice)
        val storedLiveBank = readStoredLiveBankInfoLocked(record.livePayCode, storedLivePrice)

        return ApkVipState(
            isVip = eval.isVideoActive,
            vipUntilMs = if (eval.isSignatureValid) record.vipUntilMs else 0L,
            payCode = record.payCode,
            recoveryCode = record.recoveryCode,
            priceVnd = storedPrice,
            bankInfo = storedBank,
            qrPngBytes = null,
            isLiveVip = eval.isLiveActive,
            liveVipUntilMs = if (eval.isSignatureValid && eval.isV2Signature) record.liveVipUntilMs else 0L,
            livePayCode = record.livePayCode,
            liveRecoveryCode = record.liveRecoveryCode,
            livePriceVnd = storedLivePrice,
            liveBankInfo = storedLiveBank,
            liveQrPngBytes = null,
            lastSyncedServerMs = if (eval.isSignatureValid) record.serverNowMs else 0L
        )
    }

    private fun readStoredLeaseRecordLocked(): SignedLeaseRecord {
        val rawLeaseVersion = prefs.getString(KEY_LEASE_VERSION, "")?.trim().orEmpty()
        return SignedLeaseRecord(
            deviceIdHash = deviceIdHash,
            leaseVersion = rawLeaseVersion.ifEmpty { ApkVipContract.LEASE_VERSION_PREFIX },
            payCode = prefs.getString(KEY_PAY_CODE, "")?.trim().orEmpty(),
            recoveryCode = prefs.getString(KEY_RECOVERY_CODE, "")?.trim().orEmpty(),
            vipUntilMs = prefs.getLong(KEY_VIP_UNTIL_MS, 0L),
            livePayCode = prefs.getString(KEY_LIVE_PAY_CODE, "")?.trim().orEmpty(),
            liveRecoveryCode = prefs.getString(KEY_LIVE_RECOVERY_CODE, "")?.trim().orEmpty(),
            liveVipUntilMs = prefs.getLong(KEY_LIVE_VIP_UNTIL_MS, 0L),
            serverNowMs = prefs.getLong(KEY_SERVER_NOW_MS, 0L),
            leaseExpMs = prefs.getLong(KEY_LEASE_EXP_MS, 0L),
            leaseSigDerB64 = prefs.getString(KEY_LEASE_SIG_DER_B64, "")?.trim().orEmpty(),
            syncedWallClockMs = prefs.getLong(KEY_SYNCED_WALL_MS, 0L),
            syncedElapsedRealtimeMs = prefs.getLong(KEY_SYNCED_ELAPSED_MS, -1L),
            maxSeenWallClockMs = prefs.getLong(KEY_MAX_SEEN_WALL_MS, 0L),
            syncedBootCount = prefs.getInt(KEY_SYNCED_BOOT_COUNT, -1)
        )
    }

    private fun readStoredBankInfoLocked(payCode: String, fallbackAmountVnd: Int): ApkVipBankInfo? {
        val accountNo = prefs.getString(KEY_BANK_ACCOUNT_NO, "")?.trim().orEmpty()
        val bankId = prefs.getString(KEY_BANK_ID, "")?.trim().orEmpty()
        val bankName = prefs.getString(KEY_BANK_NAME, "")?.trim().orEmpty()
        val qrUrl = prefs.getString(KEY_BANK_QR_URL, "")?.trim().orEmpty()
        if (accountNo.isEmpty() && bankId.isEmpty() && bankName.isEmpty() && qrUrl.isEmpty()) {
            return null
        }
        val amount = prefs.getInt(KEY_BANK_AMOUNT_VND, fallbackAmountVnd)
            .takeIf { it > 0 } ?: fallbackAmountVnd
        return ApkVipBankInfo(
            bankId = bankId,
            bankName = bankName.ifEmpty { bankId },
            accountNo = accountNo,
            accountName = prefs.getString(KEY_BANK_ACCOUNT_NAME, "")?.trim().orEmpty(),
            transferContent = prefs.getString(KEY_BANK_TRANSFER_CONTENT, "")?.trim().orEmpty()
                .ifEmpty { payCode },
            qrUrl = qrUrl,
            amountVnd = amount
        )
    }

    private fun readStoredLiveBankInfoLocked(livePayCode: String, fallbackAmountVnd: Int): ApkVipBankInfo? {
        val accountNo = prefs.getString(KEY_LIVE_BANK_ACCOUNT_NO, "")?.trim().orEmpty()
        val bankId = prefs.getString(KEY_LIVE_BANK_ID, "")?.trim().orEmpty()
        val bankName = prefs.getString(KEY_LIVE_BANK_NAME, "")?.trim().orEmpty()
        val qrUrl = prefs.getString(KEY_LIVE_BANK_QR_URL, "")?.trim().orEmpty()
        if (accountNo.isEmpty() && bankId.isEmpty() && bankName.isEmpty() && qrUrl.isEmpty()) {
            return null
        }
        val amount = prefs.getInt(KEY_LIVE_BANK_AMOUNT_VND, fallbackAmountVnd)
            .takeIf { it > 0 } ?: fallbackAmountVnd
        return ApkVipBankInfo(
            bankId = bankId,
            bankName = bankName.ifEmpty { bankId },
            accountNo = accountNo,
            accountName = prefs.getString(KEY_LIVE_BANK_ACCOUNT_NAME, "")?.trim().orEmpty(),
            transferContent = prefs.getString(KEY_LIVE_BANK_TRANSFER_CONTENT, "")?.trim().orEmpty()
                .ifEmpty { livePayCode },
            qrUrl = qrUrl,
            amountVnd = amount
        )
    }

    private fun syncLiveRepository(videoActive: Boolean, liveActive: Boolean) {
        val cur = LiveStateRepository.current
        if (cur.isVipActive != videoActive || cur.isLiveVipActive != liveActive) {
            LiveStateRepository.update {
                it.copy(
                    isVipActive = videoActive,
                    isLiveVipActive = liveActive
                )
            }
        }
    }

    private fun notifyListeners(state: ApkVipState) {
        if (listeners.isEmpty()) return
        mainThreadDispatcher(false) {
            for (listener in listeners) {
                listener(state)
            }
        }
    }

    class ApkVipException(
        message: String,
        val statusCode: Int = 0,
        cause: Throwable? = null
    ) : Exception(message, cause)

    internal data class SignedLeaseRecord(
        val deviceIdHash: String,
        val leaseVersion: String = ApkVipContract.LEASE_VERSION_PREFIX,
        val payCode: String,
        val recoveryCode: String,
        val vipUntilMs: Long,
        val livePayCode: String = "",
        val liveRecoveryCode: String = "",
        val liveVipUntilMs: Long = 0L,
        val serverNowMs: Long,
        val leaseExpMs: Long,
        val leaseSigDerB64: String,
        val syncedWallClockMs: Long,
        val syncedElapsedRealtimeMs: Long,
        val maxSeenWallClockMs: Long,
        val syncedBootCount: Int = -1
    )

    internal data class LeaseTierEvaluation(
        val isSignatureValid: Boolean,
        val isV2Signature: Boolean,
        val isVideoActive: Boolean,
        val isLiveActive: Boolean,
        val effectiveNowMs: Long? = null
    ) {
        fun isTierActive(tier: ApkVipTier): Boolean = when (tier) {
            ApkVipTier.VIDEO_10K -> isVideoActive
            ApkVipTier.LIVESTREAM_50K -> isLiveActive
        }

        companion object {
            val INACTIVE = LeaseTierEvaluation(
                isSignatureValid = false,
                isV2Signature = false,
                isVideoActive = false,
                isLiveActive = false,
                effectiveNowMs = null
            )
        }
    }

    internal data class VerifiedServerResponse(
        val hasVerifiedSignature: Boolean,
        val leaseVersion: String,
        val payCode: String,
        val recoveryCode: String,
        val vipUntilMs: Long,
        val priceVnd: Int,
        val bankInfo: ApkVipBankInfo?,
        val qrPngBytes: ByteArray?,
        val livePayCode: String,
        val liveRecoveryCode: String,
        val liveVipUntilMs: Long,
        val livePriceVnd: Int,
        val liveBankInfo: ApkVipBankInfo?,
        val liveQrPngBytes: ByteArray?,
        val serverNowMs: Long,
        val leaseExpMs: Long,
        val leaseSigDerB64: String
    )

    private data class HttpTextResponse(
        val statusCode: Int,
        val body: String
    )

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

    /**
     * Minimal zero-dependency RFC-8259 JSON codec so response parsing works identically
     * on Android API 24..35 and host JVM JUnit (without `android.jar` `org.json` stub pitfalls).
     */
    internal object SimpleJson {
        private const val MAX_NESTING_DEPTH = 16

        fun encodeObject(fields: List<Pair<String, Any?>>): String {
            val sb = StringBuilder(160)
            sb.append('{')
            for ((idx, pair) in fields.withIndex()) {
                if (idx > 0) sb.append(',')
                appendEscapedString(sb, pair.first)
                sb.append(':')
                appendValue(sb, pair.second)
            }
            sb.append('}')
            return sb.toString()
        }

        private fun appendValue(sb: StringBuilder, value: Any?) {
            when (value) {
                null -> sb.append("null")
                is Boolean -> sb.append(if (value) "true" else "false")
                is Int, is Long -> sb.append(value.toString())
                is Number -> {
                    val d = value.toDouble()
                    if (d.isFinite()) sb.append(value.toString()) else sb.append("null")
                }
                is String -> appendEscapedString(sb, value)
                else -> appendEscapedString(sb, value.toString())
            }
        }

        private fun appendEscapedString(sb: StringBuilder, s: String) {
            sb.append('"')
            for (ch in s) {
                when (ch) {
                    '"' -> sb.append("\\\"")
                    '\\' -> sb.append("\\\\")
                    '\b' -> sb.append("\\b")
                    '\u000C' -> sb.append("\\f")
                    '\n' -> sb.append("\\n")
                    '\r' -> sb.append("\\r")
                    '\t' -> sb.append("\\t")
                    else -> {
                        if (ch.code < 0x20) {
                            sb.append(String.format(Locale.US, "\\u%04x", ch.code))
                        } else {
                            sb.append(ch)
                        }
                    }
                }
            }
            sb.append('"')
        }

        fun parseObject(raw: String): Map<String, Any?>? {
            if (raw.isBlank()) return null
            val parser = Parser(raw)
            return try {
                val root = parser.parseValue(depth = 0)
                parser.skipWhitespace()
                if (parser.pos != raw.length) null else (root as? Map<*, *>)?.let { castMap(it) }
            } catch (_: Throwable) {
                null
            }
        }

        private fun castMap(raw: Map<*, *>): Map<String, Any?> {
            val out = LinkedHashMap<String, Any?>(raw.size)
            for ((k, v) in raw) {
                if (k is String) out[k] = v
            }
            return out
        }

        private class Parser(private val src: String) {
            var pos: Int = 0

            fun skipWhitespace() {
                while (pos < src.length) {
                    val c = src[pos]
                    if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
                        pos++
                    } else {
                        break
                    }
                }
            }

            fun parseValue(depth: Int): Any? {
                if (depth > MAX_NESTING_DEPTH) throw IllegalArgumentException("JSON depth exceeded")
                skipWhitespace()
                if (pos >= src.length) throw IllegalArgumentException("Unexpected EOF")
                return when (val c = src[pos]) {
                    '{' -> parseObj(depth + 1)
                    '[' -> parseArr(depth + 1)
                    '"' -> parseStr()
                    't' -> {
                        expectLiteral("true")
                        true
                    }
                    'f' -> {
                        expectLiteral("false")
                        false
                    }
                    'n' -> {
                        expectLiteral("null")
                        null
                    }
                    '-', in '0'..'9' -> parseNum()
                    else -> throw IllegalArgumentException("Unexpected char: $c")
                }
            }

            private fun expectLiteral(lit: String) {
                if (!src.regionMatches(pos, lit, 0, lit.length, ignoreCase = false)) {
                    throw IllegalArgumentException("Invalid literal")
                }
                pos += lit.length
            }

            private fun parseObj(depth: Int): Map<String, Any?> {
                pos++ // '{'
                skipWhitespace()
                val map = LinkedHashMap<String, Any?>()
                if (pos < src.length && src[pos] == '}') {
                    pos++
                    return map
                }
                while (true) {
                    skipWhitespace()
                    if (pos >= src.length || src[pos] != '"') {
                        throw IllegalArgumentException("Expected key string")
                    }
                    val key = parseStr()
                    skipWhitespace()
                    if (pos >= src.length || src[pos] != ':') {
                        throw IllegalArgumentException("Expected ':'")
                    }
                    pos++
                    val value = parseValue(depth)
                    map[key] = value
                    skipWhitespace()
                    if (pos >= src.length) throw IllegalArgumentException("Unclosed object")
                    when (src[pos]) {
                        ',' -> pos++
                        '}' -> {
                            pos++
                            return map
                        }
                        else -> throw IllegalArgumentException("Expected ',' or '}'")
                    }
                }
            }

            private fun parseArr(depth: Int): List<Any?> {
                pos++ // '['
                skipWhitespace()
                val list = ArrayList<Any?>()
                if (pos < src.length && src[pos] == ']') {
                    pos++
                    return list
                }
                while (true) {
                    list.add(parseValue(depth))
                    skipWhitespace()
                    if (pos >= src.length) throw IllegalArgumentException("Unclosed array")
                    when (src[pos]) {
                        ',' -> pos++
                        ']' -> {
                            pos++
                            return list
                        }
                        else -> throw IllegalArgumentException("Expected ',' or ']'")
                    }
                }
            }

            private fun parseStr(): String {
                pos++ // '"'
                val sb = StringBuilder()
                while (pos < src.length) {
                    when (val c = src[pos++]) {
                        '"' -> return sb.toString()
                        '\\' -> {
                            if (pos >= src.length) throw IllegalArgumentException("Bad escape")
                            when (val esc = src[pos++]) {
                                '"', '\\', '/' -> sb.append(esc)
                                'b' -> sb.append('\b')
                                'f' -> sb.append('\u000C')
                                'n' -> sb.append('\n')
                                'r' -> sb.append('\r')
                                't' -> sb.append('\t')
                                'u' -> {
                                    if (pos + 4 > src.length) throw IllegalArgumentException("Bad unicode escape")
                                    val hex = src.substring(pos, pos + 4)
                                    val code = hex.toIntOrNull(16)
                                        ?: throw IllegalArgumentException("Invalid hex escape")
                                    sb.append(code.toChar())
                                    pos += 4
                                }
                                else -> throw IllegalArgumentException("Unknown escape: $esc")
                            }
                        }
                        else -> sb.append(c)
                    }
                }
                throw IllegalArgumentException("Unterminated string")
            }

            private fun parseNum(): Number {
                val start = pos
                if (src[pos] == '-') pos++
                if (pos >= src.length || src[pos] !in '0'..'9') {
                    throw IllegalArgumentException("Invalid number")
                }
                while (pos < src.length && src[pos] in '0'..'9') pos++
                var isFloat = false
                if (pos < src.length && src[pos] == '.') {
                    isFloat = true
                    pos++
                    if (pos >= src.length || src[pos] !in '0'..'9') {
                        throw IllegalArgumentException("Invalid fraction")
                    }
                    while (pos < src.length && src[pos] in '0'..'9') pos++
                }
                if (pos < src.length && (src[pos] == 'e' || src[pos] == 'E')) {
                    isFloat = true
                    pos++
                    if (pos < src.length && (src[pos] == '+' || src[pos] == '-')) pos++
                    if (pos >= src.length || src[pos] !in '0'..'9') {
                        throw IllegalArgumentException("Invalid exponent")
                    }
                    while (pos < src.length && src[pos] in '0'..'9') pos++
                }
                val token = src.substring(start, pos)
                return if (!isFloat) {
                    token.toLongOrNull() ?: token.toDouble()
                } else {
                    token.toDouble()
                }
            }
        }
    }

    companion object {
        internal const val PREFS_NAME = "duckchess_apk_vip_prefs"
        internal const val BUGGY_EMULATOR_ANDROID_ID = "9774d56d682e549c"
        internal const val CLOCK_ROLLBACK_TOLERANCE_MS = 300_000L // 5 minutes
        private const val STALE_REPLAY_TOLERANCE_MS = 60_000L
        private const val WALL_WATERMARK_PERSIST_STEP_MS = 60_000L
        private const val DAY_MS = 86_400_000L
        private const val HOUR_MS = 3_600_000L

        private const val MAX_JSON_RESPONSE_BYTES = 1024 * 1024 // 1 MB (covers inline qrPngBase64)
        private const val MAX_QR_IMAGE_BYTES = 512 * 1024 // 512 KB
        private const val CONNECT_TIMEOUT_MS = 7000
        private const val READ_TIMEOUT_MS = 8500

        private const val KEY_FALLBACK_DEVICE_UUID = "fallback_device_uuid"
        private const val KEY_LEASE_VERSION = "vip_lease_version"
        private const val KEY_PAY_CODE = "vip_pay_code"
        private const val KEY_RECOVERY_CODE = "vip_recovery_code"
        private const val KEY_VIP_UNTIL_MS = "vip_until_ms"
        private const val KEY_SERVER_NOW_MS = "vip_server_now_ms"
        private const val KEY_LEASE_EXP_MS = "vip_lease_exp_ms"
        private const val KEY_LEASE_SIG_DER_B64 = "vip_lease_sig_der_b64"
        private const val KEY_SYNCED_WALL_MS = "vip_synced_wall_ms"
        private const val KEY_SYNCED_ELAPSED_MS = "vip_synced_elapsed_ms"
        private const val KEY_MAX_SEEN_WALL_MS = "vip_max_seen_wall_ms"
        private const val KEY_SYNCED_BOOT_COUNT = "vip_synced_boot_count"
        private const val KEY_PRICE_VND = "vip_price_vnd"
        private const val KEY_BANK_ID = "vip_bank_id"
        private const val KEY_BANK_NAME = "vip_bank_name"
        private const val KEY_BANK_ACCOUNT_NO = "vip_bank_account_no"
        private const val KEY_BANK_ACCOUNT_NAME = "vip_bank_account_name"
        private const val KEY_BANK_TRANSFER_CONTENT = "vip_bank_transfer_content"
        private const val KEY_BANK_QR_URL = "vip_bank_qr_url"
        private const val KEY_BANK_AMOUNT_VND = "vip_bank_amount_vnd"

        private const val KEY_LIVE_PAY_CODE = "vip_live_pay_code"
        private const val KEY_LIVE_RECOVERY_CODE = "vip_live_recovery_code"
        private const val KEY_LIVE_VIP_UNTIL_MS = "vip_live_until_ms"
        private const val KEY_LIVE_PRICE_VND = "vip_live_price_vnd"
        private const val KEY_LIVE_BANK_ID = "vip_live_bank_id"
        private const val KEY_LIVE_BANK_NAME = "vip_live_bank_name"
        private const val KEY_LIVE_BANK_ACCOUNT_NO = "vip_live_bank_account_no"
        private const val KEY_LIVE_BANK_ACCOUNT_NAME = "vip_live_bank_account_name"
        private const val KEY_LIVE_BANK_TRANSFER_CONTENT = "vip_live_transfer_content"
        private const val KEY_LIVE_BANK_QR_URL = "vip_live_bank_qr_url"
        private const val KEY_LIVE_BANK_AMOUNT_VND = "vip_live_bank_amount_vnd"

        private const val BASE64_ALPHABET =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

        private val BASE64_DECODE_LUT: IntArray = IntArray(128) { -1 }.apply {
            for (i in BASE64_ALPHABET.indices) {
                this[BASE64_ALPHABET[i].code] = i
            }
            // RFC 4648 URL-safe aliases
            this['-'.code] = 62
            this['_'.code] = 63
        }

        private val HEX_CHARS = charArrayOf(
            '0', '1', '2', '3', '4', '5', '6', '7',
            '8', '9', 'a', 'b', 'c', 'd', 'e', 'f'
        )

        private val COMPACT_RECOVERY_REGEX =
            Regex("^(DC[VL])([0-9]{6})([ABCDEFGHJKLMNPQRSTUVWXYZ23456789]{${ApkVipContract.RECOVERY_CODE_SUFFIX_LENGTH}})$")

        @Volatile
        private var instance: ApkVipManager? = null

        fun get(context: Context): ApkVipManager {
            return instance ?: synchronized(this) {
                instance ?: buildDefault(context.applicationContext).also { instance = it }
            }
        }

        private fun buildDefault(appContext: Context): ApkVipManager {
            val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return ApkVipManager(
                prefs = prefs,
                packageName = appContext.packageName,
                androidIdProvider = { readSecureAndroidId(appContext) },
                wallClockProvider = { System.currentTimeMillis() },
                elapsedRealtimeProvider = { SystemClock.elapsedRealtime() },
                bootCountProvider = { readDeviceBootCount(appContext) }
            )
        }

        private fun readSecureAndroidId(context: Context): String? {
            return try {
                Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
            } catch (_: Throwable) {
                null
            }
        }

        private fun readDeviceBootCount(context: Context): Int {
            return try {
                Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
            } catch (_: Throwable) {
                -1
            }
        }

        private fun defaultMainDispatcher(alwaysPost: Boolean, block: () -> Unit) {
            val mainLooper = try {
                Looper.getMainLooper()
            } catch (_: Throwable) {
                null
            }
            if (mainLooper != null) {
                if (!alwaysPost && Looper.myLooper() == mainLooper) {
                    block()
                } else {
                    Handler(mainLooper).post(block)
                }
            } else {
                block()
            }
        }

        internal fun resolveRawDeviceSeed(androidId: String?, prefs: SharedPreferences): String {
            val cleaned = androidId?.trim().orEmpty()
            if (cleaned.isNotBlank() &&
                !cleaned.equals(BUGGY_EMULATOR_ANDROID_ID, ignoreCase = true) &&
                cleaned.length >= 8
            ) {
                return "ssaid:" + cleaned.lowercase(Locale.US)
            }
            val existingFallback = prefs.getString(KEY_FALLBACK_DEVICE_UUID, null)?.trim()
            if (!existingFallback.isNullOrEmpty()) {
                return existingFallback
            }
            val generated = "uuid:" + UUID.randomUUID().toString().lowercase(Locale.US)
            prefs.edit().putString(KEY_FALLBACK_DEVICE_UUID, generated).commit()
            return generated
        }

        internal fun deriveDeviceCredentials(
            packageName: String,
            rawSeed: String
        ): Pair<String, String> {
            val deviceIdHash = sha256Hex("dc-apk-id-v1:$packageName:$rawSeed")
            val deviceToken = sha256Hex("dc-apk-tok-v1:$packageName:$rawSeed")
            return deviceIdHash to deviceToken
        }

        internal fun sha256Hex(input: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(input.toByteArray(Charsets.UTF_8))
            val chars = CharArray(digest.size * 2)
            var outIdx = 0
            for (b in digest) {
                val v = b.toInt() and 0xFF
                chars[outIdx++] = HEX_CHARS[v ushr 4]
                chars[outIdx++] = HEX_CHARS[v and 0x0F]
            }
            return String(chars)
        }

        /**
         * Pure-Kotlin RFC-4648 Base64 / Base64URL decoder compatible with Android API 24..35
         * and host JVM JUnit (avoids API-26 `java.util.Base64` requirement and `android.util.Base64` JUnit stub).
         */
        internal fun decodeBase64Flexible(input: String): ByteArray? {
            if (input.isEmpty()) return ByteArray(0)
            val cleanChars = CharArray(input.length)
            var cleanLen = 0
            var padSeen = 0
            for (i in input.indices) {
                val ch = input[i]
                if (ch == ' ' || ch == '\n' || ch == '\r' || ch == '\t') continue
                if (ch == '=') {
                    padSeen++
                    if (padSeen > 2) return null
                    continue
                }
                if (padSeen > 0) {
                    return null
                }
                if (ch.code >= 128 || BASE64_DECODE_LUT[ch.code] < 0) {
                    return null
                }
                cleanChars[cleanLen++] = ch
            }

            if (cleanLen == 0) {
                return if (padSeen == 0) ByteArray(0) else null
            }
            val rem = cleanLen % 4
            if (rem == 1) return null
            if (padSeen > 0 && (cleanLen + padSeen) % 4 != 0) return null

            val fullGroups = cleanLen / 4
            val tailBytes = when (rem) {
                0 -> 0
                2 -> 1
                3 -> 2
                else -> return null
            }
            val out = ByteArray(fullGroups * 3 + tailBytes)
            var inIdx = 0
            var outIdx = 0

            for (g in 0 until fullGroups) {
                val b0 = BASE64_DECODE_LUT[cleanChars[inIdx++].code]
                val b1 = BASE64_DECODE_LUT[cleanChars[inIdx++].code]
                val b2 = BASE64_DECODE_LUT[cleanChars[inIdx++].code]
                val b3 = BASE64_DECODE_LUT[cleanChars[inIdx++].code]
                val triple = (b0 shl 18) or (b1 shl 12) or (b2 shl 6) or b3
                out[outIdx++] = ((triple ushr 16) and 0xFF).toByte()
                out[outIdx++] = ((triple ushr 8) and 0xFF).toByte()
                out[outIdx++] = (triple and 0xFF).toByte()
            }

            if (rem == 2) {
                val b0 = BASE64_DECODE_LUT[cleanChars[inIdx++].code]
                val b1 = BASE64_DECODE_LUT[cleanChars[inIdx].code]
                out[outIdx] = (((b0 shl 2) or (b1 ushr 4)) and 0xFF).toByte()
            } else if (rem == 3) {
                val b0 = BASE64_DECODE_LUT[cleanChars[inIdx++].code]
                val b1 = BASE64_DECODE_LUT[cleanChars[inIdx++].code]
                val b2 = BASE64_DECODE_LUT[cleanChars[inIdx].code]
                val pair = (b0 shl 10) or (b1 shl 4) or (b2 ushr 2)
                out[outIdx++] = ((pair ushr 8) and 0xFF).toByte()
                out[outIdx] = (pair and 0xFF).toByte()
            }
            return out
        }

        internal fun encodeBase64(bytes: ByteArray): String {
            if (bytes.isEmpty()) return ""
            val sb = StringBuilder(((bytes.size + 2) / 3) * 4)
            var i = 0
            while (i + 3 <= bytes.size) {
                val n = ((bytes[i].toInt() and 0xFF) shl 16) or
                    ((bytes[i + 1].toInt() and 0xFF) shl 8) or
                    (bytes[i + 2].toInt() and 0xFF)
                sb.append(BASE64_ALPHABET[(n ushr 18) and 0x3F])
                sb.append(BASE64_ALPHABET[(n ushr 12) and 0x3F])
                sb.append(BASE64_ALPHABET[(n ushr 6) and 0x3F])
                sb.append(BASE64_ALPHABET[n and 0x3F])
                i += 3
            }
            val rem = bytes.size - i
            if (rem == 1) {
                val n = (bytes[i].toInt() and 0xFF) shl 16
                sb.append(BASE64_ALPHABET[(n ushr 18) and 0x3F])
                sb.append(BASE64_ALPHABET[(n ushr 12) and 0x3F])
                sb.append("==")
            } else if (rem == 2) {
                val n = ((bytes[i].toInt() and 0xFF) shl 16) or
                    ((bytes[i + 1].toInt() and 0xFF) shl 8)
                sb.append(BASE64_ALPHABET[(n ushr 18) and 0x3F])
                sb.append(BASE64_ALPHABET[(n ushr 12) and 0x3F])
                sb.append(BASE64_ALPHABET[(n ushr 6) and 0x3F])
                sb.append('=')
            }
            return sb.toString()
        }

        internal fun parsePublicKeyFromSpkiBase64(
            publicSpkiBase64: String = ApkVipContract.ECDSA_P256_PUBLIC_SPKI_B64
        ): PublicKey? {
            if (publicSpkiBase64.isBlank()) return null
            val spkiBytes = decodeBase64Flexible(publicSpkiBase64) ?: return null
            if (spkiBytes.isEmpty()) return null
            return try {
                val key = KeyFactory.getInstance("EC")
                    .generatePublic(X509EncodedKeySpec(spkiBytes))
                val ecKey = key as? ECPublicKey ?: return null
                if (ecKey.params.curve.field.fieldSize != 256) null else ecKey
            } catch (_: Throwable) {
                null
            }
        }

        /**
         * Pure-JVM ECDSA P-256 (`SHA256withECDSA` ASN.1 DER) signature verifier.
         */
        internal fun verifyLeaseSignature(
            canonicalMessage: String,
            sigDerBase64: String,
            publicSpkiBase64: String = ApkVipContract.ECDSA_P256_PUBLIC_SPKI_B64
        ): Boolean {
            if (canonicalMessage.isEmpty() || sigDerBase64.isBlank()) return false
            val sigBytes = decodeBase64Flexible(sigDerBase64) ?: return false
            // Valid ASN.1 DER ECDSA P-256 signature starts with SEQUENCE tag 0x30 and is 64..74 bytes
            if (sigBytes.size !in 8..96 || sigBytes[0] != 0x30.toByte()) return false
            val publicKey = parsePublicKeyFromSpkiBase64(publicSpkiBase64) ?: return false
            return try {
                val verifier = Signature.getInstance("SHA256withECDSA")
                verifier.initVerify(publicKey)
                verifier.update(canonicalMessage.toByteArray(Charsets.UTF_8))
                verifier.verify(sigBytes)
            } catch (_: Throwable) {
                false
            }
        }

        /**
         * Computes tamper-resistant current time `effectiveNowMs` or returns `null` when
         * offline clock rollback (> 5 minutes) is detected across boots.
         */
        internal fun computeEffectiveNowMs(
            record: SignedLeaseRecord,
            nowWallClockMs: Long,
            elapsedNowMs: Long,
            currentBootCount: Int = -1,
            syncedInThisProcess: Boolean = false
        ): Long? {
            if (record.serverNowMs <= 0L) return null

            val hasAuthoritativeBootMatch = syncedInThisProcess ||
                (currentBootCount >= 0 &&
                    record.syncedBootCount >= 0 &&
                    currentBootCount == record.syncedBootCount)

            val sameBoot = hasAuthoritativeBootMatch &&
                record.syncedElapsedRealtimeMs >= 0L &&
                elapsedNowMs >= record.syncedElapsedRealtimeMs

            if (sameBoot) {
                val elapsedDelta = elapsedNowMs - record.syncedElapsedRealtimeMs
                return record.serverNowMs + elapsedDelta
            }

            val minExpectedWallMs = max(record.maxSeenWallClockMs, record.serverNowMs)
            val wallRolledBack = minExpectedWallMs > 0L &&
                (nowWallClockMs + CLOCK_ROLLBACK_TOLERANCE_MS < minExpectedWallMs)
            if (wallRolledBack) {
                return null
            }
            return max(nowWallClockMs, minExpectedWallMs)
        }

        internal fun evaluateOfflineLeaseTiers(
            record: SignedLeaseRecord,
            nowWallClockMs: Long,
            elapsedNowMs: Long,
            currentBootCount: Int = -1,
            syncedInThisProcess: Boolean = false,
            publicSpkiBase64: String = ApkVipContract.ECDSA_P256_PUBLIC_SPKI_B64
        ): LeaseTierEvaluation {
            if (record.deviceIdHash.isBlank() ||
                record.leaseSigDerB64.isBlank() ||
                record.serverNowMs <= 0L ||
                record.leaseExpMs <= 0L
            ) {
                return LeaseTierEvaluation.INACTIVE
            }

            val isV2Version = record.leaseVersion == ApkVipContract.LEASE_VERSION_PREFIX_V2 ||
                record.leaseVersion.equals("v2", ignoreCase = true)

            if (isV2Version) {
                if (record.payCode.isBlank() && record.livePayCode.isBlank()) {
                    return LeaseTierEvaluation.INACTIVE
                }
                val canonicalV2 = ApkVipContract.buildCanonicalLeaseMessageV2(
                    deviceIdHash = record.deviceIdHash,
                    payCode = record.payCode,
                    vipUntilMs = record.vipUntilMs,
                    livePayCode = record.livePayCode,
                    liveVipUntilMs = record.liveVipUntilMs,
                    serverNowMs = record.serverNowMs,
                    leaseExpMs = record.leaseExpMs
                )
                if (!verifyLeaseSignature(canonicalV2, record.leaseSigDerB64, publicSpkiBase64)) {
                    return LeaseTierEvaluation.INACTIVE
                }
                val effectiveNowMs = computeEffectiveNowMs(
                    record = record,
                    nowWallClockMs = nowWallClockMs,
                    elapsedNowMs = elapsedNowMs,
                    currentBootCount = currentBootCount,
                    syncedInThisProcess = syncedInThisProcess
                ) ?: return LeaseTierEvaluation(
                    isSignatureValid = true,
                    isV2Signature = true,
                    isVideoActive = false,
                    isLiveActive = false,
                    effectiveNowMs = null
                )

                val leaseUnexpired = record.leaseExpMs > effectiveNowMs
                return LeaseTierEvaluation(
                    isSignatureValid = true,
                    isV2Signature = true,
                    isVideoActive = leaseUnexpired && record.vipUntilMs > effectiveNowMs,
                    isLiveActive = leaseUnexpired && record.liveVipUntilMs > effectiveNowMs,
                    effectiveNowMs = effectiveNowMs
                )
            } else {
                // Backward-compatible v1 lease: liveVipUntilMs is NOT signed in v1 and MUST be 0L
                if (record.payCode.isBlank() || record.liveVipUntilMs != 0L) {
                    return LeaseTierEvaluation.INACTIVE
                }
                val canonicalV1 = ApkVipContract.buildCanonicalLeaseMessage(
                    deviceIdHash = record.deviceIdHash,
                    payCode = record.payCode,
                    vipUntilMs = record.vipUntilMs,
                    serverNowMs = record.serverNowMs,
                    leaseExpMs = record.leaseExpMs
                )
                if (!verifyLeaseSignature(canonicalV1, record.leaseSigDerB64, publicSpkiBase64)) {
                    return LeaseTierEvaluation.INACTIVE
                }
                val effectiveNowMs = computeEffectiveNowMs(
                    record = record,
                    nowWallClockMs = nowWallClockMs,
                    elapsedNowMs = elapsedNowMs,
                    currentBootCount = currentBootCount,
                    syncedInThisProcess = syncedInThisProcess
                ) ?: return LeaseTierEvaluation(
                    isSignatureValid = true,
                    isV2Signature = false,
                    isVideoActive = false,
                    isLiveActive = false,
                    effectiveNowMs = null
                )

                val videoActive = record.leaseExpMs > effectiveNowMs && record.vipUntilMs > effectiveNowMs
                return LeaseTierEvaluation(
                    isSignatureValid = true,
                    isV2Signature = false,
                    isVideoActive = videoActive,
                    isLiveActive = false,
                    effectiveNowMs = effectiveNowMs
                )
            }
        }

        internal fun evaluateOfflineLeaseActive(
            record: SignedLeaseRecord,
            nowWallClockMs: Long,
            elapsedNowMs: Long,
            currentBootCount: Int = -1,
            syncedInThisProcess: Boolean = false,
            publicSpkiBase64: String = ApkVipContract.ECDSA_P256_PUBLIC_SPKI_B64
        ): Boolean {
            return evaluateOfflineLeaseTiers(
                record = record,
                nowWallClockMs = nowWallClockMs,
                elapsedNowMs = elapsedNowMs,
                currentBootCount = currentBootCount,
                syncedInThisProcess = syncedInThisProcess,
                publicSpkiBase64 = publicSpkiBase64
            ).isVideoActive
        }

        /**
         * Normalizes user-entered recovery codes for BOTH `VIDEO_10K` (`DCV-XXXXXX-YYYYYYYY`)
         * and `LIVESTREAM_50K` (`DCL-XXXXXX-ZZZZZZZZ`) matching 8-char (`40-bit`) unambiguous Base32
         * `^DC[VL][0-9]{6}[ABCDEFGHJKLMNPQRSTUVWXYZ23456789]{8}$`.
         */
        internal fun normalizeRecoveryCode(raw: String): String? {
            val cleaned = raw.trim()
                .uppercase(Locale.US)
                .replace('\u2013', '-')
                .replace('\u2014', '-')
                .replace('_', '-')
                .replace(Regex("\\s+"), "-")
                .replace(Regex("-+"), "-")
                .trim('-')

            if (cleaned.length < 17 || cleaned.length > 40) return null
            if (!cleaned.all { it in 'A'..'Z' || it in '0'..'9' || it == '-' }) return null

            val compact = cleaned.replace("-", "")
            val match = COMPACT_RECOVERY_REGEX.matchEntire(compact) ?: return null
            return ApkVipContract.normalizeRecoveryCodeOrNull(
                "${match.groupValues[1]}-${match.groupValues[2]}-${match.groupValues[3]}"
            )
        }

        internal fun parseAndVerifyServerResponse(
            rawJson: String,
            expectedDeviceIdHash: String,
            publicSpkiBase64: String = ApkVipContract.ECDSA_P256_PUBLIC_SPKI_B64,
            requestedQrTier: ApkVipTier? = null
        ): VerifiedServerResponse {
            val root = SimpleJson.parseObject(rawJson)
                ?: throw ApkVipException("Phản hồi máy chủ không đúng định dạng JSON.")

            val explicitOk = root["ok"] as? Boolean
            if (explicitOk == false) {
                val errMsg = (root["error"] as? String) ?: (root["message"] as? String)
                throw ApkVipException(mapHttpErrorToVietnamese(400, errMsg))
            }

            @Suppress("UNCHECKED_CAST")
            val leaseObj = root["lease"] as? Map<String, Any?>

            @Suppress("UNCHECKED_CAST")
            val tiersObj = root["tiers"] as? Map<String, Any?>

            @Suppress("UNCHECKED_CAST")
            val videoTierObj = tiersObj?.get("video") as? Map<String, Any?>

            @Suppress("UNCHECKED_CAST")
            val liveTierObj = tiersObj?.get("live") as? Map<String, Any?>

            val respDeviceHash = optStringFirst(root, leaseObj, "deviceIdHash")
            if (respDeviceHash.isNotEmpty() && respDeviceHash != expectedDeviceIdHash) {
                throw SecurityException("Mã định danh thiết bị từ máy chủ không khớp.")
            }

            val payCode = optStringFirst(root, leaseObj, "payCode", "transferCode")
                .ifEmpty { optStringFirst(videoTierObj ?: emptyMap(), null, "payCode", "transferCode") }
            val livePayCode = optStringFirst(root, leaseObj, "livePayCode", "liveTransferCode")
                .ifEmpty { optStringFirst(liveTierObj ?: emptyMap(), null, "payCode", "livePayCode") }

            if (payCode.isBlank() && livePayCode.isBlank()) {
                throw ApkVipException("Máy chủ chưa cấp mã thanh toán cho thiết bị này.")
            }

            val recoveryCode = optStringFirst(root, leaseObj, "recoveryCode", "backupCode")
                .ifEmpty { optStringFirst(videoTierObj ?: emptyMap(), null, "recoveryCode", "backupCode") }
            val liveRecoveryCode = optStringFirst(root, leaseObj, "liveRecoveryCode", "liveBackupCode")
                .ifEmpty { optStringFirst(liveTierObj ?: emptyMap(), null, "recoveryCode", "liveRecoveryCode") }

            val vipUntilMs = optLongFirst(root, leaseObj, "vipUntilMs", "vipUntil").coerceAtLeast(0L)
            val liveVipUntilMs = optLongFirst(root, leaseObj, "liveVipUntilMs", "liveVipUntil").coerceAtLeast(0L)
            val serverNowMs = optLongFirst(root, leaseObj, "serverNowMs", "serverNow").coerceAtLeast(0L)
            val leaseExpMs = optLongFirst(root, leaseObj, "leaseExpMs", "leaseExp", "leaseExpiresAtMs")
                .coerceAtLeast(0L)

            val rawLeaseVersion = optStringFirst(root, leaseObj, "leaseVersion", "version")
            val leaseSigDerB64 = optStringFirst(
                root,
                leaseObj,
                "leaseSigDerB64",
                "leaseSig",
                "sigDerBase64",
                "sigDerB64",
                "leaseSignature",
                "signature"
            )
            val claimedIsVip = (root["isVip"] as? Boolean) ?: (leaseObj?.get("isVip") as? Boolean) ?: false
            val claimedIsLiveVip = (root["isLiveVip"] as? Boolean)
                ?: (leaseObj?.get("isLiveVip") as? Boolean)
                ?: false

            val verifiedLeaseVersion: String
            val hasVerifiedSignature = if (leaseSigDerB64.isNotBlank()) {
                if (serverNowMs <= 0L || leaseExpMs <= 0L) {
                    throw SecurityException("Thông tin thời hạn chữ ký VIP không hợp lệ.")
                }
                val explicitV1 = rawLeaseVersion == ApkVipContract.LEASE_VERSION_PREFIX ||
                    rawLeaseVersion.equals("v1", ignoreCase = true)
                val explicitV2 = rawLeaseVersion == ApkVipContract.LEASE_VERSION_PREFIX_V2 ||
                    rawLeaseVersion.equals("v2", ignoreCase = true)

                val canonicalV2 = ApkVipContract.buildCanonicalLeaseMessageV2(
                    deviceIdHash = expectedDeviceIdHash,
                    payCode = payCode,
                    vipUntilMs = vipUntilMs,
                    livePayCode = livePayCode,
                    liveVipUntilMs = liveVipUntilMs,
                    serverNowMs = serverNowMs,
                    leaseExpMs = leaseExpMs
                )
                val v2Matched = !explicitV1 && verifyLeaseSignature(canonicalV2, leaseSigDerB64, publicSpkiBase64)

                if (v2Matched) {
                    verifiedLeaseVersion = ApkVipContract.LEASE_VERSION_PREFIX_V2
                } else if (!explicitV2) {
                    if (liveVipUntilMs > 0L || claimedIsLiveVip) {
                        throw SecurityException("Gói Livestream VIP yêu cầu chữ ký bảo mật ECDSA v2.")
                    }
                    if (payCode.isBlank()) {
                        throw SecurityException("Thiếu mã thanh toán trong chữ ký VIP v1.")
                    }
                    val canonicalV1 = ApkVipContract.buildCanonicalLeaseMessage(
                        deviceIdHash = expectedDeviceIdHash,
                        payCode = payCode,
                        vipUntilMs = vipUntilMs,
                        serverNowMs = serverNowMs,
                        leaseExpMs = leaseExpMs
                    )
                    if (!verifyLeaseSignature(canonicalV1, leaseSigDerB64, publicSpkiBase64)) {
                        throw SecurityException("Chữ ký bảo mật VIP không hợp lệ.")
                    }
                    verifiedLeaseVersion = ApkVipContract.LEASE_VERSION_PREFIX
                } else {
                    throw SecurityException("Chữ ký bảo mật VIP v2 không hợp lệ.")
                }
                true
            } else {
                if (vipUntilMs > 0L || liveVipUntilMs > 0L || claimedIsVip || claimedIsLiveVip) {
                    throw SecurityException("Thiếu chữ ký bảo mật ECDSA cho gói VIP.")
                }
                verifiedLeaseVersion = ""
                false
            }

            val priceVnd = optLongFirst(root, leaseObj, "priceVnd", "amountVnd")
                .toInt()
                .takeIf { it > 0 } ?: ApkVipContract.VIP_PRICE_VND

            val livePriceVnd = optLongFirst(root, leaseObj, "livePriceVnd", "liveAmountVnd")
                .toInt()
                .takeIf { it > 0 }
                ?: optLongFirst(liveTierObj ?: emptyMap(), null, "priceVnd", "amountVnd")
                    .toInt()
                    .takeIf { it > 0 }
                ?: ApkVipContract.LIVE_VIP_PRICE_VND

            @Suppress("UNCHECKED_CAST")
            val bankMap = (root["bankInfo"] as? Map<String, Any?>)
                ?: (root["vietQr"] as? Map<String, Any?>)
                ?: (root["bank"] as? Map<String, Any?>)
                ?: (videoTierObj?.get("bankInfo") as? Map<String, Any?>)
                ?: (videoTierObj?.get("bank") as? Map<String, Any?>)

            @Suppress("UNCHECKED_CAST")
            val liveBankMap = (root["liveBankInfo"] as? Map<String, Any?>)
                ?: (root["liveVietQr"] as? Map<String, Any?>)
                ?: (root["liveBank"] as? Map<String, Any?>)
                ?: (liveTierObj?.get("bankInfo") as? Map<String, Any?>)
                ?: (liveTierObj?.get("bank") as? Map<String, Any?>)

            val bankInfo = parseBankInfoMap(bankMap, payCode, priceVnd)
            val liveBankInfo = parseBankInfoMap(liveBankMap, livePayCode, livePriceVnd)

            val rawQrB64 = cleanInlineQrBase64(
                optStringFirst(root, videoTierObj, "qrPngBase64", "qrPngB64", "qrBase64")
            )
            val rawLiveQrB64 = cleanInlineQrBase64(
                optStringFirst(root, liveTierObj, "liveQrPngBase64", "liveQrPngB64", "liveQrBase64")
                    .ifEmpty { optStringFirst(liveTierObj ?: emptyMap(), null, "qrPngBase64", "qrPngB64") }
            )

            val respQrTierKey = optStringFirst(root, null, "qrTier").lowercase(Locale.US)
            val genericQrIsForLive = rawLiveQrB64.isEmpty() &&
                rawQrB64.isNotEmpty() &&
                (respQrTierKey == ApkVipTier.LIVESTREAM_50K.wireKey ||
                    (respQrTierKey.isEmpty() && requestedQrTier == ApkVipTier.LIVESTREAM_50K && bankInfo == null && liveBankInfo != null))

            val decodedPrimaryQr = if (rawQrB64.isNotEmpty()) {
                decodeBase64Flexible(rawQrB64)?.takeIf { it.isNotEmpty() && it.size <= MAX_QR_IMAGE_BYTES }
            } else {
                null
            }
            val decodedLiveQr = if (rawLiveQrB64.isNotEmpty()) {
                decodeBase64Flexible(rawLiveQrB64)?.takeIf { it.isNotEmpty() && it.size <= MAX_QR_IMAGE_BYTES }
            } else {
                null
            }

            val videoQrBytes = if (genericQrIsForLive) null else decodedPrimaryQr
            val liveQrBytes = decodedLiveQr ?: if (genericQrIsForLive) decodedPrimaryQr else null

            return VerifiedServerResponse(
                hasVerifiedSignature = hasVerifiedSignature,
                leaseVersion = verifiedLeaseVersion,
                payCode = payCode,
                recoveryCode = recoveryCode,
                vipUntilMs = vipUntilMs,
                priceVnd = priceVnd,
                bankInfo = bankInfo,
                qrPngBytes = videoQrBytes,
                livePayCode = livePayCode,
                liveRecoveryCode = liveRecoveryCode,
                liveVipUntilMs = liveVipUntilMs,
                livePriceVnd = livePriceVnd,
                liveBankInfo = liveBankInfo,
                liveQrPngBytes = liveQrBytes,
                serverNowMs = serverNowMs,
                leaseExpMs = leaseExpMs,
                leaseSigDerB64 = leaseSigDerB64
            )
        }

        private fun cleanInlineQrBase64(raw: String): String {
            return raw
                .removePrefix("data:image/png;base64,")
                .removePrefix("data:image/jpeg;base64,")
                .removePrefix("data:image/webp;base64,")
                .trim()
        }

        private fun parseBankInfoMap(
            bankMap: Map<String, Any?>?,
            fallbackPayCode: String,
            fallbackAmountVnd: Int
        ): ApkVipBankInfo? {
            if (bankMap == null) return null
            val bankId = optStringFirst(bankMap, null, "bankId", "bin")
            val bankName = optStringFirst(bankMap, null, "bankName", "shortName", "bank")
                .ifEmpty { bankId }
            val accountNo = optStringFirst(bankMap, null, "accountNo", "accountNumber", "stk")
            val accountName = optStringFirst(bankMap, null, "accountName", "ownerName")
            val transferContent = optStringFirst(bankMap, null, "transferContent", "memo", "addInfo")
                .ifEmpty { fallbackPayCode }
            val qrUrl = optStringFirst(bankMap, null, "qrUrl", "qrImageUrl")
            val amountVnd = optLongFirst(bankMap, null, "amountVnd", "priceVnd", "amount")
                .toInt()
                .takeIf { it > 0 } ?: fallbackAmountVnd

            return if (accountNo.isNotEmpty() || bankId.isNotEmpty() || bankName.isNotEmpty() || qrUrl.isNotEmpty()) {
                ApkVipBankInfo(
                    bankId = bankId,
                    bankName = bankName,
                    accountNo = accountNo,
                    accountName = accountName,
                    transferContent = transferContent,
                    qrUrl = qrUrl,
                    amountVnd = amountVnd
                )
            } else {
                null
            }
        }

        internal fun mapHttpErrorToVietnamese(
            statusCode: Int,
            rawServerError: String?,
            isRecover: Boolean = false
        ): String {
            val clean = rawServerError?.trim().orEmpty()
            val lower = clean.lowercase(Locale.US)

            if (clean.isNotEmpty()) {
                when {
                    lower.contains("rate") || lower.contains("too_many") || lower.contains("quá nhanh") ->
                        return "Bạn thao tác quá nhiều lần. Vui lòng đợi ít phút rồi thử lại."
                    lower.contains("not_found") || lower.contains("invalid_recovery") || lower.contains("không tồn tại") ->
                        return "Mã khôi phục không đúng hoặc không tồn tại."
                    lower.contains("expired") || lower.contains("hết hạn") ->
                        return "Mã khôi phục này chưa có gói VIP hoặc đã hết hạn."
                    lower.contains("limit") && isRecover ->
                        return "Mã khôi phục đã vượt giới hạn số lần chuyển thiết bị."
                    lower.contains("device_token") || lower.contains("forbidden") || lower.contains("unauthorized") ->
                        return if (isRecover) {
                            "Không thể khôi phục mã VIP này. Vui lòng kiểm tra lại mã khôi phục."
                        } else {
                            "Xác thực thiết bị bị từ chối. Vui lòng thử lại."
                        }
                }
                if (clean.length in 4..180 && containsVietnameseOrSpaces(clean) && !clean.startsWith("<")) {
                    return clean
                }
            }

            return when (statusCode) {
                400 -> if (isRecover) {
                    "Mã khôi phục không hợp lệ. Vui lòng kiểm tra lại (VD: ${ApkVipContract.RECOVERY_CODE_EXAMPLE_VIDEO} hoặc ${ApkVipContract.RECOVERY_CODE_EXAMPLE_LIVE})."
                } else {
                    "Yêu cầu không hợp lệ (HTTP 400)."
                }
                401, 403 -> if (isRecover) {
                    "Mã khôi phục không đúng hoặc đã bị khoá tạm thời."
                } else {
                    "Thiết bị bị từ chối xác thực (HTTP $statusCode)."
                }
                404 -> if (isRecover) {
                    "Không tìm thấy mã khôi phục này trên hệ thống."
                } else {
                    "Dịch vụ VIP tạm thời chưa sẵn sàng (HTTP 404)."
                }
                429 -> "Bạn thao tác quá nhanh. Vui lòng đợi 1–2 phút rồi thử lại."
                in 500..599 -> "Máy chủ thanh toán đang bận (HTTP $statusCode). Vui lòng thử lại sau giây lát."
                else -> "Không kết nối được máy chủ VIP. Vui lòng kiểm tra mạng Internet."
            }
        }

        private fun containsVietnameseOrSpaces(text: String): Boolean {
            return text.contains(' ') && !text.contains('{') && !text.contains('}')
        }

        private fun extractServerError(rawBody: String): String? {
            val parsed = SimpleJson.parseObject(rawBody) ?: return null
            return ((parsed["error"] as? String) ?: (parsed["message"] as? String))?.trim()
        }

        private fun toFriendlyException(err: Throwable): Throwable {
            return when (err) {
                is ApkVipException -> err
                is SecurityException -> ApkVipException(
                    err.message ?: "Xác thực chữ ký bảo mật VIP thất bại.",
                    0,
                    err
                )
                else -> ApkVipException(
                    "Không kết nối được máy chủ. Vui lòng kiểm tra mạng Internet và thử lại.",
                    0,
                    err
                )
            }
        }

        private fun optStringFirst(
            primary: Map<String, Any?>,
            secondary: Map<String, Any?>?,
            vararg keys: String
        ): String {
            for (k in keys) {
                val v1 = (primary[k] as? String)?.trim()
                if (!v1.isNullOrEmpty()) return v1
                val v2 = (secondary?.get(k) as? String)?.trim()
                if (!v2.isNullOrEmpty()) return v2
            }
            return ""
        }

        private fun optLongFirst(
            primary: Map<String, Any?>,
            secondary: Map<String, Any?>?,
            vararg keys: String
        ): Long {
            for (k in keys) {
                val n1 = toLongOrNull(primary[k])
                if (n1 != null) return n1
                val n2 = toLongOrNull(secondary?.get(k))
                if (n2 != null) return n2
            }
            return 0L
        }

        private fun toLongOrNull(v: Any?): Long? {
            return when (v) {
                is Long -> v
                is Int -> v.toLong()
                is Number -> v.toDouble().takeIf { it.isFinite() }?.toLong()
                is String -> v.trim().toLongOrNull()
                else -> null
            }
        }

        internal fun isTrustedQrHttpsUrl(rawUrl: String): Boolean {
            return isTrustedHttpsUrlForHosts(
                rawUrl = rawUrl,
                allowedHosts = setOf("duckchess.chesstutor.workers.dev", "img.vietqr.io")
            )
        }

        internal fun isTrustedApiHttpsUrl(rawUrl: String): Boolean {
            return isTrustedHttpsUrlForHosts(
                rawUrl = rawUrl,
                allowedHosts = setOf("duckchess.chesstutor.workers.dev")
            )
        }

        private fun isTrustedHttpsUrlForHosts(
            rawUrl: String,
            allowedHosts: Set<String>
        ): Boolean {
            if (rawUrl.isBlank() || rawUrl.length > 1024) return false
            return try {
                val uri = URI(rawUrl)
                val scheme = uri.scheme?.lowercase(Locale.US)
                val host = uri.host?.lowercase(Locale.US) ?: return false
                val rawAuthority = uri.rawAuthority ?: return false
                scheme == "https" &&
                    uri.userInfo == null &&
                    !rawAuthority.endsWith(":") &&
                    (uri.port == -1 || uri.port == 443) &&
                    host in allowedHosts
            } catch (_: Throwable) {
                false
            }
        }

        internal fun isValidImageBytes(bytes: ByteArray): Boolean {
            if (bytes.size < 16 || bytes.size > MAX_QR_IMAGE_BYTES) return false
            // PNG magic: 89 50 4E 47
            val isPng = bytes[0] == 0x89.toByte() &&
                bytes[1] == 0x50.toByte() &&
                bytes[2] == 0x4E.toByte() &&
                bytes[3] == 0x47.toByte()
            // JPEG magic: FF D8 FF
            val isJpeg = bytes[0] == 0xFF.toByte() &&
                bytes[1] == 0xD8.toByte() &&
                bytes[2] == 0xFF.toByte()
            // WebP magic: RIFF....WEBP
            val isWebp = bytes[0] == 'R'.code.toByte() &&
                bytes[1] == 'I'.code.toByte() &&
                bytes[2] == 'F'.code.toByte() &&
                bytes[3] == 'F'.code.toByte() &&
                bytes[8] == 'W'.code.toByte() &&
                bytes[9] == 'E'.code.toByte() &&
                bytes[10] == 'B'.code.toByte() &&
                bytes[11] == 'P'.code.toByte()
            return isPng || isJpeg || isWebp
        }

        private fun configureHttpsConnection(conn: HttpsURLConnection) {
            conn.instanceFollowRedirects = false
            conn.hostnameVerifier = HttpsURLConnection.getDefaultHostnameVerifier()
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                val baseFactory = conn.sslSocketFactory
                    ?: (SSLSocketFactory.getDefault() as SSLSocketFactory)
                conn.sslSocketFactory = Tls12OnlySocketFactory(baseFactory)
            }
            conn.connectTimeout = CONNECT_TIMEOUT_MS
            conn.readTimeout = READ_TIMEOUT_MS
            conn.useCaches = false
            conn.setRequestProperty("User-Agent", "duckchess-android/2.6")
        }

        private fun executeJsonPost(endpointUrl: String, jsonPayload: String): HttpTextResponse {
            if (!isTrustedApiHttpsUrl(endpointUrl)) {
                throw SecurityException("Địa chỉ máy chủ VIP không hợp lệ.")
            }
            var conn: HttpsURLConnection? = null
            try {
                conn = (URL(endpointUrl).openConnection() as HttpsURLConnection).apply {
                    configureHttpsConnection(this)
                    requestMethod = "POST"
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    setRequestProperty("Accept", "application/json")
                }
                val bodyBytes = jsonPayload.toByteArray(Charsets.UTF_8)
                conn.setFixedLengthStreamingMode(bodyBytes.size)
                conn.outputStream.use { out ->
                    out.write(bodyBytes)
                    out.flush()
                }
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val respText = stream?.use { readBoundedBytes(it, MAX_JSON_RESPONSE_BYTES) }
                    ?.toString(Charsets.UTF_8)
                    .orEmpty()
                return HttpTextResponse(code, respText)
            } finally {
                try {
                    conn?.disconnect()
                } catch (_: Throwable) {
                }
            }
        }

        private fun executeBoundedImageGet(imageUrl: String): ByteArray? {
            if (!isTrustedQrHttpsUrl(imageUrl)) return null
            var conn: HttpsURLConnection? = null
            try {
                conn = (URL(imageUrl).openConnection() as HttpsURLConnection).apply {
                    configureHttpsConnection(this)
                    requestMethod = "GET"
                    setRequestProperty("Accept", "image/png,image/*;q=0.8")
                }
                if (conn.responseCode != HttpsURLConnection.HTTP_OK) return null
                if (conn.contentLengthLong > MAX_QR_IMAGE_BYTES) return null
                return conn.inputStream.use { readBoundedBytes(it, MAX_QR_IMAGE_BYTES) }
            } finally {
                try {
                    conn?.disconnect()
                } catch (_: Throwable) {
                }
            }
        }

        private fun readBoundedBytes(stream: InputStream, maxBytes: Int): ByteArray? {
            val out = ByteArrayOutputStream(minOf(maxBytes, 16 * 1024))
            val buffer = ByteArray(8192)
            var total = 0
            while (true) {
                val read = stream.read(buffer)
                if (read < 0) break
                total += read
                if (total > maxBytes) return null
                out.write(buffer, 0, read)
            }
            return out.toByteArray()
        }
    }
}
