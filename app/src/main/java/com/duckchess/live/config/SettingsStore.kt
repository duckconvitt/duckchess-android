package com.duckchess.live.config

import android.content.Context
import android.content.SharedPreferences
import com.duckchess.live.model.LiveSettings
import com.duckchess.live.model.LiveStateRepository
import com.duckchess.live.security.UrlSecurityValidator
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

interface SettingsListener {
    fun onSettingsChanged(settings: LiveSettings)
}

class SettingsStore internal constructor(private val prefs: SharedPreferences) {
    private constructor(context: Context) : this(
        context.applicationContext.getSharedPreferences("duckchess_live_prefs", Context.MODE_PRIVATE)
    )

    private val listeners = CopyOnWriteArrayList<SettingsListener>()

    @Volatile
    var settings: LiveSettings = load()
        private set

    @Volatile
    var pendingOAuthCookiePurge: Boolean = prefs.getBoolean(KEY_PENDING_OAUTH_COOKIE_PURGE, false)
        private set

    private fun load(): LiveSettings {
        val rawElo = prefs.getInt(KEY_ELO, 3200).coerceIn(1320, 3200)
        val rawStoredUrl = prefs.getString(KEY_IN_APP_URL, DEFAULT_IN_APP_URL)
        val safeUrl = UrlSecurityValidator.sanitizeUserChessUrl(rawStoredUrl)?.persistedSafeUrl
            ?: DEFAULT_IN_APP_URL
        return LiveSettings(
            elo = if (rawElo >= 3200) null else rawElo.coerceIn(1320, 3190),
            movetimeMs = prefs.getInt(KEY_MOVETIME_MS, 400).coerceIn(100, 30_000),
            moveCount = prefs.getInt(KEY_MOVE_COUNT, 3).coerceIn(1, 4),
            whiteOpeningKey = prefs.getString(KEY_WHITE_OPENING, "") ?: "",
            blackOpeningKey = prefs.getString(KEY_BLACK_OPENING, "") ?: "",
            arrowOpacityPercent = prefs.getInt(KEY_ARROW_OPACITY, 88).coerceIn(20, 100),
            showOverlayArrows = prefs.getBoolean(KEY_SHOW_ARROWS, true),
            showOverlayEvalBar = prefs.getBoolean(KEY_SHOW_EVAL_BAR, true),
            showOverlayPremove = prefs.getBoolean(KEY_SHOW_PREMOVE, true),
            soundEnabled = prefs.getBoolean(KEY_SOUND_ENABLED, true),
            inAppChessUrl = safeUrl
        )
    }

    fun update(transform: (LiveSettings) -> LiveSettings): LiveSettings {
        val rawNext = transform(settings)
        val safePersistedUrl = UrlSecurityValidator.sanitizeUserChessUrl(rawNext.inAppChessUrl)?.persistedSafeUrl
            ?: DEFAULT_IN_APP_URL
        val next = rawNext.copy(inAppChessUrl = safePersistedUrl)
        settings = next
        prefs.edit()
            .putInt(KEY_ELO, next.elo ?: 3200)
            .putInt(KEY_MOVETIME_MS, next.movetimeMs)
            .putInt(KEY_MOVE_COUNT, next.moveCount)
            .putString(KEY_WHITE_OPENING, next.whiteOpeningKey)
            .putString(KEY_BLACK_OPENING, next.blackOpeningKey)
            .putInt(KEY_ARROW_OPACITY, next.arrowOpacityPercent)
            .putBoolean(KEY_SHOW_ARROWS, next.showOverlayArrows)
            .putBoolean(KEY_SHOW_EVAL_BAR, next.showOverlayEvalBar)
            .putBoolean(KEY_SHOW_PREMOVE, next.showOverlayPremove)
            .putBoolean(KEY_SOUND_ENABLED, next.soundEnabled)
            .putString(KEY_IN_APP_URL, safePersistedUrl)
            .apply()
        for (l in listeners) {
            l.onSettingsChanged(next)
        }
        return next
    }

    fun getSolvedPuzzleIds(): Set<String> {
        val stored = prefs.getStringSet(KEY_TACTICS_SOLVED_IDS, emptySet()) ?: emptySet()
        return stored.toSet()
    }

    @Synchronized
    fun markPuzzleSolved(puzzleId: String): Set<String> {
        if (puzzleId.isBlank()) return getSolvedPuzzleIds()
        val updated = HashSet(getSolvedPuzzleIds())
        if (updated.add(puzzleId)) {
            prefs.edit().putStringSet(KEY_TACTICS_SOLVED_IDS, updated).apply()
        }
        return updated
    }

