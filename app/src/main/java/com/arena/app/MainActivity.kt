package com.arena.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.DownloadManager
import android.content.ClipData
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.net.http.SslError
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.provider.MediaStore
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.ActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewFeature
import java.io.File
import java.util.Locale

class MainActivity : AppCompatActivity() {

    companion object {
        /** Change this single constant to point the app at another HTTPS site. */
        const val START_URL = "https://arena.ai/"

        private const val SPLASH_TIMEOUT_MS = 4000L
        private const val CAMERA_CAPTURE_TTL_MS = 60 * 60 * 1000L
        private const val DARK_BACKGROUND = 0xFF0B0C10.toInt()
        private const val LIGHT_BACKGROUND = 0xFFFFFFFF.toInt()
    }

    private lateinit var root: FrameLayout
    lateinit var webView: WebView
        private set
    private lateinit var popupContainer: FrameLayout
    private var popupWebView: WebView? = null
    private lateinit var errorView: LinearLayout
    private lateinit var errorTitle: TextView
    private lateinit var errorMessage: TextView
    private lateinit var retryButton: Button
    private lateinit var downloadBridge: DownloadBridge

    private var currentUserAgent: String = ""
    private var darkTheme = false
    private var themeInitialized = false
    private var mainFrameError = false
    private var lastFailedUrl: String? = null
    private var splashDone = false

    // File chooser state. Every callback is answered exactly once (null when cancelled).
    private var pendingFileCallback: ValueCallback<Array<Uri>>? = null
    private var pendingFileChooserParams: WebChromeClient.FileChooserParams? = null
    private val pendingCaptureFiles = mutableListOf<File>()
    private val pendingCaptureUris = mutableListOf<Uri>()

    // WebChromeClient.onPermissionRequest state.
    private var pendingWebPermission: PermissionRequest? = null

    // DownloadManager / blob fallback on Android 7-9, where public Downloads needs the legacy permission.
    private var pendingStorageAction: (() -> Unit)? = null
    private var pendingStorageDeniedAction: (() -> Unit)? = null

