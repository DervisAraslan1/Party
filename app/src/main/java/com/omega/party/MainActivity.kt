package com.omega.party

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.SharedPreferences
import android.provider.Settings
import android.widget.Button
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.graphics.Color
import android.media.MediaDrm
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.webkit.UserAgentMetadata
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * Adım 0: yalnızca Netflix web'i WebView'da açıp oynatabildiğimizi doğrulamak.
 * Senkron yok. Sol üstteki küçük "i" düğmesi tanı panelini açar (uzun basınca panoya kopyalar).
 */
class MainActivity : Activity() {

    private lateinit var root: FrameLayout
    private lateinit var web: WebView
    private lateinit var panel: LinearLayout
    private lateinit var diagScroll: ScrollView
    private lateinit var prefs: SharedPreferences
    private lateinit var profile: UaProfile
    private lateinit var probe: NetflixAppProbe
    private lateinit var diagText: TextView

    private var customView: View? = null
    private var customCallback: WebChromeClient.CustomViewCallback? = null

    private val logLines = ArrayDeque<String>()
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        prefs = getSharedPreferences("party", MODE_PRIVATE)
        profile = PROFILES.firstOrNull { it.id == prefs.getString("ua", null) } ?: PROFILES[0]
        probe = NetflixAppProbe(this, ::log)

        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        web = WebView(this)
        root.addView(web, FrameLayout.LayoutParams(MATCH, MATCH))
        buildDiagOverlay()
        setContentView(root)
        hideSystemBars()

        logDeviceInfo()
        log("Kimlik: ${profile.name}")
        setupWebView()

        if (savedInstanceState == null || web.restoreState(savedInstanceState) == null) {
            web.loadUrl(START_URL)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        val s = web.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        @Suppress("DEPRECATION")
        s.databaseEnabled = true
        s.mediaPlaybackRequiresUserGesture = false
        if (profile.ua != null) s.userAgentString = profile.ua
        s.useWideViewPort = true
        s.loadWithOverviewMode = true
        s.builtInZoomControls = true
        s.displayZoomControls = false
        s.setSupportMultipleWindows(false)

        // Çerezler kalıcı: CookieManager diske yazar, onPause'da flush ediliyor
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)

        // Client Hints (Sec-CH-UA) normalde "Android WebView" der: masaüstü Chrome gibi görünsün
        if (profile.chPlatform != null && WebViewFeature.isFeatureSupported(WebViewFeature.USER_AGENT_METADATA)) {
            try {
                val brands = listOf(
                    brand("Google Chrome", "131", CHROME_FULL),
                    brand("Chromium", "131", CHROME_FULL),
                    brand("Not_A Brand", "24", "24.0.0.0"),
                )
                val meta = UserAgentMetadata.Builder()
                    .setBrandVersionList(brands)
                    .setFullVersion(CHROME_FULL)
                    .setPlatform(profile.chPlatform)
                    .setPlatformVersion(profile.chPlatformVersion)
                    .setArchitecture(if (profile.chPlatform == "Android") "" else "x86")
                    .setModel("")
                    .setMobile(profile.mobile)
                    .setBitness(64)
                    .build()
                WebSettingsCompat.setUserAgentMetadata(s, meta)
                log("UA metadata: ${profile.chPlatform}")
            } catch (t: Throwable) {
                log("UA metadata ayarlanamadı: ${t.message}")
            }
        }