    fun addListener(listener: SettingsListener) {
        listeners.addIfAbsent(listener)
        listener.onSettingsChanged(settings)
    }

    fun removeListener(listener: SettingsListener) {
        listeners.remove(listener)
    }

    fun isPendingOAuthCookiePurge(): Boolean {
        return pendingOAuthCookiePurge || prefs.getBoolean(KEY_PENDING_OAUTH_COOKIE_PURGE, false)
    }

    fun getPendingOAuthHosts(): Set<String> {
        val stored = prefs.getStringSet(KEY_PENDING_OAUTH_HOSTS, emptySet()) ?: emptySet()
        return stored.toSet()
    }

    @Synchronized
    fun markPendingOAuthCookiePurge(triggerUrlOrHost: String? = null) {
        val extractedHosts = UrlSecurityValidator.extractExternalOAuthHosts(triggerUrlOrHost)
        val existingHosts = getPendingOAuthHosts()
        val mergedHosts = if (extractedHosts.isEmpty()) {
            existingHosts
        } else {
            (existingHosts + extractedHosts).take(MAX_STORED_OAUTH_HOSTS).toSet()
        }
        val persistedFlag = prefs.getBoolean(KEY_PENDING_OAUTH_COOKIE_PURGE, false)
        val flagChanged = !pendingOAuthCookiePurge || !persistedFlag
        val hostsChanged = mergedHosts != existingHosts
        pendingOAuthCookiePurge = true
        if (flagChanged || hostsChanged) {
            val editor = prefs.edit()
                .putBoolean(KEY_PENDING_OAUTH_COOKIE_PURGE, true)
            if (mergedHosts.isNotEmpty()) {
                editor.putStringSet(KEY_PENDING_OAUTH_HOSTS, HashSet(mergedHosts))
            }
            // Synchronous commit on state transition ensures sudden process kill during 2FA switch preserves flag
            editor.commit()
        }
    }

    @Synchronized
    fun clearPendingOAuthCookiePurge() {
        val hadFlag = pendingOAuthCookiePurge || prefs.getBoolean(KEY_PENDING_OAUTH_COOKIE_PURGE, false)
        val hadHosts = !prefs.getStringSet(KEY_PENDING_OAUTH_HOSTS, null).isNullOrEmpty()
        pendingOAuthCookiePurge = false
        if (hadFlag || hadHosts) {
            prefs.edit()
                .putBoolean(KEY_PENDING_OAUTH_COOKIE_PURGE, false)
                .remove(KEY_PENDING_OAUTH_HOSTS)
                .commit()
        }
    }

    companion object {
        private const val KEY_ELO = "analysis_elo"
        private const val KEY_MOVETIME_MS = "analysis_movetime_ms"
        private const val KEY_MOVE_COUNT = "display_move_count"
        private const val KEY_WHITE_OPENING = "opening_white"
        private const val KEY_BLACK_OPENING = "opening_black"
        private const val KEY_ARROW_OPACITY = "display_arrow_opacity"
        private const val KEY_SHOW_ARROWS = "display_show_arrows"
        private const val KEY_SHOW_EVAL_BAR = "display_show_eval_bar"
        private const val KEY_SHOW_PREMOVE = "display_show_premove"
        private const val KEY_SOUND_ENABLED = "app_sound_enabled"
        private const val KEY_TACTICS_SOLVED_IDS = "tactics_solved_ids"
        private const val KEY_IN_APP_URL = "in_app_chess_url"
        private const val KEY_PENDING_OAUTH_COOKIE_PURGE = "pending_oauth_cookie_purge"
        private const val KEY_PENDING_OAUTH_HOSTS = "pending_oauth_hosts"
        private const val MAX_STORED_OAUTH_HOSTS = 24
        private const val DEFAULT_IN_APP_URL = "https://www.chess.com/play/online"
        const val THEME_BANK_FILENAME = "theme_bank_v1.json"

        fun clearLearnedThemesOnDisk(context: Context) {
            try {
                File(context.applicationContext.filesDir, THEME_BANK_FILENAME).delete()
            } catch (_: Throwable) {
            }
            LiveStateRepository.notifyThemesCleared()
        }

        @Volatile
        private var instance: SettingsStore? = null

        fun get(context: Context): SettingsStore {
            return instance ?: synchronized(this) {
                instance ?: SettingsStore(context).also { instance = it }
            }
        }
    }
}
