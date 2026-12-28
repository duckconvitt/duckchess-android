package com.duckchess.live.security

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewDatabase
import com.duckchess.live.config.SettingsStore

/**
 * Centralized, race-free WebView credential & session wipe routine callable from both
 * `InAppChessActivity` (with an active `WebView`) and `LiveMainActivity` (without an active `WebView`).
 *
 * Execution sequence prevents SPA `beforeunload` / in-flight XHRs from re-writing cookies or localStorage
 * AND waits for ServiceWorker / CacheStorage unregistration Promises to settle before navigating to `about:blank`:
 * 1. Stop active network loads, execute ServiceWorker + CacheStorage + Storage cleanup on active HTTPS origin,
 *    and allow 260ms for Chromium's async ServiceWorker/CacheStorage promises to settle before `about:blank`.
 * 2. Navigate to `about:blank`, then wipe `WebStorage` (localStorage / IndexedDB), `WebViewDatabase`
 *    (HTTP Auth & Form DB), HTTP disk cache, browsing history, form popups, and SSL session preferences.
 * 3. Reset persisted `inAppChessUrl` to the clean default Chess.com URL.
 * 4. Remove all cookies via `CookieManager.removeAllCookies` and wait for its async completion callback
 *    before flushing `CookieMonster` to disk and invoking `onComplete`.
 */
object WebSessionCleaner {

    private const val SW_SETTLE_DELAY_MS = 260L

    private const val SW_AND_CACHE_CLEANUP_JS =
        "(function(){try{" +
            "try{window.localStorage&&window.localStorage.clear();}catch(e){}" +
            "try{window.sessionStorage&&window.sessionStorage.clear();}catch(e){}" +
            "var tasks=[];" +
            "if(navigator.serviceWorker&&navigator.serviceWorker.getRegistrations){" +
            "tasks.push(navigator.serviceWorker.getRegistrations().then(function(rs){" +
            "return Promise.all(rs.map(function(r){return r.unregister();}));}));}" +
            "if(window.caches&&caches.keys){" +
            "tasks.push(caches.keys().then(function(ks){" +
            "return Promise.all(ks.map(function(k){return caches.delete(k);}));}));}" +
            "return Promise.all(tasks).then(function(){return true;});" +
            "}catch(e){return false;}})();"

    const val COOKIE_EXPIRE_DIRECTIVES = "Max-Age=0; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Secure"

    val OAUTH_COOKIE_SUBPATHS: List<String> = listOf(
        "/",
        "/signin",
        "/o",
        "/o/oauth2",
        "/accounts",
        "/auth",
        "/v3/signin"
    )

    data class OAuthPurgeTarget(
        val host: String,
        val origin: String,
        val domains: List<String>
    )

    data class CookiePurgeInstruction(
        val url: String,
        val setCookieHeader: String
    )

    interface CookieOperations {
        fun getCookie(url: String): String?
        fun setCookie(url: String, value: String)
        fun flush()
    }

    private object SystemCookieOperations : CookieOperations {
        override fun getCookie(url: String): String? = CookieManager.getInstance().getCookie(url)
        override fun setCookie(url: String, value: String) = CookieManager.getInstance().setCookie(url, value)
        override fun flush() = CookieManager.getInstance().flush()
    }

    private fun target(host: String, parentDomain: String): OAuthPurgeTarget =
        OAuthPurgeTarget(
            host = host,
            origin = "https://$host",
            domains = listOf(host, parentDomain).distinct()
        )

    private val DEFAULT_OAUTH_TARGETS: List<OAuthPurgeTarget> = listOf(
        target("accounts.google.com", ".google.com"),
        target("accounts.google.com.vn", ".google.com.vn"),
        target("accounts.google.vn", ".google.vn"),
        target("myaccount.google.com", ".google.com"),
        target("gds.google.com", ".google.com"),
        target("consent.google.com", ".google.com"),
        target("accounts.google.co.jp", ".google.co.jp"),
        target("accounts.google.co.kr", ".google.co.kr"),
        target("accounts.google.co.uk", ".google.co.uk"),
        target("accounts.google.co.in", ".google.co.in"),
        target("accounts.google.co.id", ".google.co.id"),
        target("accounts.google.co.th", ".google.co.th"),
        target("accounts.google.com.sg", ".google.com.sg"),
        target("accounts.google.com.tw", ".google.com.tw"),
        target("accounts.google.com.hk", ".google.com.hk"),
        target("accounts.google.com.au", ".google.com.au"),
        target("accounts.google.com.br", ".google.com.br"),
        target("accounts.google.de", ".google.de"),
        target("accounts.google.fr", ".google.fr"),
        target("accounts.youtube.com", ".youtube.com"),
        target("www.youtube.com", ".youtube.com"),
        target("appleid.apple.com", ".apple.com"),
        target("idmsa.apple.com", ".apple.com"),
        target("www.facebook.com", ".facebook.com"),
        target("m.facebook.com", ".facebook.com"),
        target("login.microsoftonline.com", ".microsoftonline.com"),
        target("login.live.com", ".live.com"),
        target("discord.com", ".discord.com"),
        target("id.twitch.tv", ".twitch.tv"),
        target("github.com", ".github.com")
    )

