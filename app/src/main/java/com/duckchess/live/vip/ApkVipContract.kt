package com.duckchess.live.vip

import android.os.Build

enum class ApkVipTier(
    val wireKey: String,
    val priceVnd: Int,
    val memoPrefix: String,
    val minRecommendedSdk: Int
) {
    VIDEO_10K(
        wireKey = "video",
        priceVnd = ApkVipContract.VIP_PRICE_VND,
        memoPrefix = "DCV",
        minRecommendedSdk = 24
    ),
    LIVESTREAM_50K(
        wireKey = "live",
        priceVnd = ApkVipContract.LIVE_VIP_PRICE_VND,
        memoPrefix = "DCL",
        minRecommendedSdk = 34 // Android 14+ (UPSIDE_DOWN_CAKE)
    );
}

/**
 * Shared immutable wire & cryptographic contract between Android APK (`com.duckchess.live`)
 * and Cloudflare Worker (`apkVipService.mjs`) for Dual-Tier Zero-Login Subscriptions:
 * - `VIDEO_10K` (`10.000đ / 30 ngày`, prefix `DCV\d{6}`): Quay Video Sạch Ẩn Tool
 * - `LIVESTREAM_50K` (`50.000đ / 30 ngày`, prefix `DCL\d{6}`): Chế Độ Livestream Ẩn Tool (Yêu cầu Android 14+)
 */
object ApkVipContract {
    const val WORKER_BASE_URL = "https://duckchess.chesstutor.workers.dev"
    const val INIT_ENDPOINT = "$WORKER_BASE_URL/api/ext/apk-vip/init"
    const val RECOVER_ENDPOINT = "$WORKER_BASE_URL/api/ext/apk-vip/recover"
    const val QR_ENDPOINT_PREFIX = "$WORKER_BASE_URL/api/ext/apk-vip/qr.png?code="

    const val VIP_PRICE_VND = 10_000
    const val LIVE_VIP_PRICE_VND = 50_000
    const val VIP_DAYS_PER_UNIT = 30
    const val MIN_LIVESTREAM_ANDROID_SDK = 34 // Android 14

    const val LEASE_VERSION_PREFIX = "dc-apk-vip-v1"
    const val LEASE_VERSION_PREFIX_V2 = "dc-apk-vip-v2"

    const val RECOVERY_CODE_SUFFIX_LENGTH = 8
    const val RECOVERY_CODE_EXAMPLE_VIDEO = "DCV-123456-ABCD2345"
    const val RECOVERY_CODE_EXAMPLE_LIVE = "DCL-123456-ABCD2345"
    val RECOVERY_CODE_NORMALIZED_REGEX = Regex("^(DC[VL])(\\d{6})([A-Z2-9]{8})$")

    fun normalizeRecoveryCodeOrNull(rawInput: String?): String? {
        if (rawInput.isNullOrBlank()) return null
        val compact = rawInput.trim().replace(Regex("[\\s-]+"), "").uppercase()
        val match = RECOVERY_CODE_NORMALIZED_REGEX.matchEntire(compact) ?: return null
        return "${match.groupValues[1]}-${match.groupValues[2]}-${match.groupValues[3]}"
    }

    /**
     * X.509 SPKI Base64 public key for ECDSA P-256 (`SHA256withECDSA` ASN.1 DER signature verification).
     * Private key exists ONLY in Cloudflare Worker secret `APK_VIP_ECDSA_PRIV_JWK`.
     */
    const val ECDSA_P256_PUBLIC_SPKI_B64 =
        "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEKnnHovzckxaMUUiD5H1AJdTjFIXIptoLu2saIB0Y7bfCp9hDFcBBSDxM1dM0yTnx1Fkvnr/ww3jn/9ssA1mWTA=="

    fun isDeviceAndroid14OrAbove(sdkInt: Int = Build.VERSION.SDK_INT): Boolean {
        return sdkInt >= MIN_LIVESTREAM_ANDROID_SDK
    }

    fun buildCanonicalLeaseMessage(
        deviceIdHash: String,
        payCode: String,
        vipUntilMs: Long,
        serverNowMs: Long,
        leaseExpMs: Long
    ): String {
        return "$LEASE_VERSION_PREFIX|$deviceIdHash|$payCode|$vipUntilMs|$serverNowMs|$leaseExpMs"
    }

    fun buildCanonicalLeaseMessageV2(
        deviceIdHash: String,
        payCode: String,
        vipUntilMs: Long,
        livePayCode: String,
        liveVipUntilMs: Long,
        serverNowMs: Long,
        leaseExpMs: Long
    ): String {
        return "$LEASE_VERSION_PREFIX_V2|$deviceIdHash|$payCode|$vipUntilMs|$livePayCode|$liveVipUntilMs|$serverNowMs|$leaseExpMs"
    }
}

data class ApkVipBankInfo(
    val bankId: String,
    val bankName: String,
    val accountNo: String,
    val accountName: String,
    val transferContent: String,
    val qrUrl: String,
    val amountVnd: Int = ApkVipContract.VIP_PRICE_VND
)

data class ApkVipState(
    val isVip: Boolean = false,
    val vipUntilMs: Long = 0L,
    val payCode: String = "",
    val recoveryCode: String = "",
    val priceVnd: Int = ApkVipContract.VIP_PRICE_VND,
    val bankInfo: ApkVipBankInfo? = null,
    val qrPngBytes: ByteArray? = null,
    val isLiveVip: Boolean = false,
    val liveVipUntilMs: Long = 0L,
    val livePayCode: String = "",
    val liveRecoveryCode: String = "",
    val livePriceVnd: Int = ApkVipContract.LIVE_VIP_PRICE_VND,
    val liveBankInfo: ApkVipBankInfo? = null,
    val liveQrPngBytes: ByteArray? = null,
    val lastSyncedServerMs: Long = 0L
) {
    fun isTierActive(tier: ApkVipTier): Boolean = when (tier) {
        ApkVipTier.VIDEO_10K -> isVip
        ApkVipTier.LIVESTREAM_50K -> isLiveVip
    }

    fun payCodeFor(tier: ApkVipTier): String = when (tier) {
        ApkVipTier.VIDEO_10K -> payCode
        ApkVipTier.LIVESTREAM_50K -> livePayCode
    }

    fun recoveryCodeFor(tier: ApkVipTier): String = when (tier) {
        ApkVipTier.VIDEO_10K -> recoveryCode
        ApkVipTier.LIVESTREAM_50K -> liveRecoveryCode
    }

    fun priceFor(tier: ApkVipTier): Int = when (tier) {
        ApkVipTier.VIDEO_10K -> priceVnd
        ApkVipTier.LIVESTREAM_50K -> livePriceVnd
    }

    fun bankInfoFor(tier: ApkVipTier): ApkVipBankInfo? = when (tier) {
        ApkVipTier.VIDEO_10K -> bankInfo
        ApkVipTier.LIVESTREAM_50K -> liveBankInfo
    }

    fun qrPngBytesFor(tier: ApkVipTier): ByteArray? = when (tier) {
        ApkVipTier.VIDEO_10K -> qrPngBytes
        ApkVipTier.LIVESTREAM_50K -> liveQrPngBytes
    }
}
