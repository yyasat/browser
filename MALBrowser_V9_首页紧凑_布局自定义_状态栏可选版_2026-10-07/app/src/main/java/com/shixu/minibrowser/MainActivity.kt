package com.shixu.minibrowser

import android.Manifest
import android.app.DownloadManager
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.util.LruCache
import android.provider.MediaStore
import android.view.Gravity
import android.view.KeyEvent
import android.view.WindowManager
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.WebResourceError
import android.webkit.CookieManager
import android.webkit.DownloadListener
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsAnimationCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.shixu.minibrowser.backup.BackupManager
import com.shixu.minibrowser.backup.BackupScheduler
import com.shixu.minibrowser.data.BrowserDatabase
import com.shixu.minibrowser.data.PersistenceManager
import com.shixu.minibrowser.data.SavedWebsite
import com.shixu.minibrowser.data.WebsiteShortcut
import com.shixu.minibrowser.databinding.ActivityMainBinding
import com.shixu.minibrowser.service.KeepAliveService
import com.shixu.minibrowser.shortcut.ShortcutManagerHelper
import com.shixu.minibrowser.update.UpdateManager
import com.shixu.minibrowser.web.NativeWebBridge
import com.shixu.minibrowser.web.SiteIdentityHelper
import com.shixu.minibrowser.web.UrlTools
import com.shixu.minibrowser.web.WebViewCompatibility
import androidx.webkit.WebStorageCompat
import androidx.webkit.WebViewFeature
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors

open class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var database: BrowserDatabase
    private lateinit var nativeBridge: NativeWebBridge

    private var shortcutMode = false
    private var currentShortcutId: String? = null
    /** One open page. Title/icon are tracked per tab so switching tabs keeps each page's identity. */
    private class BrowserTab(val view: WebView) {
        var title: String = ""
        var favicon: Bitmap? = null
        var progress: Int = 100
    }

    private val tabs = mutableListOf<BrowserTab>()
    private var currentTabIndex = 0
    private val currentTab: BrowserTab get() = tabs[currentTabIndex]
    private val webView: WebView get() = currentTab.view
    private var lastPageTitle: String
        get() = currentTab.title
        set(value) { currentTab.title = value }
    private var lastFavicon: Bitmap?
        get() = currentTab.favicon
        set(value) { currentTab.favicon = value }
    private var currentCategory = "全部"
    private var browserVisible = false
    private var mainRendererGone = false
    private var lastSystemInsets = Insets.NONE
    private var browserChromeColor = Color.WHITE
    private val homeWebsites = mutableListOf<SavedWebsite>()
    private val iconDecodeExecutor = Executors.newFixedThreadPool(2)
    private val iconCache = object : LruCache<String, Bitmap>(
        minOf(16 * 1024, (Runtime.getRuntime().maxMemory() / 1024L / 16L).toInt().coerceAtLeast(2048))
    ) {
        override fun sizeOf(key: String, value: Bitmap): Int = (value.byteCount / 1024).coerceAtLeast(1)
    }

    private var fileChooserCallback: ValueCallback<Array<Uri>>? = null
    private var cameraPhotoUri: Uri? = null
    private var pendingFileChooserParams: WebChromeClient.FileChooserParams? = null
    private var pendingWebPermissionRequest: PermissionRequest? = null

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val callback = fileChooserCallback ?: return@registerForActivityResult
        val uris = if (result.resultCode == RESULT_OK) {
            val parsed = WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data)
            if (!parsed.isNullOrEmpty()) parsed else cameraPhotoUri?.let { arrayOf(it) }
        } else null
        callback.onReceiveValue(uris)
        fileChooserCallback = null
        cameraPhotoUri = null
    }

    private val cameraPermissionForChooser = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        pendingFileChooserParams?.let { params ->
            pendingFileChooserParams = null
            launchFileChooser(params)
        }
    }

    private val webPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val request = pendingWebPermissionRequest ?: return@registerForActivityResult
        pendingWebPermissionRequest = null
        val grantedResources = request.resources.filter { resource ->
            when (resource) {
                PermissionRequest.RESOURCE_VIDEO_CAPTURE ->
                    results[Manifest.permission.CAMERA] == true ||
                        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
                PermissionRequest.RESOURCE_AUDIO_CAPTURE ->
                    results[Manifest.permission.RECORD_AUDIO] == true ||
                        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                else -> false
            }
        }.toTypedArray()
        if (grantedResources.isNotEmpty()) request.grant(grantedResources) else request.deny()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        database = BrowserDatabase(this)
        nativeBridge = NativeWebBridge(this, { webView }, { BrowserPrefs.webNotifications(this) })

        configureSystemInsets()
        configureImeInsets()
        if (BuildConfig.DEBUG) WebView.setWebContentsDebuggingEnabled(true)
        addTab(select = true)
        configureBrowserUi()
        configureBackHandling()
        requestNotificationPermissionOnce()

        if (BrowserPrefs.keepAlive(this)) startKeepAliveService()
        establishPersistence()

        val restoredUrl = savedInstanceState?.getString(STATE_CURRENT_URL)?.takeIf(UrlTools::isHttpOrHttps)
        val wasBrowserVisible = savedInstanceState?.getBoolean("browser_visible", false) == true
        if (!restoredUrl.isNullOrBlank() && wasBrowserVisible) {
            shortcutMode = intent.action == ShortcutManagerHelper.ACTION_OPEN_SHORTCUT
            if (shortcutMode) {
                applyDisplayMode(true)
                webView.loadUrl(restoredUrl)
            } else {
                openUrl(restoredUrl)
            }
        } else if (savedInstanceState != null && !wasBrowserVisible) {
            shortcutMode = false
            showHome()
        } else {
            handleLaunchIntent(intent, initialLaunch = true)
        }

        if (intent.action != ShortcutManagerHelper.ACTION_OPEN_SHORTCUT) {
            binding.root.post { syncPinnedShortcutConfirmations() }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val incomingShortcut = if (intent.action == ShortcutManagerHelper.ACTION_OPEN_SHORTCUT) {
            intent.getStringExtra(ShortcutManagerHelper.EXTRA_SHORTCUT_ID)
        } else null
        if (shortcutMode && incomingShortcut != null && incomingShortcut == currentShortcutId &&
            UrlTools.isHttpOrHttps(webView.url.orEmpty())
        ) {
            setIntent(intent)
            return
        }
        setIntent(intent)
        handleLaunchIntent(intent, initialLaunch = false)
    }

    override fun onStart() {
        super.onStart()
        if (!mainRendererGone) tabs.forEach { runCatching { it.view.onResume() } }
        if (BrowserPrefs.keepAlive(this)) {
            runCatching { startService(Intent(this, KeepAliveService::class.java).setAction(KeepAliveService.ACTION_PAUSE_WEB)) }
        }
    }

    override fun onResume() {
        super.onResume()
        if (!mainRendererGone) applyUserAgentSetting()
        updateTabsButton()
        if (!browserVisible) refreshHome()
        applySystemUiMode()
        BackupScheduler.rescheduleAll(this)
        BackupManager.maybeRunAutomaticBackups(this)
        UpdateManager.resumePendingWork(this)
        if (UpdateManager.shouldAutoCheck(this)) {
            // Main browser and pinned website sessions both participate in automatic update checks.
            // Shortcut sessions wait a little longer so the website opens first, then the update dialog can appear.
            val updateCheckDelay = if (intent.action == ShortcutManagerHelper.ACTION_OPEN_SHORTCUT) 1200L else 700L
            binding.root.postDelayed({
                if (!isFinishing && !isDestroyed) UpdateManager.checkAndPrompt(this, manual = false)
            }, updateCheckDelay)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        if (!mainRendererGone) {
            webView.url?.takeIf(UrlTools::isHttpOrHttps)?.let { outState.putString(STATE_CURRENT_URL, it) }
        }
        outState.putBoolean("browser_visible", browserVisible)
        super.onSaveInstanceState(outState)
    }

    override fun onStop() {
        if (!mainRendererGone) tabs.forEach { runCatching { it.view.onPause() } }
        CookieManager.getInstance().flush()
        if (BrowserPrefs.keepAlive(this)) {
            val url = if (!mainRendererGone) webView.url?.takeIf(UrlTools::isHttpOrHttps) ?: database.getLastUrl() else database.getLastUrl()
            val intent = Intent(this, KeepAliveService::class.java)
                .setAction(KeepAliveService.ACTION_RESUME_WEB)
                .putExtra(KeepAliveService.EXTRA_URL, url)
            runCatching { ContextCompat.startForegroundService(this, intent) }
        }
        super.onStop()
    }

    override fun onDestroy() {
        fileChooserCallback?.onReceiveValue(null)
        fileChooserCallback = null
        pendingWebPermissionRequest?.deny()
        pendingWebPermissionRequest = null
        nativeBridge.close()
        iconDecodeExecutor.shutdownNow()
        iconCache.evictAll()
        if (!mainRendererGone) {
            tabs.forEach { tab -> runCatching {
                tab.view.apply {
                    stopLoading()
                    removeJavascriptInterface(NativeWebBridge.INTERFACE_NAME)
                    webChromeClient = null
                    webViewClient = WebViewClient()
                    destroy()
                }
            } }
        }
        database.close()
        super.onDestroy()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        when {
            level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND -> iconCache.evictAll()
            level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW -> iconCache.trimToSize((iconCache.maxSize() / 2).coerceAtLeast(1024))
        }
    }

    private fun configureSystemInsets() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
            window.isStatusBarContrastEnforced = false
        }
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            lastSystemInsets = insets.getInsetsIgnoringVisibility(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            applySystemUiMode()
            insets
        }
        ViewCompat.requestApplyInsets(binding.root)
    }

    private fun applySystemUiMode() {
        if (!::binding.isInitialized) return
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        if (shortcutMode) {
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            if (BrowserPrefs.showStatusBarInShortcut(this)) {
                // Optional top status bar for pinned web-app sessions: keep the bottom navigation
                // hidden, but reserve the real status-bar/cutout space so content is never covered.
                controller.show(WindowInsetsCompat.Type.statusBars())
                controller.hide(WindowInsetsCompat.Type.navigationBars())
                binding.root.setPadding(
                    lastSystemInsets.left,
                    lastSystemInsets.top,
                    lastSystemInsets.right,
                    0
                )
                val topColor = browserChromeColor
                binding.root.setBackgroundColor(topColor)
                controller.isAppearanceLightStatusBars = ColorUtils.calculateLuminance(topColor) > 0.5
            } else {
                // Original perfect-fullscreen behavior.
                binding.root.setPadding(0, 0, 0, 0)
                controller.hide(WindowInsetsCompat.Type.systemBars())
            }
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
            binding.root.setPadding(
                lastSystemInsets.left,
                lastSystemInsets.top,
                lastSystemInsets.right,
                lastSystemInsets.bottom
            )
            val topColor = if (browserVisible) browserChromeColor else ContextCompat.getColor(this, R.color.surface)
            binding.root.setBackgroundColor(topColor)
            controller.isAppearanceLightStatusBars = ColorUtils.calculateLuminance(topColor) > 0.5
            controller.isAppearanceLightNavigationBars = ColorUtils.calculateLuminance(topColor) > 0.5
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && shortcutMode) applySystemUiMode()
    }

    private fun configureBrowserUi() {
        binding.homeOpenButton.setOnClickListener { openFromHome() }
        binding.homeUrlInput.setOnEditorActionListener { _, actionId, event ->
            val enterPressed = event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_UP
            if (actionId == EditorInfo.IME_ACTION_GO || enterPressed) {
                openFromHome(); true
            } else false
        }
        binding.addWebsiteButton.setOnClickListener {
            val intent = Intent(this, SiteTestActivity::class.java)
            val draft = binding.homeUrlInput.text?.toString().orEmpty().trim()
            if (draft.isNotBlank()) intent.putExtra(SiteTestActivity.EXTRA_URL, draft)
            startActivity(intent)
        }
        binding.homeTabButton.setOnClickListener { showHome() }
        binding.testTabButton.setOnClickListener { startActivity(Intent(this, SiteTestActivity::class.java)) }
        binding.settingsTabButton.setOnClickListener { startActivity(Intent(this, SettingsActivity::class.java)) }
        binding.openButton.setOnClickListener { openTypedUrl() }
        binding.urlInput.setOnEditorActionListener { _, actionId, event ->
            val enterPressed = event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_UP
            if (actionId == EditorInfo.IME_ACTION_GO || enterPressed) {
                openTypedUrl(); true
            } else false
        }
        binding.backButton.setOnClickListener { if (webView.canGoBack()) webView.goBack() }
        binding.addCategoryButton.setOnClickListener { showAddCategoryDialog() }
        binding.manageCategoryButton.setOnClickListener { showManageCategoryDialog() }
        binding.browserMenuButton.setOnClickListener { showBrowserMenu() }
        binding.tabsButton.setOnClickListener { showTabsDialog() }
        binding.tabsButton.setOnLongClickListener { openNewTab(null); true }
        configureWebsiteDragging()
    }

    private fun configureBackHandling() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    webView.canGoBack() && browserVisible -> webView.goBack()
                    shortcutMode -> finish()
                    browserVisible -> showHome()
                    else -> finish()
                }
            }
        })
    }

    @Suppress("SetJavaScriptEnabled")
    private fun setupTab(webView: WebView) {
        fun isCurrent(v: WebView?): Boolean = tabs.isNotEmpty() && v === this@MainActivity.webView
        fun tabOf(v: WebView?): BrowserTab? = tabs.firstOrNull { it.view === v }
        WebViewCompatibility.applyVisibleProfile(
            webView = webView,
            context = this,
            supportMultipleWindows = true,
            mediaPlaybackRequiresGesture = true
        )
        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(webView, true)
        }
        webView.addJavascriptInterface(nativeBridge, NativeWebBridge.INTERFACE_NAME)
        NativeWebBridge.installDocumentStartScript(webView)

        webView.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                view.evaluateJavascript(NativeWebBridge.injectionScript(), null)
                tabOf(view)?.let { it.title = ""; it.favicon = null }
                if (!isCurrent(view)) { super.onPageStarted(view, url, favicon); return }
                binding.loadingProgress.visibility = View.VISIBLE
                binding.pageTitle.text = "正在打开…"
                binding.pageDomain.text = url?.let { runCatching { Uri.parse(it).host }.getOrNull() }.orEmpty()
                if (!shortcutMode || BrowserPrefs.showStatusBarInShortcut(this@MainActivity)) setBrowserChromeColor(Color.WHITE)
                super.onPageStarted(view, url, favicon)
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val url = request.url.toString()
                if (url.startsWith("mal-external:")) {
                    val target = url.removePrefix("mal-external:")
                    runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(target)).addCategory(Intent.CATEGORY_BROWSABLE)) }
                        .onFailure { Toast.makeText(this@MainActivity, "没有可用的系统浏览器。", Toast.LENGTH_SHORT).show() }
                    return true
                }
                return if (UrlTools.isHttpOrHttps(url)) false else {
                    openExternalScheme(url); true
                }
            }

            override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
                super.doUpdateVisitedHistory(view, url, isReload)
                if (isCurrent(view) && (!shortcutMode || BrowserPrefs.showStatusBarInShortcut(this@MainActivity))) {
                    view.postDelayed({ updatePageChromeColor(view) }, 120L)
                }
            }

            override fun onPageFinished(view: WebView, url: String) {
                super.onPageFinished(view, url)
                view.evaluateJavascript(NativeWebBridge.injectionScript(), null)
                tabOf(view)?.progress = 100
                applySavedZoom(view, url)
                if (!isCurrent(view)) return
                binding.loadingProgress.visibility = View.GONE
                if (UrlTools.isHttpOrHttps(url)) {
                    PersistenceManager.flush()
                    PersistenceManager.requestPersistentStorage(view)
                    database.saveLastUrl(url)
                    database.markWebsiteOpened(url)
                    if (!shortcutMode) binding.urlInput.setText(url)
                    binding.pageDomain.text = Uri.parse(url).host.orEmpty()
                    if (lastPageTitle.isBlank()) binding.pageTitle.text = binding.pageDomain.text.ifBlank { "网页" }
                    resolveVisiblePageIdentity(view, url)
                    updatePageChromeColor(view)
                    notifyKeepAliveUrl(url)
                }
                updateNavButtons()
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                super.onReceivedError(view, request, error)
                if (!request.isForMainFrame) return
                val failing = request.url.toString()
                if (!UrlTools.isHttpOrHttps(failing)) return
                tabOf(view)?.progress = 100
                if (isCurrent(view)) binding.loadingProgress.visibility = View.GONE
                showNetworkErrorPage(view, failing, error.description?.toString().orEmpty().ifBlank { "错误码 ${error.errorCode}" })
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                return handleMainRendererGone(view, detail)
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onReceivedTitle(view: WebView, title: String?) {
                tabOf(view)?.title = title.orEmpty()
                if (isCurrent(view)) binding.pageTitle.text = title.orEmpty().ifBlank { "网页" }
                super.onReceivedTitle(view, title)
            }

            override fun onReceivedIcon(view: WebView, icon: Bitmap?) {
                tabOf(view)?.favicon = icon
                super.onReceivedIcon(view, icon)
            }

            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                tabOf(view)?.progress = newProgress
                if (!isCurrent(view)) { super.onProgressChanged(view, newProgress); return }
                binding.loadingProgress.progress = newProgress
                binding.loadingProgress.visibility = if (newProgress in 1..99) View.VISIBLE else View.GONE
                super.onProgressChanged(view, newProgress)
            }

            override fun onShowFileChooser(
                webView: WebView,
                filePathCallback: ValueCallback<Array<Uri>>,
                fileChooserParams: FileChooserParams
            ): Boolean {
                fileChooserCallback?.onReceiveValue(null)
                fileChooserCallback = filePathCallback
                val wantsCameraCapture = fileChooserParams.isCaptureEnabled && acceptsImages(fileChooserParams)
                if (wantsCameraCapture &&
                    ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED
                ) {
                    pendingFileChooserParams = fileChooserParams
                    cameraPermissionForChooser.launch(Manifest.permission.CAMERA)
                } else launchFileChooser(fileChooserParams)
                return true
            }

            override fun onPermissionRequest(request: PermissionRequest) {
                runOnUiThread { promptWebPermissions(request) }
            }

            override fun onPermissionRequestCanceled(request: PermissionRequest) {
                if (pendingWebPermissionRequest == request) pendingWebPermissionRequest = null
                super.onPermissionRequestCanceled(request)
            }

            override fun onCreateWindow(
                view: WebView,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: android.os.Message
            ): Boolean {
                if (!shortcutMode && tabs.size < MAX_TABS) {
                    val tab = addTab(select = true)
                    val transport = resultMsg.obj as WebView.WebViewTransport
                    transport.webView = tab.view
                    resultMsg.sendToTarget()
                    return true
                }
                val tempWebView = WebView(this@MainActivity)
                tempWebView.settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    databaseEnabled = true
                    cacheMode = WebSettings.LOAD_DEFAULT
                    mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                    javaScriptCanOpenWindowsAutomatically = true
                    setSupportMultipleWindows(false)
                    userAgentString = webView.settings.userAgentString
                }
                CookieManager.getInstance().setAcceptThirdPartyCookies(tempWebView, true)
                tempWebView.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(temp: WebView, request: WebResourceRequest): Boolean {
                        val url = request.url.toString()
                        if (url == "about:blank") return false
                        if (UrlTools.isHttpOrHttps(url)) {
                            view.loadUrl(url)
                        } else {
                            openExternalScheme(url)
                        }
                        temp.stopLoading()
                        temp.destroy()
                        return true
                    }

                    override fun onPageStarted(temp: WebView, url: String?, favicon: Bitmap?) {
                        if (!url.isNullOrBlank() && url != "about:blank" && UrlTools.isHttpOrHttps(url)) {
                            view.loadUrl(url)
                            temp.stopLoading()
                            temp.destroy()
                        }
                    }

                    override fun onRenderProcessGone(temp: WebView, detail: RenderProcessGoneDetail): Boolean {
                        runCatching { (temp.parent as? ViewGroup)?.removeView(temp) }
                        runCatching { temp.destroy() }
                        return true
                    }
                }
                val transport = resultMsg.obj as WebView.WebViewTransport
                transport.webView = tempWebView
                resultMsg.sendToTarget()
                return true
            }
        }

        webView.setDownloadListener(DownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
            if (url.startsWith("blob:") || url.startsWith("data:")) {
                val fileName = URLUtil.guessFileName("https://mal.local/file", contentDisposition, mimeType)
                webView.evaluateJavascript(
                    "window.__MALSaveBlobUrl && window.__MALSaveBlobUrl(${JSONObject.quote(url)}, ${JSONObject.quote(fileName)});",
                    null
                )
            } else enqueueDownload(url, userAgent, contentDisposition, mimeType)
        })
    }

    private fun handleLaunchIntent(intent: Intent, initialLaunch: Boolean) {
        intent.getStringExtra(EXTRA_RENDERER_RECOVERY_URL)?.takeIf(UrlTools::isHttpOrHttps)?.let { recoveryUrl ->
            intent.removeExtra(EXTRA_RENDERER_RECOVERY_URL)
            currentShortcutId = null
            shortcutMode = false
            openUrl(recoveryUrl)
            return
        }
        val shortcutId = if (intent.action == ShortcutManagerHelper.ACTION_OPEN_SHORTCUT) {
            intent.getStringExtra(ShortcutManagerHelper.EXTRA_SHORTCUT_ID)
        } else null
        if (!shortcutId.isNullOrBlank()) {
            if (database.isShortcutTombstoned(shortcutId)) {
                Toast.makeText(this, "这个桌面快捷方式对应的网页已经从 MAL 删除。请长按桌面旧图标将它移除。", Toast.LENGTH_LONG).show()
                finish()
                return
            }
            val shortcut = database.getShortcut(shortcutId)
            if (shortcut != null) {
                currentShortcutId = shortcutId
                applyShortcutTaskIdentity(shortcut.title, shortcut.iconPath)
                applyDisplayMode(shortcut.displayMode == DISPLAY_FULLSCREEN)
                webView.loadUrl(shortcut.url)
                return
            }
            val fallbackUrl = intent.getStringExtra(ShortcutManagerHelper.EXTRA_SHORTCUT_URL)?.takeIf(UrlTools::isHttpOrHttps)
            if (!fallbackUrl.isNullOrBlank()) {
                val title = intent.getStringExtra(ShortcutManagerHelper.EXTRA_SHORTCUT_TITLE).orEmpty().ifBlank { "网页" }
                val iconPath = intent.getStringExtra(ShortcutManagerHelper.EXTRA_SHORTCUT_ICON_PATH)
                database.upsertShortcut(
                    WebsiteShortcut(
                        id = 0,
                        shortcutId = shortcutId,
                        title = title,
                        url = fallbackUrl,
                        iconPath = iconPath,
                        displayMode = DISPLAY_FULLSCREEN,
                        createdAt = System.currentTimeMillis(),
                        pinConfirmed = true
                    )
                )
                currentShortcutId = shortcutId
                applyShortcutTaskIdentity(title, iconPath)
                applyDisplayMode(true)
                webView.loadUrl(fallbackUrl)
                Toast.makeText(this, "已自动修复这个快捷方式的本地记录。", Toast.LENGTH_SHORT).show()
                return
            }
            Toast.makeText(this, "这个桌面快捷方式缺少本地记录，而且没带上网页地址，所以暂时无法打开。", Toast.LENGTH_LONG).show()
        }

        currentShortcutId = null
        shortcutMode = false
        if (BrowserPrefs.startOnHome(this)) {
            showHome()
        } else if (initialLaunch || webView.url.isNullOrBlank()) {
            val lastUrl = database.getLastUrl()
            if (!lastUrl.isNullOrBlank()) openUrl(lastUrl) else showHome()
        } else showBrowserUi()
    }

    /**
     * Each pinned web app runs in its own task (see ShortcutManagerHelper.taskUri). Label the
     * task with the site's name and icon so Recents shows separate apps, not several "二改MAL".
     */
    private fun applyShortcutTaskIdentity(title: String, iconPath: String?) {
        val icon = iconPath?.takeIf { it.isNotBlank() }?.let { path ->
            val file = File(path).let { if (it.isAbsolute) it else File(filesDir, path) }
            if (file.isFile) decodeIconSampled(file, dp(96), dp(96)) else null
        }
        val color = ContextCompat.getColor(this, R.color.surface)
        @Suppress("DEPRECATION")
        val description = android.app.ActivityManager.TaskDescription(title.ifBlank { "网页" }, icon, color)
        runCatching { setTaskDescription(description) }
    }

    private fun applyDisplayMode(shortcutMode: Boolean) {
        this.shortcutMode = shortcutMode
        browserVisible = true
        releaseHomeGrid()
        binding.homeScreen.visibility = View.GONE
        binding.browserScreen.visibility = View.VISIBLE
        val ui = if (shortcutMode) View.GONE else View.VISIBLE
        binding.browserHeader.visibility = ui
        applySystemUiMode()
    }

    private fun showBrowserUi() {
        shortcutMode = false
        browserVisible = true
        releaseHomeGrid()
        binding.homeScreen.visibility = View.GONE
        binding.browserScreen.visibility = View.VISIBLE
        binding.browserHeader.visibility = View.VISIBLE
        applySystemUiMode()
    }

    private fun showHome() {
        if (shortcutMode) {
            finish()
            return
        }
        browserVisible = false
        binding.browserScreen.visibility = View.GONE
        binding.homeScreen.visibility = View.VISIBLE
        applySystemUiMode()
        refreshHome()
    }

    private fun releaseHomeGrid() {
        if (!::binding.isInitialized) return
        binding.websiteList.removeAllViews()
        homeWebsites.clear()
    }

    private fun openFromHome() {
        val normalized = UrlTools.normalize(binding.homeUrlInput.text?.toString().orEmpty())
        if (normalized == null) {
            Toast.makeText(this, R.string.invalid_url, Toast.LENGTH_SHORT).show(); return
        }
        openUrl(normalized)
    }

    private fun openTypedUrl() {
        val normalized = UrlTools.normalize(binding.urlInput.text?.toString().orEmpty())
        if (normalized == null) {
            Toast.makeText(this, R.string.invalid_url, Toast.LENGTH_SHORT).show(); return
        }
        openUrl(normalized)
    }

    private fun openUrl(url: String) {
        showBrowserUi()
        binding.urlInput.setText(url)
        webView.loadUrl(url)
    }

    /**
     * Home-screen entries open in a new tab when the current tab already shows a page,
     * so several sites stay open at once. An existing tab on the same site is reused.
     */
    private fun openSiteFromHome(url: String) {
        val host = runCatching { Uri.parse(url).host }.getOrNull()
        val existing = tabs.indexOfFirst { tab ->
            val tabUrl = tab.view.url ?: return@indexOfFirst false
            !host.isNullOrBlank() && runCatching { Uri.parse(tabUrl).host }.getOrNull() == host
        }
        when {
            existing >= 0 -> { selectTab(existing); showBrowserUi() }
            webView.url.isNullOrBlank() || webView.url == "about:blank" -> openUrl(url)
            else -> openNewTab(url)
        }
    }

    private fun refreshHome() {
        if (!::binding.isInitialized || !::database.isInitialized) return
        val categories = listOf("全部") + database.getCategories()
        if (currentCategory !in categories) currentCategory = "全部"
        binding.categoryContainer.removeAllViews()
        categories.distinct().forEach { name ->
            val button = Button(this).apply {
                text = name
                isAllCaps = false
                textSize = 12f
                setTextColor(if (name == currentCategory) Color.WHITE else ContextCompat.getColor(this@MainActivity, R.color.ink))
                setBackgroundResource(if (name == currentCategory) R.drawable.bg_chip_selected else R.drawable.bg_chip)
                stateListAnimator = null
                minimumHeight = 0
                minHeight = 0
                minimumWidth = 0
                minWidth = 0
                setPadding(dp(14), dp(6), dp(14), dp(6))
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(36)).apply { marginEnd = dp(8) }
                setOnClickListener { currentCategory = name; refreshHome() }
                if (name != "全部") {
                    setOnLongClickListener { showCategoryMenu(name); true }
                }
            }
            binding.categoryContainer.addView(button)
        }

        val websites = database.getWebsites(currentCategory)
        homeWebsites.clear()
        homeWebsites.addAll(websites)
        binding.siteCountText.text = "${websites.size} 个网页"
        binding.emptyState.visibility = if (websites.isEmpty()) View.VISIBLE else View.GONE
        binding.websiteList.removeAllViews()
        binding.websiteList.columnCount = BrowserPrefs.homeColumns(this)
        websites.forEach { binding.websiteList.addView(createWebsiteCard(it)) }
    }

    private fun configureWebsiteDragging() {
        binding.websiteList.setOnDragListener { _, event ->
            val draggedId = event.localState as? Long
            when (event.action) {
                android.view.DragEvent.ACTION_DRAG_STARTED -> draggedId != null
                android.view.DragEvent.ACTION_DRAG_LOCATION -> {
                    if (draggedId == null) return@setOnDragListener false
                    autoScrollHomeDuringDrag(event.y)
                    val from = homeWebsites.indexOfFirst { it.id == draggedId }
                    val target = findNearestWebsiteIndex(event.x, event.y)
                    if (from >= 0 && target >= 0 && target != from && target < homeWebsites.size) {
                        val movedSite = homeWebsites.removeAt(from)
                        homeWebsites.add(target, movedSite)
                        val movedView = binding.websiteList.getChildAt(from)
                        binding.websiteList.removeViewAt(from)
                        binding.websiteList.addView(movedView, target)
                    }
                    true
                }
                android.view.DragEvent.ACTION_DROP -> {
                    if (draggedId != null && homeWebsites.size > 1) {
                        database.reorderWebsites(currentCategory, homeWebsites.map { it.id })
                    }
                    true
                }
                android.view.DragEvent.ACTION_DRAG_ENDED -> {
                    for (i in 0 until binding.websiteList.childCount) {
                        binding.websiteList.getChildAt(i).alpha = 1f
                    }
                    true
                }
                else -> draggedId != null
            }
        }
    }

    private fun autoScrollHomeDuringDrag(gridY: Float) {
        val gridLocation = IntArray(2)
        val scrollLocation = IntArray(2)
        binding.websiteList.getLocationOnScreen(gridLocation)
        binding.homeScroll.getLocationOnScreen(scrollLocation)
        val pointerY = gridLocation[1] + gridY
        val edge = dp(76)
        val step = dp(34)
        val topEdge = scrollLocation[1] + edge
        val bottomEdge = scrollLocation[1] + binding.homeScroll.height - edge
        when {
            pointerY < topEdge -> binding.homeScroll.scrollBy(0, -step)
            pointerY > bottomEdge -> binding.homeScroll.scrollBy(0, step)
        }
    }

    private fun findNearestWebsiteIndex(x: Float, y: Float): Int {
        if (binding.websiteList.childCount == 0) return -1
        var bestIndex = 0
        var bestDistance = Float.MAX_VALUE
        for (i in 0 until binding.websiteList.childCount) {
            val child = binding.websiteList.getChildAt(i)
            val cx = child.left + child.width / 2f
            val cy = child.top + child.height / 2f
            val dx = x - cx
            val dy = y - cy
            val distance = dx * dx + dy * dy
            if (distance < bestDistance) {
                bestDistance = distance
                bestIndex = i
            }
        }
        return bestIndex
    }

    private fun createWebsiteCard(site: SavedWebsite): View {
        val columns = BrowserPrefs.homeColumns(this)
        val iconSize = when (columns) {
            3 -> 68
            4 -> 60
            5 -> 52
            else -> 46
        }
        val titleSize = when (columns) {
            3 -> 13f
            4 -> 12.5f
            5 -> 11.5f
            else -> 10.5f
        }

        // Launcher-style item: no outer card. Only a rounded-square icon and its name remain,
        // matching Android home-screen/PWA shortcuts while preserving drag sorting and the menu.
        val item = FrameLayout(this).apply {
            tag = site.id
            setPadding(dp(2), dp(4), dp(2), dp(5))
            layoutParams = GridLayout.LayoutParams().apply {
                this.width = 0
                this.height = ViewGroup.LayoutParams.WRAP_CONTENT
                columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                setMargins(dp(1), 0, dp(1), dp(7))
            }
            setOnClickListener { openSiteFromHome(site.url) }
            setOnLongClickListener { view ->
                view.alpha = 0.62f
                val data = ClipData.newPlainText("mal-site", site.id.toString())
                view.startDragAndDrop(data, View.DragShadowBuilder(view), site.id, 0)
                true
            }
        }

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val icon = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(iconSize), dp(iconSize))
            setPadding(dp(5), dp(5), dp(5), dp(5))
            setBackgroundResource(R.drawable.bg_icon_tile)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            clipToOutline = true
        }
        loadStoredIconInto(icon, site)
        content.addView(icon)
        content.addView(TextView(this).apply {
            text = site.title
            textSize = titleSize
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.ink))
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(dp(2), dp(6), dp(2), 0)
            setOnClickListener { openSiteFromHome(site.url) }
            // Keep the launcher-like appearance clean: long-press the name for management,
            // long-press the icon/empty area to drag-sort.
            setOnLongClickListener { showWebsiteMenu(site); true }
        })
        item.addView(content)
        return item
    }

    private fun showWebsiteMenu(site: SavedWebsite) {
        // Websites saved to the home page are protected: the entry itself cannot be deleted.
        // Clearing a site's data is a separate, user-confirmed action.
        val items = arrayOf("打开", "移动到分类", "添加到桌面", "删除网站数据")
        AlertDialog.Builder(this)
            .setTitle(site.title)
            .setItems(items) { _, which ->
                when (which) {
                    0 -> openSiteFromHome(site.url)
                    1 -> chooseCategory(site)
                    2 -> createAndPinShortcut(site.title, site.url, site.iconPath)
                    3 -> confirmDeleteSiteData(site.url, site.title)
                }
            }.show()
    }

    private fun chooseCategory(site: SavedWebsite) {
        if (database.getCategories().isEmpty()) database.addCategory("未分类")
        val categories = database.getCategories().toTypedArray()
        val checked = categories.indexOf(site.category).coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle("移动到分类")
            .setSingleChoiceItems(categories, checked) { dialog, which ->
                database.updateWebsiteCategory(site.id, categories[which])
                dialog.dismiss(); refreshHome()
            }.show()
    }

    private fun showAddCategoryDialog() {
        val input = EditText(this).apply {
            hint = "例如：小手机 / 工作 / 娱乐"
            setPadding(dp(20), dp(14), dp(20), dp(14))
            maxLines = 1
        }
        AlertDialog.Builder(this)
            .setTitle("新建网页分类")
            .setView(input)
            .setNegativeButton("取消", null)
            .setPositiveButton("创建") { _, _ ->
                val name = input.text?.toString().orEmpty().trim()
                if (database.addCategory(name)) {
                    currentCategory = name; refreshHome()
                } else Toast.makeText(this, "分类为空或已经存在。", Toast.LENGTH_SHORT).show()
            }.show()
    }

    private fun showManageCategoryDialog() {
        val categories = database.getCategories()
        if (categories.isEmpty()) {
            Toast.makeText(this, "还没有分类，可以先新建一个。", Toast.LENGTH_SHORT).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("管理分类")
            .setItems(categories.toTypedArray()) { _, which -> showCategoryMenu(categories[which]) }
            .show()
    }

    private fun showCategoryMenu(name: String) {
        AlertDialog.Builder(this)
            .setTitle("分类 · $name")
            .setItems(arrayOf("重命名", "删除")) { _, which ->
                if (which == 0) showRenameCategoryDialog(name) else showDeleteCategoryDialog(name)
            }.show()
    }

    private fun showRenameCategoryDialog(name: String) {
        val input = EditText(this).apply {
            setText(name)
            selectAll()
            maxLines = 1
            setPadding(dp(20), dp(14), dp(20), dp(14))
        }
        AlertDialog.Builder(this)
            .setTitle("重命名分类")
            .setView(input)
            .setNegativeButton("取消", null)
            .setPositiveButton("保存") { _, _ ->
                val newName = input.text?.toString().orEmpty().trim()
                if (database.renameCategory(name, newName)) {
                    if (currentCategory == name) currentCategory = newName
                    refreshHome()
                } else {
                    Toast.makeText(this, "分类名为空、重复，或不能使用“全部”。", Toast.LENGTH_SHORT).show()
                }
            }.show()
    }

    private fun showDeleteCategoryDialog(name: String) {
        AlertDialog.Builder(this)
            .setTitle("删除分类“$name”？")
            .setMessage("不会删除分类里的网页；有网页时会自动移动到其他分类。")
            .setNegativeButton("取消", null)
            .setPositiveButton("删除") { _, _ ->
                val fallback = database.deleteCategory(name)
                currentCategory = "全部"
                refreshHome()
                if (fallback != null) Toast.makeText(this, "原分类网页已移到“$fallback”。", Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    private fun showBrowserMenu() {
        val items = arrayOf("主页", "前进", "刷新", "强制刷新（拉取最新）", "网页缩放", "删除本网站数据", "新建标签页", "标签页列表", "添加到桌面", "保存到首页", "添加网页", "新建分类", "浏览器设置")
        AlertDialog.Builder(this)
            .setTitle("网页菜单")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> showHome()
                    1 -> if (webView.canGoForward()) webView.goForward()
                         else Toast.makeText(this, "没有可前进的页面。", Toast.LENGTH_SHORT).show()
                    2 -> refreshPage(hard = false)
                    3 -> refreshPage(hard = true)
                    4 -> showZoomDialog()
                    5 -> confirmDeleteSiteData(webView.url, lastPageTitle)
                    6 -> openNewTab(null)
                    7 -> showTabsDialog()
                    8 -> showAddShortcutDialog()
                    9 -> saveCurrentPageToLibrary()
                    10 -> startActivity(Intent(this, SiteTestActivity::class.java).putExtra(SiteTestActivity.EXTRA_URL, webView.url))
                    11 -> showAddCategoryDialog()
                    12 -> startActivity(Intent(this, SettingsActivity::class.java))
                }
            }.show()
    }

    private fun saveCurrentPageToLibrary() {
        val url = webView.url?.takeIf(UrlTools::isHttpOrHttps) ?: run {
            Toast.makeText(this, "当前页面不能保存。", Toast.LENGTH_SHORT).show(); return
        }
        if (database.getCategories().isEmpty()) database.addCategory("未分类")
        val categories = database.getCategories().toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("保存到哪个分类？")
            .setSingleChoiceItems(categories, 0) { dialog, which ->
                val title = lastPageTitle.ifBlank { Uri.parse(url).host.orEmpty().ifBlank { "网页" } }
                val iconPath = saveWebsiteIcon("site_${System.currentTimeMillis()}", lastFavicon ?: SiteIdentityHelper.createFallbackIcon(this, title, url))
                database.upsertWebsite(
                    SavedWebsite(
                        title = title,
                        url = url,
                        iconPath = iconPath,
                        category = categories[which],
                        createdAt = System.currentTimeMillis(),
                        lastOpenedAt = System.currentTimeMillis()
                    )
                )
                dialog.dismiss()
                Toast.makeText(this, "已保存到 ${categories[which]}", Toast.LENGTH_SHORT).show()
                refreshHome()
            }.show()
    }

    private fun showAddShortcutDialog() {
        val url = webView.url?.takeIf(UrlTools::isHttpOrHttps)
        if (url == null) {
            Toast.makeText(this, "当前页面不能添加到桌面。", Toast.LENGTH_SHORT).show(); return
        }
        if (!ShortcutManagerHelper.isPinSupported(this)) {
            Toast.makeText(this, "当前桌面启动器不支持应用内固定快捷方式。", Toast.LENGTH_LONG).show(); return
        }
        val defaultTitle = lastPageTitle.ifBlank { Uri.parse(url).host.orEmpty().ifBlank { "网页" } }
        val input = EditText(this).apply {
            setText(defaultTitle); selectAll(); maxLines = 1; setPadding(dp(20), dp(14), dp(20), dp(14))
        }
        AlertDialog.Builder(this)
            .setTitle("添加到主屏幕")
            .setMessage("桌面入口仍保持无浏览器工具栏的独立网页模式。")
            .setView(input)
            .setNegativeButton("取消", null)
            .setPositiveButton("添加") { _, _ ->
                createAndPinShortcut(input.text?.toString()?.trim().orEmpty().ifBlank { defaultTitle }, url, null)
            }.show()
    }

    private fun createAndPinShortcut(title: String, url: String, storedIconPath: String?) {
        if (!ShortcutManagerHelper.isPinSupported(this)) {
            Toast.makeText(this, "当前桌面启动器不支持固定快捷方式。", Toast.LENGTH_LONG).show(); return
        }
        val shortcutId = "site_${UUID.randomUUID()}"
        val iconPath = storedIconPath
            ?: database.getWebsiteByUrl(url)?.iconPath
            ?: saveShortcutIcon(shortcutId, lastFavicon ?: SiteIdentityHelper.createFallbackIcon(this, title, url))
        val shortcut = WebsiteShortcut(
            id = 0,
            shortcutId = shortcutId,
            title = title,
            url = url,
            iconPath = iconPath,
            displayMode = DISPLAY_FULLSCREEN,
            createdAt = System.currentTimeMillis(),
            pinConfirmed = false
        )
        database.upsertShortcut(shortcut)
        if (ShortcutManagerHelper.requestPin(this, shortcut)) {
            Toast.makeText(this, "请在系统弹窗中确认添加到主屏幕。", Toast.LENGTH_LONG).show()
        } else Toast.makeText(this, "无法请求添加桌面快捷方式。", Toast.LENGTH_LONG).show()
    }

    private fun updatePageChromeColor(view: WebView) {
        if (mainRendererGone) return
        if (shortcutMode && !BrowserPrefs.showStatusBarInShortcut(this)) return
        val script = """
            (function() {
              try {
                var color = '';
                var metas = Array.prototype.slice.call(document.querySelectorAll('meta[name="theme-color"]'));
                for (var i = 0; i < metas.length; i++) {
                  var media = metas[i].getAttribute('media');
                  if (!media || !window.matchMedia || window.matchMedia(media).matches) {
                    color = metas[i].getAttribute('content') || '';
                    if (color) break;
                  }
                }
                function usable(c) {
                  return c && c !== 'transparent' && c !== 'rgba(0, 0, 0, 0)' && c !== 'rgba(0,0,0,0)';
                }
                if (!usable(color)) color = getComputedStyle(document.documentElement).backgroundColor || '';
                if (!usable(color) && document.body) color = getComputedStyle(document.body).backgroundColor || '';
                return usable(color) ? color : '#ffffff';
              } catch (e) { return '#ffffff'; }
            })();
        """.trimIndent()
        view.evaluateJavascript(script) { raw ->
            val css = runCatching { JSONArray("[$raw]").getString(0) }.getOrNull()
            parseCssColor(css)?.let(::setBrowserChromeColor)
        }
    }

    private fun parseCssColor(raw: String?): Int? {
        val value = raw?.trim()?.lowercase(Locale.US)?.takeIf { it.isNotBlank() } ?: return null
        runCatching { Color.parseColor(value) }.getOrNull()?.let { parsed ->
            return ColorUtils.compositeColors(parsed, Color.WHITE) or 0xFF000000.toInt()
        }
        val match = Regex("rgba?\\(([^)]+)\\)").matchEntire(value) ?: return null
        val parts = match.groupValues[1].split(',').map { it.trim() }
        if (parts.size < 3) return null
        val r = parts[0].toFloatOrNull()?.toInt()?.coerceIn(0, 255) ?: return null
        val g = parts[1].toFloatOrNull()?.toInt()?.coerceIn(0, 255) ?: return null
        val b = parts[2].toFloatOrNull()?.toInt()?.coerceIn(0, 255) ?: return null
        val a = if (parts.size >= 4) ((parts[3].toFloatOrNull() ?: 1f).coerceIn(0f, 1f) * 255).toInt() else 255
        return ColorUtils.compositeColors(Color.argb(a, r, g, b), Color.WHITE) or 0xFF000000.toInt()
    }

    private fun setBrowserChromeColor(color: Int) {
        val opaque = Color.rgb(Color.red(color), Color.green(color), Color.blue(color))
        browserChromeColor = opaque
        if (::binding.isInitialized) binding.browserHeader.setBackgroundColor(opaque)
        if (browserVisible && (!shortcutMode || BrowserPrefs.showStatusBarInShortcut(this))) applySystemUiMode()
    }

    private fun handleMainRendererGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
        val crashedIndex = tabs.indexOfFirst { it.view === view }
        if (crashedIndex < 0) {
            runCatching { (view.parent as? ViewGroup)?.removeView(view) }
            runCatching { view.destroy() }
            return true
        }
        if (tabs.size > 1) {
            val reloadUrl = runCatching { view.url }.getOrNull()?.takeIf(UrlTools::isHttpOrHttps)
            closeTab(crashedIndex, destroyView = true)
            reloadUrl?.let { addTab(select = crashedIndex == currentTabIndex).view.loadUrl(it) }
            Toast.makeText(this, "一个标签页的网页内核异常，已单独恢复。", Toast.LENGTH_SHORT).show()
            return true
        }
        val recoveryUrl = runCatching { view.url }.getOrNull()?.takeIf(UrlTools::isHttpOrHttps)
            ?: database.getLastUrl()?.takeIf(UrlTools::isHttpOrHttps)
        mainRendererGone = true
        runCatching { (view.parent as? ViewGroup)?.removeView(view) }
        runCatching { view.destroy() }
        if (!shortcutMode && !recoveryUrl.isNullOrBlank()) {
            intent.putExtra(EXTRA_RENDERER_RECOVERY_URL, recoveryUrl)
        }
        val message = if (detail.didCrash()) "网页内核异常，已自动恢复。" else "系统释放了网页内核，已自动恢复。"
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        binding.root.post {
            if (!isFinishing && !isDestroyed) recreate()
        }
        return true
    }

    private fun resolveVisiblePageIdentity(view: WebView, url: String) {
        SiteIdentityHelper.requestPageMeta(view, url) { meta ->
            if (view.url != url) return@requestPageMeta
            val resolvedTitle = meta.bestTitle.ifBlank { SiteIdentityHelper.cleanDisplayName(tabs.firstOrNull { it.view === view }?.title, url) }
            val tab = tabs.firstOrNull { it.view === view } ?: return@requestPageMeta
            if (resolvedTitle.isNotBlank()) {
                tab.title = resolvedTitle
                if (view === webView) binding.pageTitle.text = resolvedTitle
            }

            // Always try the higher-quality DOM/manifest icon list. WebChromeClient
            // can return a tiny/default favicon early, which previously prevented
            // Netlify/PWA icons from ever replacing it.
            SiteIdentityHelper.fetchBestBitmapForPage(
                webView = view,
                urls = meta.iconUrls,
                referer = url
            ) { bitmap ->
                if (view.url == url && bitmap != null) {
                    val currentArea = tab.favicon?.let { it.width.toLong() * it.height.toLong() } ?: 0L
                    val newArea = bitmap.width.toLong() * bitmap.height.toLong()
                    if (newArea >= currentArea) tab.favicon = bitmap
                }
            }
        }
    }

    private fun saveShortcutIcon(shortcutId: String, bitmap: Bitmap?): String? {
        if (bitmap == null) return null
        return saveBitmapToPrivateFolder("shortcut_icons", "$shortcutId.png", bitmap)
    }

    private fun saveWebsiteIcon(key: String, bitmap: Bitmap?): String? {
        if (bitmap == null) return null
        return saveBitmapToPrivateFolder("website_icons", "$key.png", bitmap)
    }

    private fun saveBitmapToPrivateFolder(folder: String, fileName: String, bitmap: Bitmap): String? = runCatching {
        val dir = File(filesDir, folder).apply { mkdirs() }
        val file = File(dir, fileName)
        val maxSide = 256
        val longest = maxOf(bitmap.width, bitmap.height).coerceAtLeast(1)
        val output = if (longest > maxSide) {
            val ratio = maxSide.toFloat() / longest.toFloat()
            Bitmap.createScaledBitmap(
                bitmap,
                (bitmap.width * ratio).toInt().coerceAtLeast(1),
                (bitmap.height * ratio).toInt().coerceAtLeast(1),
                true
            )
        } else bitmap
        FileOutputStream(file).use { output.compress(Bitmap.CompressFormat.PNG, 100, it) }
        if (output !== bitmap) output.recycle()
        file.relativeTo(filesDir).path
    }.getOrNull()

    private fun loadStoredIconInto(imageView: ImageView, site: SavedWebsite) {
        val fallbackKey = "fallback:${site.url}"
        val fallback = iconCache.get(fallbackKey) ?: SiteIdentityHelper.createFallbackIcon(this, site.title, site.url).also {
            iconCache.put(fallbackKey, it)
        }
        val iconPath = site.iconPath
        if (iconPath.isNullOrBlank()) {
            imageView.setImageBitmap(fallback)
            return
        }
        val file = File(iconPath).let { if (it.isAbsolute) it else File(filesDir, iconPath) }
        val key = file.absolutePath
        imageView.tag = key
        iconCache.get(key)?.let {
            imageView.setImageBitmap(it)
            return
        }
        imageView.setImageBitmap(fallback)
        if (!file.isFile) return
        iconDecodeExecutor.execute {
            val decoded = decodeIconSampled(file, dp(64), dp(64)) ?: return@execute
            iconCache.put(key, decoded)
            runOnUiThread {
                if (!isFinishing && !isDestroyed && imageView.tag == key) imageView.setImageBitmap(decoded)
            }
        }
    }

    private fun decodeIconSampled(file: File, reqWidth: Int, reqHeight: Int): Bitmap? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= reqWidth && bounds.outHeight / (sample * 2) >= reqHeight) {
            sample *= 2
        }
        BitmapFactory.decodeFile(file.absolutePath, BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        })
    }.getOrNull()

    private fun syncPinnedShortcutConfirmations() {
        if (!ShortcutManagerHelper.isPinSupported(this)) return
        val pinnedIds = ShortcutManagerHelper.pinnedIds(this)
        database.getAllShortcuts()
            .filter { !it.pinConfirmed && it.shortcutId in pinnedIds }
            .forEach { database.markPinConfirmed(it.shortcutId) }
        // 某些 Android 启动器不会可靠地把仍然可用的桌面固定图标返回给 pinnedShortcuts。
        // 因此“查不到”不再被判定为失效，避免明明能打开却反复提示快捷方式不存在。
    }

    private fun launchFileChooser(params: WebChromeClient.FileChooserParams) {
        val baseIntent = runCatching { params.createIntent() }.getOrElse {
            fileChooserCallback?.onReceiveValue(null); fileChooserCallback = null
            Toast.makeText(this, "无法打开系统文件选择器。", Toast.LENGTH_SHORT).show(); return
        }
        val extraIntents = mutableListOf<Intent>()
        if (acceptsImages(params) && ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            createCameraIntent()?.let(extraIntents::add)
        }
        val chooser = Intent.createChooser(baseIntent, "选择文件").apply {
            if (extraIntents.isNotEmpty()) putExtra(Intent.EXTRA_INITIAL_INTENTS, extraIntents.toTypedArray())
        }
        try { fileChooserLauncher.launch(chooser) }
        catch (_: ActivityNotFoundException) {
            fileChooserCallback?.onReceiveValue(null); fileChooserCallback = null
            Toast.makeText(this, "系统没有可用的文件选择器。", Toast.LENGTH_SHORT).show()
        }
    }

    private fun createCameraIntent(): Intent? {
        val intent = Intent(MediaStore.ACTION_IMAGE_CAPTURE)
        if (intent.resolveActivity(packageManager) == null) return null
        val cameraDir = File(cacheDir, "camera").apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val photoFile = File(cameraDir, "IMG_$stamp.jpg")
        val uri = FileProvider.getUriForFile(this, "$packageName.files", photoFile)
        cameraPhotoUri = uri
        return intent.apply {
            putExtra(MediaStore.EXTRA_OUTPUT, uri)
            addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    private fun acceptsImages(params: WebChromeClient.FileChooserParams): Boolean {
        val types = params.acceptTypes.filter { it.isNotBlank() }
        return types.isEmpty() || types.any { it == "*/*" || it.startsWith("image/") }
    }

    private fun promptWebPermissions(request: PermissionRequest) {
        val requestedLabels = buildList {
            if (PermissionRequest.RESOURCE_VIDEO_CAPTURE in request.resources) add("相机")
            if (PermissionRequest.RESOURCE_AUDIO_CAPTURE in request.resources) add("麦克风")
        }
        if (requestedLabels.isEmpty()) { request.deny(); return }
        pendingWebPermissionRequest?.takeIf { it != request }?.deny()
        val host = request.origin?.host ?: request.origin?.toString().orEmpty().ifBlank { "当前网页" }
        AlertDialog.Builder(this)
            .setTitle("网页权限请求")
            .setMessage("$host 请求使用${requestedLabels.joinToString("、")}。是否允许？")
            .setNegativeButton("拒绝") { _, _ -> request.deny() }
            .setPositiveButton("允许") { _, _ -> grantWebPermissionsAfterAndroidPermission(request) }
            .setOnCancelListener { request.deny() }
            .show()
    }

    private fun grantWebPermissionsAfterAndroidPermission(request: PermissionRequest) {
        val androidPermissions = mutableSetOf<String>()
        request.resources.forEach { resource ->
            when (resource) {
                PermissionRequest.RESOURCE_VIDEO_CAPTURE -> androidPermissions += Manifest.permission.CAMERA
                PermissionRequest.RESOURCE_AUDIO_CAPTURE -> androidPermissions += Manifest.permission.RECORD_AUDIO
            }
        }
        val missing = androidPermissions.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) {
            request.grant(request.resources.filter {
                it == PermissionRequest.RESOURCE_VIDEO_CAPTURE || it == PermissionRequest.RESOURCE_AUDIO_CAPTURE
            }.toTypedArray())
        } else {
            pendingWebPermissionRequest?.takeIf { it != request }?.deny()
            pendingWebPermissionRequest = request
            webPermissionLauncher.launch(missing.toTypedArray())
        }
    }

    private fun enqueueDownload(url: String, userAgent: String?, contentDisposition: String?, mimeType: String?) {
        if (!UrlTools.isHttpOrHttps(url)) {
            Toast.makeText(this, "该下载链接无法直接处理。", Toast.LENGTH_LONG).show(); return
        }
        val fileName = URLUtil.guessFileName(url, contentDisposition, mimeType)
        val request = DownloadManager.Request(Uri.parse(url)).apply {
            setTitle(fileName)
            setDescription(Uri.parse(url).host ?: "网页下载")
            mimeType?.takeIf { it.isNotBlank() }?.let { setMimeType(it) }
            setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)
            userAgent?.takeIf { it.isNotBlank() }?.let { addRequestHeader("User-Agent", it) }
            CookieManager.getInstance().getCookie(url)?.takeIf { it.isNotBlank() }?.let { addRequestHeader("Cookie", it) }
        }
        val manager = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        runCatching { manager.enqueue(request) }
            .onSuccess { Toast.makeText(this, "已开始下载：$fileName", Toast.LENGTH_SHORT).show() }
            .onFailure { Toast.makeText(this, "下载启动失败。", Toast.LENGTH_LONG).show() }
    }

    private fun openExternalScheme(url: String) {
        val intent = if (url.startsWith("intent://")) runCatching { Intent.parseUri(url, Intent.URI_INTENT_SCHEME) }.getOrNull()
        else Intent(Intent.ACTION_VIEW, Uri.parse(url))
        if (intent == null) {
            Toast.makeText(this, "无法识别这个跳转链接。", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            if (intent.resolveActivity(packageManager) != null) {
                startActivity(intent)
                return
            }
            val fallback = intent.getStringExtra("browser_fallback_url")?.takeIf(UrlTools::isHttpOrHttps)
            if (!fallback.isNullOrBlank()) {
                webView.loadUrl(fallback)
            } else {
                Toast.makeText(this, "手机没有可处理这个跳转的应用。", Toast.LENGTH_SHORT).show()
            }
        } catch (_: Exception) {
            Toast.makeText(this, "无法打开这个链接。", Toast.LENGTH_SHORT).show()
        }
    }

    private fun updateNavButtons() {
        binding.backButton.isEnabled = webView.canGoBack()
        binding.backButton.alpha = if (binding.backButton.isEnabled) 1f else 0.35f
    }

    private fun applyUserAgentSetting() {
        val ua = buildUserAgent()
        tabs.forEach { it.view.settings.userAgentString = ua }
    }

    private fun buildUserAgent(): String = WebViewCompatibility.buildBrowserLikeUserAgent(this)

    private fun requestNotificationPermissionOnce() {
        if (Build.VERSION.SDK_INT >= 33 &&
            BrowserPrefs.webNotifications(this) &&
            !BrowserPrefs.notificationPermissionAsked(this) &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            BrowserPrefs.setNotificationPermissionAsked(this, true)
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun startKeepAliveService() {
        runCatching { ContextCompat.startForegroundService(this, Intent(this, KeepAliveService::class.java)) }
    }

    private fun notifyKeepAliveUrl(url: String) {
        if (!BrowserPrefs.keepAlive(this)) return
        runCatching {
            startService(Intent(this, KeepAliveService::class.java)
                .setAction(KeepAliveService.ACTION_UPDATE_URL)
                .putExtra(KeepAliveService.EXTRA_URL, url))
        }
    }


    // ---------------------------------------------------------------- tabs

    /** Create a WebView tab, attach it to the container and optionally make it visible. */
    private fun addTab(select: Boolean): BrowserTab {
        val view = com.shixu.minibrowser.web.MalWebView(this) { collapseImePaddingEarly() }.apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(Color.WHITE)
            visibility = View.GONE
        }
        val tab = BrowserTab(view)
        tabs += tab
        binding.webContainer.addView(view)
        setupTab(view)
        if (select) selectTab(tabs.lastIndex) else updateTabsButton()
        return tab
    }

    private fun selectTab(index: Int) {
        if (index !in tabs.indices) return
        currentTabIndex = index
        tabs.forEachIndexed { i, tab ->
            tab.view.visibility = if (i == index) View.VISIBLE else View.GONE
        }
        val tab = tabs[index]
        val url = tab.view.url.orEmpty()
        if (!shortcutMode) binding.urlInput.setText(url.takeIf(UrlTools::isHttpOrHttps).orEmpty())
        binding.pageTitle.text = tab.title.ifBlank { "网页" }
        binding.pageDomain.text = runCatching { Uri.parse(url).host }.getOrNull().orEmpty()
        binding.loadingProgress.progress = tab.progress
        binding.loadingProgress.visibility = if (tab.progress in 1..99) View.VISIBLE else View.GONE
        updateNavButtons()
        updateTabsButton()
        if (UrlTools.isHttpOrHttps(url)) updatePageChromeColor(tab.view) else setBrowserChromeColor(Color.WHITE)
    }

    private fun closeTab(index: Int, destroyView: Boolean = true) {
        if (index !in tabs.indices) return
        val tab = tabs.removeAt(index)
        runCatching { binding.webContainer.removeView(tab.view) }
        if (destroyView) runCatching {
            tab.view.stopLoading()
            tab.view.removeJavascriptInterface(NativeWebBridge.INTERFACE_NAME)
            tab.view.destroy()
        }
        if (tabs.isEmpty()) {
            addTab(select = true)
            showHome()
            return
        }
        val next = when {
            index < currentTabIndex -> currentTabIndex - 1
            index == currentTabIndex -> index.coerceAtMost(tabs.lastIndex)
            else -> currentTabIndex
        }
        selectTab(next)
    }

    /** Open a page in a fresh tab; null opens a blank tab with the address bar focused. */
    private fun openNewTab(url: String?) {
        if (tabs.size >= MAX_TABS) {
            Toast.makeText(this, "最多同时打开 $MAX_TABS 个标签页，请先关闭一些。", Toast.LENGTH_SHORT).show()
            return
        }
        addTab(select = true)
        showBrowserUi()
        if (url != null) {
            binding.urlInput.setText(url)
            webView.loadUrl(url)
        } else {
            binding.urlInput.setText("")
            binding.urlInput.requestFocus()
            getSystemService(InputMethodManager::class.java)?.showSoftInput(binding.urlInput, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private fun updateTabsButton() {
        if (!::binding.isInitialized) return
        binding.tabsButton.text = if (tabs.size > 99) "∞" else tabs.size.toString()
        binding.tabsButton.contentDescription = "标签页，共 ${tabs.size} 个"
    }

    private fun showTabsDialog() {
        val labels = tabs.mapIndexed { i, tab ->
            val url = tab.view.url.orEmpty()
            val host = runCatching { Uri.parse(url).host }.getOrNull().orEmpty()
            val name = tab.title.ifBlank { host.ifBlank { "空白标签页" } }
            (if (i == currentTabIndex) "● " else "") + name
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("标签页（${tabs.size}）")
            .setItems(labels) { _, which ->
                selectTab(which)
                showBrowserUi()
            }
            .setNeutralButton("新建") { _, _ -> openNewTab(null) }
            .setNegativeButton("关闭当前") { _, _ -> closeTab(currentTabIndex) }
            .setPositiveButton("完成", null)
            .show()
    }

    // ---------------------------------------------------------------- refresh

    /**
     * Normal refresh reuses the HTTP cache rules of the page. Hard refresh bypasses the
     * WebView memory/disk cache for this load and also asks a registered Service Worker
     * to update, so PWA/Netlify/Vercel sites pull their newest deployment.
     */
    private fun refreshPage(hard: Boolean) {
        val view = webView
        val url = view.url
        if (url.isNullOrBlank() || !UrlTools.isHttpOrHttps(url)) {
            Toast.makeText(this, "当前没有可刷新的网页。", Toast.LENGTH_SHORT).show()
            return
        }
        if (!hard) {
            view.reload()
            return
        }
        view.evaluateJavascript(
            "(function(){try{if(navigator.serviceWorker&&navigator.serviceWorker.getRegistrations){" +
                "navigator.serviceWorker.getRegistrations().then(function(rs){rs.forEach(function(r){try{r.update();}catch(e){}});});}}catch(e){}})();",
            null
        )
        view.clearCache(false)
        view.settings.cacheMode = WebSettings.LOAD_NO_CACHE
        view.loadUrl(url, mapOf("Cache-Control" to "no-cache", "Pragma" to "no-cache"))
        // Restore normal caching for later navigations once this load has started.
        view.postDelayed({ runCatching { view.settings.cacheMode = WebSettings.LOAD_DEFAULT } }, 1500L)
        Toast.makeText(this, "正在强制刷新，跳过缓存拉取最新内容。", Toast.LENGTH_SHORT).show()
    }

    // ---------------------------------------------------------------- network errors

    /**
     * Main-frame network failures (common for sites that only work behind a VPN) get an
     * inline error page instead of a hang. The page offers retry and opening in the
     * system browser, so the app never sits on a dead WebView.
     */
    private fun showNetworkErrorPage(view: WebView, failingUrl: String, description: String) {
        val safeUrl = android.text.TextUtils.htmlEncode(failingUrl)
        val safeDesc = android.text.TextUtils.htmlEncode(description)
        val html = """
            <!doctype html><html><head><meta name="viewport" content="width=device-width,initial-scale=1">
            <style>
              body{font-family:sans-serif;margin:0;padding:48px 24px;color:#17181C;background:#F6F7FA}
              h1{font-size:20px;margin:0 0 12px}
              p{font-size:14px;line-height:1.6;color:#4F5560;margin:0 0 10px}
              code{font-size:12px;word-break:break-all;color:#78808C}
              .row{margin-top:24px;display:flex;gap:10px;flex-wrap:wrap}
              a{display:inline-block;padding:12px 18px;border-radius:20px;text-decoration:none;font-size:14px}
              .p{background:#17181C;color:#fff}.s{background:#fff;color:#17181C;border:1px solid #E3E7EE}
            </style></head><body>
            <h1>网页没有打开</h1>
            <p>连接失败：$safeDesc</p>
            <p>部分网站在当前网络下无法直连，开启 VPN（建议全局模式）后点“重新加载”即可。</p>
            <p><code>$safeUrl</code></p>
            <div class="row">
              <a class="p" href="$safeUrl">重新加载</a>
              <a class="s" href="mal-external:$safeUrl">用系统浏览器打开</a>
            </div>
            </body></html>
        """.trimIndent()
        view.loadDataWithBaseURL(failingUrl, html, "text/html", "UTF-8", failingUrl)
    }

    // ---------------------------------------------------------------- keyboard

    /**
     * With adjustResize + edge-to-edge, the IME inset must be applied manually. When the
     * keyboard appears, the focused field inside the page is scrolled into view so sites
     * that never move their own layout stay usable.
     */
    private var imeAnimating = false
    private val imeVisibleFrame = android.graphics.Rect()

    /**
     * Keeps the page above the keyboard without leaving a blank band behind.
     *
     * Android 11+: follow the system IME animation frame by frame, so the space shrinks and
     * grows together with the keyboard.
     * Android 10 and below: inset callbacks are unreliable (in immersive/fullscreen web-app
     * mode the "keyboard hidden" update is often never delivered), so the keyboard height is
     * measured from the window's visible frame on every layout pass instead.
     */
    private fun configureImeInsets() {
        val target = binding.browserScreen
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            ViewCompat.setWindowInsetsAnimationCallback(
                target,
                object : WindowInsetsAnimationCompat.Callback(DISPATCH_MODE_CONTINUE_ON_SUBTREE) {
                    override fun onPrepare(animation: WindowInsetsAnimationCompat) {
                        if (animation.typeMask and WindowInsetsCompat.Type.ime() != 0) imeAnimating = true
                    }

                    override fun onProgress(
                        insets: WindowInsetsCompat,
                        runningAnimations: MutableList<WindowInsetsAnimationCompat>
                    ): WindowInsetsCompat {
                        if (runningAnimations.any { it.typeMask and WindowInsetsCompat.Type.ime() != 0 }) {
                            setImePadding(imeHeightFrom(insets))
                        }
                        return insets
                    }

                    override fun onEnd(animation: WindowInsetsAnimationCompat) {
                        if (animation.typeMask and WindowInsetsCompat.Type.ime() != 0) {
                            imeAnimating = false
                            syncImePadding()
                        }
                    }
                }
            )
            ViewCompat.setOnApplyWindowInsetsListener(target) { _, insets ->
                if (!imeAnimating) setImePadding(imeHeightFrom(insets))
                insets
            }
        } else {
            binding.root.viewTreeObserver.addOnGlobalLayoutListener { syncImePadding() }
        }
    }

    /** IME height that the browser screen itself must reserve (the root already pads the nav bar). */
    private fun imeHeightFrom(insets: WindowInsetsCompat): Int =
        (insets.getInsets(WindowInsetsCompat.Type.ime()).bottom - binding.root.paddingBottom).coerceAtLeast(0)

    private fun measuredImeHeight(): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val insets = ViewCompat.getRootWindowInsets(binding.root) ?: return 0
            return imeHeightFrom(insets)
        }
        val decor = window.decorView
        if (decor.height <= 0) return 0
        decor.getWindowVisibleDisplayFrame(imeVisibleFrame)
        val covered = decor.height - imeVisibleFrame.bottom
        // Below ~15% of the screen this is just the navigation bar, not a keyboard.
        val keyboard = if (covered > decor.height * 0.15f) covered else 0
        return (keyboard - binding.root.paddingBottom).coerceAtLeast(0)
    }

    private fun syncImePadding() {
        if (!::binding.isInitialized || imeAnimating) return
        setImePadding(measuredImeHeight())
    }

    private fun setImePadding(px: Int) {
        val view = binding.browserScreen
        if (view.paddingBottom == px) return
        val wasClosed = view.paddingBottom == 0
        view.setPadding(view.paddingLeft, view.paddingTop, view.paddingRight, px)
        if (px > 0 && wasClosed) view.postDelayed({ scrollFocusedFieldIntoView() }, 160L)
    }

    /**
     * Back while the keyboard is open: drop the reserved space right away instead of waiting
     * for the system to report the keyboard is gone, then re-measure once it has settled in
     * case the input method kept itself open.
     */
    private fun collapseImePaddingEarly() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) return
        if (binding.browserScreen.paddingBottom == 0) return
        setImePadding(0)
        binding.browserScreen.postDelayed({ syncImePadding() }, 350L)
    }

    private fun scrollFocusedFieldIntoView() {
        if (tabs.isEmpty() || mainRendererGone) return
        webView.evaluateJavascript(
            "(function(){try{var e=document.activeElement;if(!e||e===document.body)return;" +
                "var t=(e.tagName||'').toLowerCase();if(t!=='input'&&t!=='textarea'&&t!=='select'&&!e.isContentEditable)return;" +
                "var r=e.getBoundingClientRect();var h=window.visualViewport?window.visualViewport.height:window.innerHeight;" +
                "if(r.top<0||r.bottom>h){e.scrollIntoView({block:'center',inline:'nearest'});}}catch(_){}})();",
            null
        )
    }


    // ---------------------------------------------------------------- persistence

    private fun establishPersistence() {
        val firstTime = runCatching { PersistenceManager.establish(this, webView) }.getOrDefault(false)
        if (!firstTime) return
        AlertDialog.Builder(this)
            .setTitle("已成功持久化")
            .setMessage(
                "网站的登录状态、Cookie、LocalStorage、IndexedDB、缓存、首页网页、分类、快捷方式和缩放设置都会长期保存在本机。\n\n" +
                    "这些数据只会在你主动删除时清除：长按首页网页名称或在网页菜单中选择“删除网站数据”，或在系统设置里清除本应用数据、卸载应用。"
            )
            .setPositiveButton("知道了", null)
            .show()
    }

    // ---------------------------------------------------------------- zoom

    /** Apply the saved zoom when a page of a different site finishes loading in this tab. */
    private fun applySavedZoom(view: WebView, url: String) {
        if (!UrlTools.isHttpOrHttps(url)) return
        if (view.settings.textZoom != 100) view.settings.textZoom = 100
        setPageZoom(view, PersistenceManager.zoomFor(this, url))
    }

    /** Whole-page zoom, like Chrome: CSS zoom on the root element so the page re-flows. */
    private fun setPageZoom(view: WebView, percent: Int) {
        view.evaluateJavascript("window.__MALApplyZoom && window.__MALApplyZoom($percent);", null)
    }

    private fun showZoomDialog() {
        val view = webView
        val url = view.url
        if (!UrlTools.isHttpOrHttps(url.orEmpty())) {
            Toast.makeText(this, "当前没有可缩放的网页。", Toast.LENGTH_SHORT).show()
            return
        }
        val host = PersistenceManager.hostOf(url).orEmpty()
        var percent = PersistenceManager.zoomFor(this, url)
        val label = TextView(this).apply {
            textSize = 28f
            gravity = Gravity.CENTER
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.ink))
            setPadding(0, dp(8), 0, dp(4))
        }
        val hint = TextView(this).apply {
            text = "整页缩放，保存给 $host，下次打开这个网站会沿用。"
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.muted))
        }
        fun apply(next: Int) {
            percent = next.coerceIn(PersistenceManager.ZOOM_MIN, PersistenceManager.ZOOM_MAX)
            setPageZoom(view, percent)
            PersistenceManager.saveZoom(this, url, percent)
            label.text = "$percent%"
        }
        fun stepButton(text: String, delta: Int) = Button(this).apply {
            this.text = text
            textSize = 20f
            setOnClickListener { apply(percent + delta) }
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply { setMargins(dp(4), 0, dp(4), 0) }
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(16), dp(12), dp(16), 0)
            addView(stepButton("−", -PersistenceManager.ZOOM_STEP))
            addView(stepButton("＋", PersistenceManager.ZOOM_STEP))
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(8), dp(8), dp(4))
            addView(label); addView(hint); addView(row)
        }
        label.text = "$percent%"
        AlertDialog.Builder(this)
            .setTitle("网页缩放")
            .setView(content)
            .setNeutralButton("恢复 100%") { _, _ -> apply(PersistenceManager.ZOOM_DEFAULT) }
            .setPositiveButton("完成", null)
            .show()
    }


    // ---------------------------------------------------------------- per-site data deletion

    /**
     * User-initiated only: shows exactly which site will be cleared and requires confirmation.
     * Never runs automatically.
     */
    private fun confirmDeleteSiteData(url: String?, displayName: String? = null) {
        val host = PersistenceManager.hostOf(url)
        if (url.isNullOrBlank() || host == null || !UrlTools.isHttpOrHttps(url)) {
            Toast.makeText(this, "当前没有可清除数据的网站。", Toast.LENGTH_SHORT).show()
            return
        }
        val name = displayName?.takeIf { it.isNotBlank() } ?: host
        AlertDialog.Builder(this)
            .setTitle("删除“$name”的网站数据？")
            .setMessage(
                "将清除 $host 的 Cookie、登录状态、LocalStorage、IndexedDB、缓存、Service Worker 和缩放设置。\n\n" +
                    "删除后需要重新登录这个网站，且无法恢复。首页里的网页入口会保留。其他网站的数据不受影响。"
            )
            .setNegativeButton("取消", null)
            .setPositiveButton("删除数据") { _, _ -> deleteSiteData(url, host, name) }
            .show()
    }

    private fun deleteSiteData(url: String, host: String, name: String) {
        PersistenceManager.saveZoom(this, url, PersistenceManager.ZOOM_DEFAULT)
        val done = Runnable {
            CookieManager.getInstance().flush()
            if (isFinishing || isDestroyed) return@Runnable
            Toast.makeText(this, "已删除“$name”的网站数据。", Toast.LENGTH_SHORT).show()
            // Reload open tabs of this site so they no longer show the old session.
            tabs.filter { PersistenceManager.hostOf(it.view.url) == host }.forEach { it.view.reload() }
        }
        val storage = android.webkit.WebStorage.getInstance()
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DELETE_BROWSING_DATA)) {
            // Clears cookies, DOM storage, IndexedDB, caches and service workers for the
            // whole site (registrable domain), the same scope Chrome uses.
            val result = runCatching { WebStorageCompat.deleteBrowsingDataForSite(storage, host, done) }
            if (result.isSuccess) return
        }
        // Fallback for older WebView versions.
        listOf("https://$host", "http://$host").forEach { origin -> runCatching { storage.deleteOrigin(origin) } }
        expireCookies(host)
        done.run()
    }

    /** Expire every cookie visible to the host and its parent domains. */
    private fun expireCookies(host: String) {
        val manager = CookieManager.getInstance()
        val domains = generateSequence(host) { d -> d.substringAfter('.', "").takeIf { it.contains('.') } }.toList()
        listOf("https://$host", "http://$host").forEach { origin ->
            val raw = manager.getCookie(origin) ?: return@forEach
            raw.split(';').map { it.substringBefore('=').trim() }.filter { it.isNotEmpty() }.forEach { cookieName ->
                val expired = "$cookieName=; Max-Age=0; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Path=/"
                manager.setCookie(origin, expired)
                domains.forEach { d -> manager.setCookie(origin, "$expired; Domain=.$d") }
            }
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        private const val DISPLAY_FULLSCREEN = "fullscreen"
        private const val EXTRA_RENDERER_RECOVERY_URL = "renderer_recovery_url"
        private const val STATE_CURRENT_URL = "state_current_url"
        private const val MAX_TABS = 12
    }
}
