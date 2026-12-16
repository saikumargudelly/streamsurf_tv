 package dev.veyra.tv.browser.ui

import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.media.AudioManager
import android.net.Uri
import android.net.http.SslError
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.Keep
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import dev.veyra.tv.browser.BuildConfig
import dev.veyra.tv.browser.R
import dev.veyra.tv.browser.databinding.ActivityMainBinding
import dev.veyra.tv.browser.engine.VeyraWebChromeClient
import dev.veyra.tv.browser.engine.VeyraWebViewClient
import dev.veyra.tv.browser.engine.VeyraWebViewController
import dev.veyra.tv.browser.filter.ContentBlocker
import dev.veyra.tv.browser.navigation.NetworkMonitor
import dev.veyra.tv.browser.navigation.UrlHandler
import dev.veyra.tv.browser.security.SecurityPolicy
import dev.veyra.tv.browser.storage.Bookmark
import dev.veyra.tv.browser.storage.BrowserPreferences
import dev.veyra.tv.browser.storage.CacheManager
import dev.veyra.tv.browser.storage.ContinueWatchingThumbCache
import dev.veyra.tv.browser.storage.FaviconCache
import dev.veyra.tv.browser.storage.HeroThumbnailCache
import dev.veyra.tv.browser.storage.TabSession
import dev.veyra.tv.browser.ui.ott.OttPlatformRegistry
import dev.veyra.tv.browser.update.GitHubUpdateChecker
import java.net.InetAddress
import java.util.concurrent.Executors