        // navigator.platform UA ile tutarlı olsun (Linux armv8l yerine Win32)
        if (profile.navPlatform != null && WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            try {
                WebViewCompat.addDocumentStartJavaScript(
                    web,
                    "try{Object.defineProperty(Navigator.prototype,'platform',{get:function(){return '${profile.navPlatform}'}})}catch(e){}",
                    setOf("https://*.netflix.com", "https://netflix.com"),
                )
            } catch (t: Throwable) {
                log("Başlangıç betiği eklenemedi: ${t.message}")
            }
        }

        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, req: WebResourceRequest): Boolean {
                val url = req.url
                val scheme = url.scheme ?: ""
                if (scheme == "http" || scheme == "https") return false
                // intent:// veya nflx:// — Netflix uygulamasına yönlendirmeyi engelle
                log("Engellenen yönlendirme: $scheme://…")
                return true
            }

            override fun onPageFinished(view: WebView, url: String) {
                CookieManager.getInstance().flush()
                view.evaluateJavascript(PROBE_JS, null)
            }

            override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
                log("Sayfa: " + url.substringBefore('?'))
            }

            override fun onReceivedError(view: WebView, req: WebResourceRequest, err: WebResourceError) {
                if (req.isForMainFrame) log("Yükleme hatası ${err.errorCode}: ${err.description}")
            }
        }

        web.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest) {
                runOnUiThread {
                    val host = request.origin?.host ?: ""
                    val wantsDrm = request.resources.contains(PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID)
                    if (wantsDrm && (host == "netflix.com" || host.endsWith(".netflix.com"))) {
                        request.grant(arrayOf(PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID))
                        log("DRM izni verildi ($host)")
                    } else {
                        request.deny()
                        log("İzin reddedildi: ${request.resources.joinToString()} ($host)")
                    }
                }
            }

            override fun onShowCustomView(view: View, callback: CustomViewCallback) {
                if (customView != null) {
                    callback.onCustomViewHidden(); return
                }
                customView = view
                customCallback = callback
                root.addView(view, 1, FrameLayout.LayoutParams(MATCH, MATCH))
                web.visibility = View.INVISIBLE
                hideSystemBars()
            }

            override fun onHideCustomView() {
                customView?.let { root.removeView(it) }
                customView = null
                customCallback = null
                web.visibility = View.VISIBLE
                hideSystemBars()
            }

            override fun onConsoleMessage(m: ConsoleMessage): Boolean {
                val text = m.message() ?: return true
                when {
                    text.startsWith("[party] ") -> log(text.removePrefix("[party] "))
                    m.messageLevel() == ConsoleMessage.MessageLevel.ERROR &&
                        NOTABLE.containsMatchIn(text) -> log("Konsol: " + text.take(200))
                }
                return true
            }
        }
    }

    private fun brand(name: String, major: String, full: String) =
        UserAgentMetadata.BrandVersion.Builder()
            .setBrand(name).setMajorVersion(major).setFullVersion(full).build()

    private fun logDeviceInfo() {
        log("Cihaz: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}")
        val wv = WebViewCompat.getCurrentWebViewPackage(this)
        log("WebView: ${wv?.packageName ?: "?"} ${wv?.versionName ?: "?"}")
        try {
            val drm = MediaDrm(WIDEVINE_UUID)
            val level = runCatching { drm.getPropertyString("securityLevel") }.getOrDefault("?")
            val ver = runCatching { drm.getPropertyString("version") }.getOrDefault("?")
            log("Widevine: $level (sürüm $ver)")
            drm.close()
        } catch (t: Throwable) {
            log("Widevine YOK: ${t.javaClass.simpleName}")
        }
    }

    // --- Tanı paneli ---------------------------------------------------------------

    private fun buildDiagOverlay() {
        val dp = resources.displayMetrics.density
        diagText = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 12f
            setPadding((12 * dp).toInt(), (12 * dp).toInt(), (12 * dp).toInt(), (12 * dp).toInt())
            typeface = android.graphics.Typeface.MONOSPACE
        }
        diagScroll = ScrollView(this).apply { addView(diagText) }
        val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun button(label: String, onClick: (Button) -> Unit) = Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 12f
            setOnClickListener { onClick(this) }
            buttons.addView(this)
        }
        button("Kimlik: ${profile.name} ▸") { switchProfile() }
        button("Netflix uyg. izni") { openListenerSettings() }
        button("Netflix uyg. oto test") { if (ensureProbe()) probe.autoTest() }
        button("Durum") { if (ensureProbe()) log("Netflix: " + probe.status()) }
        button("Duraklat") { if (ensureProbe()) probe.pause() }
        button("Oynat") { if (ensureProbe()) probe.play() }
        button("+30 sn") { if (ensureProbe()) probe.seekBy(30_000) }
        button("Netflix'i aç") { openNetflixApp() }
        button("Kopyala") { copyLog() }
        panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.argb(225, 10, 10, 18))
            visibility = View.GONE
            addView(HorizontalScrollView(this@MainActivity).apply { addView(buttons) })
            addView(diagScroll, LinearLayout.LayoutParams(MATCH, 0, 1f))
        }
        root.addView(
            panel,
            FrameLayout.LayoutParams(MATCH, (resources.displayMetrics.heightPixels * 0.6).toInt(), Gravity.BOTTOM),
        )

        val btn = TextView(this).apply {
            text = "i"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            textSize = 13f
            alpha = 0.35f
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(Color.argb(160, 124, 58, 237))
            }
            setOnClickListener {
                panel.visibility = if (panel.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                alpha = if (panel.visibility == View.VISIBLE) 0.9f else 0.35f
                diagScroll.post { diagScroll.fullScroll(View.FOCUS_DOWN) }
            }
            setOnLongClickListener { copyLog(); true }
        }
        val size = (28 * dp).toInt()
        root.addView(btn, FrameLayout.LayoutParams(size, size, Gravity.TOP or Gravity.START).apply {
            leftMargin = (6 * dp).toInt(); topMargin = (6 * dp).toInt()
        })
    }

    private fun copyLog() {
        val cm = getSystemService(ClipboardManager::class.java)
        cm.setPrimaryClip(ClipData.newPlainText("Party tanı", logLines.joinToString("\n")))
        Toast.makeText(this, "Tanı kaydı kopyalandı", Toast.LENGTH_SHORT).show()
    }

    private fun switchProfile() {
        val next = PROFILES[(PROFILES.indexOf(profile) + 1) % PROFILES.size]
        prefs.edit().putString("ua", next.id).commit()
        CookieManager.getInstance().flush()
        recreate()
    }

    private fun ensureProbe(): Boolean {
        if (!probe.hasAccess()) {
            log("Önce 'Netflix uyg. izni' → Party'ye bildirim erişimi ver")
            return false
        }
        probe.start()
        return true
    }

    private fun openListenerSettings() {
        if (probe.hasAccess()) { log("Bildirim erişimi zaten var"); probe.start(); return }
        log("Party'yi aç. 'Kısıtlı ayar' derse: Ayarlar → Uygulamalar → Party → ⋮ → Kısıtlı ayarlara izin ver")
        try {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        } catch (t: Throwable) {
            log("Ayar açılamadı: ${t.message}")
        }
    }

    private fun openNetflixApp() {
        val i = packageManager.getLaunchIntentForPackage(NetflixAppProbe.NETFLIX_PKG)
        if (i == null) log("Netflix uygulaması kurulu değil") else startActivity(i)
    }

    private fun log(msg: String) {
        Log.i(TAG, msg)
        val line = "${timeFmt.format(Date())}  $msg"
        runOnUiThread {
            logLines.addLast(line)
            while (logLines.size > 300) logLines.removeFirst()
            if (::diagText.isInitialized) {
                diagText.text = logLines.joinToString("\n")
                if (panel.visibility == View.VISIBLE) diagScroll.post { diagScroll.fullScroll(View.FOCUS_DOWN) }
            }
        }
    }

    // --- Yaşam döngüsü ----------------------------------------------------------------

    private fun hideSystemBars() {
        if (Build.VERSION.SDK_INT >= 30) {
            window.insetsController?.let {
                it.hide(WindowInsets.Type.systemBars())
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_STABLE)
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        web.saveState(outState)
    }

    override fun onResume() {
        super.onResume()
        web.onResume()
        if (probe.hasAccess()) probe.start()
    }

    override fun onPause() {
        CookieManager.getInstance().flush()
        web.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        probe.stop()
        (web.parent as? ViewGroup)?.removeView(web)
        web.destroy()
        super.onDestroy()
    }

    @Deprecated("Activity tabanlı geri tuşu")
    override fun onBackPressed() {
        when {
            panel.visibility == View.VISIBLE -> panel.visibility = View.GONE
            customView != null -> customCallback?.onCustomViewHidden()
            web.canGoBack() -> web.goBack()
            else -> @Suppress("DEPRECATION") super.onBackPressed()
        }
    }

    companion object {
        private const val TAG = "Party"
        private const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        private const val START_URL = "https://www.netflix.com/browse"
        private const val CHROME_FULL = "131.0.6778.86"
        private const val UA_TAIL = "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0"

        /** A yolu: Netflix'in hangi kimlikle oynatmaya izin verdiğini denemek için. */
        private val PROFILES = listOf(
            UaProfile("win", "Windows", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) $UA_TAIL Safari/537.36", "Windows", "15.0.0", false, "Win32"),
            UaProfile("mac", "Mac", "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) $UA_TAIL Safari/537.36", "macOS", "14.6.0", false, "MacIntel"),
            UaProfile("cros", "ChromeOS", "Mozilla/5.0 (X11; CrOS x86_64 14541.0.0) $UA_TAIL Safari/537.36", "Chrome OS", "14541.0.0", false, "Linux x86_64"),
            UaProfile("linux", "Linux", "Mozilla/5.0 (X11; Linux x86_64) $UA_TAIL Safari/537.36", "Linux", "6.5.0", false, "Linux x86_64"),
            UaProfile("andtab", "Android tablet Chrome", "Mozilla/5.0 (Linux; Android 10; K) $UA_TAIL Safari/537.36", "Android", "15.0.0", false, null),
            UaProfile("andmob", "Android telefon Chrome", "Mozilla/5.0 (Linux; Android 10; K) $UA_TAIL Mobile Safari/537.36", "Android", "15.0.0", true, null),
            UaProfile("wv", "WebView varsayılan", null, null, "", false, null),
        )
        private val WIDEVINE_UUID: UUID = UUID.fromString("edef8ba9-79d6-4ace-a3c8-27dcd51d21ed")
        private val NOTABLE = Regex("error|M7\\d|drm|widevine|eme|keysystem|playback", RegexOption.IGNORE_CASE)

        /** Oynatma durumunu ve Netflix hata kodunu tanı paneline yazar; yalnızca durum değişince. */
        private val PROBE_JS = """
            (function(){
              if (window.__partyProbe) return; window.__partyProbe = 1;
              try {
                navigator.requestMediaKeySystemAccess('com.widevine.alpha', [{
                  initDataTypes: ['cenc'],
                  videoCapabilities: [{contentType: 'video/mp4; codecs="avc1.42E01E"'}]
                }]).then(function(){ console.log('[party] EME Widevine: var'); },
                         function(e){ console.log('[party] EME Widevine: YOK ' + e); });
              } catch (e) { console.log('[party] EME hata ' + e); }
              var last = '';
              setInterval(function(){
                try {
                  var v = document.querySelector('video'), s;
                  if (!v) s = 'video yok';
                  else s = 'video ' + (v.paused ? 'duraklatıldı' : 'oynuyor') + ' rs=' + v.readyState +
                           ' ' + v.videoWidth + 'x' + v.videoHeight;
                  var er = document.querySelector('[data-uia="player-error-code"], .nf-error-code, [class*="ErrorCode"], [class*="error-code"]');
                  if (er) s += ' HATA: ' + er.textContent.trim().slice(0, 60);
                  if (s !== last) { last = s; console.log('[party] ' + s + (v ? ' t=' + Math.floor(v.currentTime) + 's' : '')); }
                } catch (e) {}
              }, 2000);
            })();
        """.trimIndent()
    }
}

/** WebView kimliği: UA dizesi + Client Hints + navigator.platform. null = dokunma. */
data class UaProfile(
    val id: String,
    val name: String,
    val ua: String?,
    val chPlatform: String?,
    val chPlatformVersion: String,
    val mobile: Boolean,
    val navPlatform: String?,
)