    /**
     * Merges built-in global/regional OAuth targets with any dynamically observed `accounts.google.<tld>`
     * or external OAuth provider hosts extracted from runtime URLs.
     */
    fun resolveOAuthPurgeTargets(extraUrlsOrHosts: Collection<String> = emptyList()): List<OAuthPurgeTarget> {
        val byHost = LinkedHashMap<String, OAuthPurgeTarget>(DEFAULT_OAUTH_TARGETS.size + 4)
        for (item in DEFAULT_OAUTH_TARGETS) {
            byHost[item.host] = item
        }
        for (raw in extraUrlsOrHosts) {
            val extractedHosts = UrlSecurityValidator.extractExternalOAuthHosts(raw)
            for (host in extractedHosts) {
                if (byHost.containsKey(host)) continue
                val parentDomain = when {
                    UrlSecurityValidator.isOfficialRegionalGoogleAccountsHost(host) ->
                        host.removePrefix("accounts") // e.g. "accounts.google.pl" -> ".google.pl"
                    host.count { it == '.' } >= 2 ->
                        "." + host.substringAfter('.')
                    else ->
                        ".$host"
                }
                byHost[host] = target(host, parentDomain)
            }
        }
        return byHost.values.toList()
    }

    fun parseCookieNames(cookieHeader: String?): Set<String> {
        if (cookieHeader.isNullOrBlank()) return emptySet()
        val names = linkedSetOf<String>()
        for (pair in cookieHeader.split(';')) {
            val eqIdx = pair.indexOf('=')
            val name = (if (eqIdx >= 0) pair.substring(0, eqIdx) else pair).trim()
            if (name.isNotEmpty()) {
                names.add(name)
            }
        }
        return names
    }

    /**
     * Builds full overwrite/expiration Set-Cookie headers across all OAuth sub-paths
     * (`"/"`, `"/signin"`, `"/o"`, `"/o/oauth2"`, `"/accounts"`, `"/auth"`, `"/v3/signin"`)
     * for both host-only cookies and domain-scoped cookies (`accounts.google.*`, `.google.*`, `.apple.com`, etc.).
     */
    fun buildCookieExpirationInstructions(
        target: OAuthPurgeTarget,
        cookieNames: Collection<String>
    ): List<CookiePurgeInstruction> {
        if (cookieNames.isEmpty()) return emptyList()
        val instructions = ArrayList<CookiePurgeInstruction>(
            cookieNames.size * OAUTH_COOKIE_SUBPATHS.size * (1 + target.domains.size)
        )
        for (rawName in cookieNames) {
            val name = rawName.trim()
            if (name.isEmpty()) continue
            for (subPath in OAUTH_COOKIE_SUBPATHS) {
                val url = "${target.origin}$subPath"
                // 1. Host-only cookie overwrite (also covers __Host-* and __Secure-* host-locked cookies)
                instructions.add(
                    CookiePurgeInstruction(
                        url = url,
                        setCookieHeader = "$name=; Path=$subPath; $COOKIE_EXPIRE_DIRECTIVES"
                    )
                )
                // 2. Explicit Domain= cookie overwrites (e.g. accounts.google.com.vn & .google.com.vn)
                for (domain in target.domains) {
                    instructions.add(
                        CookiePurgeInstruction(
                            url = url,
                            setCookieHeader = "$name=; Domain=$domain; Path=$subPath; $COOKIE_EXPIRE_DIRECTIVES"
                        )
                    )
                }
            }
        }
        return instructions
    }

    fun purgeExternalOAuthProviderCookiesOnly(triggerUrlOrHost: String?) {
        val extras = if (triggerUrlOrHost.isNullOrBlank()) emptyList() else listOf(triggerUrlOrHost)
        purgeExternalOAuthProviderCookiesOnly(extras, null)
    }

