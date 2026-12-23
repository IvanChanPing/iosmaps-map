package com.example.applemaps.map

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * AppleWebSession: the maps.apple.com browser session that native search requests reuse.
 *
 * Since 2026-12 POST maps.apple.com/data/search answers 500 unless it carries the bot-check cookie "mp_shld_btck", which
 * the page's own JavaScript sets about 3 s after loading (valid 4 h), AND the same User-Agent that earned it (tested
 * 2026-12-23: page User-Agent 200, iPhone User-Agent with the same cookie 500). The map is already a WebView on that page,
 * so its cookie is normally there; a hidden page is loaded only when it is missing, expired or refused.
 * Threads: [attach] on main; [headers]/[renew] on search workers (they wait, never call them on the main thread).
 */
internal object AppleWebSession {
    private const val PAGE = "https://maps.apple.com/"
    private const val COOKIE = "mp_shld_btck"
    private const val MAP_PAGE_WAIT_MS = 5_000L
    private const val HIDDEN_PAGE_WAIT_MS = 12_000L
    private const val RETRY_GAP_MS = 30_000L
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var appContext: Context? = null
    @Volatile private var userAgent: String? = null
    private var lastHiddenLoad = 0L

    class Session(val cookies: String, val userAgent: String)

    /** Called by the map when it creates its WebView: remembers the User-Agent the cookies belong to. */
    fun attach(view: WebView) {
        appContext = view.context.applicationContext
        userAgent = view.settings.userAgentString
    }

    /** The current session, waiting for the map page (app just opened) and then for a hidden page. Null = none obtained. */
    @Synchronized
    fun current(): Session? = read() ?: awaitCookie(MAP_PAGE_WAIT_MS) ?: loadHiddenPage()

    /** After Apple refused [refused]: a newer session if another search already renewed it, else one from a hidden page. */
    @Synchronized
    fun renew(refused: Session): Session? {
        read()?.takeIf { it.cookies != refused.cookies }?.let { return it }
        val cookies = CookieManager.getInstance()
        for (name in listOf(COOKIE, "mp_shld_btm", "shld-id")) cookies.setCookie(PAGE, "$name=; Max-Age=0; Path=/")
        return loadHiddenPage()
    }

    private fun read(): Session? {
        val ua = userAgent ?: return null
        val all = CookieManager.getInstance().getCookie(PAGE) ?: return null
        return if ("$COOKIE=" in all && "$COOKIE=;" !in all && !all.endsWith("$COOKIE=")) Session(all, ua) else null
    }

    private fun awaitCookie(timeoutMs: Long): Session? {
        val done = CountDownLatch(1)
        val poll = object : Runnable { override fun run() { if (read() != null) done.countDown() else main.postDelayed(this, 200) } }
        main.post(poll)
        try { done.await(timeoutMs, TimeUnit.MILLISECONDS) } finally { main.removeCallbacks(poll) }
        return read()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun loadHiddenPage(): Session? {
        val context = appContext ?: return null
        val now = android.os.SystemClock.elapsedRealtime()
        if (lastHiddenLoad != 0L && now - lastHiddenLoad < RETRY_GAP_MS) return null   // offline or refused: don't reload per keystroke
        lastHiddenLoad = now
        var view: WebView? = null
        main.post {
            view = WebView(context).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.allowFileAccess = false
                settings.allowContentAccess = false
                webViewClient = WebViewClient()                                           // keep redirects in this page
                loadUrl(PAGE)
            }
        }
        return try { awaitCookie(HIDDEN_PAGE_WAIT_MS) } finally { main.post { view?.stopLoading(); view?.destroy() } }
    }
}
