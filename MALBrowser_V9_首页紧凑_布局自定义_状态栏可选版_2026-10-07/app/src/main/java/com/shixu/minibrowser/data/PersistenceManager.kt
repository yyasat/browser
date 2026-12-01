package com.shixu.minibrowser.data

import android.content.Context
import android.net.Uri
import android.webkit.CookieManager
import android.webkit.WebView

/**
 * Persistence rules for 二改MAL.
 *
 * What is persisted, and where:
 * - Cookies / login sessions: CookieManager, flushed to disk on every page finish and on stop.
 * - LocalStorage, IndexedDB, Cache Storage, Service Workers: WebView profile directory
 *   (app_webview/). The page is also asked to mark its storage "persistent" via
 *   navigator.storage.persist(), so the engine does not evict it under storage pressure.
 * - Home websites, categories, shortcuts: SQLite (BrowserDatabase).
 * - Per-site whole-page zoom level (CSS zoom, like Chrome): SharedPreferences below.
 *
 * Nothing here ever clears data. MAL has no per-site delete; website data is only removed when
 * the user clears it themselves (Android: Settings > Apps > 二改MAL > Storage > Clear data,
 * or uninstalling the app).
 */
object PersistenceManager {
    private const val PREFS = "mal_persistence"
    private const val KEY_ESTABLISHED = "persistence_established"
    private const val KEY_ESTABLISHED_AT = "persistence_established_at"
    private const val ZOOM_PREFIX = "zoom:"

    const val ZOOM_MIN = 50
    const val ZOOM_MAX = 300
    const val ZOOM_DEFAULT = 100
    const val ZOOM_STEP = 10

    fun isEstablished(context: Context): Boolean = prefs(context).getBoolean(KEY_ESTABLISHED, false)
    fun establishedAt(context: Context): Long = prefs(context).getLong(KEY_ESTABLISHED_AT, 0L)

    /**
     * Turns on every persistence switch and verifies the storage locations are writable.
     * Returns true the first time persistence is established (the caller shows the dialog),
     * false when it was already established earlier or verification failed.
     */
    fun establish(context: Context, webView: WebView): Boolean {
        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(webView, true)
            flush()
        }
        webView.settings.domStorageEnabled = true
        @Suppress("DEPRECATION")
        webView.settings.databaseEnabled = true

        if (isEstablished(context)) return false
        if (!verifyStorage(context)) return false
        prefs(context).edit()
            .putBoolean(KEY_ESTABLISHED, true)
            .putLong(KEY_ESTABLISHED_AT, System.currentTimeMillis())
            .apply()
        return true
    }

    /** Asks the current page to make its origin storage persistent (no-op where unsupported). */
    fun requestPersistentStorage(webView: WebView) {
        webView.evaluateJavascript(
            "(function(){try{if(navigator.storage&&navigator.storage.persist){navigator.storage.persisted().then(function(p){if(!p)navigator.storage.persist();});}}catch(e){}})();",
            null
        )
    }

    fun flush() {
        runCatching { CookieManager.getInstance().flush() }
    }

    private fun verifyStorage(context: Context): Boolean = runCatching {
        val probe = context.filesDir.resolve(".persistence_probe")
        probe.writeText(System.currentTimeMillis().toString())
        val ok = probe.readText().isNotBlank()
        probe.delete()
        ok && BrowserDatabase(context).use { it.readableDatabase.isOpen }
    }.getOrDefault(false)

    // ------------------------------------------------------------ zoom

    /** Zoom is stored per host, so every page of a site opens at the same size next time. */
    fun zoomFor(context: Context, url: String?): Int {
        val host = hostOf(url) ?: return ZOOM_DEFAULT
        return prefs(context).getInt(ZOOM_PREFIX + host, ZOOM_DEFAULT).coerceIn(ZOOM_MIN, ZOOM_MAX)
    }

    fun saveZoom(context: Context, url: String?, percent: Int) {
        val host = hostOf(url) ?: return
        val value = percent.coerceIn(ZOOM_MIN, ZOOM_MAX)
        prefs(context).edit().apply {
            if (value == ZOOM_DEFAULT) remove(ZOOM_PREFIX + host) else putInt(ZOOM_PREFIX + host, value)
        }.apply()
    }

    fun hostOf(url: String?): String? =
        runCatching { Uri.parse(url).host?.lowercase() }.getOrNull()?.takeIf { it.isNotBlank() }

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