    /**
     * Immediately expires and flushes master third-party SSO / OAuth provider cookies
     * (`accounts.google.com`, `accounts.google.com.vn` / `accounts.google.<tld>`, `appleid.apple.com`,
     * `facebook.com`, `login.microsoftonline.com`, etc.) across all OAuth sub-paths!
     * Preserves 100% of first-party Chess.com / Lichess session cookies while preventing master
     * Google/Apple SSO cookies from lingering at rest in `app_webview/Default/Cookies`.
     */
    fun purgeExternalOAuthProviderCookiesOnly(
        extraUrlsOrHosts: Collection<String> = emptyList(),
        cookieOps: CookieOperations? = null
    ) {
        try {
            val ops = cookieOps ?: SystemCookieOperations
            val targets = resolveOAuthPurgeTargets(extraUrlsOrHosts)
            for (target in targets) {
                val discoveredNames = linkedSetOf<String>()
                for (subPath in OAUTH_COOKIE_SUBPATHS) {
                    val header = ops.getCookie("${target.origin}$subPath")
                    if (!header.isNullOrBlank()) {
                        discoveredNames.addAll(parseCookieNames(header))
                    }
                }
                if (discoveredNames.isEmpty()) continue
                val instructions = buildCookieExpirationInstructions(target, discoveredNames)
                for (inst in instructions) {
                    ops.setCookie(inst.url, inst.setCookieHeader)
                }
            }
            ops.flush()
        } catch (_: Throwable) {
        }
    }

    fun clearAllWebSessionData(
        context: Context,
        settingsStore: SettingsStore,
        activeWebView: WebView? = null,
        onBeforeNavigateBlank: (() -> Unit)? = null,
        onComplete: (() -> Unit)? = null
    ) {
        val mainHandler = Handler(Looper.getMainLooper())
        val runOnMain = Runnable {
            onBeforeNavigateBlank?.invoke()

            val finishNativeWipe = Runnable {
                if (activeWebView != null) {
                    try {
                        activeWebView.loadUrl("about:blank")
                    } catch (_: Throwable) {
                    }
                }

                // 2. Wipe DOM Storage (IndexedDB, localStorage)
                try {
                    WebStorage.getInstance().deleteAllData()
                } catch (_: Throwable) {
                }

                // 3. Wipe WebViewDatabase (HTTP Basic/Digest Auth credentials & persisted form data)
                try {
                    val db = WebViewDatabase.getInstance(context.applicationContext)
                    db.clearHttpAuthUsernamePassword()
                    @Suppress("DEPRECATION")
                    db.clearFormData()
                } catch (_: Throwable) {
                }

                // 4. Wipe HTTP disk cache, history, form autocomplete, and SSL session preferences
                if (activeWebView != null) {
                    try {
                        activeWebView.clearCache(true)
                        activeWebView.clearFormData()
                        activeWebView.clearHistory()
                        activeWebView.clearSslPreferences()
                    } catch (_: Throwable) {
                    }
                } else {
                    var tempWebView: WebView? = null
                    try {
                        tempWebView = WebView(context.applicationContext)
                        tempWebView.clearCache(true)
                        tempWebView.clearSslPreferences()
                    } catch (_: Throwable) {
                    } finally {
                        try {
                            tempWebView?.destroy()
                        } catch (_: Throwable) {
                        }
                    }
                }

                // 5. Reset persisted URL & pending OAuth purge state in SettingsStore to clean default
                try {
                    settingsStore.clearPendingOAuthCookiePurge()
                    settingsStore.update { it.copy(inAppChessUrl = UrlSecurityValidator.DEFAULT_SAFE_CHESS_URL) }
                } catch (_: Throwable) {
                }

                // 6. Remove all cookies asynchronously, flush to disk only AFTER completion, then notify caller
                try {
                    val cm = CookieManager.getInstance()
                    cm.removeAllCookies {
                        try {
                            cm.flush()
                        } catch (_: Throwable) {
                        }
                        activeWebView?.let { wv ->
                            try {
                                wv.clearHistory()
                            } catch (_: Throwable) {
                            }
                        }
                        onComplete?.invoke()
                    }
                } catch (_: Throwable) {
                    onComplete?.invoke()
                }
            }

            // 1. Kick off ServiceWorker + CacheStorage async cleanup while HTTPS origin is still mounted
            if (activeWebView != null) {
                var needsSwDelay = false
                try {
                    activeWebView.stopLoading()
                    val currentUrl = activeWebView.url.orEmpty()
                    if (currentUrl.startsWith("https://", ignoreCase = true)) {
                        needsSwDelay = true
                        activeWebView.evaluateJavascript(SW_AND_CACHE_CLEANUP_JS, null)
                    }
                } catch (_: Throwable) {
                    needsSwDelay = false
                }
                if (needsSwDelay) {
                    mainHandler.postDelayed(finishNativeWipe, SW_SETTLE_DELAY_MS)
                } else {
                    finishNativeWipe.run()
                }
            } else {
                finishNativeWipe.run()
            }
        }

        if (Looper.myLooper() == Looper.getMainLooper()) {
            runOnMain.run()
        } else {
            mainHandler.post(runOnMain)
        }
    }
}
