package dev.veyra.tv.browser.ui

import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.PixelFormat
import android.media.AudioManager
import android.net.Uri
import android.net.http.SslError
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.Editable
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.provider.Settings
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import dev.veyra.tv.browser.R
import dev.veyra.tv.browser.net.NextDnsConfig
import dev.veyra.tv.browser.net.NextDnsController
import dev.veyra.tv.browser.databinding.ActivityMainBinding
import dev.veyra.tv.browser.engine.VeyraWebChromeClient
import dev.veyra.tv.browser.engine.VeyraWebViewController
import dev.veyra.tv.browser.engine.VeyraWebViewClient
import dev.veyra.tv.browser.filter.ContentBlocker
import dev.veyra.tv.browser.navigation.UrlHandler
import dev.veyra.tv.browser.security.SecurityPolicy
import dev.veyra.tv.browser.storage.Bookmark
import dev.veyra.tv.browser.storage.BrowserPreferences
import dev.veyra.tv.browser.storage.FaviconCache
import dev.veyra.tv.browser.ui.ott.OttPlatformRegistry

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
    private val handler = Handler(Looper.getMainLooper())
    private var isNavToolbarVisible: Boolean = true
    private var tvContentNavDepth: Int = 0
    private var consumedActionDownKey: Int = KeyEvent.KEYCODE_UNKNOWN

    fun showNavToolbar() {
        isNavToolbarVisible = true
        binding.navToolbar.visibility = View.VISIBLE
        binding.navToolbar.bringToFront()
        binding.navToolbar.animate().cancel()
        binding.navToolbar.animate()
            .translationY(0f)
            .alpha(1f)
            .setDuration(180L)
            .start()
    }

    fun hideNavToolbar() {
        isNavToolbarVisible = false
        tvContentNavDepth = 0
        binding.navToolbar.animate().cancel()
        val hideDistance = if (binding.navToolbar.height > 0) binding.navToolbar.height.toFloat() else (56f * resources.displayMetrics.density)
        binding.navToolbar.animate()
            .translationY(-hideDistance)
            .alpha(0f)
            .setDuration(180L)
            .start()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        window.setFormat(PixelFormat.RGBA_8888)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        setupController()
        setupPointerController()
        setupHomeActions()
        setupToolbarActions()

        savedInstanceState?.let {
            controller.restoreState(it)
        }

        // Browser starts on Home screen, keep WebView paused initially unless intent immediately loads URL
        if (intent?.action != Intent.ACTION_VIEW) {
            controller.onPause()
        }
        handleIncomingIntent(intent)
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
                    binding.scrollShelfRecent,
                    binding.scrollShelfBookmarks
                )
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
        updatePointerStatusUI(pointerController.isPointerModeActive)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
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

        webChromeClient = VeyraWebChromeClient(
            fullscreenContainer = binding.fullscreenContainer,
            mainContainer = binding.browserContainer,
            onProgressChangedCallback = { progress ->
                if (progress in 1..99) {
                    binding.pageProgressBar.visibility = View.VISIBLE
                    binding.pageProgressBar.alpha = 1f
                    binding.pageProgressBar.setProgress(progress, true)
                } else {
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
                }
            },
            onFullscreenStateChanged = { isFullscreen ->
                if (isFullscreen) {
                    binding.tvCursorView.visibility = View.GONE
                    hideNavToolbar()
                } else {
                    if (pointerController.isPointerModeActive) {
                        binding.tvCursorView.visibility = View.VISIBLE
                    } else {
                        controller.webView?.requestFocus()
                    }
                }
            },
            onFaviconReceivedCallback = { favicon ->
                val currentUrl = controller.webView?.url
                if (!currentUrl.isNullOrBlank()) {
                    FaviconCache.put(this, currentUrl, favicon)
                }
            }
        )

        webViewClient = VeyraWebViewClient(
            onPageStartedCallback = { url ->
                tvContentNavDepth = 0
                binding.tvCurrentUrl.text = url
                updateBookmarkButtonState(url)
            },
            onPageFinishedCallback = { url ->
                tvContentNavDepth = 0
                binding.tvCurrentUrl.text = url
                updateToolbarNavigationState()
                controller.applyZoom()
                updateBookmarkButtonState(url)
            },

            onSslErrorCallback = { url, error ->
                showSslWarningDialog(url, error)
            },
            onRendererCrashCallback = { didCrash ->
                Toast.makeText(this, getString(R.string.renderer_crashed_message), Toast.LENGTH_LONG).show()
                controller.recoverRenderer(webViewClient, webChromeClient) {
                    showHomeScreen()
                    Toast.makeText(this, "Page stopped responding due to system memory or decoder limits.", Toast.LENGTH_LONG).show()
                }
            },
            isDesktopModeSupplier = { controller.isDesktopMode }
        )

        controller.initializeWebView(webViewClient, webChromeClient)
    }

    private fun setupHomeActions() {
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

        // Clear Search text action
        binding.btnClearSearch.setOnClickListener {
            binding.inputUrlOrSearch.text?.clear()
            binding.inputUrlOrSearch.requestFocus()
        }

        // Top Bar Action Buttons
        binding.btnTopShield.setOnClickListener {
            toggleShield()
        }

        binding.btnTopTheme.setOnClickListener {
            Toast.makeText(this, "StreamSurf TV Obsidian Theme active", Toast.LENGTH_SHORT).show()
        }

        // Hero Continue Card: Dynamic Resume & Open new tab
        updateHeroCard()
        binding.cardHeroContinue.setOnClickListener {
            loadWebPage(BrowserPreferences.getLastVisitedUrl(this))
        }
        binding.btnHeroResume.setOnClickListener {
            loadWebPage(BrowserPreferences.getLastVisitedUrl(this))
        }
        binding.btnHeroNewTab.setOnClickListener {
            binding.inputUrlOrSearch.requestFocus()
        }

        // 2x2 Quick Control Grid
        binding.btnTileShield.setOnClickListener {
            toggleShield()
        }

        binding.btnTilePointer.setOnClickListener {
            val active = pointerController.togglePointerMode()
            updatePointerStatusUI(active)
            val msg = if (active) "TV Virtual Pointer: ON" else "TV Virtual Pointer: OFF"
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        }

        binding.btnTileDns.setOnClickListener {
            showNextDnsDialog()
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

        // Recent and Pinned Shelf Websites
        binding.tileRecentWiki.setOnClickListener { loadWebPage("https://www.wikipedia.org") }
        binding.tileRecentHN.setOnClickListener { loadWebPage("https://news.ycombinator.com") }
        binding.tileRecentGithub.setOnClickListener { loadWebPage("https://github.com") }
        binding.tileRecentCricbuzz.setOnClickListener { loadWebPage("https://www.cricbuzz.com") }
        binding.tileRecentBbc.setOnClickListener { loadWebPage("https://www.bbc.com/news") }
        binding.tileRecentEspn.setOnClickListener { loadWebPage("https://www.espn.com") }

        // Attach SmartTube GPU-Accelerated Focus Motion to All Shelves & Elements
        val streamingTiles = listOf(
            binding.tileYoutube,
            binding.tilePrime,
            binding.tileHotstar,
            binding.tileNetflix,
            binding.tileSonyLiv,
            binding.tileZee5,
            binding.tileJioCinema,
            binding.tileAppleTv,
            binding.tileAddShortcut
        )
        streamingTiles.forEach { tile ->
            TvMotionHelper.attachTvFocusAnimation(
                tile,
                parentHorizontalScroll = binding.scrollShelfStreaming,
                parentVerticalScroll = binding.homeContainer
            )
        }

        val recentTiles = listOf(
            binding.tileRecentWiki,
            binding.tileRecentHN,
            binding.tileRecentGithub,
            binding.tileRecentCricbuzz,
            binding.tileRecentBbc,
            binding.tileRecentEspn
        )
        recentTiles.forEach { tile ->
            TvMotionHelper.attachTvFocusAnimation(
                tile,
                parentHorizontalScroll = binding.scrollShelfRecent,
                parentVerticalScroll = binding.homeContainer
            )
        }

        // Attach focus motion to Hero Card, Control Grid, and Header elements
        TvMotionHelper.attachTvFocusAnimation(binding.btnHeroResume, scaleFactor = 1.05f, parentVerticalScroll = binding.homeContainer)
        TvMotionHelper.attachTvFocusAnimation(binding.btnHeroNewTab, scaleFactor = 1.05f, parentVerticalScroll = binding.homeContainer)
        TvMotionHelper.attachTvFocusAnimation(binding.btnTileShield, scaleFactor = 1.04f, parentVerticalScroll = binding.homeContainer)
        TvMotionHelper.attachTvFocusAnimation(binding.btnTilePointer, scaleFactor = 1.04f, parentVerticalScroll = binding.homeContainer)
        TvMotionHelper.attachTvFocusAnimation(binding.btnTileDns, scaleFactor = 1.04f, parentVerticalScroll = binding.homeContainer)
        TvMotionHelper.attachTvFocusAnimation(binding.btnTileSignInCode, scaleFactor = 1.04f, parentVerticalScroll = binding.homeContainer)
        TvMotionHelper.attachTvFocusAnimation(binding.btnTopShield, scaleFactor = 1.06f, parentVerticalScroll = binding.homeContainer)
        TvMotionHelper.attachTvFocusAnimation(binding.btnTopTheme, scaleFactor = 1.06f, parentVerticalScroll = binding.homeContainer)
        TvMotionHelper.attachTvFocusAnimation(binding.btnGo, scaleFactor = 1.06f, parentVerticalScroll = binding.homeContainer)
        TvMotionHelper.attachTvFocusAnimation(binding.btnClearSearch, scaleFactor = 1.06f, parentVerticalScroll = binding.homeContainer)
        TvMotionHelper.attachTvFocusAnimation(binding.searchBarLayout, scaleFactor = 1.02f, parentVerticalScroll = binding.homeContainer)

        updateShieldStatusUI(ContentBlocker.isEnabled)
        updateNextDnsStatusUI()
        updatePointerStatusUI(pointerController.isPointerModeActive)
        refreshBookmarksShelf()
        if (!pointerController.isPointerModeActive) {
            binding.tileYoutube.post {
                binding.tileYoutube.requestFocus()
            }
        }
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
            controller.reload()
            Toast.makeText(this, "Page reloaded", Toast.LENGTH_SHORT).show()
        }

        binding.btnNavHome.setOnClickListener {
            showHomeScreen()
        }

        binding.btnNavPointer.setOnClickListener {
            val active = pointerController.togglePointerMode()
            updatePointerStatusUI(active)
            val message = if (active) {
                "Virtual Pointer: ON (Move with D-pad, OK to click anywhere)"
            } else {
                "Virtual Pointer: OFF (Remote Focus Mode)"
            }
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
            if (!active) {
                controller.webView?.requestFocus()
            }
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
            val enabled = !ContentBlocker.isEnabled
            ContentBlocker.isEnabled = enabled
            BrowserPreferences.setContentBlockerEnabled(this, enabled)
            updateShieldStatusUI(enabled)
            val msg = if (enabled) "Ad & Tracker Shield: ACTIVE" else "Ad & Tracker Shield: PAUSED"
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        }

        // NextDNS Configuration Action
        binding.btnNavNextDns.setOnClickListener {
            showNextDnsDialog()
        }

        // Easy Phone QR & TV Code Sign-in Action
        binding.btnNavQrLogin.setOnClickListener {
            handleQrLoginAction()
        }

        // Bookmark Button Action
        binding.btnNavBookmark.setOnClickListener {
            toggleBookmarkCurrentPage()
        }
        binding.btnNavBookmark.setOnLongClickListener {
            showBookmarksDialog()
            true
        }

        binding.tvCurrentUrl.setOnClickListener {
            showHomeScreen()
            binding.inputUrlOrSearch.requestFocus()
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
            binding.btnNavNextDns,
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
                Toast.makeText(this, "Loading Prime Video TV Code Sign-In...", Toast.LENGTH_LONG).show()
                loadWebPage("https://www.primevideo.com/mytv")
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
                    "Amazon Prime Video (mytv Code)",
                    "Hotstar (Scan QR with Mobile App)",
                    "Disney+ (8-Digit Code)",
                    "Netflix TV (TV Code)"
                )
                AlertDialog.Builder(this)
                    .setTitle("Easy TV Sign-In (No Typing Required)")
                    .setItems(options) { _, which ->
                        when (which) {
                            0 -> loadWebPage("https://www.youtube.com/tv")
                            1 -> loadWebPage("https://www.primevideo.com/mytv")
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
        val resolved = UrlHandler.resolveInput(url)
        binding.homeContainer.visibility = View.GONE
        binding.browserContainer.visibility = View.VISIBLE
        binding.tvCurrentUrl.text = resolved
        updateBookmarkButtonState(resolved)
        tvContentNavDepth = 0

        val hostTitle = when {
            resolved.contains("hotstar", ignoreCase = true) -> "Hotstar"
            resolved.contains("youtube.com/tv", ignoreCase = true) -> "YouTube TV"
            resolved.contains("youtube", ignoreCase = true) -> "YouTube"
            resolved.contains("primevideo", ignoreCase = true) || resolved.contains("amazon", ignoreCase = true) -> "Prime Video"
            resolved.contains("netflix", ignoreCase = true) -> "Netflix"
            resolved.contains("disney", ignoreCase = true) -> "Disney+"
            else -> UrlHandler.extractHost(resolved)
        }
        BrowserPreferences.setLastVisited(this, resolved, hostTitle)
        updateHeroCard()

        // For 10-foot TV interfaces, default to Remote Focus Mode so TV remotes navigate natively
        if (isTvAppUrl(resolved)) {
            pointerController.setPointerMode(false)
            updatePointerStatusUI(false)
        }

        controller.onResume()
        controller.loadUrl(resolved)

        // Keep header address bar visible and focused on open so user sees browser address bar
        showNavToolbar()
        binding.tvCurrentUrl.requestFocus()
    }

    fun showHomeScreen() {
        tvContentNavDepth = 0
        binding.browserContainer.visibility = View.GONE
        binding.fullscreenContainer.visibility = View.GONE
        binding.homeContainer.visibility = View.VISIBLE
        controller.onPause()
        updateShieldStatusUI(ContentBlocker.isEnabled)
        updatePointerStatusUI(pointerController.isPointerModeActive)
        updateHeroCard()
        refreshBookmarksShelf()
        if (!pointerController.isPointerModeActive) {
            binding.tileYoutube.requestFocus()
        }
        showNavToolbar()
    }

    private fun updateHeroCard() {
        val lastUrl = BrowserPreferences.getLastVisitedUrl(this)
        val lastTitle = BrowserPreferences.getLastVisitedTitle(this)
        binding.tvHeroTitle.text = lastTitle
        binding.tvHeroSubtitle.text = "Last visited • Press OK to resume"

        val ott = OttPlatformRegistry.findByUrl(lastUrl)
        if (ott != null) {
            binding.imgHeroThumbnail.setImageResource(ott.iconResId)
            binding.imgHeroThumbnail.imageTintList = null
        } else {
            val favicon = FaviconCache.get(this, lastUrl)
            if (favicon != null) {
                binding.imgHeroThumbnail.setImageBitmap(favicon)
                binding.imgHeroThumbnail.imageTintList = null
            } else {
                binding.imgHeroThumbnail.setImageResource(R.drawable.ic_ref_globe)
                binding.imgHeroThumbnail.imageTintList = ColorStateList.valueOf(
                    ContextCompat.getColor(this, R.color.text_secondary)
                )
            }
        }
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

    private fun updateToolbarNavigationState() {
        binding.btnNavBack.alpha = if (controller.canGoBack()) 1.0f else 0.5f
        binding.btnNavForward.alpha = if (controller.canGoForward()) 1.0f else 0.5f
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
        if (pointerController.isPointerModeActive && !isEditingText && !webChromeClient.isFullscreen) {
            if (pointerController.handleKeyEvent(event)) {
                return true
            }
        }

        if (event.action == KeyEvent.ACTION_DOWN) {
            // Quick Remote Toggle: Hold OK/Enter (~600ms) to toggle Virtual Pointer Mode
            if (binding.browserContainer.visibility == View.VISIBLE && event.repeatCount == 12 &&
                (event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || event.keyCode == KeyEvent.KEYCODE_ENTER)) {
                val active = pointerController.togglePointerMode()
                updatePointerStatusUI(active)
                val message = if (active) {
                    "TV Virtual Pointer: ON (Move with D-pad, OK to click anywhere)"
                } else {
                    "TV Virtual Pointer: OFF (Remote Focus Mode)"
                }
                Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
                if (!active) {
                    controller.webView?.requestFocus()
                }
                return true
            }

            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    // Down Arrow: Hide header address bar and transfer focus to web content
                    if (binding.browserContainer.visibility == View.VISIBLE) {
                        if (isNavToolbarVisible) {
                            hideNavToolbar()
                            controller.webView?.requestFocus()
                            tvContentNavDepth = 0
                            consumedActionDownKey = KeyEvent.KEYCODE_DPAD_DOWN
                            return true
                        } else {
                            val wv = controller.webView
                            val currentUrl = wv?.url ?: ""
                            if (isTvAppUrl(currentUrl)) {
                                if (tvContentNavDepth < 50) {
                                    tvContentNavDepth++
                                }
                            }
                        }
                    }
                }
                KeyEvent.KEYCODE_DPAD_UP -> {
                    // Top Arrow: Show header address bar when at the very top of content (and not in fullscreen)
                    if (binding.browserContainer.visibility == View.VISIBLE && !isNavToolbarVisible && !webChromeClient.isFullscreen) {
                        val wv = controller.webView
                        val currentUrl = wv?.url ?: ""
                        val isTvApp = isTvAppUrl(currentUrl)

                        if (isTvApp) {
                            if (tvContentNavDepth > 0) {
                                // User is navigating back up through videos; do not show toolbar
                                tvContentNavDepth--
                                // Let UP pass to webView so YouTube TV moves selection up
                            } else if (event.repeatCount == 0) {
                                // Already at top row/ceiling of TV app and user pressed UP: show address header bar
                                showNavToolbar()
                                binding.tvCurrentUrl.requestFocus()
                                consumedActionDownKey = KeyEvent.KEYCODE_DPAD_UP
                                return true
                            }
                        } else {
                            // Standard desktop web page scroll check
                            if (wv == null || !wv.canScrollVertically(-1)) {
                                showNavToolbar()
                                binding.tvCurrentUrl.requestFocus()
                                consumedActionDownKey = KeyEvent.KEYCODE_DPAD_UP
                                return true
                            }
                        }
                    }
                }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                    if (binding.browserContainer.visibility == View.VISIBLE && !isNavToolbarVisible) {
                        val currentUrl = controller.webView?.url ?: ""
                        if (isTvAppUrl(currentUrl)) {
                            tvContentNavDepth = 0
                        }
                    }
                }
                KeyEvent.KEYCODE_MENU -> {
                    // Menu Key: Toggle address header bar
                    if (binding.browserContainer.visibility == View.VISIBLE) {
                        if (isNavToolbarVisible) {
                            hideNavToolbar()
                            controller.webView?.requestFocus()
                        } else {
                            showNavToolbar()
                            binding.tvCurrentUrl.requestFocus()
                        }
                        consumedActionDownKey = KeyEvent.KEYCODE_MENU
                        return true
                    }
                }
                KeyEvent.KEYCODE_BACK -> {
                    if (webChromeClient.isFullscreen) {
                        webChromeClient.onHideCustomView()
                        return true
                    }
                    if (binding.browserContainer.visibility == View.VISIBLE) {
                        tvContentNavDepth = 0
                        if (isNavToolbarVisible && binding.navToolbar.hasFocus()) {
                            hideNavToolbar()
                            controller.webView?.requestFocus()
                            return true
                        }
                        if (controller.canGoBack()) {
                            controller.goBack()
                            return true
                        } else {
                            showHomeScreen()
                            return true
                        }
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
                    if (!webChromeClient.isFullscreen && performZoomIn()) return true
                }
                KeyEvent.KEYCODE_MEDIA_REWIND -> {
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
                        val active = pointerController.togglePointerMode()
                        updatePointerStatusUI(active)
                        val message = if (active) {
                            "TV Virtual Pointer: ON (Move with D-pad, OK to click anywhere)"
                        } else {
                            "TV Virtual Pointer: OFF (Remote Focus Mode)"
                        }
                        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
                        if (!active) {
                            controller.webView?.requestFocus()
                        }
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
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onResume() {
        super.onResume()
        if (binding.browserContainer.visibility == View.VISIBLE) {
            controller.onResume()
        }
    }

    override fun onPause() {
        super.onPause()
        controller.onPause()
    }

    override fun onStop() {
        super.onStop()
        SecurityPolicy.flushCookies()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        when {
            level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> {
                // UI is hidden or app is in background LRU: onPause() has already flushed cookies.
                // Ensure controller timers/state are paused if browserContainer was hidden.
                if (binding.browserContainer.visibility != View.VISIBLE) {
                    controller.onPause()
                }
            }
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL -> {
                // Foreground device memory is critically constrained: commit cookies in case of imminent LMK termination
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
        controller.destroyWebView()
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
        val recentTiles = listOf(
            binding.tileRecentWiki,
            binding.tileRecentHN,
            binding.tileRecentGithub,
            binding.tileRecentCricbuzz,
            binding.tileRecentBbc,
            binding.tileRecentEspn
        )

        binding.inputUrlOrSearch.nextFocusDownId = R.id.btnHeroResume
        binding.btnGo.nextFocusDownId = R.id.btnHeroResume
        binding.btnClearSearch.nextFocusDownId = R.id.btnHeroResume

        if (bookmarks.isEmpty()) {
            binding.tvHomeBookmarksCount.text = getString(R.string.home_bookmarks)
            binding.sectionBookmarksHeader.visibility = View.GONE
            binding.scrollShelfBookmarks.visibility = View.GONE
            binding.containerBookmarks.removeAllViews()
            recentTiles.forEach { it.nextFocusDownId = View.NO_ID }
            return
        }

        binding.tvHomeBookmarksCount.text = "${getString(R.string.home_bookmarks)} (${bookmarks.size})"
        binding.sectionBookmarksHeader.visibility = View.VISIBLE
        binding.scrollShelfBookmarks.visibility = View.VISIBLE
        binding.containerBookmarks.removeAllViews()

        val bookmarkViews = mutableListOf<View>()
        for (bm in bookmarks) {
            val itemView = layoutInflater.inflate(R.layout.item_bookmark_tile, binding.containerBookmarks, false)
            val imgIcon = itemView.findViewById<android.widget.ImageView>(R.id.imgBookmarkIcon)
            val tvHost = itemView.findViewById<TextView>(R.id.tvBookmarkHost)
            val tvTitle = itemView.findViewById<TextView>(R.id.tvBookmarkTitle)

            val uri = try { Uri.parse(bm.url) } catch (_: Exception) { null }
            tvHost.text = uri?.host?.removePrefix("www.") ?: bm.url
            tvTitle.text = bm.title

            val ott = OttPlatformRegistry.findByUrl(bm.url)
            if (ott != null) {
                imgIcon.setImageResource(ott.iconResId)
                imgIcon.imageTintList = null
            } else {
                val favicon = FaviconCache.get(this, bm.url)
                if (favicon != null) {
                    imgIcon.setImageBitmap(favicon)
                    imgIcon.imageTintList = null
                } else {
                    imgIcon.setImageResource(R.drawable.ic_ref_globe)
                    imgIcon.imageTintList = ColorStateList.valueOf(
                        ContextCompat.getColor(this, R.color.text_secondary)
                    )
                }
            }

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
            itemView.nextFocusUpId = when (index) {
                0 -> R.id.tileRecentWiki
                1 -> R.id.tileRecentHN
                2 -> R.id.tileRecentGithub
                3 -> R.id.tileRecentCricbuzz
                4 -> R.id.tileRecentBbc
                else -> R.id.tileRecentEspn
            }

            TvMotionHelper.attachTvFocusAnimation(
                itemView,
                scaleFactor = 1.05f,
                parentHorizontalScroll = binding.scrollShelfBookmarks,
                parentVerticalScroll = binding.homeContainer
            )
        }

        // Connect Recent shelf tiles DOWN to bookmarks row
        binding.tileRecentWiki.nextFocusDownId = bookmarkViews[0].id
        binding.tileRecentHN.nextFocusDownId = if (bookmarkViews.size > 1) bookmarkViews[1].id else bookmarkViews[0].id
        binding.tileRecentGithub.nextFocusDownId = if (bookmarkViews.size > 2) bookmarkViews[2].id else bookmarkViews.last().id
        binding.tileRecentCricbuzz.nextFocusDownId = if (bookmarkViews.size > 3) bookmarkViews[3].id else bookmarkViews.last().id
        binding.tileRecentBbc.nextFocusDownId = if (bookmarkViews.size > 4) bookmarkViews[4].id else bookmarkViews.last().id
        binding.tileRecentEspn.nextFocusDownId = bookmarkViews.last().id
    }

    private fun toggleShield() {
        val enabled = !ContentBlocker.isEnabled
        ContentBlocker.isEnabled = enabled
        BrowserPreferences.setContentBlockerEnabled(this, enabled)
        updateShieldStatusUI(enabled)
        val msg = if (enabled) "Ad & Tracker Shield: ACTIVE (Blocking ads, popups & trackers)" else "Ad & Tracker Shield: PAUSED"
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    private fun updatePointerStatusUI(active: Boolean) {
        binding.btnNavPointer.isSelected = active
        binding.btnTilePointer.isSelected = active
        binding.tvTilePointerStatus.text = if (active) "ON" else "OFF"
        if (active) {
            binding.tvTilePointerStatus.setTextColor(ContextCompat.getColor(this, R.color.status_on))
            binding.imgTilePointerIcon.imageTintList = ContextCompat.getColorStateList(this, R.color.icon_active)
            binding.btnNavPointer.imageTintList = ContextCompat.getColorStateList(this, R.color.icon_active)
        } else {
            binding.tvTilePointerStatus.setTextColor(ContextCompat.getColor(this, R.color.status_off))
            binding.imgTilePointerIcon.imageTintList = ContextCompat.getColorStateList(this, R.color.icon_default)
            binding.btnNavPointer.imageTintList = ContextCompat.getColorStateList(this, R.color.icon_default)
        }
    }

    private fun updateShieldStatusUI(enabled: Boolean) {
        binding.btnNavShield.isSelected = enabled
        binding.btnTopShield.isSelected = enabled
        binding.btnTileShield.isSelected = enabled
        if (enabled) {
            binding.tvTileShieldStatus.text = "ON"
            binding.tvTileShieldStatus.setTextColor(ContextCompat.getColor(this, R.color.status_on))
            binding.imgTileShieldIcon.imageTintList = ContextCompat.getColorStateList(this, R.color.icon_active)
            binding.btnTopShield.imageTintList = ContextCompat.getColorStateList(this, R.color.icon_active)
            binding.btnNavShield.imageTintList = ContextCompat.getColorStateList(this, R.color.icon_active)
        } else {
            binding.tvTileShieldStatus.text = "OFF"
            binding.tvTileShieldStatus.setTextColor(ContextCompat.getColor(this, R.color.status_off))
            binding.imgTileShieldIcon.imageTintList = ContextCompat.getColorStateList(this, R.color.icon_default)
            binding.btnTopShield.imageTintList = ContextCompat.getColorStateList(this, R.color.icon_default)
            binding.btnNavShield.imageTintList = ContextCompat.getColorStateList(this, R.color.icon_default)
        }
    }

    private fun updateNextDnsStatusUI() {
        val enabled = BrowserPreferences.isNextDnsEnabled(this)
        val input = BrowserPreferences.getNextDnsInput(this)
        val profileId = NextDnsConfig.extractProfileId(input)

        binding.btnNavNextDns.isSelected = enabled
        binding.btnTileDns.isSelected = enabled

        if (enabled && profileId.isNotEmpty()) {
            binding.tvTileDnsStatus.text = profileId
            binding.tvTileDnsStatus.setTextColor(ContextCompat.getColor(this, R.color.status_on))
            binding.imgTileDnsIcon.imageTintList = ContextCompat.getColorStateList(this, R.color.icon_active)
            binding.btnNavNextDns.imageTintList = ContextCompat.getColorStateList(this, R.color.icon_active)
        } else if (enabled) {
            binding.tvTileDnsStatus.text = "ON"
            binding.tvTileDnsStatus.setTextColor(ContextCompat.getColor(this, R.color.status_on))
            binding.imgTileDnsIcon.imageTintList = ContextCompat.getColorStateList(this, R.color.icon_active)
            binding.btnNavNextDns.imageTintList = ContextCompat.getColorStateList(this, R.color.icon_active)
        } else {
            binding.tvTileDnsStatus.text = "OFF"
            binding.tvTileDnsStatus.setTextColor(ContextCompat.getColor(this, R.color.status_off))
            binding.imgTileDnsIcon.imageTintList = ContextCompat.getColorStateList(this, R.color.icon_default)
            binding.btnNavNextDns.imageTintList = ContextCompat.getColorStateList(this, R.color.icon_default)
        }
    }

    private fun showNextDnsDialog() {
        val dialogView = layoutInflater.inflate(R.layout.dialog_nextdns, null)
        val chkEnable = dialogView.findViewById<CheckBox>(R.id.chkEnableNextDns)
        val editInput = dialogView.findViewById<EditText>(R.id.editNextDnsInput)
        val tvDoHPreview = dialogView.findViewById<TextView>(R.id.tvDoHPreview)
        val tvDotPreview = dialogView.findViewById<TextView>(R.id.tvDotPreview)
        val btnOpenSettings = dialogView.findViewById<Button>(R.id.btnOpenSystemSettings)
        val tvTestStatus = dialogView.findViewById<TextView>(R.id.tvTestStatus)
        val btnTest = dialogView.findViewById<Button>(R.id.btnTestNextDns)
        val btnDisable = dialogView.findViewById<Button>(R.id.btnDisableNextDns)
        val btnSave = dialogView.findViewById<Button>(R.id.btnSaveNextDns)
        val btnClose = dialogView.findViewById<Button>(R.id.btnCloseNextDns)

        val currentEnabled = BrowserPreferences.isNextDnsEnabled(this)
        val currentInput = BrowserPreferences.getNextDnsInput(this)

        chkEnable.isChecked = currentEnabled
        editInput.setText(currentInput)

        fun updatePreviews(text: String) {
            tvDoHPreview.text = "DoH Endpoint: ${NextDnsConfig.buildDoHUrl(text)}"
            tvDotPreview.text = "Android TV Hostname: ${NextDnsConfig.buildDotHostname(text)}"
        }
        updatePreviews(currentInput)

        editInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                updatePreviews(s?.toString() ?: "")
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        btnOpenSettings.setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_NETWORK_OPERATOR_SETTINGS))
            } catch (_: Throwable) {
                try {
                    startActivity(Intent(Settings.ACTION_WIRELESS_SETTINGS))
                } catch (_: Throwable) {
                    try {
                        startActivity(Intent(Settings.ACTION_SETTINGS))
                    } catch (_: Throwable) {
                        Toast.makeText(this, "Could not open TV Network Settings directly", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }

        val dialog = AlertDialog.Builder(this)
            .setView(dialogView)
            .create()

        btnTest.setOnClickListener {
            val input = editInput.text.toString().trim()
            tvTestStatus.visibility = View.VISIBLE
            tvTestStatus.text = "Testing NextDNS resolution..."
            tvTestStatus.setTextColor(ContextCompat.getColor(this, R.color.text_muted))

            val dohUrl = NextDnsConfig.buildDoHUrl(input)
            Thread {
                val resolver = dev.veyra.tv.browser.net.NextDnsResolver(dohUrl)
                val result = resolver.testConnection()
                runOnUiThread {
                    if (result.success) {
                        tvTestStatus.text = "✓ ${result.message}"
                        tvTestStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_green))
                    } else {
                        tvTestStatus.text = "✗ ${result.message}"
                        tvTestStatus.setTextColor(ContextCompat.getColor(this, R.color.danger))
                    }
                }
            }.start()
        }

        btnDisable.setOnClickListener {
            BrowserPreferences.setNextDnsEnabled(this, false)
            NextDnsController.stop(this)
            updateNextDnsStatusUI()
            Toast.makeText(this, "NextDNS Disabled", Toast.LENGTH_SHORT).show()
            dialog.dismiss()
        }

        btnSave.setOnClickListener {
            val input = editInput.text.toString().trim()
            val enable = chkEnable.isChecked || input.isNotEmpty()

            BrowserPreferences.setNextDnsInput(this, input)
            BrowserPreferences.setNextDnsEnabled(this, enable)

            if (enable) {
                val started = NextDnsController.start(this)
                val profileId = NextDnsConfig.extractProfileId(input)
                if (started) {
                    Toast.makeText(this, "NextDNS Activated (Profile: $profileId)", Toast.LENGTH_LONG).show()
                } else {
                    Toast.makeText(this, "Saved, but proxy override failed on this device", Toast.LENGTH_SHORT).show()
                }
            } else {
                NextDnsController.stop(this)
                Toast.makeText(this, "NextDNS Deactivated", Toast.LENGTH_SHORT).show()
            }
            updateNextDnsStatusUI()
            dialog.dismiss()
        }

        btnClose.setOnClickListener {
            dialog.dismiss()
        }

        dialog.show()
        editInput.post {
            editInput.requestFocus()
        }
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
}