    private val fileChooserLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        deliverFileChooserResult(result)
    }

    private val cameraPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (pendingFileCallback == null) {
            return@registerForActivityResult
        }
        launchSystemFileChooser(cameraGranted = granted && hasPermission(Manifest.permission.CAMERA))
    }

    private val webPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        finishWebPermissionRequest()
    }

    private val storagePermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val grantedAction = pendingStorageAction
        val deniedAction = pendingStorageDeniedAction
        pendingStorageAction = null
        pendingStorageDeniedAction = null
        if (granted) grantedAction?.invoke() else deniedAction?.invoke()
    }

    private val backCallback = object : OnBackPressedCallback(true) {
        override fun handleOnBackPressed() {
            val popup = popupWebView
            if (popup != null) {
                if (popup.canGoBack()) popup.goBack() else closePopup()
                return
            }
            if (::webView.isInitialized && webView.canGoBack()) {
                webView.goBack()
            } else {
                finish()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        val splashScreen = installSplashScreen()
        super.onCreate(savedInstanceState)
        splashScreen.setKeepOnScreenCondition { !splashDone }
        Handler(Looper.getMainLooper()).postDelayed({ splashDone = true }, SPLASH_TIMEOUT_MS)

        WindowCompat.setDecorFitsSystemWindows(window, false)
        setupSystemBars()
        buildUi()

        currentUserAgent = chromeLikeUserAgent(WebSettings.getDefaultUserAgent(this))
        downloadBridge = DownloadBridge(applicationContext)
        configureMainWebView()

        applyTheme(isNightMode(), force = true)
        setupInsets()
        onBackPressedDispatcher.addCallback(this, backCallback)

        if (savedInstanceState != null) {
            val restored = webView.restoreState(savedInstanceState)
            if (restored == null) webView.loadUrl(START_URL)
        } else {
            webView.loadUrl(START_URL)
        }

        if ((applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            WebView.setWebContentsDebuggingEnabled(true)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        if (::webView.isInitialized) {
            webView.saveState(outState)
        }
        super.onSaveInstanceState(outState)
    }

    override fun onPause() {
        CookieManager.getInstance().flush()
        if (::webView.isInitialized) webView.onPause()
        popupWebView?.onPause()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        if (::webView.isInitialized) webView.onResume()
        popupWebView?.onResume()
    }

    override fun onDestroy() {
        cancelPendingFileChooser()
        pendingWebPermission?.let { request -> runCatching { request.deny() } }
        pendingWebPermission = null
        pendingStorageAction = null
        pendingStorageDeniedAction = null
        if (::downloadBridge.isInitialized) downloadBridge.cancelAll()
        closePopup()
        CookieManager.getInstance().flush()
        if (::webView.isInitialized) {
            runCatching { webView.stopLoading() }
            runCatching { webView.destroy() }
        }
        super.onDestroy()
    }

    // region UI, theme and insets

    private fun buildUi() {
        root = FrameLayout(this).apply {
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }

        webView = createMainWebView()
        root.addView(webView)

        errorView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(32), dp(32), dp(32), dp(32))
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
            isClickable = true
            isFocusable = true
        }
        errorView.addView(ImageView(this).apply {
            setImageResource(R.mipmap.ic_launcher)
            layoutParams = LinearLayout.LayoutParams(dp(72), dp(72))
        })
        errorTitle = TextView(this).apply {
            textSize = 22f
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(20) }
        }
        errorMessage = TextView(this).apply {
            textSize = 15f
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        retryButton = Button(this).apply {
            text = "Retry"
            isAllCaps = false
            backgroundTintList = ColorStateList.valueOf(0xFFFF6B4A.toInt())
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(22) }
            setOnClickListener { retryLoad() }
        }
        errorView.addView(errorTitle)
        errorView.addView(errorMessage)
        errorView.addView(retryButton)
        root.addView(errorView)

        popupContainer = FrameLayout(this).apply {
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
            isClickable = true
        }
        root.addView(popupContainer)

        setContentView(root)
    }

    private fun setupInsets() {
        // Root is padded by system bars + IME so the page above the keyboard never overlaps or jumps.
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            view.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, ime.bottom))
            WindowInsetsCompat.CONSUMED
        }
        ViewCompat.requestApplyInsets(root)
    }

    @Suppress("DEPRECATION")
    private fun setupSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isStatusBarContrastEnforced = false
            window.isNavigationBarContrastEnforced = false
        }
    }

    private fun isNightMode(): Boolean =
        (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    private fun applyTheme(dark: Boolean, force: Boolean = false) {
        if (!force && themeInitialized && darkTheme == dark) return
        darkTheme = dark
        themeInitialized = true
        val background = if (dark) DARK_BACKGROUND else LIGHT_BACKGROUND
        root.setBackgroundColor(background)
        webView.setBackgroundColor(background)
        errorView.setBackgroundColor(background)
        popupContainer.setBackgroundColor(background)
        popupWebView?.setBackgroundColor(background)
        errorTitle.setTextColor(if (dark) 0xFFF4F4F5.toInt() else 0xFF111827.toInt())
        errorMessage.setTextColor(if (dark) 0xFFA1A7B3.toInt() else 0xFF4B5563.toInt())
        val controller = WindowCompat.getInsetsController(window, root)
        controller.isAppearanceLightStatusBars = !dark
        controller.isAppearanceLightNavigationBars = !dark
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun showErrorPage(title: String, message: String, failedUrl: String?) {
        errorTitle.text = title
        errorMessage.text = message
        if (!failedUrl.isNullOrBlank()) lastFailedUrl = failedUrl
        errorView.visibility = View.VISIBLE
        splashDone = true
    }

    private fun retryLoad() {
        errorView.visibility = View.GONE
        mainFrameError = false
        val target = lastFailedUrl?.takeIf { it.startsWith("https://", ignoreCase = true) } ?: START_URL
        lastFailedUrl = null
        webView.loadUrl(target)
    }

    private fun describeError(code: Int, fallback: String?): String = when (code) {
        WebViewClient.ERROR_HOST_LOOKUP -> "Check your internet connection and try again."
        WebViewClient.ERROR_CONNECT,
        WebViewClient.ERROR_TIMEOUT,
        WebViewClient.ERROR_IO -> "Arena couldn't be reached. Check your connection and try again."
        WebViewClient.ERROR_FAILED_SSL_HANDSHAKE -> "A secure connection couldn't be established."
        else -> fallback?.takeIf { it.isNotBlank() } ?: "Something went wrong while loading the page."
    }

    // endregion

    // region WebView configuration and bridging

    private fun chromeLikeUserAgent(defaultUserAgent: String): String {
        // Google blocks OAuth in WebViews that advertise "; wv" or "Version/4.0 ".
        return defaultUserAgent
            .replace("; wv", "")
            .replace("Version/4.0 ", "")
            .replace(Regex(" {2,}"), " ")
            .trim()
    }

    private fun createMainWebView(): WebView = WebView(this).apply {
        layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        isFocusable = true
        isFocusableInTouchMode = true
        overScrollMode = View.OVER_SCROLL_NEVER
    }

    private fun configureMainWebView() {
        configureWebView(webView, isPopup = false)
        webView.webViewClient = ArenaWebViewClient(isPopup = false)
        webView.webChromeClient = ArenaChromeClient(isPopup = false)
        webView.setDownloadListener { url, userAgent, contentDisposition, mimeType, contentLength ->
            handleDownload(webView, url, userAgent, contentDisposition, mimeType, contentLength)
        }
    }

    private fun recoverFromRendererCrash() {
        if (::downloadBridge.isInitialized) downloadBridge.cancelAll()
        closePopup()
        val target = webView.url?.takeIf { it.startsWith("https://", ignoreCase = true) } ?: START_URL
        val dead = webView
        root.removeView(dead)
        runCatching { dead.stopLoading() }
        runCatching { dead.destroy() }
        webView = createMainWebView()
        root.addView(webView, 0)
        configureMainWebView()
        errorView.visibility = View.GONE
        mainFrameError = false
        lastFailedUrl = null
        webView.loadUrl(target)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView(target: WebView, isPopup: Boolean) {
        target.setBackgroundColor(if (darkTheme) DARK_BACKGROUND else LIGHT_BACKGROUND)
        val settings = target.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.databaseEnabled = true
        settings.setSupportMultipleWindows(true)
        settings.javaScriptCanOpenWindowsAutomatically = true
        settings.useWideViewPort = true
        settings.loadWithOverviewMode = true
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        settings.cacheMode = WebSettings.LOAD_DEFAULT
        settings.userAgentString = currentUserAgent

        if (WebViewFeature.isFeatureSupported(WebViewFeature.REQUESTED_WITH_HEADER_ALLOW_LIST)) {
            // Removes the X-Requested-With header that helps Google detect embedded WebViews.
            WebSettingsCompat.setRequestedWithHeaderOriginAllowList(settings, emptySet())
        }

        val cookies = CookieManager.getInstance()
        cookies.setAcceptCookie(true)
        cookies.setAcceptThirdPartyCookies(target, true)

        target.isFocusable = true
        target.isFocusableInTouchMode = true

        if (!isPopup) {
            target.addJavascriptInterface(ThemeBridge(), "AndroidTheme")
            target.addJavascriptInterface(downloadBridge, "AndroidDownload")
        }
    }

    private inner class ThemeBridge {
        @android.webkit.JavascriptInterface
        fun setDark(dark: Boolean) {
            runOnUiThread { applyTheme(dark) }
        }
    }

    // endregion

    // region Popup windows and navigation

    private fun openPopupWindow(resultMsg: Message?): Boolean {
        val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
        closePopup()

        val popup = WebView(this)
        configureWebView(popup, isPopup = true)
        popup.webViewClient = ArenaWebViewClient(isPopup = true)
        popup.webChromeClient = ArenaChromeClient(isPopup = true)
        popup.setDownloadListener { url, _, contentDisposition, mimeType, contentLength ->
            handleDownload(popup, url, currentUserAgent, contentDisposition, mimeType, contentLength)
        }

        popupContainer.removeAllViews()
        popupContainer.addView(
            popup,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        )
        popupContainer.visibility = View.VISIBLE
        popupWebView = popup
        transport.webView = popup
        resultMsg?.sendToTarget()
        return true
    }

    private fun closePopup() {
        val popup = popupWebView ?: return
        popupWebView = null
        popupContainer.removeAllViews()
        popupContainer.visibility = View.GONE
        runCatching { popup.stopLoading() }
        // Destroy outside the current WebView callback to avoid re-entrant native teardown.
        Handler(Looper.getMainLooper()).post {
            runCatching { popup.destroy() }
        }
        CookieManager.getInstance().flush()
    }

    private fun isAllowedInWebView(uri: Uri): Boolean {
        if (uri.scheme?.lowercase(Locale.US) != "https") return false
        val host = uri.host?.lowercase(Locale.US) ?: return false
        return host == "arena.ai" ||
            host.endsWith(".arena.ai") || // includes auth.arena.ai (Supabase auth proxy)
            host == "accounts.google.com" ||
            host == "accounts.youtube.com" ||
            host == "myaccount.google.com"
    }

    private fun openExternal(url: String) {
        try {
            val uri = Uri.parse(url)
            val scheme = uri.scheme?.lowercase(Locale.US).orEmpty()
            if (scheme == "file" || scheme == "content" || scheme == "javascript" ||
                scheme == "data" || scheme == "blob" || scheme == "about" ||
                scheme == "intent" || scheme.isEmpty()
            ) {
                toast("This link can't be opened")
                return
            }
            val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                addCategory(Intent.CATEGORY_BROWSABLE)
            }
            startActivity(intent)
        } catch (e: Exception) {
            toast("No app can open this link")
        }
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private inner class ArenaChromeClient(private val isPopup: Boolean) : WebChromeClient() {
        override fun onCreateWindow(view: WebView?, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message?): Boolean {
            if (isPopup) return false
            return openPopupWindow(resultMsg)
        }

        override fun onCloseWindow(window: WebView?) {
            if (window != null && window === popupWebView) {
                closePopup()
            }
        }

        override fun onShowFileChooser(
            webView: WebView?,
            filePathCallback: ValueCallback<Array<Uri>>?,
            fileChooserParams: FileChooserParams?
        ): Boolean {
            return handleShowFileChooser(filePathCallback, fileChooserParams)
        }

        override fun onPermissionRequest(request: PermissionRequest?) {
            handleWebPermissionRequest(request)
        }

        override fun onPermissionRequestCanceled(request: PermissionRequest?) {
            if (pendingWebPermission === request) {
                pendingWebPermission = null
            }
        }
    }

    private inner class ArenaWebViewClient(private val isPopup: Boolean) : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            if (!request.isForMainFrame) return false
            val uri = request.url ?: return false
            val url = uri.toString()
            if (url == "about:blank") return false

            if (url.startsWith("blob:") || url.startsWith("data:")) {
                if (!isPopup) {
                    handleDownload(view, url, currentUserAgent, null, null, -1)
                } else {
                    toast("Download isn't supported in this window")
                }
                return true
            }

            val scheme = uri.scheme?.lowercase(Locale.US).orEmpty()
            if (scheme == "javascript") return false
            if (scheme == "about") return true

            if (scheme == "https" && isAllowedInWebView(uri)) {
                return false
            }

            if (isPopup) closePopup()
            openExternal(url)
            return true
        }

        override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
            if (isPopup) {
                if (view == null || view === popupWebView) closePopup()
                return true
            }
            if (view == null || view === webView) recoverFromRendererCrash()
            return true
        }

        override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
            if (!isPopup && view === webView) {
                downloadBridge.cancelAll()
                mainFrameError = false
                lastFailedUrl = null
                errorView.visibility = View.GONE
            }
        }

        override fun onPageFinished(view: WebView?, url: String?) {
            if (isPopup || view !== webView) return
            splashDone = true
            CookieManager.getInstance().flush()
            val host = url?.let { runCatching { Uri.parse(it).host?.lowercase(Locale.US) }.getOrNull() }.orEmpty()
            if (host == "arena.ai" || host.endsWith(".arena.ai")) {
                // Keyboard fallback plus live theme synchronization with Arena's own theme.
                view.evaluateJavascript(KEYBOARD_FALLBACK_JS, null)
                view.evaluateJavascript(THEME_REPORT_JS, null)
            }
        }

        override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
            if (isPopup || view !== webView) return
            if (request == null || !request.isForMainFrame || error == null) return
            mainFrameError = true
            showErrorPage(
                title = "Can't reach Arena",
                message = describeError(error.errorCode, error.description?.toString()),
                failedUrl = request.url?.toString()
            )
        }

        override fun onReceivedHttpError(view: WebView?, request: WebResourceRequest?, errorResponse: WebResourceResponse?) {
            if (isPopup || view !== webView) return
            if (request == null || !request.isForMainFrame) return
            val status = errorResponse?.statusCode ?: return
            if (status >= 500) {
                mainFrameError = true
                showErrorPage(
                    title = "Arena is having trouble",
                    message = "The server responded with error $status. Please try again.",
                    failedUrl = request.url?.toString()
                )
            }
        }

        override fun onReceivedSslError(view: WebView?, handler: SslErrorHandler?, error: SslError?) {
            handler?.cancel()
            if (isPopup || view !== webView) return
            mainFrameError = true
            showErrorPage(
                title = "Secure connection failed",
                message = "Arena couldn't establish a secure connection. Please try again.",
                failedUrl = view?.url ?: lastFailedUrl
            )
        }
    }

    // endregion
    // region File uploads (gallery, files, camera)

    private fun hasPermission(permission: String): Boolean =
        checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private fun allowsMedia(acceptTypes: List<String>, kind: String): Boolean {
        if (acceptTypes.isEmpty()) return true
        return acceptTypes.any { raw ->
            val token = raw.trim().lowercase(Locale.US)
            when {
                token.isEmpty() || token == "*" || token == "*/*" -> true
                token == "$kind/*" || token.startsWith("$kind/") -> true
                !token.contains('/') -> mimeFromExtension(token.removePrefix("."))?.startsWith("$kind/") == true
                else -> false
            }
        }
    }

    private fun resolveMimeTypes(acceptTypes: List<String>): List<String> {
        if (acceptTypes.isEmpty()) return emptyList()
        val result = LinkedHashSet<String>()
        for (raw in acceptTypes) {
            val token = raw.trim().lowercase(Locale.US)
            if (token.isEmpty() || token == "*" || token == "*/*") return emptyList()
            if (token.contains('/')) {
                val mime = token.substringBefore(';').trim()
                if (Regex("^[a-z0-9.+-]+/[a-z0-9.+*_-]+$").matches(mime)) {
                    result.add(mime)
                } else {
                    return emptyList()
                }
            } else {
                val mime = mimeFromExtension(token.removePrefix(".")) ?: return emptyList()
                result.add(mime)
            }
        }
        return result.toList()
    }

    private fun handleShowFileChooser(
        callback: ValueCallback<Array<Uri>>?,
        params: WebChromeClient.FileChooserParams?
    ): Boolean {
        if (callback == null) return false
        // A new chooser supersedes any stale one; always answer the old callback so its input never hangs.
        cancelPendingFileChooser()
        pendingFileCallback = callback
        pendingFileChooserParams = params

        val accept = params?.acceptTypes?.filter { it.isNotBlank() } ?: emptyList()
        val mode = params?.mode ?: WebChromeClient.FileChooserParams.MODE_OPEN
        val wantsCamera = params != null &&
            (allowsMedia(accept, "image") || allowsMedia(accept, "video"))

        if (wantsCamera && !hasPermission(Manifest.permission.CAMERA)) {
            // Ask for the camera permission only when this chooser can actually use the camera.
            try {
                cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
            } catch (e: Exception) {
                launchSystemFileChooser(cameraGranted = false)
            }
        } else {
            launchSystemFileChooser(cameraGranted = wantsCamera)
        }
        return true
    }

    private fun launchSystemFileChooser(cameraGranted: Boolean) {
        if (pendingFileCallback == null) return
        val params = pendingFileChooserParams
        val accept = params?.acceptTypes?.filter { it.isNotBlank() } ?: emptyList()
        val mode = params?.mode ?: WebChromeClient.FileChooserParams.MODE_OPEN
        val allowsMultiple = mode == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE
        val allowsImage = allowsMedia(accept, "image")
        val allowsVideo = allowsMedia(accept, "video")
        val allowCamera = cameraGranted &&
            hasPermission(Manifest.permission.CAMERA) &&
            (allowsImage || allowsVideo)

        try {
            val mimeTypes = resolveMimeTypes(accept)
            val pickIntent = Intent(Intent.ACTION_GET_CONTENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                if (mimeTypes.size == 1) {
                    type = mimeTypes[0]
                } else {
                    type = "*/*"
                    if (mimeTypes.size > 1) {
                        putExtra(Intent.EXTRA_MIME_TYPES, mimeTypes.toTypedArray())
                    }
                }
                if (allowsMultiple) {
                    putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                }
            }
            val chooser = Intent.createChooser(pickIntent, "Choose file")
            val cameraIntents = mutableListOf<Intent>()
            if (allowCamera) {
                val cameraIntent = when {
                    allowsImage -> createCameraCaptureIntent(MediaStore.ACTION_IMAGE_CAPTURE, ".jpg")
                    allowsVideo -> createCameraCaptureIntent(MediaStore.ACTION_VIDEO_CAPTURE, ".mp4")
                    else -> null
                }
                if (cameraIntent != null) cameraIntents.add(cameraIntent)
            }
            if (cameraIntents.isNotEmpty()) {
                val initialIntents: Array<android.os.Parcelable> = cameraIntents
                    .map { it as android.os.Parcelable }
                    .toTypedArray()
                chooser.putExtra(Intent.EXTRA_INITIAL_INTENTS, initialIntents)
                val firstUri = pendingCaptureUris.firstOrNull()
                if (firstUri != null) {
                    val clip = ClipData.newRawUri("captures", firstUri)
                    pendingCaptureUris.drop(1).forEach { uri -> clip.addItem(ClipData.Item(uri)) }
                    chooser.clipData = clip
                }
                chooser.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            }
            fileChooserLauncher.launch(chooser)
        } catch (e: Exception) {
            cancelPendingFileChooser()
        }
    }

    private fun createCameraCaptureIntent(action: String, suffix: String): Intent? {
        return try {
            val dir = File(cacheDir, "uploads").apply { mkdirs() }
            val now = System.currentTimeMillis()
            dir.listFiles()?.forEach { file ->
                if (now - file.lastModified() > CAMERA_CAPTURE_TTL_MS) {
                    runCatching { file.delete() }
                }
            }
            val file = File.createTempFile("capture_", suffix, dir)
            pendingCaptureFiles.add(file)
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            pendingCaptureUris.add(uri)
            Intent(action).apply {
                putExtra(MediaStore.EXTRA_OUTPUT, uri)
                clipData = ClipData.newRawUri("output", uri)
                addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun deliverFileChooserResult(result: ActivityResult) {
        if (pendingFileCallback == null) {
            pendingCaptureFiles.clear()
            pendingCaptureUris.clear()
            return
        }
        try {
            if (result.resultCode != Activity.RESULT_OK) {
                deliverFileChooser(null)
                return
            }
            val data = result.data
            val uris = mutableListOf<Uri>()
            val clip = data?.clipData
            if (clip != null) {
                for (index in 0 until clip.itemCount) {
                    clip.getItemAt(index)?.uri?.let { uris.add(it) }
                }
            }
            if (uris.isEmpty()) {
                data?.data?.let { uris.add(it) }
            }
            if (uris.isEmpty()) {
                // Camera capture returns no data Intent when EXTRA_OUTPUT is set.
                val captured = pendingCaptureFiles.firstOrNull { it.exists() && it.length() > 0 }
                if (captured != null) {
                    uris.add(FileProvider.getUriForFile(this, "$packageName.fileprovider", captured))
                }
            }
            val limit = if (pendingFileChooserParams?.mode == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE) {
                Int.MAX_VALUE
            } else {
                1
            }
            val selected = uris.distinct().take(limit)
            deliverFileChooser(if (selected.isEmpty()) null else selected.toTypedArray())
        } catch (e: Exception) {
            deliverFileChooser(null)
        }
    }

    private fun deliverFileChooser(value: Array<Uri>?) {
        val callback = pendingFileCallback ?: return
        pendingFileCallback = null
        pendingFileChooserParams = null
        try {
            callback.onReceiveValue(value)
        } catch (_: Exception) {
        }
        // Keep non-empty capture files: WebView reads them asynchronously after the callback returns.
        pendingCaptureFiles.filter { it.length() == 0L }.forEach { runCatching { it.delete() } }
        pendingCaptureFiles.clear()
        pendingCaptureUris.clear()
    }

    private fun cancelPendingFileChooser() {
        if (pendingFileCallback != null) {
            deliverFileChooser(null)
        } else {
            pendingCaptureFiles.clear()
            pendingCaptureUris.clear()
        }
    }

    // endregion

    // region Camera / microphone permission requests from the page

    private fun permissionForResource(resource: String): String? = when (resource) {
        PermissionRequest.RESOURCE_AUDIO_CAPTURE -> Manifest.permission.RECORD_AUDIO
        PermissionRequest.RESOURCE_VIDEO_CAPTURE -> Manifest.permission.CAMERA
        else -> null
    }

    private fun isArenaHttpsOrigin(origin: Uri?): Boolean {
        if (origin == null) return false
        val scheme = origin.scheme?.lowercase(Locale.US) ?: return false
        val host = origin.host?.lowercase(Locale.US) ?: return false
        return scheme == "https" && (host == "arena.ai" || host.endsWith(".arena.ai"))
    }

    private fun handleWebPermissionRequest(request: PermissionRequest?) {
        if (request == null) return
        if (!isArenaHttpsOrigin(request.origin)) {
            runCatching { request.deny() }
            return
        }
        pendingWebPermission?.let { old -> runCatching { old.deny() } }
        pendingWebPermission = null
        val resources = request.resources ?: emptyArray()
        val needed = resources.mapNotNull { permissionForResource(it) }.distinct()
        if (needed.isEmpty()) {
            runCatching { request.deny() }
            return
        }
        val missing = needed.filter { !hasPermission(it) }
        if (missing.isEmpty()) {
            grantWebPermission(request, resources)
            return
        }
        pendingWebPermission = request
        try {
            webPermissionLauncher.launch(missing.toTypedArray())
        } catch (e: Exception) {
            pendingWebPermission = null
            runCatching { request.deny() }
        }
    }

    private fun finishWebPermissionRequest() {
        val request = pendingWebPermission ?: return
        pendingWebPermission = null
        val resources = request.resources ?: emptyArray()
        val grantable = resources.filter { resource ->
            permissionForResource(resource)?.let { hasPermission(it) } == true
        }
        if (grantable.isEmpty()) {
            runCatching { request.deny() }
        } else {
            runCatching { request.grant(grantable.toTypedArray()) }
                .onFailure { runCatching { request.deny() } }
        }
    }

    private fun grantWebPermission(request: PermissionRequest, resources: Array<String>) {
        val grantable = resources.filter { permissionForResource(it) != null }
        if (grantable.isEmpty()) {
            runCatching { request.deny() }
        } else {
            runCatching { request.grant(grantable.toTypedArray()) }
                .onFailure { runCatching { request.deny() } }
        }
    }

    // endregion

    // region Downloads (DownloadManager + blob:/data: bridge)

    private fun handleDownload(
        source: WebView,
        url: String,
        userAgent: String?,
        contentDisposition: String?,
        mimeType: String?,
        contentLength: Long
    ) {
        if (url.startsWith("blob:") || url.startsWith("data:")) {
            if (source !== webView) {
                toast("Download isn't supported in this window")
                return
            }
            startBlobOrDataDownload(url, contentDisposition, mimeType)
            return
        }
        if (!url.startsWith("https://", ignoreCase = true)) {
            if (url.startsWith("http://", ignoreCase = true)) openExternal(url) else toast("Unsupported download link")
            return
        }
        startHttpDownload(url, userAgent, contentDisposition, mimeType)
    }

    private fun startHttpDownload(
        url: String,
        userAgent: String?,
        contentDisposition: String?,
        mimeType: String?
    ) {
        val fileName = suggestedDownloadName(url, contentDisposition, mimeType)
        val enqueue: (Boolean) -> Unit = { useAppDir ->
            enqueueDownloadManager(url, userAgent, mimeType, fileName, useAppDir)
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q && !hasPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)) {
            requestLegacyStorage(onGranted = { enqueue(false) }, onDenied = { enqueue(true) })
        } else {
            enqueue(false)
        }
    }

    private fun enqueueDownloadManager(
        url: String,
        userAgent: String?,
        mimeType: String?,
        fileName: String,
        useAppDir: Boolean
    ) {
        try {
            val request = DownloadManager.Request(Uri.parse(url))
            if (!mimeType.isNullOrBlank()) request.setMimeType(mimeType)
            request.addRequestHeader("User-Agent", userAgent?.takeIf { it.isNotBlank() } ?: currentUserAgent)
            val cookie = CookieManager.getInstance().getCookie(url)
            if (!cookie.isNullOrBlank()) request.addRequestHeader("Cookie", cookie)
            request.setTitle(fileName)
            request.setDescription("Arena download")
            request.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            if (useAppDir) {
                request.setDestinationInExternalFilesDir(this, Environment.DIRECTORY_DOWNLOADS, fileName)
            } else {
                request.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)
            }
            request.setAllowedOverMetered(true)
            request.setAllowedOverRoaming(true)
            val manager = getSystemService(DOWNLOAD_SERVICE) as DownloadManager
            manager.enqueue(request)
            toast(if (useAppDir) "Download started (app storage): $fileName" else "Download started: $fileName")
        } catch (e: Exception) {
            if (!useAppDir && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                enqueueDownloadManager(url, userAgent, mimeType, fileName, useAppDir = true)
            } else {
                toast("Download failed: ${e.message ?: "unknown error"}")
            }
        }
    }

    private fun startBlobOrDataDownload(url: String, contentDisposition: String?, mimeType: String?) {
        val fileName = suggestedDownloadName(url, contentDisposition, mimeType)
        val mime = mimeType?.takeIf { it.isNotBlank() } ?: if (url.startsWith("data:", ignoreCase = true)) {
            url.substring(5).substringBefore(',').substringBefore(';').ifBlank { "application/octet-stream" }
        } else {
            "application/octet-stream"
        }
        val run: () -> Unit = { executeBlobDownloadScript(url, fileName, mime) }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q && !hasPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)) {
            // Both paths are safe: granted writes to public Downloads, denied falls back to app storage.
            requestLegacyStorage(onGranted = { run() }, onDenied = { run() })
        } else {
            run()
        }
    }

    private fun executeBlobDownloadScript(url: String, fileName: String, mimeType: String) {
        val script = buildBlobDownloadScript(url, fileName, mimeType, downloadBridge.newToken())
        webView.evaluateJavascript(script, null)
    }

    private fun requestLegacyStorage(onGranted: () -> Unit, onDenied: () -> Unit) {
        pendingStorageDeniedAction?.invoke()
        pendingStorageAction = onGranted
        pendingStorageDeniedAction = onDenied
        try {
            storagePermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        } catch (e: Exception) {
            pendingStorageAction = null
            pendingStorageDeniedAction = null
            onDenied()
        }
    }

    // endregion
}