/**
 * Main Android TV Browser Activity.
 * Provides remote-friendly D-pad navigation, single active WebView management,
 * OTT shortcuts (Desktop + TV QR Activate), and HTML5 video fullscreen support.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var controller: VeyraWebViewController
    private lateinit var webChromeClient: VeyraWebChromeClient
    private lateinit var webViewClient: VeyraWebViewClient
    private lateinit var pointerController: VirtualPointerController
    private lateinit var networkMonitor: NetworkMonitor
    private var networkBannerAutoHideRunnable: Runnable? = null
    private val handler = Handler(Looper.getMainLooper())
    private var isNavToolbarVisible: Boolean = true
    private var isPageLoading: Boolean = false
    private var isMoreDropdownOpen: Boolean = false
    private val toolbarAutoHideRunnable = Runnable {
        if (!isFinishing && !isDestroyed && binding.browserContainer.visibility == View.VISIBLE) {
            if (!isMoreDropdownOpen && !binding.navToolbar.hasFocus()) {
                hideNavToolbar()
            } else {
                scheduleToolbarAutoHide()
            }
        }
    }

    private fun scheduleToolbarAutoHide() {
        handler.removeCallbacks(toolbarAutoHideRunnable)
        if (binding.browserContainer.visibility == View.VISIBLE) {
            handler.postDelayed(toolbarAutoHideRunnable, 5_000L)
        }
    }
    private var consumedActionDownKey: Int = KeyEvent.KEYCODE_UNKNOWN
    private var pointerOverrideHost: String? = null
    private var pendingReleaseUpdate: GitHubUpdateChecker.ReleaseInfo? = null
    private var isDownloadingUpdate: Boolean = false
    private var isActivityResumed: Boolean = false
    private var pendingRendererRecovery: Boolean = false
    private var pendingRendererCrashDidCrash: Boolean = false
    private var lastProgressUiValue: Int = -1
    private var lastProgressUiUpdateMs: Long = 0L
    private val dnsExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "VeyraDnsPrewarm").apply { isDaemon = true }
    }
    private val idleParkRunnable = Runnable {
        if (!isFinishing && !isDestroyed && binding.browserContainer.visibility != View.VISIBLE) {
            controller.parkIdleWebView {
                !isFinishing && !isDestroyed && binding.browserContainer.visibility != View.VISIBLE
            }
        }
    }

    fun showNavToolbar() {
        binding.navToolbar.animate().cancel()
        isNavToolbarVisible = true
        binding.navToolbar.visibility = View.VISIBLE
        binding.navToolbar.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        binding.navToolbar.bringToFront()
        binding.navToolbar.animate()
            .translationY(0f)
            .alpha(1f)
            .setDuration(180L)
            .withLayer()
            .start()
        scheduleToolbarAutoHide()
    }

    fun hideNavToolbar() {
        handler.removeCallbacks(toolbarAutoHideRunnable)
        binding.navToolbar.animate().cancel()
        isNavToolbarVisible = false
        binding.navToolbar.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        if (binding.navToolbar.hasFocus()) {
            binding.navToolbar.clearFocus()
            val targetFocus = if (webChromeClient.isFullscreen) {
                binding.fullscreenContainer.getChildAt(0)
            } else {
                controller.webView
            }
            targetFocus?.requestFocus()
        }
        val hideDistance = if (binding.navToolbar.height > 0) binding.navToolbar.height.toFloat() else (56f * resources.displayMetrics.density)
        binding.navToolbar.animate()
            .translationY(-hideDistance)
            .alpha(0f)
            .setDuration(180L)
            .withLayer()
            .withEndAction {
                if (!isNavToolbarVisible) {
                    binding.navToolbar.visibility = View.GONE
                }
            }
            .start()
    }

        // --- Lifecycle ---

        override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        window.setBackgroundDrawable(null)

        setupController()
        setupPointerController()
        networkMonitor = NetworkMonitor(this) { isOnline ->
            handleNetworkStateChanged(isOnline)
        }
        setupHomeActions()
        setupToolbarActions()

        savedInstanceState?.let {
            controller.restoreState(it)
        }

        // Browser starts on Home screen, keep WebView paused initially unless intent immediately loads URL
        if (intent?.action != Intent.ACTION_VIEW) {
            controller.onPause()
            controller.setRendererActive(false)
        }
        handleIncomingIntent(intent)
        scheduleDeferredStartupWork()
    }

    private fun scheduleDeferredStartupWork() {
        // Defer WebView warm-up, Safe Browsing, auto-trim, & GitHub update check until after first Home frame
        window.decorView.post {
            if (controller.webView == null && !isFinishing && !isDestroyed) {
                val wv = controller.initializeWebView(webViewClient, webChromeClient)
                if (wv == null) {
                    showHomeScreen()
                } else {
                    attachContinueWatchingBridge(wv)
                    if (binding.browserContainer.visibility != View.VISIBLE) {
                        controller.onPause()
                        controller.setRendererActive(false)
                    }
                }
            }
            try {
                if (WebViewFeature.isFeatureSupported(WebViewFeature.START_SAFE_BROWSING)) {
                    WebViewCompat.startSafeBrowsing(applicationContext) { _ -> }
                }
            } catch (_: Throwable) {}

            CacheManager.autoTrimIfNeeded(
                this,
                webViewProvider = { controller.webView },
                isFullscreenPlaying = { webChromeClient.isFullscreen }
            )

            dnsExecutor.execute {
                val hosts = listOf("www.youtube.com", "i.ytimg.com", "googlevideo.com")
                for (host in hosts) {
                    try {
                        InetAddress.getByName(host)
                    } catch (_: Throwable) {}
                }
            }

            GitHubUpdateChecker.checkForUpdateOnStartup(this) { release ->
                if (!isFinishing && !isDestroyed) {
                    pendingReleaseUpdate = release
                    binding.btnHomeUpdate.text = "Update Available (${release.tagName})"
                    binding.btnHomeUpdate.visibility = View.VISIBLE
                }
            }
        }
    }

    private fun setupPointerController() {
        pointerController = VirtualPointerController(
            cursorView = binding.tvCursorView,
            webViewProvider = { controller.webView },
            container = binding.rootContainer,
            toolbarProvider = { binding.navToolbar },
            homeScrollProvider = { binding.homeContainer },
            horizontalShelvesProvider = {
                listOf(
                    binding.scrollShelfStreaming,
                    binding.scrollShelfBookmarks
                )
            },
            fullscreenTargetProvider = {
                if (webChromeClient.isFullscreen) binding.fullscreenContainer else null
            }
        )
        pointerController.initialize()
        pointerController.onCursorNearTopToolbar = { nearTop ->
            if (binding.browserContainer.visibility == View.VISIBLE && pointerController.isPointerModeActive) {
                if (nearTop && !isNavToolbarVisible) {
                    showNavToolbar()
                } else if (!nearTop && isNavToolbarVisible && !binding.navToolbar.hasFocus()) {
                    hideNavToolbar()
                }
            }
        }
        pointerController.onPointerAutoHidden = {
            updatePointerStatusUI(false)
            restoreNonCursorFocus()
        }
        updatePointerStatusUI(pointerController.isPointerModeActive)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
        scheduleDeferredStartupWork()
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_VIEW) {
            val data: Uri? = intent.data
            data?.toString()?.let { url ->
                loadWebPage(url)
            }
        }
    }

    private fun setupController() {
        controller = VeyraWebViewController(this, binding.webViewContainer)
        controller.setOnExitToHomeRequested {
            if (binding.browserContainer.visibility == View.VISIBLE) {
                showHomeScreen()
            }
        }

        webChromeClient = VeyraWebChromeClient(
            fullscreenContainer = binding.fullscreenContainer,
            mainContainer = binding.browserContainer,
            onProgressChangedCallback = { progress ->
                val now = SystemClock.uptimeMillis()
                if (progress in 1..99) {
                    if (progress != lastProgressUiValue &&
                        (progress - lastProgressUiValue >= 5 || now - lastProgressUiUpdateMs >= 60L)
                    ) {
                        lastProgressUiValue = progress
                        lastProgressUiUpdateMs = now
                        if (binding.pageProgressBar.visibility != View.VISIBLE) {
                            binding.pageProgressBar.visibility = View.VISIBLE
                            binding.pageProgressBar.alpha = 1f
                        }
                        binding.pageProgressBar.setProgress(progress, true)
                    }
                } else {
                    lastProgressUiValue = -1
                    lastProgressUiUpdateMs = now
                    binding.pageProgressBar.animate()
                        .alpha(0f)
                        .setDuration(250)
                        .withEndAction { binding.pageProgressBar.visibility = View.GONE }
                        .start()
                }
            },
            onTitleReceivedCallback = { title ->
                if (!title.isNullOrEmpty() && binding.browserContainer.visibility == View.VISIBLE) {
                    binding.tvCurrentUrl.text = title
                    val currentUrl = controller.webView?.url
                    if (!currentUrl.isNullOrBlank()) {
                        updateLastVisited(currentUrl, title)
                    }
                }
            },
            onFullscreenStateChanged = { isFullscreen ->
                if (isFullscreen) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    requestPlaybackAudioFocus()
                    hideNavToolbar()
                    pointerController.setFullscreenMode(true)
                    if (pointerController.isPointerModeActive) {
                        binding.tvCursorView.bringToFront()
                    }
                } else {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    abandonPlaybackAudioFocus()
                    val inTv = isTvAppUrl(controller.webView?.url ?: "")
                    if (!inTv) {
                        showNavToolbar()
                    }
                    pointerController.setFullscreenMode(false)
                    if (!pointerController.isPointerModeActive) {
                        controller.webView?.requestFocus()
                    }
                }
            },
            onFaviconReceivedCallback = { favicon ->
                val currentUrl = controller.webView?.url
                if (!currentUrl.isNullOrBlank()) {
                    FaviconCache.put(this, currentUrl, favicon)
                }
            },
            onCloseWindowCallback = {
                showHomeScreen()
            }
        )

        webViewClient = VeyraWebViewClient(
            onPageStartedCallback = { url ->
                setPageLoadingState(true)
                binding.tvCurrentUrl.text = url
                updateBookmarkButtonState(url)
                if (binding.browserContainer.visibility == View.VISIBLE) {
                    applyAutoPointerModeForUrl(url)
                }
            },
            onPageFinishedCallback = { url ->
                setPageLoadingState(false)
                if (url != "about:blank") {
                    binding.tvCurrentUrl.text = url
                    updateToolbarNavigationState()
                    controller.applyZoom()
                    updateBookmarkButtonState(url)
                    updateLastVisited(url, controller.webView?.title)
                }
            },
            onSslErrorCallback = { url, error ->
                setPageLoadingState(false)
                showSslWarningDialog(url, error)
            },
            onRendererCrashCallback = { didCrash ->
                setPageLoadingState(false)
                controller.clearDeadWebViewReference()
                if (!isActivityResumed) {
                    pendingRendererRecovery = true
                    pendingRendererCrashDidCrash = didCrash
                } else {
                    Toast.makeText(this, getString(R.string.renderer_crashed_message), Toast.LENGTH_LONG).show()
                    controller.recoverRenderer(webViewClient, webChromeClient, didCrash = didCrash) {
                        showHomeScreen()
                        Toast.makeText(this, "Page stopped responding due to system memory or decoder limits.", Toast.LENGTH_LONG).show()
                    }
                }
            },
            isDesktopModeSupplier = { controller.isDesktopMode },
            onHistoryUpdatedCallback = { url ->
                updateToolbarNavigationState()
                updateLastVisited(url, controller.webView?.title)
            },
            onPageErrorCallback = {
                setPageLoadingState(false)
            }
        )

        // WebView is lazily initialized after the first Home frame (or immediately in loadWebPage)
        if (intent?.action == Intent.ACTION_VIEW) {
            if (controller.initializeWebView(webViewClient, webChromeClient) == null) {
                showHomeScreen()
            }
        }
    }

    private fun setupHomeActions() {
        binding.btnTileSettings.setOnClickListener {
            showHomeSettingsDialog()
        }
        binding.btnTileCache.setOnClickListener {
            showCacheManagerDialog()
        }
        binding.btnHomeUpdate.setOnClickListener {
            val release = pendingReleaseUpdate ?: return@setOnClickListener
            if (isDownloadingUpdate) {
                Toast.makeText(this, "Downloading ${release.tagName}...", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val notesSummary = release.releaseNotes
                .ifBlank { "Bug fixes and TV performance improvements." }
                .take(800)
            AlertDialog.Builder(this)
                .setTitle("StreamSurf TV ${release.tagName} Available")
                .setMessage(
                    "Current version: v${BuildConfig.VERSION_NAME}\n\n" +
                        "Release Notes:\n$notesSummary"
                )
                .setPositiveButton("Download & Install") { _, _ ->
                    GitHubUpdateChecker.downloadAndInstallUpdate(this, release) { downloading, error ->
                        isDownloadingUpdate = downloading
                        if (downloading) {
                            binding.btnHomeUpdate.text = "Downloading..."
                        } else {
                            binding.btnHomeUpdate.text = "Update Available (${release.tagName})"
                            if (error != null) {
                                Toast.makeText(this, "Update download failed: $error", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                }
                .setNegativeButton("Later", null)
                .show()
        }

        // Go / Surf button
        binding.btnGo.setOnClickListener {
            val query = binding.inputUrlOrSearch.text.toString()
            if (query.isNotBlank()) {
                val targetUrl = UrlHandler.resolveInput(query)
                loadWebPage(targetUrl)
            }
        }

        // Search Input IME Action
        binding.inputUrlOrSearch.setOnEditorActionListener { _, actionId, event ->
            if (actionId == EditorInfo.IME_ACTION_GO ||
                (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
            ) {
                val query = binding.inputUrlOrSearch.text.toString()
                if (query.isNotBlank()) {
                    val targetUrl = UrlHandler.resolveInput(query)
                    loadWebPage(targetUrl)
                    true
                } else {
                    false
                }
            } else {
                false
            }
        }

        // Search text watcher to toggle Clear button visibility & D-pad navigation
        binding.inputUrlOrSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val hasText = !s.isNullOrEmpty()
                binding.btnClearSearch.visibility = if (hasText) View.VISIBLE else View.GONE
                binding.inputUrlOrSearch.nextFocusRightId = if (hasText) R.id.btnClearSearch else R.id.btnGo
                binding.btnGo.nextFocusLeftId = if (hasText) R.id.btnClearSearch else R.id.inputUrlOrSearch
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        // Search capsule focus glow & auto-scroll home container to top
        binding.inputUrlOrSearch.setOnFocusChangeListener { _, hasFocus ->
            binding.searchBarLayout.isActivated = hasFocus
            if (hasFocus) {
                binding.homeContainer.smoothScrollTo(0, 0)
            }
        }
        binding.btnGo.setOnFocusChangeListener { _, hasFocus ->
            binding.searchBarLayout.isActivated = hasFocus || binding.inputUrlOrSearch.hasFocus() || binding.btnClearSearch.hasFocus()
        }
        binding.btnClearSearch.setOnFocusChangeListener { _, hasFocus ->
            binding.searchBarLayout.isActivated = hasFocus || binding.inputUrlOrSearch.hasFocus() || binding.btnGo.hasFocus()
        }

        // Clear Search text action
        binding.btnClearSearch.setOnClickListener {
            binding.inputUrlOrSearch.text?.clear()
            binding.inputUrlOrSearch.requestFocus()
        }

        binding.btnTopTheme.setOnClickListener {
            Toast.makeText(this, "StreamSurf TV Obsidian Theme active", Toast.LENGTH_SHORT).show()
        }

        // Top Navigation Category Pills (Home, Streaming, Bookmarks, History, Tabs)
        binding.btnNavPillHome.setOnClickListener {
            showHomePage()
        }
        binding.btnNavPillStreaming.setOnClickListener {
            showHomePage()
            selectNavPill(binding.btnNavPillStreaming)
            binding.homeContainer.smoothScrollTo(0, binding.scrollShelfStreaming.top - 20)
            binding.tileYoutube.requestFocus()
        }
        binding.btnNavPillBookmarks.setOnClickListener {
            showHomePage()
            selectNavPill(binding.btnNavPillBookmarks)
            if (binding.scrollShelfBookmarks.visibility == View.VISIBLE) {
                binding.homeContainer.smoothScrollTo(0, binding.scrollShelfBookmarks.top - 20)
                binding.containerBookmarks.getChildAt(0)?.requestFocus()
            } else {
                showBookmarksDialog()
            }
        }
        binding.btnNavPillHistory.setOnClickListener {
            showHistoryPage()
        }
        binding.btnNavPillTabs.setOnClickListener {
            showTabsPage()
        }

        // Top Search Action Button: Toggles expandable search bar
        binding.btnTopSearch.setOnClickListener {
            val isCurrentlyVisible = binding.searchBarLayout.visibility == View.VISIBLE
            binding.searchBarLayout.visibility = if (isCurrentlyVisible) View.GONE else View.VISIBLE
            updateDpadFocusGraph()
            if (!isCurrentlyVisible) {
                binding.inputUrlOrSearch.requestFocus()
            }
        }

        // Hero Continue Card: Dynamic Resume & Open new tab (crisp high-resolution thumbnail, no blur)
        updateHeroCard()
        binding.cardHeroContinue.isFocusable = false
        binding.btnHeroResume.setOnClickListener {
            val lastUrl = BrowserPreferences.getLastVisitedUrl(this)
            loadWebPage(lastUrl)
            controller.webView?.post {
                controller.webView?.requestFocus()
            }
        }
        binding.btnHeroNewTab.setOnClickListener {
            binding.searchBarLayout.visibility = View.VISIBLE
            updateDpadFocusGraph()
            binding.inputUrlOrSearch.requestFocus()
        }

        // Top Horizontal Quick Control Buttons
        binding.btnTileShield.setOnClickListener {
            toggleShield()
        }

        binding.btnTilePointer.setOnClickListener {
            togglePointerMode()
        }

        binding.btnTileSignInCode.setOnClickListener {
            handleQrLoginAction()
        }

        // Streaming Shelf Apps (Official OTT Platforms)
        binding.tileYoutube.setOnClickListener { loadWebPage("https://www.youtube.com/tv") }
        binding.tilePrime.setOnClickListener { loadWebPage("https://www.primevideo.com") }
        binding.tileHotstar.setOnClickListener { loadWebPage("https://www.hotstar.com") }
        binding.tileNetflix.setOnClickListener { loadWebPage("https://www.netflix.com") }
        binding.tileSonyLiv.setOnClickListener { loadWebPage("https://www.sonyliv.com") }
        binding.tileZee5.setOnClickListener { loadWebPage("https://www.zee5.com") }
        binding.tileJioCinema.setOnClickListener { loadWebPage("https://www.jiocinema.com") }
        binding.tileAppleTv.setOnClickListener { loadWebPage("https://tv.apple.com") }
        binding.tileAddShortcut.setOnClickListener { showBookmarksDialog() }

        // Attach SmartTube GPU-Accelerated Focus Motion to All Shelves & Elements
        val streamingTiles = listOf(
            binding.tileYoutube,
            binding.tilePrime,
            binding.tileHotstar,
            binding.tileNetflix,
            binding.tileSonyLiv,
            binding.tileZee5,
            binding.tileJioCinema,
            binding.tileAppleTv
        )
        streamingTiles.forEach { tile ->
            TvMotionHelper.attachTvFocusAnimation(
                tile,
                parentHorizontalScroll = binding.scrollShelfStreaming,
                parentVerticalScroll = binding.homeContainer
            )
        }

        updateDpadFocusGraph()

        // Attach focus motion to Nav Pills, Hero Card, Control Icons, and Header elements
        listOf(
            binding.btnNavPillHome,
            binding.btnNavPillStreaming,
            binding.btnNavPillBookmarks,
            binding.btnNavPillHistory,
            binding.btnNavPillTabs
        ).forEach { pill ->
            TvMotionHelper.attachTvFocusAnimation(pill, scaleFactor = 1.05f, parentVerticalScroll = binding.homeContainer)
        }
        TvMotionHelper.attachTvFocusAnimation(binding.btnTopSearch, scaleFactor = 1.08f, parentVerticalScroll = binding.homeContainer)
        TvMotionHelper.attachTvFocusAnimation(binding.btnHeroResume, scaleFactor = 1.05f, elevationDp = 0f, parentVerticalScroll = binding.homeContainer)
        TvMotionHelper.attachTvFocusAnimation(binding.btnHeroNewTab, scaleFactor = 1.05f, elevationDp = 0f, parentVerticalScroll = binding.homeContainer)
        TvMotionHelper.attachTvFocusAnimation(binding.btnTileShield, scaleFactor = 1.08f, parentVerticalScroll = binding.homeContainer)
        TvMotionHelper.attachTvFocusAnimation(binding.btnTilePointer, scaleFactor = 1.08f, parentVerticalScroll = binding.homeContainer)
        TvMotionHelper.attachTvFocusAnimation(binding.btnGo, scaleFactor = 1.06f, parentVerticalScroll = binding.homeContainer)
        TvMotionHelper.attachTvFocusAnimation(binding.btnClearSearch, scaleFactor = 1.06f, parentVerticalScroll = binding.homeContainer)

        selectNavPill(binding.btnNavPillHome)
        pointerOverrideHost = null
        pointerController.setPointerMode(false)
        updateShieldStatusUI(ContentBlocker.isEnabled)
        updatePointerStatusUI(false)
        refreshBookmarksShelf()
        binding.homeContainer.scrollTo(0, 0)
        if (!pointerController.isPointerModeActive) {
            binding.btnHeroResume.post {
                if (isFinishing || isDestroyed) return@post
                if (binding.homeContainer.visibility == View.VISIBLE && binding.btnHeroResume.visibility == View.VISIBLE) {
                    binding.homeContainer.scrollTo(0, 0)
                    binding.btnHeroResume.requestFocus()
                }
            }
        }
    }

    private fun selectNavPill(selected: android.widget.TextView) {
        listOf(
            binding.btnNavPillHome,
            binding.btnNavPillStreaming,
            binding.btnNavPillBookmarks,
            binding.btnNavPillHistory,
            binding.btnNavPillTabs
        ).forEach { pill ->
            pill.isSelected = (pill == selected)
        }
    }

    private fun updateDpadFocusGraph() {
        val searchVisible = binding.searchBarLayout.visibility == View.VISIBLE
        if (searchVisible) {
            binding.btnTopSearch.nextFocusDownId = R.id.inputUrlOrSearch
            binding.btnNavPillHome.nextFocusDownId = R.id.inputUrlOrSearch
            binding.btnNavPillStreaming.nextFocusDownId = R.id.inputUrlOrSearch
            binding.btnNavPillBookmarks.nextFocusDownId = R.id.inputUrlOrSearch
            binding.btnNavPillHistory.nextFocusDownId = R.id.inputUrlOrSearch
            binding.btnNavPillTabs.nextFocusDownId = R.id.inputUrlOrSearch
            binding.btnTileShield.nextFocusDownId = R.id.inputUrlOrSearch
            binding.btnTilePointer.nextFocusDownId = R.id.inputUrlOrSearch

            binding.inputUrlOrSearch.nextFocusUpId = R.id.btnTopSearch
            binding.inputUrlOrSearch.nextFocusDownId = R.id.btnHeroResume
            binding.btnClearSearch.nextFocusUpId = R.id.btnTopSearch
            binding.btnClearSearch.nextFocusDownId = R.id.btnHeroResume
            binding.btnGo.nextFocusUpId = R.id.btnTopSearch
            binding.btnGo.nextFocusDownId = R.id.btnHeroResume

            binding.btnHeroResume.nextFocusUpId = R.id.inputUrlOrSearch
            binding.btnHeroNewTab.nextFocusUpId = R.id.inputUrlOrSearch
        } else if (binding.layoutHistoryPage.visibility == View.VISIBLE) {
            binding.btnNavPillHome.nextFocusDownId = R.id.btnClearHistory
            binding.btnNavPillStreaming.nextFocusDownId = R.id.btnClearHistory
            binding.btnNavPillBookmarks.nextFocusDownId = R.id.btnClearHistory
            binding.btnNavPillHistory.nextFocusDownId = R.id.btnClearHistory
            binding.btnNavPillTabs.nextFocusDownId = R.id.btnClearHistory
            binding.btnTopSearch.nextFocusDownId = R.id.btnClearHistory
            binding.btnTileShield.nextFocusDownId = R.id.btnClearHistory
            binding.btnTilePointer.nextFocusDownId = R.id.btnClearHistory

            binding.btnClearHistory.nextFocusUpId = R.id.btnNavPillHistory
        } else if (binding.layoutTabsPage.visibility == View.VISIBLE) {
            binding.btnNavPillHome.nextFocusDownId = R.id.btnTabsNewTab
            binding.btnNavPillStreaming.nextFocusDownId = R.id.btnTabsNewTab
            binding.btnNavPillBookmarks.nextFocusDownId = R.id.btnTabsNewTab
            binding.btnNavPillHistory.nextFocusDownId = R.id.btnTabsNewTab
            binding.btnNavPillTabs.nextFocusDownId = R.id.btnTabsNewTab
            binding.btnTopSearch.nextFocusDownId = R.id.btnTabsNewTab
            binding.btnTileShield.nextFocusDownId = R.id.btnTabsNewTab
            binding.btnTilePointer.nextFocusDownId = R.id.btnTabsNewTab

            binding.btnTabsNewTab.nextFocusUpId = R.id.btnNavPillTabs
            binding.btnTabsCloseAll.nextFocusUpId = R.id.btnNavPillTabs
            binding.btnTabsNewTab.nextFocusRightId = R.id.btnTabsCloseAll
            binding.btnTabsCloseAll.nextFocusLeftId = R.id.btnTabsNewTab
        } else {
            binding.btnNavPillHome.nextFocusDownId = R.id.btnHeroResume
            binding.btnNavPillStreaming.nextFocusDownId = R.id.btnHeroResume
            binding.btnNavPillBookmarks.nextFocusDownId = R.id.btnHeroResume
            binding.btnNavPillHistory.nextFocusDownId = R.id.btnHeroResume
            binding.btnNavPillTabs.nextFocusDownId = R.id.btnHeroResume
            binding.btnTopSearch.nextFocusDownId = R.id.btnHeroResume
            binding.btnTileShield.nextFocusDownId = R.id.btnHeroResume
            binding.btnTilePointer.nextFocusDownId = R.id.btnHeroResume

            binding.btnHeroResume.nextFocusUpId = R.id.btnNavPillHome
            binding.btnHeroNewTab.nextFocusUpId = R.id.btnTopSearch
        }

        binding.btnNavPillHome.nextFocusRightId = R.id.btnNavPillStreaming
        binding.btnNavPillStreaming.nextFocusLeftId = R.id.btnNavPillHome
        binding.btnNavPillStreaming.nextFocusRightId = R.id.btnNavPillBookmarks
        binding.btnNavPillBookmarks.nextFocusLeftId = R.id.btnNavPillStreaming
        binding.btnNavPillBookmarks.nextFocusRightId = R.id.btnNavPillHistory
        binding.btnNavPillHistory.nextFocusLeftId = R.id.btnNavPillBookmarks
        binding.btnNavPillHistory.nextFocusRightId = R.id.btnNavPillTabs
        binding.btnNavPillTabs.nextFocusLeftId = R.id.btnNavPillHistory
        binding.btnNavPillTabs.nextFocusRightId = R.id.btnTopSearch

        binding.btnTopSearch.nextFocusLeftId = R.id.btnNavPillTabs
        binding.btnTopSearch.nextFocusRightId = R.id.btnTileShield
        binding.btnTileShield.nextFocusLeftId = R.id.btnTopSearch
        binding.btnTileShield.nextFocusRightId = R.id.btnTilePointer
        binding.btnTilePointer.nextFocusLeftId = R.id.btnTileShield

        binding.btnHeroResume.nextFocusRightId = R.id.btnHeroNewTab
        binding.btnHeroNewTab.nextFocusLeftId = R.id.btnHeroResume
        val firstContinueCardId = if (
            binding.layoutContinueWatchingSection.visibility == View.VISIBLE &&
            binding.containerContinueWatching.childCount > 0
        ) {
            binding.containerContinueWatching.getChildAt(0).id.takeIf { it != View.NO_ID }
        } else {
            null
        }
        val heroDownTargetId = firstContinueCardId ?: R.id.tileYoutube
        binding.btnHeroResume.nextFocusDownId = heroDownTargetId
        binding.btnHeroNewTab.nextFocusDownId = heroDownTargetId

        listOf(
            binding.tileYoutube,
            binding.tilePrime,
            binding.tileHotstar,
            binding.tileNetflix,
            binding.tileSonyLiv,
            binding.tileZee5,
            binding.tileJioCinema,
            binding.tileAppleTv
        ).forEach { it.nextFocusUpId = R.id.btnHeroResume }
    }

    private fun setupToolbarActions() {
        binding.btnNavBack.setOnClickListener {
            if (controller.canGoBack()) {
                controller.goBack()
            } else {
                showHomeScreen()
            }
        }

        binding.btnNavForward.setOnClickListener {
            if (controller.canGoForward()) {
                controller.goForward()
            }
        }

        binding.btnNavReload.setOnClickListener {
            if (isPageLoading) {
                controller.webView?.stopLoading()
                setPageLoadingState(false)
            } else {
                controller.reload()
                Toast.makeText(this, "Page reloaded", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnNavHome.setOnClickListener {
            showHomeScreen()
        }

        binding.btnNavPointer.setOnClickListener {
            togglePointerMode()
        }

        binding.btnNavDesktop.isSelected = controller.isDesktopMode
        binding.btnNavDesktop.setOnClickListener {
            val isDesktop = controller.toggleDesktopMode()
            binding.btnNavDesktop.isSelected = isDesktop
            val message = if (isDesktop) {
                "Desktop Web Mode: ON (1440px High-Definition View)"
            } else {
                "Standard Web Mode: ON"
            }
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        }

        // Fullscreen Video Toggle Action
        binding.btnNavFullscreen.setOnClickListener {
            toggleFullscreen()
        }

        // Magnifier & Page Zoom Controls
        updateZoomLevelDisplay(controller.currentZoomPercent)
        binding.btnNavZoomIn.setOnClickListener {
            performZoomIn()
        }
        binding.btnNavZoomOut.setOnClickListener {
            performZoomOut()
        }
        binding.tvNavZoomLevel.setOnClickListener {
            val resetZoom = controller.resetZoom()
            updateZoomLevelDisplay(resetZoom)
            showZoomOverlay(resetZoom)
        }

        // Master TV Volume Controls for Pointer and Remote
        binding.btnNavVolumeDown.setOnClickListener {
            adjustMasterVolume(AudioManager.ADJUST_LOWER)
        }
        binding.btnNavVolumeUp.setOnClickListener {
            adjustMasterVolume(AudioManager.ADJUST_RAISE)
        }

        // In-App Ad & Tracker Blocker Shield Toggle
        binding.btnNavShield.setOnClickListener {
            toggleShield()
        }

        // Easy Phone QR & TV Code Sign-in Action
        binding.btnNavQrLogin.setOnClickListener {
            handleQrLoginAction()
        }
        binding.btnNavMore.setOnClickListener {
            showBrowserMoreDropdown()
        }
        listOf(
            binding.btnNavZoomOut,
            binding.tvNavZoomLevel,
            binding.btnNavZoomIn,
            binding.btnNavVolumeDown,
            binding.btnNavVolumeUp,
            binding.btnNavShield,
            binding.btnNavQrLogin
        ).forEach { it.visibility = View.GONE }

        // Bookmark Button Action
        binding.btnNavBookmark.setOnClickListener {
            toggleBookmarkCurrentPage()
        }
        binding.btnNavBookmark.setOnLongClickListener {
            showBookmarksDialog()
            true
        }

        binding.tvCurrentUrl.setOnClickListener {
            showEditUrlDialog()
        }

        // Attach smooth focus pulse animations to toolbar buttons
        val toolbarButtons = listOf(
            binding.btnNavBack,
            binding.btnNavForward,
            binding.btnNavReload,
            binding.btnNavHome,
            binding.btnNavPointer,
            binding.btnNavDesktop,
            binding.btnNavFullscreen,
            binding.btnNavZoomOut,
            binding.tvNavZoomLevel,
            binding.btnNavZoomIn,
            binding.btnNavVolumeDown,
            binding.btnNavVolumeUp,
            binding.btnNavShield,
            binding.btnNavQrLogin,
            binding.btnNavBookmark,
            binding.tvCurrentUrl
        )
        toolbarButtons.forEach { btn ->
            TvMotionHelper.attachToolbarFocusAnimation(btn)
        }
    }


    private fun handleQrLoginAction() {
        val currentUrl = controller.webView?.url ?: ""
        when {
            currentUrl.contains("youtube.com") -> {
                Toast.makeText(this, "Loading YouTube TV (Scan QR Code on screen)...", Toast.LENGTH_LONG).show()
                loadWebPage("https://www.youtube.com/tv")
            }
            currentUrl.contains("amazon.") || currentUrl.contains("primevideo.") -> {
                Toast.makeText(this, "Loading Prime Video Sign-In...", Toast.LENGTH_LONG).show()
                loadWebPage("https://www.primevideo.com/signin")
            }
            currentUrl.contains("hotstar.") -> {
                Toast.makeText(this, "Loading Hotstar QR Sign-In...", Toast.LENGTH_LONG).show()
                loadWebPage("https://www.hotstar.com/in/subscribe/sign-in")
            }
            currentUrl.contains("disney") -> {
                Toast.makeText(this, "Loading Disney+ TV Code Sign-In...", Toast.LENGTH_LONG).show()
                loadWebPage("https://www.disneyplus.com/begin")
            }
            currentUrl.contains("netflix") -> {
                Toast.makeText(this, "Loading Netflix TV Code Sign-In...", Toast.LENGTH_LONG).show()
                loadWebPage("https://www.netflix.com/tv8")
            }
            else -> {
                // Show Quick Activation Chooser Dialog
                val options = arrayOf(
                    "YouTube TV (Scan QR Code)",
                    "Amazon Prime Video (Sign-In)",
                    "Hotstar (Scan QR with Mobile App)",
                    "Disney+ (8-Digit Code)",
                    "Netflix TV (TV Code)"
                )
                AlertDialog.Builder(this)
                    .setTitle("Easy TV Sign-In (No Typing Required)")
                    .setItems(options) { _, which ->
                        when (which) {
                            0 -> loadWebPage("https://www.youtube.com/tv")
                            1 -> loadWebPage("https://www.primevideo.com/signin")
                            2 -> loadWebPage("https://www.hotstar.com/in/subscribe/sign-in")
                            3 -> loadWebPage("https://www.disneyplus.com/begin")
                            4 -> loadWebPage("https://www.netflix.com/tv8")
                        }
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        }
    }

    private fun showEditUrlDialog() {
        val currentUrl = controller.webView?.url ?: ""
        val input = EditText(this).apply {
            setText(currentUrl)
            setSingleLine(true)
            selectAll()
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
            hint = "Enter website URL or search term..."
            background = ContextCompat.getDrawable(this@MainActivity, R.drawable.bg_search_capsule_bar)
            setPadding(32, 24, 32, 24)
            imeOptions = EditorInfo.IME_ACTION_GO
        }

        val container = FrameLayout(this).apply {
            setPadding(40, 20, 40, 10)
            addView(input)
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle("Navigate or Search")
            .setView(container)
            .setPositiveButton("Go") { d, _ ->
                val query = input.text.toString().trim()
                if (query.isNotEmpty()) {
                    loadWebPage(query)
                }
                d.dismiss()
            }
            .setNegativeButton("Cancel") { d, _ ->
                d.dismiss()
                if (binding.browserContainer.visibility == View.VISIBLE) {
                    controller.webView?.requestFocus()
                }
            }
            .create()

        input.setOnEditorActionListener { _, actionId, event ->
            if (actionId == EditorInfo.IME_ACTION_GO ||
                (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
            ) {
                val query = input.text.toString().trim()
                if (query.isNotEmpty()) {
                    dialog.dismiss()
                    loadWebPage(query)
                    true
                } else {
                    false
                }
            } else {
                false
            }
        }

        dialog.show()
    }

    private fun isTvAppUrl(url: String): Boolean {
        val lower = url.lowercase()
        return lower.contains("youtube.com/tv") ||
                lower.contains("/tv#") ||
                lower.contains("netflix.com/tv") ||
                lower.contains("primevideo.com/mytv") ||
                lower.contains("hotstar.com/in/subscribe/sign-in") ||
                lower.contains("disneyplus.com/begin")
    }

    fun loadWebPage(url: String) {
        handler.removeCallbacks(idleParkRunnable)
        if (controller.webView == null) {
            val wv = controller.initializeWebView(webViewClient, webChromeClient)
            if (wv == null) {
                showHomeScreen()
                return
            }
        }
        controller.webView?.let { attachContinueWatchingBridge(it) }
        val resolved = UrlHandler.resolveInput(url)
        val targetHost = UrlHandler.extractHost(resolved)
        ContentBlocker.isEnabled = BrowserPreferences.getDomainShieldEnabled(
            this, targetHost, BrowserPreferences.isContentBlockerEnabled(this)
        )
        if (!isTvAppUrl(resolved)) {
            val domainDesktop = BrowserPreferences.getDomainDesktopMode(
                this, targetHost, BrowserPreferences.isDesktopMode(this)
            )
            controller.webView?.settings?.userAgentString =
                if (domainDesktop) SecurityPolicy.DESKTOP_USER_AGENT else null
        }
        if (binding.homeContainer.visibility == View.VISIBLE && currentFocus != null) {
            lastFocusedHomeView = currentFocus
        }
        binding.homeContainer.animate().cancel()
        binding.homeContainer.visibility = View.GONE
        binding.browserContainer.animate().cancel()
        binding.browserContainer.alpha = 0f
        binding.browserContainer.scaleX = 0.98f
        binding.browserContainer.scaleY = 0.98f
        binding.browserContainer.visibility = View.VISIBLE
        binding.browserContainer.animate()
            .alpha(1f)
            .scaleX(1.0f)
            .scaleY(1.0f)
            .setDuration(180L)
            .setInterpolator(android.view.animation.DecelerateInterpolator())
            .withLayer()
            .start()
        binding.tvCurrentUrl.text = resolved
        updateBookmarkButtonState(resolved)

        val hostTitle = when {
            resolved.contains("hotstar", ignoreCase = true) -> "Hotstar"
            resolved.contains("youtube.com/tv", ignoreCase = true) -> "YouTube TV"
            resolved.contains("youtube", ignoreCase = true) -> "YouTube"
            resolved.contains("primevideo", ignoreCase = true) || resolved.contains("amazon", ignoreCase = true) -> "Prime Video"
            resolved.contains("netflix", ignoreCase = true) -> "Netflix"
            resolved.contains("disney", ignoreCase = true) -> "Disney+"
            else -> UrlHandler.extractHost(resolved)
        }
        updateLastVisited(resolved, hostTitle)

        // Sync tab state
        val tabs = BrowserPreferences.getTabs(this)
        val activeTab = tabs.firstOrNull { it.isActive }
        if (activeTab != null) {
            val updated = tabs.map { if (it.id == activeTab.id) it.copy(url = resolved, title = hostTitle) else it }
            BrowserPreferences.saveTabs(this, updated)
        } else {
            BrowserPreferences.addTab(this, resolved, hostTitle)
        }

        applyAutoPointerModeForUrl(resolved)

        controller.setRendererActive(true)
        controller.onResume()
        if (controller.webView?.url != resolved) {
            setPageLoadingState(true)
            controller.loadUrl(resolved)
        }

        // Keep the navigation toolbar visible on regular sites, hidden in 10-foot TV apps
        if (isTvAppUrl(resolved)) {
            hideNavToolbar()
        } else {
            showNavToolbar()
        }
        binding.tvCurrentUrl.clearFocus()
        controller.webView?.requestFocus()
    }

    fun showHomeScreen() {
        val rawUrl = controller.webView?.url
        val currentUrl = if (controller.isAuthOrTrapUrl(rawUrl) && !controller.lastTvEntryUrl.isNullOrBlank()) {
            controller.lastTvEntryUrl
        } else {
            rawUrl
        }
        if (!currentUrl.isNullOrBlank()) {
            controller.webView?.let { wv ->
                wv.evaluateJavascript("window.__veyraFlushContinueWatching && window.__veyraFlushContinueWatching();", null)
                if (HeroThumbnailCache.get(this, currentUrl) == null) {
                    HeroThumbnailCache.captureFromWebView(this, currentUrl, wv) {
                        updateHeroCard()
                    }
                }
            }
            updateLastVisited(currentUrl, if (currentUrl == rawUrl) controller.webView?.title else "YouTube TV")
        }
        binding.browserContainer.animate().cancel()
        binding.browserContainer.visibility = View.GONE
        binding.fullscreenContainer.visibility = View.GONE
        if (binding.homeContainer.visibility == View.VISIBLE && currentFocus != null) {
            lastFocusedHomeView = currentFocus
        }
        binding.homeContainer.animate().cancel()
        binding.homeContainer.alpha = 0f
        binding.homeContainer.visibility = View.VISIBLE
        binding.homeContainer.animate()
            .alpha(1f)
            .setDuration(180L)
            .setInterpolator(android.view.animation.DecelerateInterpolator())
            .withLayer()
            .start()
        showHomePage()
        controller.onPause()
        controller.setRendererActive(false)
        pointerOverrideHost = null
        pointerController.setPointerMode(false)
        updateShieldStatusUI(ContentBlocker.isEnabled)
        updatePointerStatusUI(false)
        updateHeroCard()
        refreshBookmarksShelf()
        refreshContinueWatchingShelf()
        if (!pointerController.isPointerModeActive) {
            val restoreTarget = lastFocusedHomeView?.takeIf { it.isShown && it.isFocusable } ?: binding.btnHeroResume
            restoreTarget.requestFocus()
        }
        showNavToolbar()
        handler.removeCallbacks(idleParkRunnable)
        handler.postDelayed(idleParkRunnable, 75_000L)
    }

    private fun updateLastVisited(url: String?, title: String?) {
        if (url.isNullOrBlank() || url == "about:blank" || url.startsWith("data:") || url.startsWith("javascript:") || controller.isAuthOrTrapUrl(url)) {
            return
        }

        val displayTitle = title?.takeIf { it.isNotBlank() } ?: UrlHandler.extractDisplayHost(url)

        // Record entry in browsing history
        BrowserPreferences.addHistory(this, url, displayTitle)

        // If we already saved a specific video/content URL for this domain,
        // don't overwrite it with the site's bare root home page when backing out.
        val currentSaved = BrowserPreferences.getLastVisitedUrl(this)
        val isHome = isSiteHomePage(url)
        if (isHome && !isSiteHomePage(currentSaved) && isSameDomain(url, currentSaved)) {
            return
        }

        BrowserPreferences.setLastVisited(this, url, displayTitle)
        binding.homeContainer.post { updateHeroCard() }

        // Fetch and cache program/video thumbnail if not already present
        if (HeroThumbnailCache.get(this, url) == null) {
            val ytId = extractYouTubeVideoId(url)
            if (ytId != null) {
                HeroThumbnailCache.fetchAndCache(this, url, "https://img.youtube.com/vi/$ytId/hqdefault.jpg") {
                    updateHeroCard()
                }
            } else {
                extractAndCachePageThumbnail(url)
                handler.postDelayed({ extractAndCachePageThumbnail(url) }, 1500)
            }
        }
    }

    private fun extractAndCachePageThumbnail(pageUrl: String) {
        val js = """
            (function() {
                var m = document.querySelector('meta[property="og:image"], meta[name="twitter:image"], meta[name="twitter:image:src"], link[rel="image_src"]');
                if (m && m.content && !m.content.includes('logo') && !m.content.includes('icon')) return m.content;
                var v = document.querySelector('video');
                if (v && v.poster) return v.poster;
                var selectors = [
                    'img[src*="image/upload"]', 'img[src*="horizontal"]', 'img[src*="banner"]', 'img[src*="poster"]',
                    'img[data-testid*="hero"]', 'img[data-testid*="banner"]', 'img[data-testid*="poster"]',
                    'img[class*="hero"]', 'img[class*="banner"]', 'img[class*="poster"]', 'img[class*="backdrop"]',
                    'picture img'
                ];
                for (var i = 0; i < selectors.length; i++) {
                    var el = document.querySelector(selectors[i]);
                    if (el) {
                        var src = el.currentSrc || el.src || el.getAttribute('data-src');
                        if (src && !src.includes('logo') && !src.includes('icon') && !src.includes('avatar')) return src;
                    }
                }
                var imgs = Array.from(document.querySelectorAll('img')).filter(function(img) {
                    var rect = img.getBoundingClientRect();
                    return rect.width > 280 && rect.height > 140 && !img.src.includes('logo') && !img.src.includes('avatar');
                });
                if (imgs.length > 0) {
                    imgs.sort(function(a, b) {
                        var ra = a.getBoundingClientRect();
                        var rb = b.getBoundingClientRect();
                        return (rb.width * rb.height) - (ra.width * ra.height);
                    });
                    return imgs[0].currentSrc || imgs[0].src;
                }
                return (m && m.content) ? m.content : '';
            })()
        """.trimIndent()

        controller.webView?.evaluateJavascript(js) { result ->
            val raw = result?.trim('"', ' ', '\'', '\\')
            val imgUrl = when {
                raw.isNullOrBlank() -> null
                raw.startsWith("//") -> "https:$raw"
                raw.startsWith("/") -> {
                    try {
                        val base = Uri.parse(pageUrl)
                        "${base.scheme}://${base.host}$raw"
                    } catch (_: Exception) { null }
                }
                raw.startsWith("http://") || raw.startsWith("https://") -> raw
                else -> null
            }
            if (!imgUrl.isNullOrBlank()) {
                HeroThumbnailCache.fetchAndCache(this, pageUrl, imgUrl) {
                    updateHeroCard()
                }
            }
        }
    }

    private fun extractYouTubeVideoId(url: String): String? {
        val pattern = Regex("""(?:v=|/v/|youtu\.be/|/shorts/)([a-zA-Z0-9_-]{11})""")
        return pattern.find(url)?.groupValues?.get(1)
    }

    private fun isSiteHomePage(url: String): Boolean {
        val path = try { Uri.parse(url).path.orEmpty().removeSuffix("/") } catch (_: Exception) { "" }
        return path.isEmpty() || path == "/in" || path == "/home" || path == "/browse" || path == "/tv"
    }

    private fun isSameDomain(u1: String, u2: String): Boolean {
        val h1 = UrlHandler.extractDomain(u1)
        val h2 = UrlHandler.extractDomain(u2)
        return h1.isNotEmpty() && h1 == h2
    }

    private fun sanitizeHeroTitle(rawTitle: String): String {
        if (rawTitle.isBlank()) return "Dhurandhar"
        var title = rawTitle.trim()
            .replace("&amp;", "&")
            .replace("&#39;", "'")
            .replace("&quot;", "\"")

        // Strip "Watch " or "Watching " prefix (case-insensitive)
        if (title.startsWith("Watch ", ignoreCase = true)) {
            title = title.substring(6).trim()
        } else if (title.startsWith("Watching ", ignoreCase = true)) {
            title = title.substring(9).trim()
        }

        // Strip " - Site" or " | Site" or " — Site" suffix
        val separators = listOf(" - ", " — ", " – ", " | ", " · ")
        for (sep in separators) {
            val lastIdx = title.lastIndexOf(sep)
            if (lastIdx > 0) {
                val prefix = title.substring(0, lastIdx).trim()
                if (prefix.isNotEmpty()) {
                    title = prefix
                    break
                }
            }
        }

        // Strip trailing " on <Platform>" (e.g. " on JioHotstar", " on Netflix", " on Prime Video")
        val onSitePattern = Regex("""(?i)\s+on\s+[A-Za-z0-9+\s]+$""")
        title = title.replace(onSitePattern, "").trim()

        if (title.length > 70) {
            title = title.take(67).trimEnd() + "..."
        }

        return if (title.isNotBlank()) title else rawTitle.trim()
    }

    private fun applyOttOrFavicon(
        imgView: ImageView,
        url: String,
        fallbackResId: Int = R.drawable.ic_ref_globe
    ) {
        val ott = OttPlatformRegistry.findByUrl(url)
        if (ott != null) {
            imgView.setImageResource(ott.iconResId)
            imgView.imageTintList = null
        } else {
            val favicon = FaviconCache.get(this, url) { loaded ->
                if (!isFinishing && !isDestroyed && !loaded.isRecycled) {
                    imgView.setImageBitmap(loaded)
                    imgView.imageTintList = null
                }
            }
            if (favicon != null && !favicon.isRecycled) {
                imgView.setImageBitmap(favicon)
                imgView.imageTintList = null
            } else {
                imgView.setImageResource(fallbackResId)
                imgView.imageTintList = ColorStateList.valueOf(
                    ContextCompat.getColor(this, R.color.text_secondary)
                )
            }
        }
    }

    private fun updateHeroCard() {
        val lastUrl = BrowserPreferences.getLastVisitedUrl(this)
        val lastTitle = BrowserPreferences.getLastVisitedTitle(this)
        val ott = OttPlatformRegistry.findByUrl(lastUrl)

        val rawTitle = if (lastTitle.isNotBlank()) lastTitle else "Dhurandhar"
        binding.tvHeroTitle.text = sanitizeHeroTitle(rawTitle)

        val platformName = ott?.displayName
            ?: UrlHandler.extractDomain(lastUrl).takeIf { it.isNotEmpty() }?.replaceFirstChar { it.uppercase() }
            ?: "StreamSurf"
        binding.tvHeroPlatform.text = platformName
        binding.tvHeroSubtitle.text = "Last visited"
        binding.chipHeroShield.text = if (ContentBlocker.isEnabled) "Ad blocking on" else "Ad blocking off"
        binding.chipHeroTime.visibility = View.GONE
        binding.barHeroProgress.visibility = View.GONE
        binding.tvHeroDescription.visibility = View.GONE

        val isDhurandhar = rawTitle.contains("Dhurandhar", ignoreCase = true) || lastUrl.contains("dhurandhar", ignoreCase = true)
        val cachedThumb = if (isDhurandhar) null else HeroThumbnailCache.get(this, lastUrl)
        if (isDhurandhar) {
            binding.imgHeroBackground.setImageResource(R.drawable.hero_dhurandhar)
            binding.imgHeroBackground.visibility = View.VISIBLE
            binding.scrimHeroBackground.visibility = View.VISIBLE
        } else if (cachedThumb != null && !cachedThumb.isRecycled) {
            binding.imgHeroBackground.setImageBitmap(cachedThumb)
            binding.imgHeroBackground.visibility = View.VISIBLE
            binding.scrimHeroBackground.visibility = View.VISIBLE
        } else {
            binding.imgHeroBackground.visibility = View.GONE
        }

        applyOttOrFavicon(binding.imgHeroThumbnail, lastUrl, R.drawable.ic_ref_play)
    }

    private var zoomOverlayRunnable: Runnable? = null

    private fun updateZoomLevelDisplay(percent: Int) {
        binding.tvNavZoomLevel.text = "$percent%"
    }

    private fun showZoomOverlay(percent: Int) {
        binding.tvZoomToastText.text = "🔍 Zoom: $percent%"
        binding.zoomToastOverlay.visibility = View.VISIBLE
        binding.zoomToastOverlay.alpha = 1f

        zoomOverlayRunnable?.let { binding.zoomToastOverlay.removeCallbacks(it) }
        val runnable = Runnable {
            binding.zoomToastOverlay.animate()
                .alpha(0f)
                .setDuration(350)
                .withEndAction { binding.zoomToastOverlay.visibility = View.GONE }
                .start()
        }
        zoomOverlayRunnable = runnable
        binding.zoomToastOverlay.postDelayed(runnable, 1500)
    }

    private fun showHudToast(message: String) {
        binding.tvZoomToastText.text = message
        binding.zoomToastOverlay.visibility = View.VISIBLE
        binding.zoomToastOverlay.alpha = 1f
        binding.zoomToastOverlay.bringToFront()

        zoomOverlayRunnable?.let { binding.zoomToastOverlay.removeCallbacks(it) }
        val runnable = Runnable {
            binding.zoomToastOverlay.animate()
                .alpha(0f)
                .setDuration(250)
                .withEndAction { binding.zoomToastOverlay.visibility = View.GONE }
                .start()
        }
        zoomOverlayRunnable = runnable
        binding.zoomToastOverlay.postDelayed(runnable, 1200)
    }

    private fun toggleFullscreenVideoPlayPause() {
        val wv = controller.webView ?: return
        val js = """
            (function() {
                function toggleInDoc(doc) {
                    if (!doc) return null;
                    var videos = doc.querySelectorAll('video');
                    var target = null;
                    for (var i = 0; i < videos.length; i++) {
                        var v = videos[i];
                        if (v.currentSrc || v.src || v.readyState > 0) {
                            target = v;
                            if (!v.paused) break;
                        }
                    }
                    if (!target && videos.length > 0) target = videos[0];
                    if (target) {
                        if (target.paused) {
                            try {
                                var p = target.play();
                                if (p && typeof p.catch === 'function') p.catch(function() {});
                            } catch(e) {}
                            return 'playing';
                        } else {
                            try { target.pause(); } catch(e) {}
                            return 'paused';
                        }
                    }
                    var iframes = doc.querySelectorAll('iframe');
                    for (var j = 0; j < iframes.length; j++) {
                        try {
                            var childDoc = iframes[j].contentDocument || (iframes[j].contentWindow && iframes[j].contentWindow.document);
                            var res = toggleInDoc(childDoc);
                            if (res) return res;
                        } catch(e) {}
                    }
                    return null;
                }
                return toggleInDoc(document) || 'none';
            })();
        """.trimIndent()
        wv.evaluateJavascript(js) { result ->
            val clean = result?.trim('"') ?: "none"
            when (clean) {
                "playing" -> showHudToast("▶ Playing")
                "paused" -> showHudToast("⏸ Paused")
            }
        }
    }

    private fun performZoomIn(): Boolean {
        if (binding.browserContainer.visibility == View.VISIBLE) {
            val newZoom = controller.zoomIn()
            updateZoomLevelDisplay(newZoom)
            showZoomOverlay(newZoom)
            return true
        }
        return false
    }

    private fun performZoomOut(): Boolean {
        if (binding.browserContainer.visibility == View.VISIBLE) {
            val newZoom = controller.zoomOut()
            updateZoomLevelDisplay(newZoom)
            showZoomOverlay(newZoom)
            return true
        }
        return false
    }

    fun toggleFullscreen(): Boolean {
        if (webChromeClient.isFullscreen) {
            webChromeClient.onHideCustomView()
            return true
        }
        val targetWv = controller.webView ?: return false
        val js = """
            (function() {
                try {
                    var v = document.querySelector('video');
                    if (!v) return false;
                    var target = v.closest('.html5-video-player, #movie_player, [class*="player"], [data-testid*="player"]') || v;
                    if (target.requestFullscreen) {
                        target.requestFullscreen().catch(function() {
                            if (v.webkitEnterFullscreen) v.webkitEnterFullscreen();
                        });
                        return true;
                    } else if (v.webkitEnterFullscreen) {
                        v.webkitEnterFullscreen();
                        return true;
                    }
                } catch(e) {}
                return false;
            })();
        """.trimIndent()
        targetWv.evaluateJavascript(js, null)
        return true
    }

    private fun adjustMasterVolume(direction: Int) {
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        audioManager?.adjustStreamVolume(
            AudioManager.STREAM_MUSIC,
            direction,
            AudioManager.FLAG_SHOW_UI
        )
    }

    private fun setPageLoadingState(loading: Boolean) {
        isPageLoading = loading
        binding.btnNavReload.setImageResource(
            if (loading) R.drawable.ic_clear else R.drawable.ic_nav_reload
        )
        binding.btnNavReload.contentDescription =
            if (loading) "Stop loading" else getString(R.string.nav_reload)
    }

    private fun updateToolbarNavigationState() {
        binding.btnNavBack.alpha = if (controller.canGoBack()) 1.0f else 0.5f
        val canForward = controller.canGoForward()
        binding.btnNavForward.visibility = if (canForward) View.VISIBLE else View.GONE
        binding.btnNavForward.alpha = if (canForward) 1.0f else 0.5f
    }


    private fun handleNetworkStateChanged(isOnline: Boolean) {
        if (isFinishing || isDestroyed) return
        showNetworkStatusBanner(isOnline)
        if (!isOnline) return

        if (binding.browserContainer.visibility == View.VISIBLE) {
            if (webViewClient.hasNetworkError) {
                val wv = controller.webView
                val failedUrl = webViewClient.lastFailedUrl
                if (wv != null && !wv.url.isNullOrBlank() && wv.url != "about:blank") {
                    wv.reload()
                } else if (!failedUrl.isNullOrBlank()) {
                    loadWebPage(failedUrl)
                }
            } else {
                val resumeJs = """
                    (function() {
                        try {
                            window.dispatchEvent(new Event('online'));
                            var videos = document.querySelectorAll('video');
                            for (var i = 0; i < videos.length; i++) {
                                var v = videos[i];
                                if (!v.ended && (v.paused || v.readyState < 3)) {
                                    var p = v.play();
                                    if (p && typeof p.catch === 'function') p.catch(function(){});
                                }
                            }
                        } catch (e) {}
                    })();
                """.trimIndent()
                controller.webView?.evaluateJavascript(resumeJs, null)
            }
        } else if (binding.homeContainer.visibility == View.VISIBLE && pendingReleaseUpdate == null) {
            GitHubUpdateChecker.checkForUpdateOnStartup(this) { release ->
                if (!isFinishing && !isDestroyed) {
                    pendingReleaseUpdate = release
                    binding.btnHomeUpdate.text = "Update Available (${release.tagName})"
                    binding.btnHomeUpdate.visibility = View.VISIBLE
                }
            }
        }
    }

    private fun showNetworkStatusBanner(isOnline: Boolean) {
        val banner = binding.tvNetworkStatusBanner
        val density = resources.displayMetrics.density
        networkBannerAutoHideRunnable?.let { banner.removeCallbacks(it) }

        val bgColor = Color.parseColor(if (isOnline) "#13261E" else "#2A161B")
        val accentColor = Color.parseColor(if (isOnline) "#4CAF50" else "#EF5350")
        banner.background = GradientDrawable().apply {
            setColor(bgColor)
            cornerRadius = 999f
            setStroke((1 * density).toInt().coerceAtLeast(1), accentColor)
        }
        binding.dotNetworkStatus.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(accentColor)
        }
        binding.tvNetworkStatusText.text = if (isOnline) {
            "Back online • Reconnecting…"
        } else {
            "Offline • Waiting for connection…"
        }

        banner.animate().cancel()
        if (banner.visibility != View.VISIBLE) {
            banner.alpha = 0f
            banner.translationY = -12f * density
            banner.visibility = View.VISIBLE
        }
        banner.bringToFront()
        banner.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(150L)
            .start()

        if (isOnline) {
            val hideTask = Runnable {
                banner.animate().cancel()
                banner.animate()
                    .alpha(0f)
                    .translationY(-12f * density)
                    .setDuration(150L)
                    .withEndAction { banner.visibility = View.GONE }
                    .start()
            }
            networkBannerAutoHideRunnable = hideTask
            banner.postDelayed(hideTask, 2200L)
        }
    }

    private fun showSslWarningDialog(url: String, error: SslError) {
        AlertDialog.Builder(this)
            .setTitle("SSL Security Warning")
            .setMessage("The security certificate for $url is not trusted (Error: ${error.primaryError}). Connection blocked for privacy and security.")
            .setPositiveButton("OK") { dialog, _ ->
                dialog.dismiss()
                showHomeScreen()
            }
            .setCancelable(false)
            .show()
    }

    /**
     * Remote control D-pad and Back button handling.
     * Follows TV navigation hierarchy:
     * 1. Virtual Pointer Mode -> intercepts D-pad movements and clicks (anywhere on screen)
     * 2. Fullscreen video -> exits fullscreen
     * 3. Toolbar navigation -> UP at top of page jumps to toolbar; DOWN on toolbar jumps to page
     * 4. WebView back stack -> navigates back in page history
     * 5. Home view -> standard Android exit
     */
    override fun dispatchKeyEvent(rawEvent: KeyEvent): Boolean {
        val event = TvKeyTranslator.translate(rawEvent)
        val isEditingText = currentFocus is android.widget.EditText

        // Quick Remote Toggle: Hold OK/Enter (~600ms) toggles Virtual Pointer Mode both ON and OFF
        if (event.action == KeyEvent.ACTION_DOWN && !isEditingText &&
            binding.browserContainer.visibility == View.VISIBLE && event.repeatCount == 12 &&
            (event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || event.keyCode == KeyEvent.KEYCODE_ENTER)) {
            togglePointerMode()
            consumedActionDownKey = event.keyCode
            return true
        }

        if (pointerController.isPointerModeActive && !isEditingText) {
            if (pointerController.handleKeyEvent(event)) {
                return true
            }
        }

        val currentBrowserUrl = controller.webView?.url ?: ""
        val inTvApp = binding.browserContainer.visibility == View.VISIBLE && isTvAppUrl(currentBrowserUrl)

        if (event.action == KeyEvent.ACTION_DOWN) {
            // Prevent intermediate key-repeat double-taps on OK/Enter inside 10-foot TV apps
            if (inTvApp && event.repeatCount in 1..11 &&
                (event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || event.keyCode == KeyEvent.KEYCODE_ENTER)) {
                return true
            }

            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    // Down Arrow: Hide header address bar and transfer focus when toolbar is focused;
                    // if WebView already has focus, hide toolbar passively without swallowing the key.
                    if (binding.browserContainer.visibility == View.VISIBLE && !isMoreDropdownOpen) {
                        if (binding.navToolbar.hasFocus()) {
                            hideNavToolbar()
                            controller.webView?.requestFocus()
                            consumedActionDownKey = KeyEvent.KEYCODE_DPAD_DOWN
                            return true
                        } else if (isNavToolbarVisible && !inTvApp) {
                            hideNavToolbar()
                        }
                    }
                }
                KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_BOOKMARK -> {
                    // Menu / Bookmark Key: Toggle address header bar
                    if (binding.browserContainer.visibility == View.VISIBLE) {
                        if (binding.navToolbar.hasFocus() || isNavToolbarVisible) {
                            hideNavToolbar()
                            controller.webView?.requestFocus()
                        } else {
                            showNavToolbar()
                            binding.btnNavHome.requestFocus()
                        }
                        consumedActionDownKey = event.keyCode
                        return true
                    }
                }
                KeyEvent.KEYCODE_BACK -> {
                    if (webChromeClient.isFullscreen && !inTvApp) {
                        webChromeClient.onHideCustomView()
                        return true
                    }
                    if (binding.layoutHistoryPage.visibility == View.VISIBLE || binding.layoutTabsPage.visibility == View.VISIBLE) {
                        showHomePage()
                        return true
                    }
                    if (binding.searchBarLayout.visibility == View.VISIBLE && binding.homeContainer.visibility == View.VISIBLE) {
                        binding.searchBarLayout.visibility = View.GONE
                        updateDpadFocusGraph()
                        binding.btnNavPillHome.requestFocus()
                        return true
                    }
                    if (binding.browserContainer.visibility == View.VISIBLE) {
                        if (binding.navToolbar.hasFocus()) {
                            hideNavToolbar()
                            controller.webView?.requestFocus()
                            return true
                        }
                        if (inTvApp) {
                            if (event.isLongPress) {
                                showNavToolbar()
                                binding.btnNavHome.requestFocus()
                                return true
                            }
                            if (event.repeatCount == 0) {
                                val imm = getSystemService(INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
                                if (imm?.isAcceptingText == true) {
                                    controller.webView?.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ESCAPE))
                                    controller.webView?.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ESCAPE))
                                }
                                controller.handleBackOrExitInWebView {
                                    if (binding.browserContainer.visibility == View.VISIBLE) {
                                        showHomeScreen()
                                    }
                                }
                            }
                            return true
                        }
                        if (isNavToolbarVisible) {
                            hideNavToolbar()
                            controller.webView?.requestFocus()
                            return true
                        }
                        if (controller.isAuthOrTrapUrl(currentBrowserUrl) && !controller.lastTvEntryUrl.isNullOrBlank()) {
                            showHomeScreen()
                            return true
                        }
                        if (controller.goBackSkippingAuth()) {
                            return true
                        } else {
                            showHomeScreen()
                            return true
                        }
                    }
                }
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                    if (inTvApp) {
                        if (event.repeatCount == 0) controller.dispatchMediaKeyToWebView("k", "KeyK", 75)
                        consumedActionDownKey = KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                        return true
                    }
                }
                KeyEvent.KEYCODE_MEDIA_NEXT -> {
                    if (inTvApp) {
                        if (event.repeatCount == 0) controller.dispatchMediaKeyToWebView("N", "KeyN", 78, shiftKey = true)
                        consumedActionDownKey = KeyEvent.KEYCODE_MEDIA_NEXT
                        return true
                    }
                }
                KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                    if (inTvApp) {
                        if (event.repeatCount == 0) controller.dispatchMediaKeyToWebView("P", "KeyP", 80, shiftKey = true)
                        consumedActionDownKey = KeyEvent.KEYCODE_MEDIA_PREVIOUS
                        return true
                    }
                }
                KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN -> {
                    if (binding.browserContainer.visibility == View.VISIBLE) {
                        controller.pageWebDown()
                        return true
                    } else if (binding.homeContainer.visibility == View.VISIBLE) {
                        binding.homeContainer.pageScroll(View.FOCUS_DOWN)
                        return true
                    }
                }
                KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_CHANNEL_UP -> {
                    if (binding.browserContainer.visibility == View.VISIBLE) {
                        controller.pageWebUp()
                        return true
                    } else if (binding.homeContainer.visibility == View.VISIBLE) {
                        binding.homeContainer.pageScroll(View.FOCUS_UP)
                        return true
                    }
                }
                KeyEvent.KEYCODE_ZOOM_IN,
                KeyEvent.KEYCODE_EQUALS,
                KeyEvent.KEYCODE_PLUS,
                KeyEvent.KEYCODE_NUMPAD_ADD -> {
                    if (performZoomIn()) return true
                }
                KeyEvent.KEYCODE_ZOOM_OUT,
                KeyEvent.KEYCODE_MINUS,
                KeyEvent.KEYCODE_NUMPAD_SUBTRACT -> {
                    if (performZoomOut()) return true
                }
                KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                    if (inTvApp) {
                        if (event.repeatCount == 0) controller.dispatchMediaKeyToWebView("l", "KeyL", 76)
                        consumedActionDownKey = KeyEvent.KEYCODE_MEDIA_FAST_FORWARD
                        return true
                    }
                    if (!webChromeClient.isFullscreen && performZoomIn()) return true
                }
                KeyEvent.KEYCODE_MEDIA_REWIND -> {
                    if (inTvApp) {
                        if (event.repeatCount == 0) controller.dispatchMediaKeyToWebView("j", "KeyJ", 74)
                        consumedActionDownKey = KeyEvent.KEYCODE_MEDIA_REWIND
                        return true
                    }
                    if (!webChromeClient.isFullscreen && performZoomOut()) return true
                }
                KeyEvent.KEYCODE_WINDOW,
                KeyEvent.KEYCODE_MEDIA_TOP_MENU -> {
                    if (binding.browserContainer.visibility == View.VISIBLE) {
                        toggleFullscreen()
                        return true
                    }
                }
                else -> {
                    // Dedicated Remote Control Quick Pointer Toggle Keys
                    if (binding.browserContainer.visibility == View.VISIBLE && TvKeyTranslator.isActionPointerToggle(event.keyCode)) {
                        togglePointerMode()
                        return true
                    }
                }
            }
        }

        if (event.action == KeyEvent.ACTION_UP) {
            if (consumedActionDownKey != KeyEvent.KEYCODE_UNKNOWN && event.keyCode == consumedActionDownKey) {
                consumedActionDownKey = KeyEvent.KEYCODE_UNKNOWN
                return true
            }
            if (event.keyCode == KeyEvent.KEYCODE_BACK) {
                if (binding.browserContainer.visibility == View.VISIBLE || webChromeClient.isFullscreen) {
                    return true
                }
                if (binding.homeContainer.visibility == View.VISIBLE && binding.searchBarLayout.visibility == View.VISIBLE) {
                    binding.searchBarLayout.visibility = View.GONE
                    updateDpadFocusGraph()
                    binding.btnTopSearch.requestFocus()
                    return true
                }
                if (binding.homeContainer.visibility == View.VISIBLE && binding.homeContainer.scrollY > 0) {
                    binding.homeContainer.smoothScrollTo(0, 0)
                    val activePill = when (activeNavTabIndex) {
                        1 -> binding.btnNavPillStreaming
                        2 -> binding.btnNavPillBookmarks
                        3 -> binding.btnNavPillHistory
                        4 -> binding.btnNavPillTabs
                        else -> binding.btnNavPillHome
                    }
                    activePill.requestFocus()
                    return true
                }
            }
        }
        val handled = super.dispatchKeyEvent(event)
        if (!handled &&
            event.action == KeyEvent.ACTION_DOWN &&
            event.keyCode == KeyEvent.KEYCODE_DPAD_UP &&
            binding.browserContainer.visibility == View.VISIBLE &&
            !webChromeClient.isFullscreen &&
            !inTvApp &&
            !binding.navToolbar.hasFocus()
        ) {
            if (!isNavToolbarVisible) {
                showNavToolbar()
            }
            binding.btnNavHome.requestFocus()
            consumedActionDownKey = KeyEvent.KEYCODE_DPAD_UP
            return true
        }
        return handled
    }

    override fun onStart() {
        super.onStart()
        networkMonitor.start()
        controller.webView?.resumeTimers()
        if (binding.browserContainer.visibility == View.VISIBLE) {
            controller.onResume()
        }
    }

    override fun onResume() {
        super.onResume()
        isActivityResumed = true
        if (pendingRendererRecovery) {
            val crashed = pendingRendererCrashDidCrash
            pendingRendererRecovery = false
            pendingRendererCrashDidCrash = false
            controller.recoverRenderer(webViewClient, webChromeClient, didCrash = crashed) {
                showHomeScreen()
                Toast.makeText(this, "Page stopped responding due to system memory or decoder limits.", Toast.LENGTH_LONG).show()
            }
        } else if (binding.browserContainer.visibility == View.VISIBLE) {
            controller.setRendererActive(true)
            controller.onResume()
        } else if (binding.homeContainer.visibility == View.VISIBLE) {
            refreshContinueWatchingShelf()
        }
    }

    override fun onPause() {
        super.onPause()
        isActivityResumed = false
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        controller.webView?.evaluateJavascript("window.__veyraFlushContinueWatching && window.__veyraFlushContinueWatching();", null)
        controller.onPause()
        controller.setRendererActive(false)
    }

    override fun onStop() {
        super.onStop()
        networkMonitor.stop()
        abandonPlaybackAudioFocus()
        controller.setRendererActive(false)
        controller.webView?.onPause()
        controller.webView?.pauseTimers()
        SecurityPolicy.flushCookies()
        BrowserPreferences.flushPendingWrites(300L)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        when {
            level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> {
                // UI is hidden or app is in background LRU: onPause() has already flushed cookies.
                // Ensure controller timers/state are paused if browserContainer was hidden.
                if (binding.browserContainer.visibility != View.VISIBLE) {
                    controller.onPause()
        controller.setRendererActive(false)
                }
            }
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL -> {
                // Foreground device memory is constrained: skip cache eviction during active fullscreen video
                if (!webChromeClient.isFullscreen) {
                    controller.webView?.clearCache(false)
                }
                SecurityPolicy.flushCookies()
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        controller.saveState(outState)
    }

    override fun onDestroy() {
        super.onDestroy()
        networkMonitor.stop()
        networkBannerAutoHideRunnable?.let { binding.tvNetworkStatusBanner.removeCallbacks(it) }
        networkBannerAutoHideRunnable = null
        handler.removeCallbacksAndMessages(null)
        zoomOverlayRunnable?.let { binding.zoomToastOverlay.removeCallbacks(it) }
        zoomOverlayRunnable = null
        pointerController.destroy()
        controller.destroyWebView()
    }

    @Suppress("DEPRECATION")
    private fun requestPlaybackAudioFocus() {
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            am.requestAudioFocus(null, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN)
        } catch (_: Throwable) {}
    }

    @Suppress("DEPRECATION")
    private fun abandonPlaybackAudioFocus() {
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            am.abandonAudioFocus(null)
        } catch (_: Throwable) {}
    }

    // --- Toolbar & Dropdowns ---

    private fun createDropdownMenuRow(
        label: String,
        onDismiss: () -> Unit,
        action: () -> Unit
    ): TextView = TextView(this).apply {
        id = View.generateViewId()
        text = label
        textSize = 15f
        setTextColor(Color.WHITE)
        setPadding(24, 16, 24, 16)
        isFocusable = true
        isClickable = true
        setBackgroundResource(R.drawable.bg_nav_pill_selector)
        setOnClickListener {
            onDismiss()
            action()
        }
        setOnKeyListener { _, keyCode, event ->
            event.action == KeyEvent.ACTION_DOWN &&
                (keyCode == KeyEvent.KEYCODE_DPAD_LEFT || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT)
        }
    }

    private fun showDropdownPopup(anchor: View, items: List<Pair<String, () -> Unit>>) {
        val density = resources.displayMetrics.density
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(16, 16, 16, 16)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#181A22"))
                cornerRadius = 20f
                setStroke((1 * density).toInt().coerceAtLeast(1), Color.parseColor("#2E3344"))
            }
        }

        var popupRef: android.widget.PopupWindow? = null
        val rowViews = items.map { (label, action) ->
            createDropdownMenuRow(label, onDismiss = { popupRef?.dismiss() }, action = action).also { row ->
                card.addView(
                    row,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = 6 }
                )
            }
        }

        if (rowViews.size > 1) {
            rowViews.first().nextFocusUpId = rowViews.last().id
            rowViews.last().nextFocusDownId = rowViews.first().id
            for (i in rowViews.indices) {
                if (i > 0) rowViews[i].nextFocusUpId = rowViews[i - 1].id
                if (i < rowViews.lastIndex) rowViews[i].nextFocusDownId = rowViews[i + 1].id
            }
        }

        val popup = android.widget.PopupWindow(
            card,
            (290 * density).toInt(),
            LinearLayout.LayoutParams.WRAP_CONTENT,
            true
        ).apply {
            elevation = 8f * density
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            isOutsideTouchable = true
            setOnDismissListener {
                isMoreDropdownOpen = false
                scheduleToolbarAutoHide()
            }
        }
        popupRef = popup
        isMoreDropdownOpen = true
        handler.removeCallbacks(toolbarAutoHideRunnable)
        popup.showAsDropDown(anchor, (-220 * density).toInt(), 12)
        card.post {
            card.pivotX = card.width.toFloat()
            card.pivotY = 0f
            card.scaleX = 0.94f
            card.scaleY = 0.94f
            card.alpha = 0f
            card.animate().cancel()
            card.animate()
                .scaleX(1.0f)
                .scaleY(1.0f)
                .alpha(1f)
                .setDuration(130L)
                .setInterpolator(android.view.animation.DecelerateInterpolator())
                .withLayer()
                .start()
        }
        rowViews.firstOrNull()?.requestFocus()
    }

    private fun showBrowserMoreDropdown() {
        val host = UrlHandler.extractHost(controller.webView?.url ?: "")
        val desktopState = if (controller.isDesktopMode) "ON" else "OFF"
        val shieldState = if (ContentBlocker.isEnabled) "ON" else "OFF"
        val zoomPercent = controller.currentZoomPercent
        val tabCount = BrowserPreferences.getTabs(this).size
        val cacheSize = CacheManager.formatSize(CacheManager.measureTotalCacheBytes(this))

        showDropdownPopup(
            binding.btnNavMore,
            listOf(
                "Open Tabs ($tabCount)" to {
                    showHomeScreen()
                    showTabsPage()
                },
                "Desktop Mode: $desktopState" to {
                    binding.btnNavDesktop.performClick()
                    BrowserPreferences.setDomainDesktopMode(this, host, controller.isDesktopMode)
                },
                "Ad & Tracker Shield: $shieldState" to {
                    binding.btnNavShield.performClick()
                    BrowserPreferences.setDomainShieldEnabled(this, host, ContentBlocker.isEnabled)
                },
                "Zoom In ($zoomPercent%)" to { binding.btnNavZoomIn.performClick() },
                "Zoom Out ($zoomPercent%)" to { binding.btnNavZoomOut.performClick() },
                "TV QR / Code Sign-In" to { binding.btnNavQrLogin.performClick() },
                "Storage & Cache ($cacheSize)" to { showCacheManagerDialog() }
            )
        )
    }

    private fun showHomeSettingsDialog() {
        val shieldState = if (ContentBlocker.isEnabled) "ON" else "OFF"
        val pointerState = if (pointerController.isPointerModeActive) "ON" else "OFF"
        val cacheSize = CacheManager.formatSize(CacheManager.measureTotalCacheBytes(this))

        showDropdownPopup(
            binding.btnTileSettings,
            listOf(
                "Ad & Tracker Shield: $shieldState" to { binding.btnTileShield.performClick() },
                "Virtual Pointer Mode: $pointerState" to { binding.btnTilePointer.performClick() },
                "Storage & Cache ($cacheSize)" to { showCacheManagerDialog() }
            )
        )
    }

    private fun showCacheManagerDialog() {
        val currentSize = CacheManager.formatSize(CacheManager.measureTotalCacheBytes(this))
        AlertDialog.Builder(this)
            .setTitle("Storage & Cache ($currentSize)")
            .setMessage(
                "• Clear Cache frees temporary WebView & thumbnail files while keeping all YouTube and OTT logins.\n\n" +
                    "• Reset All Site Data signs out of all websites and wipes cookies & local storage."
            )
            .setPositiveButton("Clear Cache (Keep Logins)") { _, _ ->
                CacheManager.clearSafeCache(
                    context = this,
                    webView = controller.webView,
                    isFullscreenPlaying = { webChromeClient.isFullscreen }
                ) { freedBytes ->
                    val freedText = CacheManager.formatSize(freedBytes)
                    Toast.makeText(this, "Cleared $freedText cache (logins preserved)", Toast.LENGTH_LONG).show()
                }
            }
            .setNeutralButton("Reset All Site Data") { _, _ ->
                AlertDialog.Builder(this)
                    .setTitle("Sign Out Everywhere?")
                    .setMessage("This will sign you out of YouTube, Hotstar, Prime Video, and all other websites, and wipe all site data.")
                    .setPositiveButton("Reset Everything") { _, _ ->
                        CacheManager.resetAllSiteData(
                            context = this,
                            webView = controller.webView,
                            isFullscreenPlaying = { webChromeClient.isFullscreen }
                        ) {
                            Toast.makeText(this, "All site data and logins cleared", Toast.LENGTH_LONG).show()
                        }
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // --- Bookmarks Feature Implementation ---

    private fun updateBookmarkButtonState(url: String?) {
        val current = url ?: controller.webView?.url ?: ""
        val isBookmarked = BrowserPreferences.isBookmarked(this, current)
        if (isBookmarked) {
            binding.btnNavBookmark.setImageResource(R.drawable.ic_nav_bookmark_filled)
            binding.btnNavBookmark.setColorFilter(getColor(R.color.star_gold))
        } else {
            binding.btnNavBookmark.setImageResource(R.drawable.ic_nav_bookmark)
            binding.btnNavBookmark.setColorFilter(getColor(R.color.icon_default))
        }
    }

    private fun toggleBookmarkCurrentPage() {
        if (binding.homeContainer.visibility == View.VISIBLE) {
            Toast.makeText(this, "Open a website first to bookmark it", Toast.LENGTH_SHORT).show()
            return
        }
        val url = controller.currentUrl ?: controller.webView?.url ?: ""
        if (url.isBlank() || url == "about:blank") {
            Toast.makeText(this, "No active web page to bookmark", Toast.LENGTH_SHORT).show()
            return
        }
        val title = controller.webView?.title?.takeIf { it.isNotBlank() } ?: UrlHandler.extractHost(url)
        if (BrowserPreferences.isBookmarked(this, url)) {
            BrowserPreferences.removeBookmark(this, url)
            updateBookmarkButtonState(url)
            Toast.makeText(this, getString(R.string.bookmark_removed), Toast.LENGTH_SHORT).show()
        } else {
            BrowserPreferences.addBookmark(this, url, title)
            updateBookmarkButtonState(url)
            Toast.makeText(this, "${getString(R.string.bookmark_added)}: $title", Toast.LENGTH_SHORT).show()
        }
        refreshBookmarksShelf()
    }

    private fun refreshBookmarksShelf() {
        val bookmarks = BrowserPreferences.getBookmarks(this)
        val streamingTiles = listOf(
            binding.tileYoutube,
            binding.tilePrime,
            binding.tileHotstar,
            binding.tileNetflix,
            binding.tileSonyLiv,
            binding.tileZee5,
            binding.tileJioCinema,
            binding.tileAppleTv
        )

        updateDpadFocusGraph()

        if (bookmarks.isEmpty()) {
            binding.tvHomeBookmarksCount.text = getString(R.string.home_bookmarks)
            binding.sectionBookmarksHeader.visibility = View.GONE
            binding.scrollShelfBookmarks.visibility = View.GONE
            binding.containerBookmarks.removeAllViews()
            streamingTiles.forEach { it.nextFocusDownId = View.NO_ID }
            return
        }

        binding.tvHomeBookmarksCount.text = "${getString(R.string.home_bookmarks)} (${bookmarks.size})"
        binding.sectionBookmarksHeader.visibility = View.VISIBLE
        binding.scrollShelfBookmarks.visibility = View.VISIBLE
        binding.containerBookmarks.removeAllViews()

        val bookmarkViews = mutableListOf<View>()
        for (bm in bookmarks) {
            val itemView = layoutInflater.inflate(R.layout.item_bookmark_tile, binding.containerBookmarks, false)
            val imgIcon = itemView.findViewById<ImageView>(R.id.imgBookmarkIcon)
            val tvHost = itemView.findViewById<TextView>(R.id.tvBookmarkHost)
            tvHost.text = UrlHandler.extractDomain(bm.url).ifEmpty { bm.url }

            applyOttOrFavicon(imgIcon, bm.url, R.drawable.ic_ref_globe)

            itemView.setOnClickListener {
                loadWebPage(bm.url)
            }

            itemView.setOnLongClickListener {
                showDeleteBookmarkDialog(bm)
                true
            }

            itemView.id = View.generateViewId()
            bookmarkViews.add(itemView)
            binding.containerBookmarks.addView(itemView)
        }

        // Configure deterministic bidirectional focus chaining for bookmarks
        for ((index, itemView) in bookmarkViews.withIndex()) {
            itemView.nextFocusLeftId = if (index > 0) bookmarkViews[index - 1].id else View.NO_ID
            itemView.nextFocusRightId = if (index < bookmarkViews.size - 1) bookmarkViews[index + 1].id else View.NO_ID
            itemView.nextFocusDownId = View.NO_ID
            itemView.nextFocusUpId = if (index < streamingTiles.size) streamingTiles[index].id else streamingTiles.last().id

            TvMotionHelper.attachTvFocusAnimation(
                itemView,
                scaleFactor = 1.05f,
                parentHorizontalScroll = binding.scrollShelfBookmarks,
                parentVerticalScroll = binding.homeContainer
            )
        }

        // Connect Streaming shelf tiles DOWN to bookmarks row
        streamingTiles.forEachIndexed { i, tile ->
            tile.nextFocusDownId = if (i < bookmarkViews.size) bookmarkViews[i].id else bookmarkViews.last().id
        }
    }

    private fun toggleShield() {
        val enabled = !ContentBlocker.isEnabled
        ContentBlocker.isEnabled = enabled
        BrowserPreferences.setContentBlockerEnabled(this, enabled)
        updateShieldStatusUI(enabled)
        val msg = if (enabled) "Ad & Tracker Shield: ACTIVE (Blocking ads, popups & trackers)" else "Ad & Tracker Shield: PAUSED"
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    private fun applyAutoPointerModeForUrl(url: String) {
        if (url.isBlank() || url == "about:blank") return
        val host = UrlHandler.extractHost(url).lowercase()
        if (host.isNotBlank() && host == pointerOverrideHost) {
            updatePointerStatusUI(pointerController.isPointerModeActive)
            return
        }
        pointerOverrideHost = null
        val desiredPointer = !isTvAppUrl(url)
        if (pointerController.isPointerModeActive != desiredPointer) {
            pointerController.setPointerMode(desiredPointer)
        }
        updatePointerStatusUI(pointerController.isPointerModeActive)
        if (!desiredPointer && binding.browserContainer.visibility == View.VISIBLE) {
            restoreNonCursorFocus()
        }
    }

    private fun restoreNonCursorFocus() {
        when {
            webChromeClient.isFullscreen -> {
                binding.fullscreenContainer.getChildAt(0)?.requestFocus()
            }
            binding.browserContainer.visibility == View.VISIBLE -> {
                controller.webView?.requestFocus()
            }
            binding.homeContainer.visibility == View.VISIBLE -> {
                val restoreTarget = lastFocusedHomeView?.takeIf { it.isShown && it.isFocusable }
                    ?: binding.btnTilePointer.takeIf { it.isShown && it.isFocusable }
                    ?: binding.btnHeroResume
                restoreTarget.requestFocus()
            }
        }
    }

    private fun togglePointerMode() {
        val active = pointerController.togglePointerMode()
        if (binding.browserContainer.visibility == View.VISIBLE) {
            val currentHost = UrlHandler.extractHost(controller.webView?.url ?: "").lowercase()
            pointerOverrideHost = currentHost.takeIf { it.isNotBlank() }
        }
        updatePointerStatusUI(active)
        val message = if (active) {
            "TV Virtual Pointer: ON (Move with D-pad, OK to click anywhere)"
        } else {
            "TV Virtual Pointer: OFF (Remote Focus Mode)"
        }
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        if (!active) {
            restoreNonCursorFocus()
        }
    }

    private fun updatePointerStatusUI(active: Boolean) {
        binding.btnNavPointer.isSelected = active
        binding.btnTilePointer.isSelected = active
        val tint = ContextCompat.getColorStateList(this, if (active) R.color.icon_active else R.color.icon_default)
        binding.btnTilePointer.imageTintList = tint
        binding.btnNavPointer.imageTintList = tint
    }

    private fun updateShieldStatusUI(enabled: Boolean) {
        binding.btnNavShield.isSelected = enabled
        binding.btnTileShield.isSelected = enabled
        val tint = ContextCompat.getColorStateList(this, if (enabled) R.color.icon_active else R.color.icon_default)
        binding.btnTileShield.imageTintList = tint
        binding.btnNavShield.imageTintList = tint
        binding.chipHeroShield.text = if (enabled) "Ad blocking on" else "Ad blocking off"
    }

    private fun showDeleteBookmarkDialog(bm: Bookmark) {
        AlertDialog.Builder(this)
            .setTitle("Remove Bookmark?")
            .setMessage("Do you want to delete bookmark for \"${bm.title}\"?")
            .setPositiveButton("Remove") { _, _ ->
                BrowserPreferences.removeBookmark(this, bm.url)
                updateBookmarkButtonState(controller.webView?.url)
                refreshBookmarksShelf()
                Toast.makeText(this, getString(R.string.bookmark_removed), Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showBookmarksDialog() {
        val bookmarks = BrowserPreferences.getBookmarks(this)
        if (bookmarks.isEmpty()) {
            Toast.makeText(this, "No saved bookmarks yet • Click star on any page", Toast.LENGTH_SHORT).show()
            return
        }
        val titles = bookmarks.map { "${it.title}\n${it.url}" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Saved Bookmarks (${bookmarks.size})")
            .setItems(titles) { _, which ->
                loadWebPage(bookmarks[which].url)
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private var activeNavTabIndex: Int = 0
    private var lastFocusedHomeView: View? = null

    private fun animateTabTransition(outgoing: View?, incoming: View, targetIndex: Int) {
        val slidePx = 24f * resources.displayMetrics.density
        val forward = targetIndex >= activeNavTabIndex
        val outOffset = if (forward) -slidePx else slidePx
        val inOffset = if (forward) slidePx else -slidePx
        val interp = android.view.animation.DecelerateInterpolator()

        if (outgoing != null && outgoing !== incoming && outgoing.visibility == View.VISIBLE) {
            outgoing.animate().cancel()
            outgoing.animate()
                .alpha(0f)
                .translationX(outOffset)
                .setDuration(150L)
                .setInterpolator(interp)
                .withLayer()
                .withEndAction {
                    outgoing.visibility = View.GONE
                    outgoing.alpha = 1f
                    outgoing.translationX = 0f
                }
                .start()
        } else if (outgoing != null && outgoing !== incoming) {
            outgoing.visibility = View.GONE
        }

        incoming.animate().cancel()
        incoming.alpha = 0f
        incoming.translationX = inOffset
        incoming.visibility = View.VISIBLE
        incoming.animate()
            .alpha(1f)
            .translationX(0f)
            .setDuration(150L)
            .setInterpolator(interp)
            .withLayer()
            .start()

        activeNavTabIndex = targetIndex
    }

    fun showHomePage() {
        selectNavPill(binding.btnNavPillHome)
        val outgoing = when {
            binding.layoutHistoryPage.visibility == View.VISIBLE -> binding.layoutHistoryPage
            binding.layoutTabsPage.visibility == View.VISIBLE -> binding.layoutTabsPage
            else -> null
        }
        animateTabTransition(outgoing, binding.layoutHomeMainContent, 0)
        binding.homeContainer.scrollTo(0, 0)
        updateDpadFocusGraph()
        if (!pointerController.isPointerModeActive) {
            binding.btnHeroResume.requestFocus()
        }
    }

    fun showHistoryPage() {
        selectNavPill(binding.btnNavPillHistory)
        val outgoing = when {
            binding.layoutHomeMainContent.visibility == View.VISIBLE -> binding.layoutHomeMainContent
            binding.layoutTabsPage.visibility == View.VISIBLE -> binding.layoutTabsPage
            else -> null
        }
        animateTabTransition(outgoing, binding.layoutHistoryPage, 3)
        binding.homeContainer.scrollTo(0, 0)
        binding.layoutHistoryPage.post {
            renderHistoryPage()
            updateDpadFocusGraph()
        }
    }

    fun showTabsPage() {
        selectNavPill(binding.btnNavPillTabs)
        val outgoing = when {
            binding.layoutHomeMainContent.visibility == View.VISIBLE -> binding.layoutHomeMainContent
            binding.layoutHistoryPage.visibility == View.VISIBLE -> binding.layoutHistoryPage
            else -> null
        }
        animateTabTransition(outgoing, binding.layoutTabsPage, 4)
        binding.homeContainer.scrollTo(0, 0)
        binding.layoutTabsPage.post {
            renderTabsPage()
            updateDpadFocusGraph()
        }
    }

    private var lastRenderedHistoryHash: Int? = null

    private fun renderHistoryPage() {
        val history = BrowserPreferences.getHistory(this)
        val dataHash = history.hashCode()
        if (lastRenderedHistoryHash == dataHash && binding.containerHistoryItems.childCount > 0) {
            return
        }
        lastRenderedHistoryHash = dataHash
        binding.tvHistoryCount.text = "${history.size} ${if (history.size == 1) "item" else "items"}"
        binding.containerHistoryItems.removeAllViews()

        if (history.isEmpty()) {
            binding.layoutHistoryEmpty.visibility = View.VISIBLE
            binding.containerHistoryItems.visibility = View.GONE
            binding.btnClearHistory.visibility = View.GONE
            binding.btnNavPillHistory.requestFocus()
            return
        }

        binding.layoutHistoryEmpty.visibility = View.GONE
        binding.containerHistoryItems.visibility = View.VISIBLE
        binding.btnClearHistory.visibility = View.VISIBLE

        binding.btnClearHistory.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("Clear Browsing History")
                .setMessage("Are you sure you want to delete all visited websites and streaming history?")
                .setPositiveButton("Clear All") { _, _ ->
                    BrowserPreferences.clearHistory(this)
                    renderHistoryPage()
                    Toast.makeText(this, "History cleared", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("Cancel", null)
                .show()
        }

        val dateFormat = java.text.SimpleDateFormat("MMM d, h:mm a", java.util.Locale.getDefault())

        history.forEachIndexed { index, item ->
            val row = LinearLayout(this).apply {
                val rowHeight = (54 * resources.displayMetrics.density).toInt()
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    rowHeight
                ).apply {
                    bottomMargin = (8 * resources.displayMetrics.density).toInt()
                }
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = ContextCompat.getDrawable(this@MainActivity, R.drawable.bg_recent_card_selector)
                isClickable = true
                isFocusable = true
                val padH = (14 * resources.displayMetrics.density).toInt()
                setPadding(padH, 0, padH, 0)

                setOnClickListener {
                    loadWebPage(item.url)
                }

                TvMotionHelper.attachTvFocusAnimation(this, 1.01f)
            }

            // Platform or Favicon Mark
            val mark = FrameLayout(this).apply {
                val markSize = (34 * resources.displayMetrics.density).toInt()
                layoutParams = LinearLayout.LayoutParams(markSize, markSize).apply {
                    marginEnd = (12 * resources.displayMetrics.density).toInt()
                }
                background = ContextCompat.getDrawable(this@MainActivity, R.drawable.bg_squircle_mark)

                val iconView = ImageView(this@MainActivity).apply {
                    val iconSize = (20 * resources.displayMetrics.density).toInt()
                    layoutParams = FrameLayout.LayoutParams(iconSize, iconSize, Gravity.CENTER)
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    applyOttOrFavicon(this, item.url, R.drawable.ic_ref_globe)
                }
                addView(iconView)
            }
            row.addView(mark)

            // Title & URL column
            val textCol = LinearLayout(this).apply {
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = (12 * resources.displayMetrics.density).toInt()
                }
                orientation = LinearLayout.VERTICAL

                val titleView = TextView(this@MainActivity).apply {
                    text = item.title
                    setTextColor(Color.parseColor("#F2F3F5"))
                    textSize = 13f
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }
                val urlView = TextView(this@MainActivity).apply {
                    text = item.url
                    setTextColor(Color.parseColor("#8B90A0"))
                    textSize = 11f
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }
                addView(titleView)
                addView(urlView)
            }
            row.addView(textCol)

            // Time stamp
            val timeView = TextView(this).apply {
                text = dateFormat.format(java.util.Date(item.visitedAt))
                setTextColor(Color.parseColor("#5B6070"))
                textSize = 11f
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginEnd = (12 * resources.displayMetrics.density).toInt()
                }
            }
            row.addView(timeView)

            // Remove item button
            val delBtn = ImageView(this).apply {
                val btnSize = (30 * resources.displayMetrics.density).toInt()
                layoutParams = LinearLayout.LayoutParams(btnSize, btnSize)
                background = ContextCompat.getDrawable(this@MainActivity, R.drawable.bg_circle_icon_button)
                val pad = (7 * resources.displayMetrics.density).toInt()
                setPadding(pad, pad, pad, pad)
                setImageResource(R.drawable.ic_ref_trash)
                imageTintList = ColorStateList.valueOf(Color.parseColor("#8B90A0"))
                isFocusable = true
                isClickable = true
                contentDescription = "Remove from history"

                setOnClickListener {
                    BrowserPreferences.removeHistoryItem(this@MainActivity, item.id)
                    renderHistoryPage()
                }
            }
            row.addView(delBtn)

            binding.containerHistoryItems.addView(row)
        }

        if (binding.containerHistoryItems.childCount > 0) {
            binding.containerHistoryItems.getChildAt(0).requestFocus()
        }
    }

    private var lastRenderedTabsHash: Int? = null

    private fun renderTabsPage() {
        val tabs = BrowserPreferences.getTabs(this)
        val dataHash = tabs.hashCode()
        if (lastRenderedTabsHash == dataHash && binding.containerTabCards.childCount > 0) {
            return
        }
        lastRenderedTabsHash = dataHash
        binding.tvTabsCount.text = "${tabs.size} ${if (tabs.size == 1) "open tab" else "open tabs"}"
        binding.containerTabCards.removeAllViews()

        binding.btnTabsNewTab.setOnClickListener {
            val newTab = BrowserPreferences.addTab(this, "https://www.google.com", "Google")
            loadWebPage(newTab.url)
        }

        binding.btnTabsCloseAll.setOnClickListener {
            BrowserPreferences.saveTabs(this, listOf(TabSession(url = "https://www.google.com", title = "New Tab", isActive = true)))
            renderTabsPage()
            Toast.makeText(this, "Closed all tabs", Toast.LENGTH_SHORT).show()
        }

        val cardW = (240 * resources.displayMetrics.density).toInt()
        val cardH = (160 * resources.displayMetrics.density).toInt()
        val marginR = (12 * resources.displayMetrics.density).toInt()

        tabs.forEachIndexed { index, tab ->
            val card = FrameLayout(this).apply {
                layoutParams = LinearLayout.LayoutParams(cardW, cardH).apply {
                    marginEnd = marginR
                }
                background = ContextCompat.getDrawable(this@MainActivity, R.drawable.bg_streaming_card_selector)
                isClickable = true
                isFocusable = true
                clipToOutline = true

                setOnClickListener {
                    BrowserPreferences.setActiveTab(this@MainActivity, tab.id)
                    loadWebPage(tab.url)
                }

                TvMotionHelper.attachTvFocusAnimation(this, 1.03f)
            }

            // Artwork / Preview FrameLayout
            val previewFrame = FrameLayout(this).apply {
                val previewH = (104 * resources.displayMetrics.density).toInt()
                layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, previewH, Gravity.TOP)
                background = ContextCompat.getDrawable(this@MainActivity, R.drawable.bg_hero_artwork_default)

                val thumbView = ImageView(this@MainActivity).apply {
                    layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    val thumb = HeroThumbnailCache.get(this@MainActivity, tab.url)
                    if (thumb != null && !thumb.isRecycled) {
                        setImageBitmap(thumb)
                    } else if (tab.title.contains("Dhurandhar", ignoreCase = true) || tab.url.contains("dhurandhar", ignoreCase = true)) {
                        setImageResource(R.drawable.hero_dhurandhar)
                    } else {
                        val ott = OttPlatformRegistry.findByUrl(tab.url)
                        if (ott != null) {
                            setImageResource(ott.iconResId)
                            scaleType = ImageView.ScaleType.FIT_CENTER
                            val pad = (24 * resources.displayMetrics.density).toInt()
                            setPadding(pad, pad, pad, pad)
                        } else {
                            setImageResource(R.drawable.ic_ref_globe)
                            scaleType = ImageView.ScaleType.CENTER_INSIDE
                            imageTintList = ColorStateList.valueOf(Color.parseColor("#3DFFFFFF"))
                        }
                    }
                }
                addView(thumbView)

                // Dark bottom gradient on preview
                val scrim = View(this@MainActivity).apply {
                    layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, (36 * resources.displayMetrics.density).toInt(), Gravity.BOTTOM)
                    background = ContextCompat.getDrawable(this@MainActivity, R.drawable.bg_hero_card_scrim)
                }
                addView(scrim)

                // Active badge in top-left
                if (tab.isActive) {
                    val activeBadge = TextView(this@MainActivity).apply {
                        layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, (22 * resources.displayMetrics.density).toInt()).apply {
                            topMargin = (8 * resources.displayMetrics.density).toInt()
                            marginStart = (8 * resources.displayMetrics.density).toInt()
                        }
                        background = ContextCompat.getDrawable(this@MainActivity, R.drawable.bg_pill_new_tab)
                        text = "ACTIVE"
                        setTextColor(Color.parseColor("#7C83FF"))
                        textSize = 9f
                        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                        gravity = Gravity.CENTER
                        val padX = (8 * resources.displayMetrics.density).toInt()
                        setPadding(padX, 0, padX, 0)
                    }
                    addView(activeBadge)
                }

                // Close (X) button in top-right
                val closeBtn = ImageView(this@MainActivity).apply {
                    val btnSize = (26 * resources.displayMetrics.density).toInt()
                    layoutParams = FrameLayout.LayoutParams(btnSize, btnSize, Gravity.TOP or Gravity.END).apply {
                        topMargin = (6 * resources.displayMetrics.density).toInt()
                        marginEnd = (6 * resources.displayMetrics.density).toInt()
                    }
                    background = ContextCompat.getDrawable(this@MainActivity, R.drawable.bg_circle_icon_button)
                    val pad = (6 * resources.displayMetrics.density).toInt()
                    setPadding(pad, pad, pad, pad)
                    setImageResource(R.drawable.ic_clear)
                    imageTintList = ColorStateList.valueOf(Color.parseColor("#F2F3F5"))
                    isFocusable = true
                    isClickable = true
                    contentDescription = "Close Tab"

                    setOnClickListener {
                        BrowserPreferences.closeTab(this@MainActivity, tab.id)
                        renderTabsPage()
                    }
                }
                addView(closeBtn)
            }
            card.addView(previewFrame)

            // Bottom metadata bar
            val bottomBar = LinearLayout(this).apply {
                val bottomH = (56 * resources.displayMetrics.density).toInt()
                layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, bottomH, Gravity.BOTTOM)
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                val padH = (10 * resources.displayMetrics.density).toInt()
                setPadding(padH, 0, padH, 0)

                val favView = ImageView(this@MainActivity).apply {
                    val favSize = (18 * resources.displayMetrics.density).toInt()
                    layoutParams = LinearLayout.LayoutParams(favSize, favSize).apply {
                        marginEnd = (8 * resources.displayMetrics.density).toInt()
                    }
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    applyOttOrFavicon(this, tab.url, R.drawable.ic_ref_globe)
                }
                addView(favView)

                val textCol = LinearLayout(this@MainActivity).apply {
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    orientation = LinearLayout.VERTICAL

                    val titleText = TextView(this@MainActivity).apply {
                        text = tab.title
                        setTextColor(Color.parseColor("#F2F3F5"))
                        textSize = 12f
                        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    }
                    val urlText = TextView(this@MainActivity).apply {
                        text = UrlHandler.extractDisplayHost(tab.url)
                        setTextColor(Color.parseColor("#8B90A0"))
                        textSize = 10f
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    }
                    addView(titleText)
                    addView(urlText)
                }
                addView(textCol)
            }
            card.addView(bottomBar)

            binding.containerTabCards.addView(card)
        }

        if (binding.containerTabCards.childCount > 0) {
            val activeIdx = tabs.indexOfFirst { it.isActive }
            val focusIdx = if (activeIdx >= 0) activeIdx else 0
            binding.containerTabCards.getChildAt(focusIdx)?.requestFocus()
        }
    }

    // --- Continue Watching (Zero-Screenshot 16:9 Branded Gradient Shelf) ---

    private var bridgedWebViewHash: Int = 0

    private fun attachContinueWatchingBridge(webView: WebView) {
        val idHash = System.identityHashCode(webView)
        if (bridgedWebViewHash == idHash) return
        bridgedWebViewHash = idHash
        try {
            webView.removeJavascriptInterface("__veyraContinueWatching")
            webView.addJavascriptInterface(ContinueWatchingBridge(), "__veyraContinueWatching")
        } catch (_: Throwable) {}
    }

    @Keep
    private inner class ContinueWatchingBridge {
        @JavascriptInterface
        fun reportPlayback(
            rawTitle: String?,
            currentTimeSec: Double,
            durationSec: Double,
            posterUrl: String?,
            relX: Double,
            relY: Double,
            relW: Double,
            relH: Double
        ) {
            val cur = currentTimeSec.toLong().coerceAtLeast(0L)
            val dur = durationSec.toLong().coerceAtLeast(0L)
            if (cur < 5L) return
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                val rawUrl = controller.webView?.url
                val url = if (controller.isAuthOrTrapUrl(rawUrl) && !controller.lastTvEntryUrl.isNullOrBlank()) {
                    controller.lastTvEntryUrl
                } else {
                    rawUrl
                }
                if (url.isNullOrBlank() || url == "about:blank") return@runOnUiThread
                val host = UrlHandler.extractDomain(url)
                val genericPlayerTitles = setOf("streamvin", "vidsrc", "filemoon", "embed", "player", "video")
                val candidateTitle = rawTitle?.trim()?.takeIf {
                    it.isNotBlank() && it.lowercase() !in genericPlayerTitles
                } ?: controller.webView?.title
                val title = cleanContinueWatchingTitle(candidateTitle, url)
                android.util.Log.i("VeyraCW", "reportPlayback url=$url cur=$cur dur=$dur title=$title")
                val resolvedThumbUrl = ContinueWatchingThumbCache.extractYouTubeThumbnailUrl(url)
                    ?: posterUrl?.trim()?.takeIf { it.startsWith("http") }

                BrowserPreferences.saveContinueWatchingItem(
                    context = this@MainActivity,
                    url = url,
                    cleanedTitle = title,
                    domain = host,
                    progressSeconds = cur,
                    durationSeconds = dur,
                    thumbnailUrl = resolvedThumbUrl
                )
                if (resolvedThumbUrl != null) {
                    ContinueWatchingThumbCache.prefetchRemoteThumbnail(this@MainActivity, url, resolvedThumbUrl)
                } else if (binding.browserContainer.visibility == View.VISIBLE) {
                    val isFs = binding.fullscreenContainer.visibility == View.VISIBLE
                    if (isFs || (relW > 0.25 && relH > 0.25)) {
                        val targetView = if (isFs) {
                            binding.fullscreenContainer
                        } else {
                            controller.webView ?: binding.browserContainer
                        }
                        ContinueWatchingThumbCache.capturePixelCopyFallback(
                            activity = this@MainActivity,
                            targetView = targetView,
                            pageUrl = url,
                            relX = if (isFs) 0f else relX.toFloat(),
                            relY = if (isFs) 0f else relY.toFloat(),
                            relW = if (isFs) 1f else relW.toFloat(),
                            relH = if (isFs) 1f else relH.toFloat()
                        )
                    }
                }
                if (binding.homeContainer.visibility == View.VISIBLE) {
                    refreshContinueWatchingShelf()
                }
            }
        }
    }

    private fun cleanContinueWatchingTitle(rawTitle: String?, url: String): String {
        var title = (rawTitle ?: "").trim()
        if (title.isBlank()) {
            return UrlHandler.extractDomain(url).ifEmpty { url }
        }
        val bracketedTags = Regex("\\s*[\\[\\(](?:1080p|720p|480p|4K|UHD|HD|CAM|HDRip|WEB-DL|BluRay)[^\\]\\)]*[\\]\\)]", RegexOption.IGNORE_CASE)
        title = title.replace(bracketedTags, "")
        val seoSuffixes = listOf(
            " - Watch Online", " | Watch Online", " - Full Movie", " | Full Movie",
            " - Free Streaming", " | Free Streaming", " - Watch Free", " | Watch Free",
            " - YouTube", " | YouTube", " - JioHotstar", " | JioHotstar",
            " - Hotstar", " | Hotstar", " - Netflix", " | Netflix",
            " - Prime Video", " | Prime Video", " - SonyLIV", " | SonyLIV",
            " - ZEE5", " | ZEE5", " - MX Player", " | MX Player"
        )
        for (suffix in seoSuffixes) {
            val idx = title.indexOf(suffix, ignoreCase = true)
            if (idx > 0) {
                title = title.substring(0, idx)
            }
        }
        title = title.trim(' ', '-', '|', '•', ':', '—', '–')
        return title.ifBlank { UrlHandler.extractDomain(url).ifEmpty { url } }
    }

    private var lastRenderedContinueWatchingHash: Int? = null

    private fun refreshContinueWatchingShelf() {
        val items = BrowserPreferences.getContinueWatchingItems(this)
        val dataHash = items.hashCode()
        if (lastRenderedContinueWatchingHash == dataHash &&
            ((items.isEmpty() && binding.layoutContinueWatchingSection.visibility == View.GONE) ||
                (items.isNotEmpty() && binding.containerContinueWatching.childCount == items.size))
        ) {
            return
        }
        lastRenderedContinueWatchingHash = dataHash
        val container = binding.containerContinueWatching
        container.removeAllViews()

        if (items.isEmpty()) {
            binding.layoutContinueWatchingSection.visibility = View.GONE
            binding.btnHeroResume.nextFocusDownId = R.id.tileYoutube
            binding.btnHeroNewTab.nextFocusDownId = R.id.tileYoutube
            return
        }

        binding.layoutContinueWatchingSection.visibility = View.VISIBLE
        val density = resources.displayMetrics.density
        val cardMarginEndPx = (8 * density).toInt()
        val cardHeightPx = (76 * density).toInt()
        val cardWidthPx = (cardHeightPx * 16f / 9f).toInt()

        var firstCardId = View.NO_ID
        items.forEachIndexed { index, item ->
            val card = createContinueWatchingCard(item, cardWidthPx, cardHeightPx, cardMarginEndPx, index == items.lastIndex)
            if (index == 0) firstCardId = card.id
            container.addView(card)
        }

        if (firstCardId != View.NO_ID) {
            binding.btnHeroResume.nextFocusDownId = firstCardId
            binding.btnHeroNewTab.nextFocusDownId = firstCardId
        }
    }

    private fun createContinueWatchingCard(
        item: BrowserPreferences.ContinueWatchingItem,
        widthPx: Int,
        heightPx: Int,
        marginEndPx: Int,
        isLast: Boolean
    ): FrameLayout {
        val density = resources.displayMetrics.density
        val card = FrameLayout(this).apply {
            id = View.generateViewId()
            layoutParams = LinearLayout.LayoutParams(widthPx, heightPx).apply {
                marginEnd = if (isLast) 0 else marginEndPx
            }
            isFocusable = true
            isFocusableInTouchMode = true
            isClickable = true
            nextFocusUpId = R.id.btnHeroResume
            nextFocusDownId = R.id.tileYoutube
            background = buildDomainGradientDrawable(item.domain, density)
            foreground = buildContinueWatchingFocusBorder(density)
            clipToOutline = true
        }

        val thumbView = ImageView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            scaleType = ImageView.ScaleType.CENTER_CROP
            visibility = View.GONE
        }
        val scrimView = View(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.TRANSPARENT, Color.parseColor("#660A0B0F"), Color.parseColor("#E60A0B0F"))
            )
        }
        card.addView(thumbView)
        card.addView(scrimView)

        val cachedThumb = ContinueWatchingThumbCache.loadThumbnail(this@MainActivity, item) { loadedBmp ->
            if (!isFinishing && !isDestroyed && !loadedBmp.isRecycled) {
                thumbView.setImageBitmap(loadedBmp)
                thumbView.visibility = View.VISIBLE
            }
        }
        if (cachedThumb != null && !cachedThumb.isRecycled) {
            thumbView.setImageBitmap(cachedThumb)
            thumbView.visibility = View.VISIBLE
        }

        val content = LinearLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            orientation = LinearLayout.VERTICAL
            val padH = (7 * density).toInt()
            val padV = (6 * density).toInt()
            setPadding(padH, padV, padH, padV)
        }

        // Top row: favicon + domain + relative time
        val topRow = LinearLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val faviconSize = (13 * density).toInt()
        val faviconSlot = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(faviconSize, faviconSize).apply {
                marginEnd = (4 * density).toInt()
            }
        }
        val monogram = TextView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            gravity = Gravity.CENTER
            text = (item.domain.firstOrNull()?.uppercaseChar() ?: 'W').toString()
            textSize = 8f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#44FFFFFF"))
            }
        }
        val faviconView = ImageView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            scaleType = ImageView.ScaleType.FIT_CENTER
            visibility = View.GONE
        }
        faviconSlot.addView(monogram)
        faviconSlot.addView(faviconView)

        val cached = FaviconCache.get(this@MainActivity, item.domain) { loadedBmp ->
            if (!isFinishing && !isDestroyed && !loadedBmp.isRecycled) {
                faviconView.setImageBitmap(loadedBmp)
                faviconView.visibility = View.VISIBLE
                monogram.visibility = View.GONE
            }
        }
        if (cached != null && !cached.isRecycled) {
            faviconView.setImageBitmap(cached)
            faviconView.visibility = View.VISIBLE
            monogram.visibility = View.GONE
        }

        val domainView = TextView(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            text = item.domain.ifBlank { "web" }
            textSize = 8.5f
            setTextColor(Color.parseColor("#E2E8F0"))
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
        }

        topRow.addView(faviconSlot)
        topRow.addView(domainView)

        val spacer = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }

        val titleView = TextView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            text = item.cleanedTitle
            textSize = 10.5f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(Color.WHITE)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }

        content.addView(topRow)
        content.addView(spacer)
        content.addView(titleView)
        card.addView(content)

        // Thin bottom progress bar when durationSeconds > 0
        if (item.durationSeconds > 0L) {
            val pct = (item.progressSeconds.toFloat() / item.durationSeconds.toFloat()).coerceIn(0.03f, 1f)
            val barTrack = FrameLayout(this).apply {
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    (3 * density).toInt(),
                    Gravity.BOTTOM
                )
                setBackgroundColor(Color.parseColor("#44FFFFFF"))
            }
            val barFill = View(this).apply {
                layoutParams = FrameLayout.LayoutParams(
                    (widthPx * pct).toInt().coerceAtLeast((6 * density).toInt()),
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
                setBackgroundColor(Color.parseColor("#38BDF8"))
            }
            barTrack.addView(barFill)
            card.addView(barTrack)
        }

        TvMotionHelper.attachTvFocusAnimation(
            view = card,
            scaleFactor = 1.05f,
            elevationDp = 0f,
            parentHorizontalScroll = binding.scrollShelfContinueWatching,
            parentVerticalScroll = binding.homeContainer
        )

        card.setOnClickListener {
            loadWebPage(item.url)
        }

        card.setOnLongClickListener {
            showRemoveContinueWatchingDialog(item)
            true
        }

        card.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_MENU && event.action == KeyEvent.ACTION_UP) {
                showRemoveContinueWatchingDialog(item)
                true
            } else {
                false
            }
        }

        return card
    }

    private fun showRemoveContinueWatchingDialog(item: BrowserPreferences.ContinueWatchingItem) {
        AlertDialog.Builder(this)
            .setTitle("Remove from Continue Watching")
            .setMessage("Remove \"${item.cleanedTitle}\"?")
            .setPositiveButton("Remove") { _, _ ->
                BrowserPreferences.removeContinueWatchingItem(this, item.url)
                refreshContinueWatchingShelf()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun buildContinueWatchingFocusBorder(density: Float): StateListDrawable {
        val focused = GradientDrawable().apply {
            cornerRadius = 10f * density
            setColor(Color.TRANSPARENT)
            setStroke((2 * density).toInt().coerceAtLeast(2), Color.parseColor("#7C83FF"))
        }
        val normal = GradientDrawable().apply {
            cornerRadius = 10f * density
            setColor(Color.TRANSPARENT)
            setStroke((1 * density).toInt().coerceAtLeast(1), Color.parseColor("#2EFFFFFF"))
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(intArrayOf(), normal)
        }
    }

    private fun buildDomainGradientDrawable(domain: String, density: Float): GradientDrawable {
        val palettes = arrayOf(
            intArrayOf(Color.parseColor("#4C1D24"), Color.parseColor("#111827")), // Crimson / Slate (YouTube)
            intArrayOf(Color.parseColor("#1E2952"), Color.parseColor("#0F172A")), // Indigo / Navy (Hotstar)
            intArrayOf(Color.parseColor("#13382C"), Color.parseColor("#0F172A")), // Emerald / Charcoal
            intArrayOf(Color.parseColor("#422D15"), Color.parseColor("#111827")), // Amber / Slate
            intArrayOf(Color.parseColor("#2E1D47"), Color.parseColor("#111827"))  // Violet / Slate
        )
        val idx = when {
            domain.contains("youtube") -> 0
            domain.contains("hotstar") -> 1
            else -> kotlin.math.abs(domain.hashCode()) % palettes.size
        }
        return GradientDrawable(GradientDrawable.Orientation.TL_BR, palettes[idx]).apply {
            cornerRadius = 10f * density
            setStroke((1 * density).toInt().coerceAtLeast(1), Color.parseColor("#2EFFFFFF"))
        }
    }
}
