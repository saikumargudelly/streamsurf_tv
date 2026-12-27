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
import android.speech.RecognizerIntent
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.Keep
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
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
import dev.veyra.tv.browser.remote.LanRemoteServer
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
    private lateinit var zapperController: ElementZapperController
    private lateinit var networkMonitor: NetworkMonitor
    private var lanRemoteServer: LanRemoteServer? = null
    private var remoteNsdAdvertiser: dev.veyra.tv.browser.remote.RemoteNsdAdvertiser? = null
    private var remoteWifiLock: android.net.wifi.WifiManager.WifiLock? = null
    private var activeRemoteDialog: RemoteDialog.OverlayHandle? = null
    private var networkBannerAutoHideRunnable: Runnable? = null
    private val handler = Handler(Looper.getMainLooper())
    private var isNavToolbarVisible: Boolean = true
    private var isPageLoading: Boolean = false
    private lateinit var sideDrawerController: TvSideDrawerController
    private lateinit var searchModalController: TvSearchModalController
    private var historyPageView: View? = null
    private var tvHistoryCountView: TextView? = null
    private var btnClearHistoryView: TextView? = null
    private var layoutHistoryEmptyView: View? = null
    private var rvHistoryItemsView: RecyclerView? = null
    private var historyAdapter: TvHistoryAdapter? = null
    private var tabsPageView: View? = null
    private var tvTabsCountView: TextView? = null
    private var btnTabsReopenClosedView: TextView? = null
    private var btnTabsNewTabView: TextView? = null
    private var btnTabsCloseAllView: TextView? = null
    private var rvTabCardsView: RecyclerView? = null
    private var tabsAdapter: TvTabsAdapter? = null

    private data class ClosedTabEntry(
        val url: String,
        val title: String,
        val closedAtMs: Long
    )
    private val closedTabsRing = ArrayDeque<ClosedTabEntry>(3)
    private var parkedPlayerPageUrl: String? = null
    private var parkedPlayerSeekMs: Long = 0L
    private var playerLaunchInFlight: Boolean = false
    private val playerActivityLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()
    ) { result ->
        playerLaunchInFlight = false
        val wasParked = parkedPlayerPageUrl != null
        val savedPageUrl = parkedPlayerPageUrl
        parkedPlayerPageUrl = null
        val finalPosMs = result.data?.getLongExtra(PlayerActivity.EXTRA_FINAL_POSITION_MS, -1L) ?: -1L
        val wv = controller.webView
        wv?.resumeTimers()
        wv?.onResume()

        if (wasParked) {
            if (!savedPageUrl.isNullOrBlank()) {
                parkedPlayerSeekMs = if (finalPosMs > 0L) finalPosMs else 0L
                controller.loadUrl(savedPageUrl)
                if (parkedPlayerSeekMs > 0L) {
                    val seekSec = parkedPlayerSeekMs / 1000.0
                    parkedPlayerSeekMs = 0L
                    android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                        controller.webView?.evaluateJavascript(
                            "(function(){var n=0;function apply(){var v=document.querySelector('video');if(v&&v.readyState>=1){try{v.currentTime=$seekSec;v.dispatchEvent(new Event('timeupdate'));}catch(e){}return;}if(++n<10)setTimeout(apply,800);}apply();})();",
                            null
                        )
                    }, 1200L)
                }
            }
            return@registerForActivityResult
        }

        if (result.resultCode != RESULT_OK) return@registerForActivityResult
        if (finalPosMs > 0L && wv != null) {
            val sec = finalPosMs / 1000.0
            wv.evaluateJavascript(
                "(function(){var v=document.querySelector('video');if(!v)return;try{v.currentTime=$sec;v.dispatchEvent(new Event('timeupdate'));}catch(e){}})();",
                null
            )
        }
    }
    private val errorRetryTracker = dev.veyra.tv.browser.engine.WebErrorRetryTracker()
    private var pendingErrorRetryRunnable: Runnable? = null
    private var currentFailedUrl: String? = null
    private var lastRequestedUrl: String? = null
    private var isWebErrorOverlayVisible: Boolean = false
    private var webErrorOverlayView: View? = null
    private var tvWebErrorTitleView: TextView? = null
    private var tvWebErrorSubtitleView: TextView? = null
    private var tvWebErrorDetailView: TextView? = null
    private var btnWebErrorRetryView: TextView? = null
    private var btnWebErrorHomeView: TextView? = null
    private var btnWebErrorShieldActionView: TextView? = null
    private val voiceSearchLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK) {
            val matches = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
            val spoken = matches?.firstOrNull()?.trim()
            if (!spoken.isNullOrEmpty() && ::searchModalController.isInitialized) {
                searchModalController.onVoiceResult(spoken)
            }
        }
    }
    private val toolbarAutoHideRunnable = Runnable {
        if (!isFinishing && !isDestroyed && binding.browserContainer.visibility == View.VISIBLE) {
            val drawerOpen = ::sideDrawerController.isInitialized && sideDrawerController.isOpen
            val searchOpen = ::searchModalController.isInitialized && searchModalController.isOpen
            val remoteOpen = activeRemoteDialog?.isShowing == true
            if (shouldAutoHideToolbar(drawerOpen, searchOpen, remoteOpen, binding.navToolbar.hasFocus())) {
                hideNavToolbar()
            } else {
                scheduleToolbarAutoHide()
            }
        }
    }

    private val menuAutoCloseRunnable = Runnable {
        dismissBrowserMenu()
    }
    private val pointerTipScreenPos = FloatArray(2)

    private fun scheduleMenuAutoClose() {
        handler.removeCallbacks(menuAutoCloseRunnable)
        if (!isFinishing && !isDestroyed && ::sideDrawerController.isInitialized && sideDrawerController.isOpen) {
            handler.postDelayed(menuAutoCloseRunnable, MENU_AUTO_CLOSE_MS)
        }
    }

    private fun cancelMenuAutoClose() {
        handler.removeCallbacks(menuAutoCloseRunnable)
    }

    private fun dismissBrowserMenu(): Boolean {
        cancelMenuAutoClose()
        if (::sideDrawerController.isInitialized && sideDrawerController.isOpen) {
            sideDrawerController.dismiss()
            return true
        }
        return false
    }

    private fun scheduleToolbarAutoHide() {
        handler.removeCallbacks(toolbarAutoHideRunnable)
        if (binding.browserContainer.visibility == View.VISIBLE) {
            handler.postDelayed(toolbarAutoHideRunnable, 5_000L)
        }
    }
    private var consumedActionDownKey: Int = KeyEvent.KEYCODE_UNKNOWN
    private var deferredTvAppBackDown: Boolean = false
    private var tvAppBackLongPressFired: Boolean = false
    private var pointerOverrideHost: String? = null
    private var currentInputMode: BrowserPreferences.SiteInputMode = BrowserPreferences.SiteInputMode.POINTER
    private var pendingTopUpCheckRunnable: Runnable? = null
    private var lastDpadModeHintHost: String? = null

    private fun cancelPendingTopUpCheck() {
        pendingTopUpCheckRunnable?.let { handler.removeCallbacks(it) }
        pendingTopUpCheckRunnable = null
    }

    private fun isWebViewAtTop(): Boolean {
        val wv = controller.webView ?: return true
        return !wv.canScrollVertically(-1) && wv.scrollY <= 0
    }

    private fun installTopUpNavTracker() {
        val wv = controller.webView ?: return
        wv.evaluateJavascript(TOP_UP_NAV_TRACKER_JS, null)
    }

    private fun scheduleTopUpToolbarCheck(pressElapsedMs: Long) {
        cancelPendingTopUpCheck()
        val wv = controller.webView ?: return
        val check = Runnable {
            pendingTopUpCheckRunnable = null
            if (isFinishing || isDestroyed ||
                binding.browserContainer.visibility != View.VISIBLE ||
                isNavToolbarVisible ||
                webChromeClient.isFullscreen ||
                pointerController.isPointerModeActive ||
                sideDrawerController.isOpen ||
                (::searchModalController.isInitialized && searchModalController.isOpen) ||
                activeRemoteDialog?.isShowing == true
            ) {
                return@Runnable
            }
            val nowMs = SystemClock.elapsedRealtime()
            val elapsedSincePress = (nowMs - pressElapsedMs).coerceAtLeast(1L)
            val probeJs = """
                (function() {
                    try {
                        if (!window.__veyraTopUpInstalled) {
                            $TOP_UP_NAV_TRACKER_JS
                            return 'installed';
                        }
                        var age = Date.now() - (window.__veyraLastNavChange || 0);
                        if (age < ${elapsedSincePress + 60}) return 'moved';
                        if ((window.scrollY || document.documentElement.scrollTop || document.body.scrollTop || 0) > 2) return 'scrolled';
                        var el = document.activeElement;
                        var p = el;
                        while (p && p !== document.body && p !== document.documentElement) {
                            if (p.scrollTop > 2 && p.scrollHeight > p.clientHeight) return 'scrolled';
                            p = p.parentElement;
                        }
                        var videos = document.querySelectorAll('video');
                        for (var i = 0; i < videos.length; i++) {
                            var v = videos[i];
                            var r = v.getBoundingClientRect();
                            if (!v.paused && !v.ended && r.width > window.innerWidth * 0.5 && r.height > window.innerHeight * 0.5) {
                                return 'video';
                            }
                        }
                        return 'top_stuck';
                    } catch (e) {
                        return 'error';
                    }
                })();
            """.trimIndent()
            wv.evaluateJavascript(probeJs) { result ->
                if (result?.trim('"') == "top_stuck" &&
                    !isFinishing && !isDestroyed &&
                    binding.browserContainer.visibility == View.VISIBLE &&
                    !isNavToolbarVisible &&
                    !webChromeClient.isFullscreen &&
                    !pointerController.isPointerModeActive &&
                    !sideDrawerController.isOpen &&
                    (!::searchModalController.isInitialized || !searchModalController.isOpen) &&
                    activeRemoteDialog?.isShowing != true
                ) {
                    showNavToolbar()
                    binding.btnNavHome.requestFocus()
                }
            }
        }
        pendingTopUpCheckRunnable = check
        handler.postDelayed(check, 90L)
    }
    private var pendingReleaseUpdate: GitHubUpdateChecker.ReleaseInfo? = null
    private var isDownloadingUpdate: Boolean = false
    private var isActivityResumed: Boolean = false
    private var pendingRendererRecovery: Boolean = false
    private var pendingRendererCrashDidCrash: Boolean = false
    private var isDeviceOnline: Boolean = true
    private var lastProgressUiValue: Int = -1
    private var lastProgressUiUpdateMs: Long = 0L
    private var loadStartElapsedMs: Long = 0L
    private var commitLoggedForCurrentLoad: Boolean = false
    private val revealWebViewFallbackRunnable = Runnable {
        revealActiveWebView(reason = "timeout")
    }

    private fun prepareWebViewForReveal() {
        handler.removeCallbacks(revealWebViewFallbackRunnable)
        commitLoggedForCurrentLoad = false
        loadStartElapsedMs = SystemClock.elapsedRealtime()
        controller.webView?.let { wv ->
            wv.animate().cancel()
            wv.alpha = 0f
        }
        binding.pageProgressBar.animate().cancel()
        binding.pageProgressBar.isIndeterminate = true
        binding.pageProgressBar.alpha = 1f
        binding.pageProgressBar.visibility = View.VISIBLE
        handler.postDelayed(revealWebViewFallbackRunnable, 1_500L)
    }

    private fun revealActiveWebView(reason: String, url: String? = null) {
        handler.removeCallbacks(revealWebViewFallbackRunnable)
        if (!commitLoggedForCurrentLoad && loadStartElapsedMs > 0L && url != "about:blank") {
            commitLoggedForCurrentLoad = true
            val elapsed = SystemClock.elapsedRealtime() - loadStartElapsedMs
            android.util.Log.i("VeyraPerf", "firstVisualCommit ($reason) in ${elapsed}ms host=${UrlHandler.extractHostForLog(url ?: controller.currentUrl)}")
        }
        val wv = controller.webView ?: return
        if (wv.alpha < 1f) {
            wv.animate().cancel()
            wv.alpha = 1f
        }
    }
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

    private var previousWebViewDescendantFocusability: Int = ViewGroup.FOCUS_AFTER_DESCENDANTS
    private var hidCursorForToolbar: Boolean = false
    @Volatile private var remoteVideoPlaying: Boolean = false
    @Volatile private var remoteVideoMuted: Boolean = false
    @Volatile private var remoteInputFocused: Boolean = false
    @Volatile private var remoteInputText: String = ""
    @Volatile private var remoteWasMirroringWebInput: Boolean = false
    @Volatile private var lastMirroredWebUrl: String? = null
    private var lastRemoteProbeMs: Long = 0L

    fun showNavToolbar() = showToolbar(autoHide = true)

    fun showToolbar(autoHide: Boolean = true) {
        handler.removeCallbacks(toolbarAutoHideRunnable)
        binding.navToolbar.animate().cancel()
        binding.navToolbarScrim.animate().cancel()
        isNavToolbarVisible = true

        if (::pointerController.isInitialized && pointerController.isPointerModeActive) {
            pointerController.cancelTopEdgeDwell()
            pointerController.hideCursorForOverlay()
            hidCursorForToolbar = true
        }

        if (binding.webViewContainer.descendantFocusability != ViewGroup.FOCUS_BLOCK_DESCENDANTS) {
            previousWebViewDescendantFocusability = binding.webViewContainer.descendantFocusability
            binding.webViewContainer.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        }

        binding.navToolbarScrim.alpha = 1f
        binding.navToolbarScrim.visibility = View.VISIBLE
        binding.navToolbarScrim.bringToFront()

        binding.navToolbar.visibility = View.VISIBLE
        binding.navToolbar.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        binding.navToolbar.bringToFront()
        binding.navToolbar.animate()
            .translationY(0f)
            .alpha(1f)
            .setDuration(140L)
            .setInterpolator(android.view.animation.DecelerateInterpolator())
            .start()

        if (binding.browserContainer.visibility == View.VISIBLE) {
            binding.btnNavHome.requestFocus()
        }
        if (autoHide) {
            scheduleToolbarAutoHide()
        }
    }

    fun hideNavToolbar() = hideToolbar()

    fun hideToolbar() {
        handler.removeCallbacks(toolbarAutoHideRunnable)
        binding.navToolbar.animate().cancel()
        binding.navToolbarScrim.animate().cancel()
        isNavToolbarVisible = false
        binding.navToolbar.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        binding.webViewContainer.descendantFocusability = previousWebViewDescendantFocusability
        if (binding.navToolbar.hasFocus()) {
            binding.navToolbar.clearFocus()
            val targetFocus = if (webChromeClient.isFullscreen) {
                binding.fullscreenContainer.getChildAt(0)
            } else {
                controller.webView
            }
            targetFocus?.requestFocus()
        }
        if (hidCursorForToolbar) {
            hidCursorForToolbar = false
            if (::pointerController.isInitialized && pointerController.isPointerModeActive) {
                pointerController.restoreCursorAfterOverlay(nudgeY = 24f)
            }
        }
        val topMarginPx = (binding.navToolbar.layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin
            ?: (27f * resources.displayMetrics.density).toInt()
        val hideDistance = if (binding.navToolbar.height > 0) {
            (binding.navToolbar.height + topMarginPx).toFloat()
        } else {
            (56f + 27f) * resources.displayMetrics.density
        }
        binding.navToolbarScrim.visibility = View.GONE
        binding.navToolbar.animate()
            .translationY(-hideDistance)
            .alpha(0f)
            .setDuration(120L)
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
        loadAlpha8HeroWatermark()

        setupController()
        setupPointerController()
        setupSideDrawer()
        setupSearchModal()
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
        // Defer auto-trim & GitHub update check until after first Home frame.
        // WebView, Safe Browsing, and ProxyController are deferred to lazy first initializeWebView()
        // so cold-start Home stays at WebViews: 0 with zero sandboxed renderer process spawned.
        window.decorView.post {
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
                    updateDpadFocusGraph()
                }
            }
        }
    }

    private fun setupSideDrawer() {
        sideDrawerController = TvSideDrawerController(
            activity = this,
            viewStub = binding.stubSideDrawer,
            onDrawerOpened = {
                handler.removeCallbacks(toolbarAutoHideRunnable)
                scheduleMenuAutoClose()
            },
            onDrawerClosed = { restoreTarget ->
                cancelMenuAutoClose()
                if (isWebErrorOverlayVisible) {
                    btnWebErrorRetryView?.requestFocus()
                } else if (isNavToolbarVisible && binding.browserContainer.visibility == View.VISIBLE) {
                    val inToolbar = restoreTarget != null &&
                        restoreTarget.isShown && restoreTarget.isFocusable &&
                        isDescendantOf(restoreTarget, binding.navToolbar)
                    if (inToolbar) {
                        restoreTarget?.requestFocus()
                    } else {
                        binding.btnNavHome.requestFocus()
                    }
                } else if (restoreTarget != null && restoreTarget.isShown && restoreTarget.isFocusable) {
                    restoreTarget.requestFocus()
                } else {
                    restoreNonCursorFocus()
                }
                scheduleToolbarAutoHide()
            },
            onUserInteraction = {
                scheduleMenuAutoClose()
            }
        )
    }

    private fun setupSearchModal() {
        searchModalController = TvSearchModalController(
            activity = this,
            viewStub = binding.stubSearchModal,
            onLaunchVoiceSearch = { intent ->
                try {
                    voiceSearchLauncher.launch(intent)
                } catch (_: Throwable) {
                    showHudToast("Voice search unavailable")
                }
            },
            onSubmitQuery = { query ->
                loadWebPage(UrlHandler.resolveInput(query), fromUserNavigation = true)
            },
            onModalClosed = { restoreTarget ->
                if (restoreTarget != null && restoreTarget.isShown && restoreTarget.isFocusable) {
                    restoreTarget.requestFocus()
                } else if (binding.browserContainer.visibility == View.VISIBLE) {
                    controller.webView?.requestFocus()
                } else {
                    defaultHomeFocusTarget().requestFocus()
                }
                if (isNavToolbarVisible && binding.browserContainer.visibility == View.VISIBLE) {
                    scheduleToolbarAutoHide()
                }
            }
        )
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
        pointerController.onTopEdgeDwellReveal = {
            if (binding.browserContainer.visibility == View.VISIBLE && !isNavToolbarVisible) {
                showNavToolbar()
            }
        }
        pointerController.onWebClick = {
            if (binding.browserContainer.visibility == View.VISIBLE && !isNavToolbarVisible) {
                controller.markSessionInputGesture()
            }
        }
        pointerController.onPointerAutoHidden = {
            updatePointerStatusUI(false)
            restoreNonCursorFocus()
        }
        zapperController = ElementZapperController(
            context = this,
            pointerController = pointerController,
            onToast = { showHudToast(it) },
            onPointerStateChanged = { active -> updatePointerStatusUI(active) }
        )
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
        controller.setSponsorBlockCallbacks(
            onVideoChanged = { videoId ->
                if (BrowserPreferences.isSponsorBlockEnabled(this)) {
                    dev.veyra.tv.browser.filter.SponsorBlockClient.fetchSegmentsAsync(videoId) { segments ->
                        val payload = dev.veyra.tv.browser.filter.SponsorBlockClient.toJson(segments)
                        val safeId = org.json.JSONObject.quote(videoId)
                        runOnUiThread {
                            controller.webView?.evaluateJavascript(
                                "window.__veyraSetSponsorSegments && window.__veyraSetSponsorSegments($safeId, $payload);",
                                null
                            )
                        }
                    }
                }
            },
            onSkipped = { category ->
                showHudToast(dev.veyra.tv.browser.filter.SponsorBlockClient.formatSkipToast(category))
            }
        )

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
                        if (binding.pageProgressBar.isIndeterminate) {
                            binding.pageProgressBar.isIndeterminate = false
                        }
                        binding.pageProgressBar.setProgress(progress, true)
                    }
                } else {
                    lastProgressUiValue = -1
                    lastProgressUiUpdateMs = now
                    if (pendingErrorRetryRunnable == null) {
                        binding.pageProgressBar.animate()
                            .alpha(0f)
                            .setDuration(250)
                            .withEndAction { binding.pageProgressBar.visibility = View.GONE }
                            .start()
                    }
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
                    binding.pageProgressBar.animate().cancel()
                    binding.pageProgressBar.visibility = View.GONE
                    binding.zoomToastOverlay.animate().cancel()
                    binding.zoomToastOverlay.visibility = View.GONE
                    if (isDeviceOnline) {
                        binding.tvNetworkStatusBanner.animate().cancel()
                        binding.tvNetworkStatusBanner.visibility = View.GONE
                    }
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
            },
            onBlockedPopupCallback = { targetUrl ->
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        showActionHudPill("Blocked popup", "Open", 5_000L) {
                            loadWebPage(targetUrl)
                        }
                    }
                }
            }
        )

        webViewClient = VeyraWebViewClient(
            onPageStartedCallback = { url ->
                if (dev.veyra.tv.browser.engine.WebErrorRecovery.isErrorPageUrl(url)) {
                    return@VeyraWebViewClient
                }
                hideWebErrorOverlay()
                controller.updateCurrentUrl(url)
                controller.recordSessionNavigation(url)
                setPageLoadingState(true)
                binding.tvCurrentUrl.text = url
                updateBookmarkButtonState(url)
                if (binding.browserContainer.visibility == View.VISIBLE) {
                    applyAutoPointerModeForUrl(url)
                }
            },
            onPageFinishedCallback = { url ->
                if (dev.veyra.tv.browser.engine.WebErrorRecovery.isErrorPageUrl(url)) {
                    return@VeyraWebViewClient
                }
                controller.updateCurrentUrl(url)
                controller.onSessionPageFinished(url)
                if (pendingErrorRetryRunnable == null && !isWebErrorOverlayVisible) {
                    setPageLoadingState(false)
                    revealActiveWebView(reason = "pageFinished", url = url)
                }
                if (url != "about:blank") {
                    binding.tvCurrentUrl.text = url
                    installTopUpNavTracker()
                    updateToolbarNavigationState()
                    controller.applyZoom()
                    applyPerSitePageMemoryOnLoad(url)
                    updateBookmarkButtonState(url)
                    updateLastVisited(url, controller.webView?.title)
                    cacheTabThumbnailIfNeeded(url)
                }
            },
            onSslErrorCallback = { url, error ->
                cancelPendingErrorRetry()
                hideWebErrorOverlay()
                setPageLoadingState(false)
                showSslWarningDialog(url, error)
            },
            onRendererCrashCallback = { didCrash ->
                handler.removeCallbacks(revealWebViewFallbackRunnable)
                cancelPendingErrorRetry()
                hideWebErrorOverlay()
                if (webChromeClient.isFullscreen) {
                    webChromeClient.onHideCustomView()
                }
                setPageLoadingState(false)
                controller.clearDeadWebViewReference()
                if (!isActivityResumed) {
                    pendingRendererRecovery = true
                    pendingRendererCrashDidCrash = didCrash
                } else {
                    showHudToast(getString(R.string.renderer_crashed_message))
                    controller.recoverRenderer(webViewClient, webChromeClient, didCrash = didCrash) {
                        showHomeScreen()
                        showHudToast("Page stopped responding due to system memory or decoder limits.")
                    }
                }
            },
            isDesktopModeSupplier = { controller.isDesktopMode },
            onHistoryUpdatedCallback = { url ->
                controller.updateCurrentUrl(url)
                controller.recordSessionNavigation(url)
                updateToolbarNavigationState()
                updateLastVisited(url, controller.webView?.title)
            },
            onPageErrorCallback = {
                setPageLoadingState(false)
                revealActiveWebView(reason = "pageError")
            },
            onPageCommitVisibleCallback = { url ->
                if (url != "about:blank" && !dev.veyra.tv.browser.engine.WebErrorRecovery.isErrorPageUrl(url)) {
                    cancelPendingErrorRetry()
                    errorRetryTracker.reset()
                    currentFailedUrl = null
                    hideWebErrorOverlay()
                    installTopUpNavTracker()
                    revealActiveWebView(reason = "onPageCommitVisible", url = url)
                }
            },
            isOnlineSupplier = { networkMonitor.isCurrentlyOnline() },
            onMainFrameErrorCallback = { errorCode, description, failingUrl ->
                handleMainFrameWebError(errorCode, description, failingUrl)
            },
            onUserGestureNavigationCallback = {
                controller.markSessionUserGesture()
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
        binding.btnTopPhoneRemote.setOnClickListener {
            openPhoneRemoteDialog()
        }
        binding.imgHeaderShieldStatus.setOnClickListener {
            toggleShield()
        }
        binding.btnTileSettings.setOnClickListener {
            showHomeSettingsDialog()
        }
        binding.btnHomeUpdate.setOnClickListener {
            val release = pendingReleaseUpdate ?: return@setOnClickListener
            if (isDownloadingUpdate) {
                showHudToast("Downloading ${release.tagName}...")
                return@setOnClickListener
            }
            val notesSummary = release.releaseNotes
                .ifBlank { "Bug fixes and TV performance improvements." }
                .take(800)
            sideDrawerController.showConfirmation(
                title = "StreamSurf TV ${release.tagName} Available",
                message = "Current version: v${BuildConfig.VERSION_NAME}\n\nRelease Notes:\n$notesSummary",
                confirmLabel = "Download & Install",
                cancelLabel = "Later",
                isDestructive = false
            ) {
                GitHubUpdateChecker.downloadAndInstallUpdate(this, release) { downloading, error ->
                    isDownloadingUpdate = downloading
                    if (downloading) {
                        binding.btnHomeUpdate.text = "Downloading..."
                    } else {
                        binding.btnHomeUpdate.text = "Update Available (${release.tagName})"
                        if (error != null) {
                            showHudToast("Update download failed: $error")
                        }
                    }
                }
            }
        }

        // Top Navigation Category Pills (Home, Tabs (N), History)
        binding.btnNavPillHome.setOnClickListener {
            showHomePage()
        }
        binding.btnNavPillTabs.setOnClickListener {
            showTabsPage(opener = binding.btnNavPillTabs)
        }
        binding.btnNavPillHistory.setOnClickListener {
            showHistoryPage(opener = binding.btnNavPillHistory)
        }

        // Top Search Action Button: Opens top-anchored Search & URL modal
        binding.btnTopSearch.setOnClickListener {
            searchModalController.show()
        }

        // Hero Continue Card: Dynamic Resume & Open new tab (crisp high-resolution thumbnail, no blur)
        updateHeroCard()
        binding.cardHeroContinue.isFocusable = false
        binding.btnHeroResume.setOnClickListener {
            val targetUrl = activeHeroTarget?.url ?: BrowserPreferences.getLastVisitedUrl(this)
            loadWebPage(targetUrl)
            controller.webView?.post {
                controller.webView?.requestFocus()
            }
        }
        binding.btnHeroNewTab.setOnClickListener {
            searchModalController.show()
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

        // Attach SmartTube GPU-Accelerated Focus Motion + speculative preconnect/prefetch to OTT tiles
        val streamingTileUrls = listOf(
            binding.tileYoutube to "https://www.youtube.com/tv",
            binding.tilePrime to "https://www.primevideo.com",
            binding.tileHotstar to "https://www.hotstar.com",
            binding.tileNetflix to "https://www.netflix.com",
            binding.tileSonyLiv to "https://www.sonyliv.com",
            binding.tileZee5 to "https://www.zee5.com",
            binding.tileJioCinema to "https://www.jiocinema.com",
            binding.tileAppleTv to "https://tv.apple.com"
        )
        val streamingTiles = streamingTileUrls.map { it.first }
        streamingTileUrls.forEach { (tile, url) ->
            val platform = dev.veyra.tv.browser.ui.ott.OttPlatformRegistry.findByUrl(url)
            if (platform != null) {
                tile.setOnLongClickListener {
                    showOttTileOptionsDrawer(platform, url)
                }
            }
            TvMotionHelper.attachTvFocusAnimation(
                tile,
                parentHorizontalScroll = binding.scrollShelfStreaming,
                parentVerticalScroll = binding.homeContainer,
                onFocusChanged = { _, hasFocus ->
                    updateStreamingRowLayer(streamingTiles, hasFocus)
                    dev.veyra.tv.browser.engine.SpeculativeLoadManager.onTileFocusChanged(url, hasFocus)
                }
            )
        }
        restoreStreamingRowLayerIfUnfocused()

        updateDpadFocusGraph()

        // Attach focus motion to Nav Pills, Hero Card, Control Icons, and Header elements
        listOf(
            binding.btnNavPillHome,
            binding.btnNavPillTabs,
            binding.btnNavPillHistory
        ).forEach { pill ->
            TvMotionHelper.attachTvFocusAnimation(pill, scaleFactor = 1.05f, parentVerticalScroll = binding.homeContainer)
        }
        TvMotionHelper.attachTvFocusAnimation(binding.btnTopSearch, scaleFactor = 1.04f, parentVerticalScroll = binding.homeContainer)
        TvMotionHelper.attachTvFocusAnimation(binding.btnTopPhoneRemote, scaleFactor = 1.04f, parentVerticalScroll = binding.homeContainer)
        TvMotionHelper.attachTvFocusAnimation(binding.btnTileSettings, scaleFactor = 1.04f, parentVerticalScroll = binding.homeContainer)
        TvMotionHelper.attachTvFocusAnimation(
            binding.imgHeaderShieldStatus,
            scaleFactor = 1.04f,
            parentVerticalScroll = binding.homeContainer,
            onFocusChanged = { _, hasFocus ->
                binding.imgHeaderShieldStatus.alpha =
                    if (hasFocus || ContentBlocker.isEnabled) 1.0f else SHIELD_INACTIVE_ALPHA
            }
        )
        TvMotionHelper.attachTvFocusAnimation(binding.btnHomeUpdate, scaleFactor = 1.05f, parentVerticalScroll = binding.homeContainer)
        TvMotionHelper.attachTvFocusAnimation(
            binding.btnHeroResume,
            scaleFactor = 1.05f,
            elevationDp = 0f,
            parentVerticalScroll = binding.homeContainer,
            onFocusChanged = { _, hasFocus ->
                if (!hasFocus) scheduleHeroRevertToRecent()
            }
        )
        TvMotionHelper.attachTvFocusAnimation(
            binding.btnHeroNewTab,
            scaleFactor = 1.05f,
            elevationDp = 0f,
            parentVerticalScroll = binding.homeContainer,
            onFocusChanged = { _, hasFocus ->
                if (!hasFocus) scheduleHeroRevertToRecent()
            }
        )

        selectNavPill(binding.btnNavPillHome)
        updateTabsPillLabel()
        pointerOverrideHost = null
        zapperController.cancel(showMessage = false)
        pointerController.setPointerMode(false)
        updateShieldStatusUI(ContentBlocker.isEnabled)
        updatePointerStatusUI(false)
        refreshBookmarksShelf()
        refreshContinueWatchingShelf()
        binding.homeContainer.scrollTo(0, 0)
        if (!pointerController.isPointerModeActive) {
            binding.homeContainer.post {
                if (isFinishing || isDestroyed) return@post
                if (binding.homeContainer.visibility == View.VISIBLE) {
                    binding.homeContainer.scrollTo(0, 0)
                    defaultHomeFocusTarget().requestFocus()
                }
            }
        }
    }

    private fun updateTabsPillLabel() {
        val count = BrowserPreferences.getTabs(this).size
        binding.btnNavPillTabs.text = "Tabs · $count"
    }

    private var lastFocusedCwPosition: Int = -1
    private var lastFocusedCwCard: View? = null

    private fun defaultHomeFocusTarget(): View {
        val cw = binding.containerContinueWatching
        if (lastFocusedCwPosition in 0 until cw.childCount &&
            binding.layoutContinueWatchingSection.visibility == View.VISIBLE
        ) {
            return cw.getChildAt(lastFocusedCwPosition)
        }
        return if (binding.btnHeroResume.isShown) {
            binding.btnHeroResume
        } else {
            binding.tileYoutube
        }
    }

    private fun selectNavPill(selected: android.widget.TextView) {
        listOf(
            binding.btnNavPillHome,
            binding.btnNavPillTabs,
            binding.btnNavPillHistory
        ).forEach { pill ->
            pill.isSelected = (pill == selected)
        }
    }

    private var restoreStreamingLayerRunnable: Runnable? = null

    private fun cancelPendingStreamingLayerRestore() {
        val pending = restoreStreamingLayerRunnable ?: return
        restoreStreamingLayerRunnable = null
        if (::binding.isInitialized) {
            binding.scrollShelfStreaming.removeCallbacks(pending)
        }
    }

    private fun releaseStreamingRowLayer() {
        cancelPendingStreamingLayerRestore()
        if (!::binding.isInitialized) return
        val row = binding.scrollShelfStreaming
        if (row.layerType != View.LAYER_TYPE_NONE) {
            row.setLayerType(View.LAYER_TYPE_NONE, null)
        }
    }

    private fun restoreStreamingRowLayerIfUnfocused() {
        cancelPendingStreamingLayerRestore()
        if (!::binding.isInitialized || isFinishing || isDestroyed) return
        if (binding.homeContainer.visibility != View.VISIBLE) return
        val row = binding.scrollShelfStreaming
        if (streamingTilesList().none { it.hasFocus() } && row.layerType != View.LAYER_TYPE_HARDWARE) {
            row.setLayerType(View.LAYER_TYPE_HARDWARE, null)
        }
    }

    private fun updateStreamingRowLayer(streamingTiles: List<View>, hasFocus: Boolean) {
        val row = binding.scrollShelfStreaming
        cancelPendingStreamingLayerRestore()
        if (hasFocus) {
            if (row.layerType != View.LAYER_TYPE_NONE) {
                row.setLayerType(View.LAYER_TYPE_NONE, null)
            }
        } else {
            val runnable = Runnable {
                restoreStreamingLayerRunnable = null
                if (isFinishing || isDestroyed || !isActivityResumed || binding.homeContainer.visibility != View.VISIBLE) {
                    return@Runnable
                }
                if (streamingTiles.none { it.hasFocus() } && row.layerType != View.LAYER_TYPE_HARDWARE) {
                    row.setLayerType(View.LAYER_TYPE_HARDWARE, null)
                }
            }
            restoreStreamingLayerRunnable = runnable
            row.postDelayed(runnable, 120L)
        }
    }

    private fun streamingTilesList(): List<View> = listOf(
        binding.tileYoutube,
        binding.tilePrime,
        binding.tileHotstar,
        binding.tileNetflix,
        binding.tileSonyLiv,
        binding.tileZee5,
        binding.tileJioCinema,
        binding.tileAppleTv
    )

    private fun updateDpadFocusGraph() {
        val cwContainer = binding.containerContinueWatching
        val hasCw = binding.layoutContinueWatchingSection.visibility == View.VISIBLE &&
            cwContainer.childCount > 0
        val firstContinueCardId = if (hasCw) {
            cwContainer.getChildAt(0).id.takeIf { it != View.NO_ID }
        } else {
            null
        }
        if (isHistoryPageVisible()) {
            val downTarget = if (btnClearHistoryView?.visibility == View.VISIBLE) R.id.btnClearHistory else R.id.rvHistoryItems
            binding.btnNavPillHome.nextFocusDownId = downTarget
            binding.btnNavPillTabs.nextFocusDownId = downTarget
            binding.btnNavPillHistory.nextFocusDownId = downTarget
            binding.btnTopSearch.nextFocusDownId = downTarget
            binding.btnTopPhoneRemote.nextFocusDownId = downTarget
            binding.btnTileSettings.nextFocusDownId = downTarget
            binding.imgHeaderShieldStatus.nextFocusDownId = downTarget
            binding.btnHomeUpdate.nextFocusDownId = downTarget

            btnClearHistoryView?.nextFocusUpId = R.id.btnNavPillHistory
        } else if (isTabsPageVisible()) {
            binding.btnNavPillHome.nextFocusDownId = R.id.btnTabsNewTab
            binding.btnNavPillTabs.nextFocusDownId = R.id.btnTabsNewTab
            binding.btnNavPillHistory.nextFocusDownId = R.id.btnTabsNewTab
            binding.btnTopSearch.nextFocusDownId = R.id.btnTabsNewTab
            binding.btnTopPhoneRemote.nextFocusDownId = R.id.btnTabsNewTab
            binding.btnTileSettings.nextFocusDownId = R.id.btnTabsNewTab
            binding.imgHeaderShieldStatus.nextFocusDownId = R.id.btnTabsNewTab
            binding.btnHomeUpdate.nextFocusDownId = R.id.btnTabsNewTab

            btnTabsNewTabView?.nextFocusUpId = R.id.btnNavPillTabs
            btnTabsCloseAllView?.nextFocusUpId = R.id.btnNavPillTabs
            btnTabsNewTabView?.nextFocusRightId = R.id.btnTabsCloseAll
            btnTabsCloseAllView?.nextFocusLeftId = R.id.btnTabsNewTab
        } else {
            binding.btnNavPillHome.nextFocusDownId = R.id.btnHeroResume
            binding.btnNavPillTabs.nextFocusDownId = R.id.btnHeroResume
            binding.btnNavPillHistory.nextFocusDownId = R.id.btnHeroResume
            binding.btnTopSearch.nextFocusDownId = R.id.btnHeroResume
            binding.btnTopPhoneRemote.nextFocusDownId = R.id.btnHeroResume
            binding.btnTileSettings.nextFocusDownId = R.id.btnHeroResume
            binding.imgHeaderShieldStatus.nextFocusDownId = R.id.btnHeroResume
            binding.btnHomeUpdate.nextFocusDownId = R.id.btnHeroResume

            binding.btnHeroResume.nextFocusUpId = R.id.btnNavPillHome
            binding.btnHeroNewTab.nextFocusUpId = R.id.btnTopSearch
        }

        binding.btnNavPillHome.nextFocusRightId = R.id.btnNavPillTabs
        binding.btnNavPillTabs.nextFocusLeftId = R.id.btnNavPillHome
        binding.btnNavPillTabs.nextFocusRightId = R.id.btnNavPillHistory
        binding.btnNavPillHistory.nextFocusLeftId = R.id.btnNavPillTabs
        binding.btnNavPillHistory.nextFocusRightId = R.id.btnTopSearch

        val updateVisible = binding.btnHomeUpdate.visibility == View.VISIBLE
        binding.btnTopSearch.nextFocusLeftId = R.id.btnNavPillHistory
        binding.btnTopSearch.nextFocusRightId = R.id.btnTopPhoneRemote
        binding.btnTopPhoneRemote.nextFocusLeftId = R.id.btnTopSearch
        binding.btnTopPhoneRemote.nextFocusRightId = R.id.btnTileSettings
        binding.btnTileSettings.nextFocusLeftId = R.id.btnTopPhoneRemote
        binding.btnTileSettings.nextFocusRightId = R.id.imgHeaderShieldStatus
        binding.imgHeaderShieldStatus.nextFocusLeftId = R.id.btnTileSettings
        binding.imgHeaderShieldStatus.nextFocusRightId = if (updateVisible) R.id.btnHomeUpdate else View.NO_ID
        binding.btnHomeUpdate.nextFocusLeftId = R.id.imgHeaderShieldStatus

        binding.btnHeroResume.nextFocusRightId = R.id.btnHeroNewTab
        binding.btnHeroNewTab.nextFocusLeftId = R.id.btnHeroResume
        val heroDownTargetId = firstContinueCardId ?: R.id.tileYoutube
        binding.btnHeroResume.nextFocusDownId = heroDownTargetId
        binding.btnHeroNewTab.nextFocusDownId = heroDownTargetId

        val streamingTiles = streamingTilesList()
        val bmContainer = binding.containerBookmarks
        val hasBookmarks = binding.scrollShelfBookmarks.visibility == View.VISIBLE &&
            bmContainer.childCount > 0

        if (hasCw) {
            for (i in 0 until cwContainer.childCount) {
                val cwCard = cwContainer.getChildAt(i)
                cwCard.nextFocusUpId = R.id.btnHeroResume
                cwCard.nextFocusDownId = streamingTiles[i.coerceAtMost(streamingTiles.lastIndex)].id
                cwCard.nextFocusLeftId = if (i > 0) cwContainer.getChildAt(i - 1).id else View.NO_ID
                cwCard.nextFocusRightId = if (i < cwContainer.childCount - 1) cwContainer.getChildAt(i + 1).id else View.NO_ID
            }
        }

        streamingTiles.forEachIndexed { i, tile ->
            tile.nextFocusUpId = if (hasCw) {
                cwContainer.getChildAt(i.coerceAtMost(cwContainer.childCount - 1)).id
            } else {
                R.id.btnHeroResume
            }
            tile.nextFocusDownId = if (hasBookmarks) {
                bmContainer.getChildAt(i.coerceAtMost(bmContainer.childCount - 1)).id
            } else {
                View.NO_ID
            }
        }

        if (hasBookmarks) {
            for (i in 0 until bmContainer.childCount) {
                val bmCard = bmContainer.getChildAt(i)
                bmCard.nextFocusUpId = streamingTiles[i.coerceAtMost(streamingTiles.lastIndex)].id
                bmCard.nextFocusDownId = View.NO_ID
                bmCard.nextFocusLeftId = if (i > 0) bmContainer.getChildAt(i - 1).id else View.NO_ID
                bmCard.nextFocusRightId = if (i < bmContainer.childCount - 1) bmContainer.getChildAt(i + 1).id else View.NO_ID
            }
        }
    }

    private fun setupToolbarActions() {
        binding.btnNavBack.setOnClickListener {
            executeBackDecision(isToolbarButton = true)
        }

        binding.btnNavForward.setOnClickListener {
            if (controller.canGoForward()) {
                controller.goForward()
            }
        }

        binding.btnNavReload.setOnClickListener {
            if (isWebErrorOverlayVisible) {
                val target = lastRequestedUrl ?: currentFailedUrl ?: webViewClient.lastFailedUrl
                if (!target.isNullOrBlank()) {
                    retryFailedUrl(target)
                }
            } else if (isPageLoading || pendingErrorRetryRunnable != null) {
                cancelPendingErrorRetry()
                controller.webView?.stopLoading()
                setPageLoadingState(false)
            } else {
                errorRetryTracker.reset()
                controller.reload()
                showHudToast("Page reloaded")
            }
        }

        binding.btnNavHome.setOnClickListener {
            showHomeScreen()
        }

        binding.btnNavPointer.setOnClickListener {
            togglePointerMode()
        }

        binding.btnNavPhoneRemote.setOnClickListener {
            openPhoneRemoteDialog()
        }

        binding.btnNavMore.setOnClickListener {
            showBrowserMoreDropdown()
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
            cancelPendingTopUpCheck()
            handler.removeCallbacks(toolbarAutoHideRunnable)
            searchModalController.show(controller.webView?.url)
        }

        // Attach smooth focus pulse animations to visible toolbar buttons
        val toolbarButtons = listOf(
            binding.btnNavBack,
            binding.btnNavForward,
            binding.btnNavReload,
            binding.btnNavHome,
            binding.tvCurrentUrl,
            binding.btnNavBookmark,
            binding.btnNavPointer,
            binding.btnNavPhoneRemote,
            binding.btnNavMore
        )
        toolbarButtons.forEach { btn ->
            TvMotionHelper.attachToolbarFocusAnimation(btn)
        }
    }


    private fun handleQrLoginAction() {
        val currentUrl = controller.webView?.url ?: ""
        when {
            currentUrl.contains("youtube.com") -> {
                showHudToast("Loading YouTube TV (Scan QR Code on screen)")
                loadWebPage("https://www.youtube.com/tv")
            }
            currentUrl.contains("amazon.") || currentUrl.contains("primevideo.") -> {
                showHudToast("Loading Prime Video Sign-In")
                loadWebPage("https://www.primevideo.com/signin")
            }
            currentUrl.contains("hotstar.") -> {
                showHudToast("Loading Hotstar QR Sign-In")
                loadWebPage("https://www.hotstar.com/in/subscribe/sign-in")
            }
            currentUrl.contains("disney") -> {
                showHudToast("Loading Disney+ TV Code Sign-In")
                loadWebPage("https://www.disneyplus.com/begin")
            }
            currentUrl.contains("netflix") -> {
                showHudToast("Loading Netflix TV Code Sign-In")
                loadWebPage("https://www.netflix.com/tv8")
            }
            else -> {
                showEasyTvSignInDrawer(pushToBackStack = false)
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

    fun loadWebPage(url: String, fromUserNavigation: Boolean = false) {
        handler.removeCallbacks(idleParkRunnable)
        cancelPendingErrorRetry()
        errorRetryTracker.reset()
        currentFailedUrl = null
        val resolved = UrlHandler.stripTrackingParams(UrlHandler.resolveInput(url))
        lastRequestedUrl = resolved
        hideWebErrorOverlay()
        dev.veyra.tv.browser.engine.SpeculativeLoadManager.cancelPendingPrefetch()
        if (controller.webView == null) {
            val wv = controller.initializeWebView(webViewClient, webChromeClient)
            if (wv == null) {
                showHomeScreen()
                return
            }
        }
        controller.webView?.let { attachContinueWatchingBridge(it) }
        val targetHost = UrlHandler.extractHost(resolved)
        dev.veyra.tv.browser.engine.RedirectGuard.recordIntentionalLoad(resolved)
        val shieldLevel = BrowserPreferences.getShieldLevel(this)
        SecurityPolicy.syncShieldDocumentStartScript(
            controller.webView,
            ContentBlocker.isShieldActiveForUrl(resolved),
            shieldLevel
        )
        SecurityPolicy.syncThirdPartyCookiePolicy(controller.webView, shieldLevel)
        if (!isTvAppUrl(resolved)) {
            val domainDesktop = BrowserPreferences.getDomainDesktopMode(
                this, targetHost, BrowserPreferences.isDesktopMode(this)
            )
            controller.webView?.settings?.userAgentString =
                if (domainDesktop) SecurityPolicy.DESKTOP_USER_AGENT else null
        }
        val launchedFromHome = binding.homeContainer.visibility == View.VISIBLE || controller.needsFreshSession
        if (binding.homeContainer.visibility == View.VISIBLE && currentFocus != null) {
            lastFocusedHomeView = currentFocus
        }
        binding.homeContainer.animate().cancel()
        binding.homeContainer.visibility = View.GONE
        binding.homeBackdropContainer.visibility = View.GONE
        releaseStreamingRowLayer()
        binding.browserContainer.animate().cancel()
        binding.browserContainer.alpha = 1f
        binding.browserContainer.scaleX = 0.98f
        binding.browserContainer.scaleY = 0.98f
        binding.browserContainer.visibility = View.VISIBLE
        binding.browserContainer.animate()
            .scaleX(1.0f)
            .scaleY(1.0f)
            .setDuration(180L)
            .setInterpolator(android.view.animation.DecelerateInterpolator())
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
            if (fromUserNavigation && !launchedFromHome) {
                controller.markSessionUserGesture()
            }
            prepareWebViewForReveal()
            setPageLoadingState(true)
            controller.loadUrl(resolved, newSession = launchedFromHome)
        } else {
            if (launchedFromHome) {
                controller.startNewSession(resolved)
            }
            revealActiveWebView(reason = "alreadyLoaded", url = resolved)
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
                // Skip WebView UI snapshots (they capture site menus/overlays); rely on real og:image / YouTube artwork.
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
        binding.homeContainer.alpha = 1f
        binding.homeContainer.visibility = View.VISIBLE
        binding.homeBackdropContainer.visibility = View.VISIBLE
        showHomePage()
        cancelPendingTopUpCheck()
        deferredTvAppBackDown = false
        tvAppBackLongPressFired = false
        handler.removeCallbacks(revealWebViewFallbackRunnable)
        cancelPendingErrorRetry()
        currentFailedUrl = null
        lastRequestedUrl = null
        lastDpadModeHintHost = null
        hideWebErrorOverlay()
        controller.resetForHome()
        controller.onPause()
        controller.setRendererActive(false)
        pointerOverrideHost = null
        zapperController.cancel(showMessage = false)
        pointerController.setPointerMode(false)
        updateShieldStatusUI(ContentBlocker.isEnabled)
        updatePointerStatusUI(false)
        updateHeroCard()
        refreshBookmarksShelf()
        refreshContinueWatchingShelf()
        updateTabsPillLabel()
        if (!pointerController.isPointerModeActive) {
            val restoreTarget = lastFocusedHomeView?.takeIf { it.isShown && it.isFocusable } ?: defaultHomeFocusTarget()
            restoreTarget.requestFocus()
        }
        handler.removeCallbacks(idleParkRunnable)
        handler.postDelayed(idleParkRunnable, 75_000L)
    }

    private fun loadAlpha8HeroWatermark() {
        try {
            val opts = android.graphics.BitmapFactory.Options().apply {
                inScaled = false
                inPreferredConfig = android.graphics.Bitmap.Config.ALPHA_8
            }
            val decoded = android.graphics.BitmapFactory.decodeResource(resources, R.drawable.ic_hero_watermark, opts)
                ?: return
            val alpha8 = if (decoded.config == android.graphics.Bitmap.Config.ALPHA_8) {
                decoded
            } else {
                decoded.extractAlpha().also { decoded.recycle() }
            }
            val drawable = android.graphics.drawable.BitmapDrawable(resources, alpha8).apply {
                paint.color = 0xFFEAEAEA.toInt()
                paint.isFilterBitmap = true
            }
            binding.imgHeroWatermark.setImageDrawable(drawable)
        } catch (_: Throwable) {}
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
    }

    private fun cacheTabThumbnailIfNeeded(url: String) {
        if (BrowserPreferences.getTabs(this).none { it.url == url }) return
        if (HeroThumbnailCache.hasCached(this, url)) return
        val ytId = extractYouTubeVideoId(url)
        if (ytId != null) {
            HeroThumbnailCache.fetchAndCache(this, url, "https://i.ytimg.com/vi/$ytId/hqdefault.jpg")
        } else {
            extractAndCachePageThumbnail(url)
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
                HeroThumbnailCache.fetchAndCache(this, pageUrl, imgUrl)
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
            val targetPx = imgView.layoutParams?.width?.takeIf { it > 0 }
                ?: imgView.width.takeIf { it > 0 }
                ?: FaviconCache.defaultTargetPx(this)
            val favicon = FaviconCache.get(this, url, targetPx) { loaded ->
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

    private fun updateHeaderShieldIcon(enabled: Boolean) {
        binding.imgHeaderShieldStatus.setImageResource(
            if (enabled) R.drawable.ic_ref_shield else R.drawable.ic_ref_shield_off
        )
        binding.imgHeaderShieldStatus.alpha = if (enabled) 1.0f else SHIELD_INACTIVE_ALPHA
        binding.imgHeaderShieldStatus.contentDescription =
            if (enabled) "Ad Shield active — press OK to disable" else "Ad Shield inactive — press OK to enable"
    }

    private data class HeroTarget(
        val url: String,
        val title: String,
        val subtitle: String
    )

    private var activeHeroTarget: HeroTarget? = null
    private var heroSyncRunnable: Runnable? = null

    private fun updateHeroCard() {
        cancelPendingHeroSync()
        val lastUrl = BrowserPreferences.getLastVisitedUrl(this)
        val lastTitle = BrowserPreferences.getLastVisitedTitle(this)
        val rawTitle = if (lastTitle.isNotBlank()) lastTitle else "Ready to Stream"
        syncHeroContent(
            url = lastUrl,
            rawTitle = rawTitle,
            subtitle = "Last visited",
            dedupeByContent = false
        )
        updateHeaderShieldIcon(ContentBlocker.isEnabled)
        binding.chipHeroTime.visibility = View.GONE
        binding.barHeroProgress.visibility = View.GONE
        binding.tvHeroDescription.visibility = View.GONE

        // Option 1: Strict Obsidian & Chalk — keep clean architectural backdrop (no webpage screenshots).
        binding.imgHeroBackground.setImageDrawable(null)
        binding.imgHeroBackground.visibility = View.GONE
        binding.scrimHeroBackground.visibility = View.GONE
    }

    private fun syncHeroContent(
        url: String,
        rawTitle: String,
        subtitle: String,
        dedupeByContent: Boolean
    ) {
        val sanitizedTitle = UrlHandler.sanitizeTitle(rawTitle, fallback = "Ready to Stream")
        val nextTarget = HeroTarget(url = url, title = sanitizedTitle, subtitle = subtitle)
        if (dedupeByContent && activeHeroTarget == nextTarget) return
        activeHeroTarget = nextTarget

        val ott = OttPlatformRegistry.findByUrl(url)
        val platformName = ott?.displayName
            ?: UrlHandler.extractDomain(url).takeIf { it.isNotEmpty() }?.replaceFirstChar { it.uppercase() }
            ?: "StreamSurf"

        binding.tvHeroTitle.text = sanitizedTitle
        val sep = "  •  "
        val combinedMeta = android.text.SpannableStringBuilder(platformName).apply {
            val sepStart = length
            append(sep)
            setSpan(
                android.text.style.ForegroundColorSpan(ContextCompat.getColor(this@MainActivity, R.color.text_muted)),
                sepStart,
                length,
                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            if (subtitle.isNotBlank()) {
                val subStart = length
                append(subtitle)
                setSpan(
                    android.text.style.ForegroundColorSpan(ContextCompat.getColor(this@MainActivity, R.color.text_secondary)),
                    subStart,
                    length,
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
        }
        binding.tvHeroPlatform.text = combinedMeta
        binding.tvHeroSubtitle.text = subtitle
        applyOttOrFavicon(binding.imgHeroThumbnail, url, R.drawable.ic_ref_play)
    }

    private fun cancelPendingHeroSync() {
        heroSyncRunnable?.let { binding.cardHeroContinue.removeCallbacks(it) }
        heroSyncRunnable = null
    }

    private fun scheduleHeroSyncToItem(item: BrowserPreferences.ContinueWatchingItem) {
        cancelPendingHeroSync()
        val runnable = Runnable {
            heroSyncRunnable = null
            if (isFinishing || isDestroyed) return@Runnable
            val subtitle = if (item.durationSeconds > 0L) {
                val pct = ((item.progressSeconds.toFloat() / item.durationSeconds.toFloat()) * 100f)
                    .toInt()
                    .coerceIn(1, 99)
                "$pct% watched"
            } else {
                "Continue watching"
            }
            syncHeroContent(
                url = item.url,
                rawTitle = item.cleanedTitle.ifBlank { item.domain },
                subtitle = subtitle,
                dedupeByContent = true
            )
        }
        heroSyncRunnable = runnable
        binding.cardHeroContinue.postDelayed(runnable, HERO_SYNC_DELAY_MS)
    }

    private fun scheduleHeroRevertToRecent() {
        cancelPendingHeroSync()
        val runnable = Runnable {
            heroSyncRunnable = null
            if (isFinishing || isDestroyed) return@Runnable
            val cwContainer = binding.containerContinueWatching
            val anyCwFocused = (0 until cwContainer.childCount).any { idx ->
                cwContainer.getChildAt(idx).hasFocus()
            }
            val heroCtaFocused = binding.btnHeroResume.hasFocus() ||
                binding.btnHeroNewTab.hasFocus() ||
                binding.cardHeroContinue.hasFocus()
            if (!anyCwFocused && !heroCtaFocused) {
                resetContinueWatchingRowAlpha(cwContainer)
                val lastUrl = BrowserPreferences.getLastVisitedUrl(this)
                val lastTitle = BrowserPreferences.getLastVisitedTitle(this)
                syncHeroContent(
                    url = lastUrl,
                    rawTitle = if (lastTitle.isNotBlank()) lastTitle else "Ready to Stream",
                    subtitle = "Last visited",
                    dedupeByContent = true
                )
            }
        }
        heroSyncRunnable = runnable
        binding.cardHeroContinue.postDelayed(runnable, HERO_SYNC_DELAY_MS)
    }

    private var zoomOverlayRunnable: Runnable? = null

    private fun showZoomOverlay(percent: Int) {
        showHudToast("Zoom: $percent%")
    }

    private fun showHudToast(message: String) {
        binding.btnHudToastAction.visibility = View.GONE
        binding.btnHudToastAction.setOnClickListener(null)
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
        binding.zoomToastOverlay.postDelayed(runnable, 1400)
    }

    private fun showActionHudPill(
        message: String,
        actionLabel: String,
        durationMs: Long = 5_000L,
        onAction: () -> Unit
    ) {
        binding.tvZoomToastText.text = message
        binding.btnHudToastAction.text = actionLabel
        binding.btnHudToastAction.visibility = View.VISIBLE
        binding.btnHudToastAction.setOnClickListener {
            zoomOverlayRunnable?.let { binding.zoomToastOverlay.removeCallbacks(it) }
            binding.zoomToastOverlay.visibility = View.GONE
            binding.btnHudToastAction.visibility = View.GONE
            onAction()
        }
        binding.zoomToastOverlay.visibility = View.VISIBLE
        binding.zoomToastOverlay.alpha = 1f
        binding.zoomToastOverlay.bringToFront()

        zoomOverlayRunnable?.let { binding.zoomToastOverlay.removeCallbacks(it) }
        val runnable = Runnable {
            binding.zoomToastOverlay.animate()
                .alpha(0f)
                .setDuration(250)
                .withEndAction {
                    binding.zoomToastOverlay.visibility = View.GONE
                    binding.btnHudToastAction.visibility = View.GONE
                }
                .start()
        }
        zoomOverlayRunnable = runnable
        binding.zoomToastOverlay.postDelayed(runnable, durationMs)
    }

    private fun pushClosedTab(url: String, title: String) {
        if (url.isBlank() || url == "about:blank") return
        if (closedTabsRing.size >= 3) {
            closedTabsRing.removeFirst()
        }
        closedTabsRing.addLast(ClosedTabEntry(url = url, title = title.ifBlank { UrlHandler.extractDisplayHost(url) }, closedAtMs = System.currentTimeMillis()))
    }

    private fun reopenLastClosedTab(): TabSession? {
        val entry = if (closedTabsRing.isNotEmpty()) closedTabsRing.removeLast() else return null
        val restored = BrowserPreferences.addTab(this, entry.url, entry.title)
        if (isTabsPageVisible()) {
            renderTabsPage()
        }
        loadWebPage(restored.url)
        return restored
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
                "playing" -> {
                    remoteVideoPlaying = true
                    updateKeepScreenOn()
                    showHudToast("▶ Playing")
                }
                "paused" -> {
                    remoteVideoPlaying = false
                    updateKeepScreenOn()
                    showHudToast("⏸ Paused")
                }
            }
        }
    }

    private fun performZoomIn(): Boolean {
        if (binding.browserContainer.visibility == View.VISIBLE) {
            val newZoom = controller.zoomIn()
            showZoomOverlay(newZoom)
            return true
        }
        return false
    }

    private fun performZoomOut(): Boolean {
        if (binding.browserContainer.visibility == View.VISIBLE) {
            val newZoom = controller.zoomOut()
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
        binding.btnNavBack.alpha = if (controller.canGoBackInSession()) 1.0f else 0.5f
        val canForward = controller.canGoForward()
        binding.btnNavForward.visibility = if (canForward) View.VISIBLE else View.GONE
        binding.btnNavForward.alpha = if (canForward) 1.0f else 0.5f
    }

    private fun executeBackDecision(isLongPress: Boolean = false, isToolbarButton: Boolean = false) {
        val currentBrowserUrl = controller.webView?.url ?: ""
        val inTvApp = binding.browserContainer.visibility == View.VISIBLE && isTvAppUrl(currentBrowserUrl)
        val decision = controller.decideBack(
            isOverlayOpen = false,
            isToolbarVisible = if (isToolbarButton) false else isNavToolbarVisible,
            isFullscreen = webChromeClient.isFullscreen,
            isErrorOverlayVisible = isWebErrorOverlayVisible,
            isInTvApp = inTvApp,
            isLongPress = isLongPress
        )
        when (decision) {
            dev.veyra.tv.browser.engine.BackDecision.DismissOverlay -> Unit
            dev.veyra.tv.browser.engine.BackDecision.HideToolbar -> {
                hideNavToolbar()
                if (isWebErrorOverlayVisible) {
                    btnWebErrorRetryView?.requestFocus()
                } else {
                    controller.webView?.requestFocus()
                }
            }
            dev.veyra.tv.browser.engine.BackDecision.ExitFullscreen -> {
                webChromeClient.onHideCustomView()
            }
            dev.veyra.tv.browser.engine.BackDecision.ShowToolbar -> {
                showNavToolbar()
                binding.btnNavHome.requestFocus()
            }
            dev.veyra.tv.browser.engine.BackDecision.DelegateToWebViewBackOrExit -> {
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
            is dev.veyra.tv.browser.engine.BackDecision.GoBackTo -> {
                if (!controller.navigateBackToIndex(decision.targetIndex)) {
                    showHomeScreen()
                }
            }
            dev.veyra.tv.browser.engine.BackDecision.ExitToHome -> {
                showHomeScreen()
            }
        }
    }

    private fun isDescendantOf(child: View, ancestor: ViewGroup): Boolean {
        var cur: android.view.ViewParent? = child.parent
        while (cur != null) {
            if (cur === ancestor) return true
            cur = cur.parent
        }
        return false
    }


    private fun handleMainFrameWebError(errorCode: Int, description: String?, failingUrl: String) {
        if (isFinishing || isDestroyed) return
        val targetUrl = failingUrl
            .takeIf { it.isNotBlank() && !dev.veyra.tv.browser.engine.WebErrorRecovery.isErrorPageUrl(it) }
            ?: controller.currentUrl?.takeUnless { dev.veyra.tv.browser.engine.WebErrorRecovery.isErrorPageUrl(it) }
            ?: currentFailedUrl
        val isOnline = networkMonitor.isCurrentlyOnline()
        isDeviceOnline = isOnline

        when (val decision = errorRetryTracker.nextAction(errorCode, description, targetUrl, isOnline)) {
            dev.veyra.tv.browser.engine.WebErrorDecision.Ignore -> return
            is dev.veyra.tv.browser.engine.WebErrorDecision.ScheduleAutoRetry -> {
                currentFailedUrl = targetUrl
                hideWebErrorOverlay()
                handler.removeCallbacks(revealWebViewFallbackRunnable)
                controller.webView?.let { wv ->
                    wv.animate().cancel()
                    wv.alpha = 0f
                }
                binding.pageProgressBar.animate().cancel()
                binding.pageProgressBar.isIndeterminate = true
                binding.pageProgressBar.alpha = 1f
                binding.pageProgressBar.visibility = View.VISIBLE
                setPageLoadingState(true)

                cancelPendingErrorRetry()
                val retryTask = Runnable {
                    pendingErrorRetryRunnable = null
                    if (isFinishing || isDestroyed || binding.browserContainer.visibility != View.VISIBLE) {
                        return@Runnable
                    }
                    val retryUrl = lastRequestedUrl ?: currentFailedUrl ?: return@Runnable
                    if (!networkMonitor.isCurrentlyOnline()) {
                        isDeviceOnline = false
                        showWebErrorOverlay(
                            dev.veyra.tv.browser.engine.WebErrorRecovery.resolveCopy(
                                errorCode = dev.veyra.tv.browser.engine.WebErrorRecovery.ERROR_CONNECT,
                                description = "ERR_INTERNET_DISCONNECTED",
                                failedUrl = retryUrl,
                                isOnline = false
                            )
                        )
                        return@Runnable
                    }
                    dev.veyra.tv.browser.engine.RedirectGuard.recordIntentionalLoad(retryUrl)
                    prepareWebViewForReveal()
                    setPageLoadingState(true)
                    controller.loadUrl(retryUrl)
                }
                pendingErrorRetryRunnable = retryTask
                android.util.Log.i(
                    "VeyraNav",
                    "Auto-retry ${decision.attemptNumber}/${dev.veyra.tv.browser.engine.WebErrorRecovery.RETRY_DELAYS_MS.size} in ${decision.delayMs}ms for host=${UrlHandler.extractHostForLog(lastRequestedUrl ?: targetUrl)}"
                )
                handler.postDelayed(retryTask, decision.delayMs)
            }
            is dev.veyra.tv.browser.engine.WebErrorDecision.ShowOverlay -> {
                currentFailedUrl = targetUrl
                showWebErrorOverlay(decision.copy)
            }
        }
    }

    private fun ensureWebErrorOverlayInflated(): View {
        webErrorOverlayView?.let { return it }
        val inflated = binding.stubWebErrorOverlay.inflate()
        webErrorOverlayView = inflated
        tvWebErrorTitleView = inflated.findViewById(R.id.tvWebErrorTitle)
        tvWebErrorSubtitleView = inflated.findViewById(R.id.tvWebErrorSubtitle)
        tvWebErrorDetailView = inflated.findViewById(R.id.tvWebErrorDetail)
        btnWebErrorRetryView = inflated.findViewById(R.id.btnWebErrorRetry)
        btnWebErrorHomeView = inflated.findViewById(R.id.btnWebErrorHome)
        btnWebErrorShieldActionView = inflated.findViewById(R.id.btnWebErrorShieldAction)

        btnWebErrorRetryView?.let { btn ->
            TvMotionHelper.attachTvFocusAnimation(btn, scaleFactor = 1.05f)
            btn.setOnClickListener {
                retryFailedUrl(lastRequestedUrl ?: currentFailedUrl ?: webViewClient.lastFailedUrl)
            }
        }
        btnWebErrorHomeView?.let { btn ->
            TvMotionHelper.attachTvFocusAnimation(btn, scaleFactor = 1.05f)
            btn.setOnClickListener {
                showHomeScreen()
            }
        }
        btnWebErrorShieldActionView?.let { btn ->
            TvMotionHelper.attachTvFocusAnimation(btn, scaleFactor = 1.05f)
            btn.setOnClickListener {
                val originUrl = lastRequestedUrl ?: currentFailedUrl ?: webViewClient.lastFailedUrl
                val siteDomain = dev.veyra.tv.browser.navigation.UrlHandler.extractRegistrableDomain(originUrl)
                showBlockedDomainsInspector(siteDomain, pushToBackStack = false)
            }
        }
        return inflated
    }

    private fun showWebErrorOverlay(copy: dev.veyra.tv.browser.engine.WebErrorCopy) {
        cancelPendingErrorRetry()
        handler.removeCallbacks(revealWebViewFallbackRunnable)
        setPageLoadingState(false)
        binding.pageProgressBar.animate().cancel()
        binding.pageProgressBar.visibility = View.GONE
        controller.webView?.let { wv ->
            wv.animate().cancel()
            wv.alpha = 0f
        }

        val overlay = ensureWebErrorOverlayInflated()
        tvWebErrorTitleView?.text = copy.title
        tvWebErrorSubtitleView?.text = copy.subtitle
        if (!copy.detail.isNullOrBlank()) {
            tvWebErrorDetailView?.text = copy.detail
            tvWebErrorDetailView?.visibility = View.VISIBLE
        } else {
            tvWebErrorDetailView?.visibility = View.GONE
        }

        val blockedCount = ContentBlocker.getPageBlockedCount()
        val showShieldEscape = blockedCount > 0 && copy.title != "No Internet Connection"
        btnWebErrorShieldActionView?.let { btn ->
            if (showShieldEscape) {
                btn.text = "Blocked Hosts ($blockedCount)"
                btn.visibility = View.VISIBLE
                btnWebErrorHomeView?.nextFocusRightId = R.id.btnWebErrorShieldAction
            } else {
                btn.visibility = View.GONE
                btnWebErrorHomeView?.nextFocusRightId = View.NO_ID
            }
        }

        isWebErrorOverlayVisible = true
        pointerController.setPointerMode(false)
        updatePointerStatusUI(false)
        overlay.visibility = View.VISIBLE
        overlay.bringToFront()
        binding.navToolbar.bringToFront()
        binding.pageProgressBar.bringToFront()
        btnWebErrorRetryView?.post {
            if (isWebErrorOverlayVisible && !isFinishing && !isDestroyed) {
                btnWebErrorRetryView?.requestFocus()
            }
        }
    }

    private fun hideWebErrorOverlay() {
        isWebErrorOverlayVisible = false
        webErrorOverlayView?.visibility = View.GONE
    }

    private fun cancelPendingErrorRetry() {
        pendingErrorRetryRunnable?.let { handler.removeCallbacks(it) }
        pendingErrorRetryRunnable = null
    }

    private fun retryFailedUrl(url: String?, toastMessage: String? = null) {
        val target = url
            ?.takeIf { it.isNotBlank() && !dev.veyra.tv.browser.engine.WebErrorRecovery.isErrorPageUrl(it) }
            ?: return
        android.util.Log.i("VeyraNav", "Manual Retry clicked -> loading host=${UrlHandler.extractHostForLog(target)}")
        cancelPendingErrorRetry()
        errorRetryTracker.reset()
        hideWebErrorOverlay()
        currentFailedUrl = null
        webViewClient.errorInCurrentLoad = false
        webViewClient.hasNetworkError = false
        webViewClient.lastFailedUrl = null
        if (controller.webView == null) {
            loadWebPage(target)
        } else {
            dev.veyra.tv.browser.engine.RedirectGuard.recordIntentionalLoad(target)
            controller.setRendererActive(true)
            controller.onResume()
            prepareWebViewForReveal()
            setPageLoadingState(true)
            try { controller.webView?.stopLoading() } catch (_: Exception) {}
            controller.loadUrl(target)
        }
        if (!toastMessage.isNullOrBlank()) {
            showHudToast(toastMessage)
        }
    }

    private fun handleNetworkStateChanged(isOnline: Boolean) {
        if (isFinishing || isDestroyed) return
        isDeviceOnline = isOnline
        showNetworkStatusBanner(isOnline)
        if (!isOnline) {
            if (pendingErrorRetryRunnable != null && !currentFailedUrl.isNullOrBlank()) {
                cancelPendingErrorRetry()
                showWebErrorOverlay(
                    dev.veyra.tv.browser.engine.WebErrorRecovery.resolveCopy(
                        errorCode = dev.veyra.tv.browser.engine.WebErrorRecovery.ERROR_CONNECT,
                        description = "ERR_INTERNET_DISCONNECTED",
                        failedUrl = currentFailedUrl,
                        isOnline = false
                    )
                )
            }
            networkMonitor.scheduleOneShotOnlineRetry {
                dev.veyra.tv.browser.filter.FilterListUpdater.retryIfPending(applicationContext) {
                    (ContentBlocker.engine as? dev.veyra.tv.browser.filter.FilterListAdBlockingEngine)
                        ?.reloadRulesAsync(applicationContext)
                }
            }
            return
        }

        // One-shot retry for any cold-boot DNS/fetch failure in FilterListUpdater
        dev.veyra.tv.browser.filter.FilterListUpdater.retryIfPending(applicationContext) {
            (ContentBlocker.engine as? dev.veyra.tv.browser.filter.FilterListAdBlockingEngine)
                ?.reloadRulesAsync(applicationContext)
        }

        if (BrowserPreferences.isRemoteEnabled(this) && lanRemoteServer?.isActuallyRunning() != true) {
            startLanRemoteServer(showDialog = false, rotateToken = false)
        }

        if (binding.browserContainer.visibility == View.VISIBLE) {
            val failedUrl = lastRequestedUrl ?: currentFailedUrl ?: webViewClient.lastFailedUrl
            if ((isWebErrorOverlayVisible || webViewClient.hasNetworkError) && !failedUrl.isNullOrBlank()) {
                retryFailedUrl(
                    failedUrl,
                    toastMessage = getString(R.string.error_back_online_retrying)
                )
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
                    updateDpadFocusGraph()
                }
            }
        }
    }

    private fun showNetworkStatusBanner(isOnline: Boolean) {
        val banner = binding.tvNetworkStatusBanner
        val density = resources.displayMetrics.density
        networkBannerAutoHideRunnable?.let { banner.removeCallbacks(it) }

        val bgColor = ContextCompat.getColor(this, R.color.bg_surface_2)
        val accentColor = ContextCompat.getColor(
            this,
            if (isOnline) R.color.semantic_live else R.color.semantic_warn
        )
        banner.background = GradientDrawable().apply {
            setColor(bgColor)
            cornerRadius = 0f
            setStroke((1 * density).toInt().coerceAtLeast(1), accentColor)
        }
        binding.dotNetworkStatus.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 0f
            setColor(accentColor)
        }
        binding.tvNetworkStatusText.text = if (isOnline) {
            "Back online • Reconnecting"
        } else {
            "Offline • Waiting for connection"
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
        sideDrawerController.showSslWarning(url, error.primaryError) {
            showHomeScreen()
        }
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
    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        if (ev.actionMasked == android.view.MotionEvent.ACTION_DOWN &&
            binding.browserContainer.visibility == View.VISIBLE &&
            !isNavToolbarVisible &&
            (!::sideDrawerController.isInitialized || !sideDrawerController.isOpen) &&
            (!::searchModalController.isInitialized || !searchModalController.isOpen)
        ) {
            controller.markSessionInputGesture()
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun dispatchKeyEvent(rawEvent: KeyEvent): Boolean {
        val event = TvKeyTranslator.translate(rawEvent)
        val isEditingText = currentFocus is android.widget.EditText

        activeRemoteDialog?.let { overlay ->
            if (overlay.isShowing && overlay.handleKeyEvent(event)) {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    consumedActionDownKey = event.keyCode
                } else if (event.action == KeyEvent.ACTION_UP && consumedActionDownKey == event.keyCode) {
                    consumedActionDownKey = KeyEvent.KEYCODE_UNKNOWN
                }
                return true
            }
        }

        if (::sideDrawerController.isInitialized && sideDrawerController.isOpen) {
            if (sideDrawerController.handleKeyEvent(event)) {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    consumedActionDownKey = event.keyCode
                } else if (event.action == KeyEvent.ACTION_UP && consumedActionDownKey == event.keyCode) {
                    consumedActionDownKey = KeyEvent.KEYCODE_UNKNOWN
                }
                return true
            }
        }

        if (::searchModalController.isInitialized && searchModalController.isOpen) {
            if (searchModalController.handleKeyEvent(event)) {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    consumedActionDownKey = event.keyCode
                } else if (event.action == KeyEvent.ACTION_UP && consumedActionDownKey == event.keyCode) {
                    consumedActionDownKey = KeyEvent.KEYCODE_UNKNOWN
                }
                return true
            }
        }

        if (isWebErrorOverlayVisible &&
            (event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER ||
                event.keyCode == KeyEvent.KEYCODE_ENTER ||
                event.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER)
        ) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                dev.veyra.tv.browser.engine.RedirectGuard.recordUserGesture()
            }
            return super.dispatchKeyEvent(event)
        }

        // Quick Remote Toggle: Hold OK/Enter (~600ms) toggles Virtual Pointer Mode both ON and OFF
        if (event.action == KeyEvent.ACTION_DOWN && !isEditingText && !isWebErrorOverlayVisible &&
            binding.browserContainer.visibility == View.VISIBLE && event.repeatCount == 12 &&
            (event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || event.keyCode == KeyEvent.KEYCODE_ENTER)) {
            togglePointerMode()
            consumedActionDownKey = event.keyCode
            return true
        }

        if (event.action == KeyEvent.ACTION_DOWN &&
            (event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER ||
                event.keyCode == KeyEvent.KEYCODE_ENTER ||
                event.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER ||
                event.keyCode == KeyEvent.KEYCODE_BUTTON_A)
        ) {
            dev.veyra.tv.browser.engine.RedirectGuard.recordUserGesture()
            if (binding.browserContainer.visibility == View.VISIBLE && !isNavToolbarVisible) {
                controller.markSessionInputGesture()
            }
        }

        if (event.action == KeyEvent.ACTION_DOWN && event.keyCode != KeyEvent.KEYCODE_DPAD_UP) {
            cancelPendingTopUpCheck()
        }

        if (zapperController.isActive && !isEditingText && !isWebErrorOverlayVisible) {
            if (zapperController.handleKeyEvent(event)) {
                return true
            }
        }

        if (pointerController.isPointerModeActive && !isEditingText && !isWebErrorOverlayVisible && !isNavToolbarVisible) {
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
                KeyEvent.KEYCODE_DPAD_UP -> {
                    if (binding.browserContainer.visibility == View.VISIBLE &&
                        !webChromeClient.isFullscreen &&
                        !isNavToolbarVisible &&
                        !pointerController.isPointerModeActive &&
                        !sideDrawerController.isOpen &&
                        !isEditingText &&
                        !isWebErrorOverlayVisible &&
                        (event.isLongPress || event.repeatCount == 12) &&
                        (isWebViewAtTop() || inTvApp)
                    ) {
                        cancelPendingTopUpCheck()
                        showNavToolbar()
                        binding.btnNavHome.requestFocus()
                        consumedActionDownKey = KeyEvent.KEYCODE_DPAD_UP
                        return true
                    }
                }
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (binding.browserContainer.visibility == View.VISIBLE && !sideDrawerController.isOpen && isNavToolbarVisible) {
                        hideNavToolbar()
                        consumedActionDownKey = KeyEvent.KEYCODE_DPAD_DOWN
                        return true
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
                    if (isHistoryPageVisible() || isTabsPageVisible()) {
                        val restoreTarget = if (isHistoryPageVisible()) historyOpenerView else tabsOpenerView
                        consumedActionDownKey = KeyEvent.KEYCODE_BACK
                        showHomePage(restoreFocusTarget = restoreTarget)
                        return true
                    }
                    if (binding.browserContainer.visibility == View.VISIBLE) {
                        if (inTvApp && !isNavToolbarVisible) {
                            if (event.repeatCount == 0 && !event.isLongPress) {
                                deferredTvAppBackDown = true
                                tvAppBackLongPressFired = false
                            } else if ((event.repeatCount == 0 || !tvAppBackLongPressFired) &&
                                (event.isLongPress || event.repeatCount == 12)
                            ) {
                                tvAppBackLongPressFired = true
                                deferredTvAppBackDown = false
                                consumedActionDownKey = KeyEvent.KEYCODE_BACK
                                executeBackDecision(isLongPress = true)
                            }
                            return true
                        }
                        if (event.repeatCount > 0 && tvAppBackLongPressFired) {
                            return true
                        }
                        if (event.repeatCount == 0 || isNavToolbarVisible || (webChromeClient.isFullscreen && !inTvApp)) {
                            executeBackDecision(isLongPress = false)
                        }
                        return true
                    }
                    if (webChromeClient.isFullscreen && !inTvApp) {
                        webChromeClient.onHideCustomView()
                        return true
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
                if (event.keyCode == KeyEvent.KEYCODE_BACK) {
                    deferredTvAppBackDown = false
                    tvAppBackLongPressFired = false
                }
                return true
            }
            if (event.keyCode == KeyEvent.KEYCODE_BACK) {
                if (deferredTvAppBackDown) {
                    val wasLongPress = tvAppBackLongPressFired
                    deferredTvAppBackDown = false
                    tvAppBackLongPressFired = false
                    if (!wasLongPress && !event.isCanceled && binding.browserContainer.visibility == View.VISIBLE) {
                        executeBackDecision(isLongPress = false)
                    }
                    return true
                }
                if (binding.browserContainer.visibility == View.VISIBLE || webChromeClient.isFullscreen) {
                    return true
                }
                if (binding.homeContainer.visibility == View.VISIBLE && binding.homeContainer.scrollY > 0) {
                    binding.homeContainer.smoothScrollTo(0, 0)
                    val activePill = when (activeNavTabIndex) {
                        3 -> binding.btnNavPillHistory
                        4 -> binding.btnNavPillTabs
                        else -> binding.btnNavPillHome
                    }
                    activePill.requestFocus()
                    return true
                }
            }
        }
        val isDpadTopUpCandidate =
            event.action == KeyEvent.ACTION_DOWN &&
                event.repeatCount == 0 &&
                event.keyCode == KeyEvent.KEYCODE_DPAD_UP &&
                binding.browserContainer.visibility == View.VISIBLE &&
                !webChromeClient.isFullscreen &&
                !inTvApp &&
                !isNavToolbarVisible &&
                !binding.navToolbar.hasFocus() &&
                !pointerController.isPointerModeActive &&
                !isEditingText &&
                !isWebErrorOverlayVisible
        val upPressElapsedMs = if (isDpadTopUpCandidate) SystemClock.elapsedRealtime() else 0L
        val handled = super.dispatchKeyEvent(event)
        if (!handled &&
            event.action == KeyEvent.ACTION_DOWN &&
            event.keyCode == KeyEvent.KEYCODE_DPAD_UP &&
            binding.browserContainer.visibility == View.VISIBLE &&
            !webChromeClient.isFullscreen &&
            !inTvApp &&
            !binding.navToolbar.hasFocus()
        ) {
            cancelPendingTopUpCheck()
            if (!isNavToolbarVisible) {
                showNavToolbar()
            }
            binding.btnNavHome.requestFocus()
            consumedActionDownKey = KeyEvent.KEYCODE_DPAD_UP
            return true
        }
        if (handled && isDpadTopUpCandidate && isWebViewAtTop()) {
            scheduleTopUpToolbarCheck(upPressElapsedMs)
        }
        return handled
    }

    private fun updateKeepScreenOn() {
        val shouldKeepOn = webChromeClient.isFullscreen || remoteVideoPlaying
        if (shouldKeepOn) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    override fun onStart() {
        super.onStart()
        networkMonitor.start()
        controller.webView?.resumeTimers()
        if (binding.browserContainer.visibility == View.VISIBLE) {
            controller.onResume()
        }
        if (BrowserPreferences.isRemoteEnabled(this) && lanRemoteServer?.isActuallyRunning() != true) {
            if (LanRemoteServer.resolveLanIpv4() != null) {
                startLanRemoteServer(showDialog = false, rotateToken = false)
            } else {
                updateRemoteIndicator(false)
            }
        } else {
            updateRemoteIndicator(lanRemoteServer?.isActuallyRunning() == true)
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
                showHudToast("Page stopped responding due to system memory or decoder limits.")
            }
        } else if (binding.browserContainer.visibility == View.VISIBLE) {
            controller.setRendererActive(true)
            controller.onResume()
        } else if (binding.homeContainer.visibility == View.VISIBLE) {
            restoreStreamingRowLayerIfUnfocused()
            refreshContinueWatchingShelf()
        }
    }

    override fun onPause() {
        super.onPause()
        isActivityResumed = false
        cancelPendingErrorRetry()
        cancelPendingTopUpCheck()
        deferredTvAppBackDown = false
        tvAppBackLongPressFired = false
        cancelPendingStreamingLayerRestore()
        cancelMenuAutoClose()
        handler.removeCallbacks(toolbarAutoHideRunnable)
        heroSyncRunnable?.let { binding.cardHeroContinue.removeCallbacks(it) }
        heroSyncRunnable = null
        val cwContainer = binding.containerContinueWatching
        for (i in 0 until cwContainer.childCount) {
            cwContainer.getChildAt(i).animate().cancel()
        }
        if (::pointerController.isInitialized) {
            pointerController.cancelTopEdgeDwell()
        }
        dev.veyra.tv.browser.engine.SpeculativeLoadManager.cancelPendingPrefetch()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        controller.webView?.evaluateJavascript("window.__veyraFlushContinueWatching && window.__veyraFlushContinueWatching();", null)
        controller.onPause()
        controller.setRendererActive(false)
    }

    override fun onStop() {
        super.onStop()
        releaseStreamingRowLayer()
        if (!playerLaunchInFlight) {
            stopLanRemoteServer(clearPersistence = false, restoreFocus = false)
        }
        networkMonitor.stop()
        abandonPlaybackAudioFocus()
        controller.setRendererActive(false)
        controller.webView?.onPause()
        controller.webView?.pauseTimers()
        if (controller.webView != null) {
            SecurityPolicy.flushCookies()
        }
        BrowserPreferences.flushPendingWrites(300L)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        when {
            level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> {
                releaseStreamingRowLayer()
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
        stopLanRemoteServer(clearPersistence = false, restoreFocus = false)
        cancelPendingErrorRetry()
        cancelPendingTopUpCheck()
        deferredTvAppBackDown = false
        tvAppBackLongPressFired = false
        cancelPendingStreamingLayerRestore()
        cancelMenuAutoClose()
        handler.removeCallbacks(toolbarAutoHideRunnable)
        if (::pointerController.isInitialized) {
            pointerController.cancelTopEdgeDwell()
        }
        dev.veyra.tv.browser.engine.SpeculativeLoadManager.cancelPendingPrefetch()
        networkMonitor.stop()
        networkBannerAutoHideRunnable?.let { binding.tvNetworkStatusBanner.removeCallbacks(it) }
        networkBannerAutoHideRunnable = null
        handler.removeCallbacksAndMessages(null)
        zoomOverlayRunnable?.let { binding.zoomToastOverlay.removeCallbacks(it) }
        zoomOverlayRunnable = null
        zapperController.destroy()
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

    private fun formatVolumeBadge(): String {
        val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return "Audio"
        val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        return "${(cur * 100) / max}%"
    }

    private fun showBrowserMoreDropdown() {
        val currentUrl = controller.webView?.url ?: ""
        val host = UrlHandler.extractHost(currentUrl)
        val tabCount = BrowserPreferences.getTabs(this).size
        val cacheSize = CacheManager.formatSize(CacheManager.measureTotalCacheBytes(this))
        val siteDomain = UrlHandler.extractRegistrableDomain(currentUrl)
        val isYouTubeTv = currentUrl.contains("youtube.com/tv", ignoreCase = true)
        val customRuleCount = if (!isYouTubeTv && siteDomain.isNotBlank()) {
            BrowserPreferences.getCustomCosmeticRules(this, siteDomain).size
        } else {
            0
        }

        val items = mutableListOf<TvSideDrawerController.DrawerItem>(
                TvSideDrawerController.DrawerItem.Action(
                    iconRes = R.drawable.ic_nav_tabs,
                    title = "Open Tabs",
                    badge = tabCount.toString(),
                    badgeActive = tabCount > 1
                ) {
                    showHomeScreen()
                    showTabsPage()
                },
                TvSideDrawerController.DrawerItem.Action(
                    iconRes = R.drawable.ic_ref_shield,
                    title = if (siteDomain.isNotBlank()) "Shield ($siteDomain)" else "Ad & Tracker Shield",
                    badge = if (ContentBlocker.isShieldActiveForUrl(currentUrl)) "ON" else "OFF",
                    badgeActive = ContentBlocker.isShieldActiveForUrl(currentUrl),
                    dismissOnClick = false
                ) { handle ->
                    if (siteDomain.isBlank() || !ContentBlocker.isEnabled) {
                        toggleShield()
                        val active = ContentBlocker.isShieldActiveForUrl(currentUrl)
                        handle.updateBadge(if (active) "ON" else "OFF", active)
                    } else {
                        val currentlyEnabled = BrowserPreferences.isSiteShieldEnabled(this, siteDomain)
                        val nextEnabled = !currentlyEnabled
                        BrowserPreferences.setSiteShieldEnabled(this, siteDomain, nextEnabled)
                        if (nextEnabled) {
                            ContentBlocker.removeAllowlistedHost(siteDomain, this)
                        } else {
                            ContentBlocker.allowlistHost(siteDomain)
                        }
                        val shieldLevel = BrowserPreferences.getShieldLevel(this)
                        SecurityPolicy.syncShieldDocumentStartScript(controller.webView, nextEnabled, shieldLevel)
                        handle.updateBadge(if (nextEnabled) "ON" else "OFF", nextEnabled)
                        showHudToast(
                            if (nextEnabled) "Shield ON for $siteDomain" else "Shield OFF for $siteDomain"
                        )
                        controller.reload()
                    }
                },
                TvSideDrawerController.DrawerItem.Action(
                    iconRes = R.drawable.ic_ref_shield,
                    title = "Shield Level",
                    badge = if (BrowserPreferences.getShieldLevel(this) == BrowserPreferences.ShieldLevel.AGGRESSIVE) "Aggressive" else "Standard",
                    badgeActive = BrowserPreferences.getShieldLevel(this) == BrowserPreferences.ShieldLevel.AGGRESSIVE,
                    dismissOnClick = false
                ) { handle ->
                    val nextLevel = if (BrowserPreferences.getShieldLevel(this) == BrowserPreferences.ShieldLevel.AGGRESSIVE) {
                        BrowserPreferences.ShieldLevel.STANDARD
                    } else {
                        BrowserPreferences.ShieldLevel.AGGRESSIVE
                    }
                    BrowserPreferences.setShieldLevel(this, nextLevel)
                    SecurityPolicy.syncThirdPartyCookiePolicy(controller.webView, nextLevel)
                    SecurityPolicy.syncShieldDocumentStartScript(
                        controller.webView,
                        ContentBlocker.isShieldActiveForUrl(currentUrl),
                        nextLevel
                    )
                    val isAgg = nextLevel == BrowserPreferences.ShieldLevel.AGGRESSIVE
                    handle.updateBadge(if (isAgg) "Aggressive" else "Standard", isAgg)
                    showHudToast(
                        if (isAgg) "Shield Level: Aggressive (3P cookies blocked)" else "Shield Level: Standard"
                    )
                    controller.reload()
                },
                TvSideDrawerController.DrawerItem.Action(
                    iconRes = R.drawable.ic_ref_shield,
                    title = "Blocked on this site",
                    badge = ContentBlocker.getPageBlockedCount().toString(),
                    badgeActive = ContentBlocker.getPageBlockedCount() > 0,
                    dismissOnClick = false
                ) {
                    showBlockedDomainsInspector(siteDomain, pushToBackStack = true)
                }
        )

        if (!isYouTubeTv && ContentBlocker.isShieldActiveForUrl(currentUrl) && siteDomain.isNotBlank()) {
            items.add(
                TvSideDrawerController.DrawerItem.Action(
                    iconRes = R.drawable.ic_ref_pointer,
                    title = "Hide Element"
                ) {
                    zapperController.start(controller.webView, siteDomain)
                }
            )
        }
        if (!isYouTubeTv && customRuleCount > 0 && siteDomain.isNotBlank()) {
            items.add(
                TvSideDrawerController.DrawerItem.Action(
                    iconRes = R.drawable.ic_clear,
                    title = "Reset Hidden Elements",
                    badge = customRuleCount.toString(),
                    isDestructive = true
                ) {
                    BrowserPreferences.clearCustomCosmeticRules(this, siteDomain)
                    (ContentBlocker.engine as? dev.veyra.tv.browser.filter.FilterListAdBlockingEngine)
                        ?.clearCustomCosmeticStyle(controller.webView)
                    showHudToast("Restored hidden elements for $siteDomain")
                }
            )
        }

        if (host.isNotBlank()) {
            val siteMem = BrowserPreferences.getSiteMemory(this, currentUrl)
            val effectiveMode = siteMem?.inputMode ?: currentInputMode
            fun formatModeLabel(m: BrowserPreferences.SiteInputMode): String = when (m) {
                BrowserPreferences.SiteInputMode.DPAD -> "D-Pad"
                BrowserPreferences.SiteInputMode.POINTER -> "Pointer"
            }
            items.add(
                TvSideDrawerController.DrawerItem.Action(
                    iconRes = R.drawable.ic_ref_pointer,
                    title = "Input Mode",
                    badge = formatModeLabel(effectiveMode),
                    badgeActive = effectiveMode != BrowserPreferences.SiteInputMode.DPAD,
                    dismissOnClick = false
                ) { handle ->
                    val nextMode = when (currentInputMode) {
                        BrowserPreferences.SiteInputMode.DPAD -> BrowserPreferences.SiteInputMode.POINTER
                        BrowserPreferences.SiteInputMode.POINTER -> BrowserPreferences.SiteInputMode.DPAD
                    }
                    applyInputMode(nextMode, persistForCurrentSite = true, showToast = true)
                    handle.updateBadge(
                        formatModeLabel(nextMode),
                        nextMode != BrowserPreferences.SiteInputMode.DPAD
                    )
                }
            )
            items.add(
                TvSideDrawerController.DrawerItem.Stepper(
                    iconRes = R.drawable.ic_nav_zoom_in,
                    title = "Site Zoom ($host)",
                    initialBadge = "${siteMem?.zoomPercent ?: 100}%",
                    badgeActive = (siteMem?.zoomPercent ?: 100) != 100,
                    onDecrement = { handle ->
                        val cur = BrowserPreferences.getSiteMemory(this, currentUrl)?.zoomPercent ?: 100
                        val next = (cur - 5).coerceIn(75, 150)
                        BrowserPreferences.updateSiteMemory(this, currentUrl, zoomPercent = next)
                        applySiteZoomCss(next)
                        handle.updateBadge("$next%", next != 100)
                    },
                    onIncrement = { handle ->
                        val cur = BrowserPreferences.getSiteMemory(this, currentUrl)?.zoomPercent ?: 100
                        val next = (cur + 5).coerceIn(75, 150)
                        BrowserPreferences.updateSiteMemory(this, currentUrl, zoomPercent = next)
                        applySiteZoomCss(next)
                        handle.updateBadge("$next%", next != 100)
                    },
                    onConfirm = { handle ->
                        BrowserPreferences.updateSiteMemory(this, currentUrl, zoomPercent = 100)
                        applySiteZoomCss(100)
                        handle.updateBadge("100%", false)
                    }
                )
            )
            items.add(
                TvSideDrawerController.DrawerItem.Action(
                    iconRes = R.drawable.ic_nav_fullscreen,
                    title = "Auto-Fullscreen",
                    badge = if (siteMem?.autoFullscreen == true) "ON" else "OFF",
                    badgeActive = siteMem?.autoFullscreen == true,
                    dismissOnClick = false
                ) { handle ->
                    val nextFs = !(BrowserPreferences.getSiteMemory(this, currentUrl)?.autoFullscreen ?: false)
                    BrowserPreferences.updateSiteMemory(this, currentUrl, autoFullscreen = nextFs)
                    handle.updateBadge(if (nextFs) "ON" else "OFF", nextFs)
                    showHudToast(if (nextFs) "Auto-Fullscreen ON for $host" else "Auto-Fullscreen OFF for $host")
                }
            )
            items.add(
                TvSideDrawerController.DrawerItem.Action(
                    iconRes = R.drawable.ic_nav_reload,
                    title = "Reset Site Settings",
                    dismissOnClick = false
                ) {
                    BrowserPreferences.resetSiteMemory(this, currentUrl)
                    applySiteZoomCss(100)
                    pointerOverrideHost = null
                    applyAutoPointerModeForUrl(currentUrl)
                    showHudToast("Reset site settings for $host")
                    dismissBrowserMenu()
                }
            )
        }

        val activeOttPlatform = dev.veyra.tv.browser.ui.ott.OttPlatformRegistry.findByUrl(currentUrl)
        if (activeOttPlatform != null) {
            val nativeIntent = dev.veyra.tv.browser.media.ExternalMediaLauncher.resolveNativeOttLaunchIntent(this, activeOttPlatform)
            if (nativeIntent != null) {
                items.add(
                    TvSideDrawerController.DrawerItem.Action(
                        iconRes = activeOttPlatform.iconResId,
                        title = "Open in ${activeOttPlatform.displayName} App",
                        badge = "4K/HDR",
                        badgeActive = true
                    ) {
                        try {
                            startActivity(nativeIntent)
                        } catch (_: Throwable) {
                            showHudToast("Unable to launch ${activeOttPlatform.displayName} app")
                        }
                    }
                )
            }
        }

        val directMediaMime = dev.veyra.tv.browser.media.ExternalMediaLauncher.resolveMediaMimeType(currentUrl)
        items.add(
            TvSideDrawerController.DrawerItem.Action(
                iconRes = R.drawable.ic_ref_play,
                title = "Play in Built-in 4K Player",
                badge = if (directMediaMime != null) "4K" else "Native",
                badgeActive = true
            ) {
                openCurrentVideoInBuiltInPlayer(currentUrl, directMediaMime)
            }
        )

        val qualityMode = BrowserPreferences.getVideoQualityMode(this)
        items.add(
            TvSideDrawerController.DrawerItem.Action(
                iconRes = R.drawable.ic_nav_fullscreen,
                title = "Video Quality",
                subtitle = dev.veyra.tv.browser.media.MediaCapabilityProbe.getCapability(this).formatCapabilityBadge(),
                badge = qualityMode.label,
                badgeActive = qualityMode != BrowserPreferences.VideoQualityMode.CAP_1080P,
                dismissOnClick = false
            ) { handle ->
                cycleVideoQualityMode(handle, withReloadAction = true)
            }
        )

        items.addAll(listOf(
                TvSideDrawerController.DrawerItem.Stepper(
                    iconRes = R.drawable.ic_nav_zoom_in,
                    title = "Page Zoom",
                    initialBadge = "${controller.currentZoomPercent}%",
                    badgeActive = true,
                    onDecrement = { handle ->
                        val z = controller.zoomOut()
                        handle.updateBadge("$z%", true)
                        showZoomOverlay(z)
                    },
                    onIncrement = { handle ->
                        val z = controller.zoomIn()
                        handle.updateBadge("$z%", true)
                        showZoomOverlay(z)
                    },
                    onConfirm = { handle ->
                        val z = controller.resetZoom()
                        handle.updateBadge("$z%", true)
                        showZoomOverlay(z)
                    }
                ),
                TvSideDrawerController.DrawerItem.Stepper(
                    iconRes = R.drawable.ic_nav_volume_up,
                    title = "Volume",
                    initialBadge = formatVolumeBadge(),
                    badgeActive = true,
                    onDecrement = { handle ->
                        adjustMasterVolume(AudioManager.ADJUST_LOWER)
                        handle.updateBadge(formatVolumeBadge(), true)
                    },
                    onIncrement = { handle ->
                        adjustMasterVolume(AudioManager.ADJUST_RAISE)
                        handle.updateBadge(formatVolumeBadge(), true)
                    }
                ),
                TvSideDrawerController.DrawerItem.Action(
                    iconRes = R.drawable.ic_nav_phone_remote,
                    title = "Phone Remote",
                    badge = if (lanRemoteServer?.isActuallyRunning() == true) "ON" else "OFF",
                    badgeActive = lanRemoteServer?.isActuallyRunning() == true
                ) {
                    openPhoneRemoteDialog()
                },
                TvSideDrawerController.DrawerItem.Action(
                    iconRes = R.drawable.ic_nav_qr_login,
                    title = "TV QR / Code Sign-In"
                ) {
                    handleQrLoginAction()
                },
                TvSideDrawerController.DrawerItem.Action(
                    iconRes = R.drawable.ic_ref_trash,
                    title = "Storage & Cache",
                    badge = cacheSize,
                    dismissOnClick = false
                ) {
                    showCacheManagerDialog(pushToBackStack = true)
                }
            )
        )
        sideDrawerController.showMenu(
            title = "Browser Menu",
            subtitle = host.ifBlank { null },
            items = items
        )
    }

    // --- On-Demand Embedded LAN Phone Web Remote ---

    private fun openPhoneRemoteDialog() {
        handler.removeCallbacks(toolbarAutoHideRunnable)
        val preservedFocus = activeRemoteDialog?.takeIf { it.isShowing }?.previousFocus
        activeRemoteDialog?.dismiss(restoreFocus = false)
        activeRemoteDialog = null

        val existing = lanRemoteServer
        if (existing != null) {
            val liveIp = LanRemoteServer.resolveLanIpv4()
            if (existing.isActuallyRunning()) {
                val info = if (liveIp != null && liveIp != existing.serverInfo?.host) {
                    existing.refreshAdvertisedHost(liveIp)
                } else {
                    existing.serverInfo
                }
                updateRemoteIndicator(true)
                showRemoteOverlay(info = info, errorMessage = null, initialPreviousFocus = preservedFocus)
                return
            } else {
                // Instance exists but socket died; cleanly rebind
                stopLanRemoteServer(clearPersistence = false)
            }
        }

        startLanRemoteServer(showDialog = true, rotateToken = false, initialPreviousFocus = preservedFocus)
    }

    private fun showRemoteOverlay(
        info: LanRemoteServer.ServerInfo?,
        errorMessage: String?,
        initialPreviousFocus: View? = null,
        onRetryOverride: (() -> Unit)? = null
    ) {
        cancelPendingTopUpCheck()
        handler.removeCallbacks(toolbarAutoHideRunnable)
        val preservedFocus = initialPreviousFocus
            ?: activeRemoteDialog?.takeIf { it.isShowing }?.previousFocus
            ?: binding.rootContainer.findFocus()
        activeRemoteDialog?.dismiss(restoreFocus = false)
        activeRemoteDialog = null

        val overlay = RemoteDialog.show(
            container = binding.rootContainer,
            info = info,
            errorMessage = errorMessage,
            previousFocusOverride = preservedFocus,
            onStopRequested = { stopLanRemoteServer(clearPersistence = true) },
            onNewQrRequested = if (info != null && errorMessage == null) {
                { rotatePhoneRemoteToken(preservedFocus = preservedFocus) }
            } else null,
            onRetryRequested = onRetryOverride ?: if (info == null) {
                { startLanRemoteServer(showDialog = true, rotateToken = false, initialPreviousFocus = preservedFocus) }
            } else {
                {
                    stopLanRemoteServer(clearPersistence = false, restoreFocus = false)
                    startLanRemoteServer(
                        showDialog = true,
                        rotateToken = false,
                        preferredPortOverride = LanRemoteServer.DEFAULT_PORT,
                        initialPreviousFocus = preservedFocus
                    )
                }
            }
        )
        overlay.setOnDismissListener { restoreFocus ->
            if (activeRemoteDialog === overlay) {
                activeRemoteDialog = null
            }
            if (restoreFocus &&
                lanRemoteServer?.isActuallyRunning() == true &&
                binding.browserContainer.visibility == View.VISIBLE
            ) {
                hideNavToolbar()
            } else if (activeRemoteDialog == null &&
                isNavToolbarVisible &&
                binding.browserContainer.visibility == View.VISIBLE
            ) {
                scheduleToolbarAutoHide()
            }
        }
        activeRemoteDialog = overlay
    }

    private fun rotatePhoneRemoteToken(preservedFocus: View? = null) {
        stopLanRemoteServer(clearPersistence = true, restoreFocus = false)
        startLanRemoteServer(showDialog = true, rotateToken = true, initialPreviousFocus = preservedFocus)
    }

    private fun createLanRemoteServer(): LanRemoteServer {
        return LanRemoteServer(
            htmlProvider = { loadRemoteHtmlAsset() },
            listener = object : LanRemoteServer.Listener {
                override fun onNavigate(input: String) {
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        PlayerActivity.activeInstance?.get()?.takeIf { !it.isFinishing && !it.isDestroyed }?.finish()
                        dismissRemoteDialogIfShowing()
                        dismissBrowserMenu()
                        if (::searchModalController.isInitialized && searchModalController.isOpen) {
                            searchModalController.dismiss(restoreFocus = false)
                        }
                        loadWebPage(UrlHandler.resolveInput(input))
                        hideToolbar()
                    }
                }

                override fun onType(text: String, submit: Boolean) {
                    onTypeWithTarget(text, submit)
                }

                override fun onTypeWithTarget(text: String, submit: Boolean): String {
                    return onTypeWithOptions(text, submit, forceNavigate = false)
                }

                override fun onTypeWithOptions(text: String, submit: Boolean, forceNavigate: Boolean): String {
                    val result = java.util.concurrent.atomic.AtomicReference("none")
                    val latch = java.util.concurrent.CountDownLatch(1)
                    runOnUiThread {
                        if (isFinishing || isDestroyed) {
                            latch.countDown()
                            return@runOnUiThread
                        }
                        dismissRemoteDialogIfShowing()
                        if (binding.browserContainer.visibility == View.VISIBLE && isNavToolbarVisible) {
                            hideToolbar()
                        }
                        val decision = LanRemoteServer.resolveSubmitDecision(
                            rawInput = text,
                            forceNavigate = forceNavigate,
                            hasActiveTvInput = activeNativeEditText() != null || remoteInputFocused,
                            wasMirroringToWebInput = isRemoteMirroringCurrentWebPage()
                        )
                        if (submit && forceNavigate) {
                            remoteWasMirroringWebInput = false
                            lastMirroredWebUrl = null
                            result.set("none")
                            latch.countDown()
                            return@runOnUiThread
                        }
                        if (submit && decision == LanRemoteServer.SubmitDecision.NAVIGATE &&
                            LanRemoteServer.isExplicitHttpUrl(text)
                        ) {
                            remoteWasMirroringWebInput = false
                            lastMirroredWebUrl = null
                            result.set("none")
                            latch.countDown()
                            return@runOnUiThread
                        }
                        injectRemoteText(text, submit) { target ->
                            result.set(target)
                            latch.countDown()
                        }
                    }
                    val completed = try {
                        latch.await(1_200L, java.util.concurrent.TimeUnit.MILLISECONDS)
                    } catch (_: InterruptedException) {
                        false
                    }
                    if (!completed && !forceNavigate && !LanRemoteServer.isExplicitHttpUrl(text) &&
                        (remoteInputFocused || isRemoteMirroringCurrentWebPage())
                    ) {
                        return "web"
                    }
                    return result.get()
                }

                override fun onPointer(dx: Float, dy: Float, click: Boolean, scrollY: Float) {
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        val activePlayer = PlayerActivity.activeInstance?.get()
                        if (activePlayer != null && !activePlayer.isFinishing && !activePlayer.isDestroyed) {
                            activePlayer.handleRemotePointer(dx, dy, click)
                            return@runOnUiThread
                        }
                        dismissRemoteDialogIfShowing()
                        val menuOpen = ::sideDrawerController.isInitialized && sideDrawerController.isOpen
                        if (dx != 0f || dy != 0f) {
                            pointerController.movePointerBy(dx, dy)
                            if (menuOpen) {
                                pointerController.getTipScreenPosition(pointerTipScreenPos)
                                if (sideDrawerController.isPointInsidePanel(pointerTipScreenPos[0], pointerTipScreenPos[1])) {
                                    scheduleMenuAutoClose()
                                }
                            }
                        }
                        if (scrollY != 0f) {
                            if (menuOpen) {
                                sideDrawerController.handlePointerScroll(scrollY.toInt())
                                scheduleMenuAutoClose()
                            } else {
                                pointerController.scrollBy(0, scrollY.toInt())
                            }
                        }
                        if (click) {
                            if (menuOpen) {
                                pointerController.getTipScreenPosition(pointerTipScreenPos)
                                sideDrawerController.handlePointerClick(pointerTipScreenPos[0], pointerTipScreenPos[1])
                            } else {
                                pointerController.clickAtCursor()
                            }
                        }
                    }
                }

                override fun onAction(action: String) {
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        val activePlayer = PlayerActivity.activeInstance?.get()
                        if (activePlayer != null && !activePlayer.isFinishing && !activePlayer.isDestroyed) {
                            if (activePlayer.dispatchRemoteAction(action)) return@runOnUiThread
                        }
                        handleRemoteAction(action)
                    }
                }

                override fun onGetState(): String {
                    return buildRemoteStateJson()
                }

                override fun onGetQuick(): String {
                    return buildRemoteQuickJson()
                }

                override fun onTabAction(action: String, tabId: String?): Boolean {
                    return handleRemoteTabAction(action, tabId)
                }
            },
            onStateChanged = { running, _, _ ->
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        val active = running && lanRemoteServer?.isActuallyRunning() == true
                        if (!active) {
                            releaseRemoteWifiLock()
                        }
                        updateRemoteIndicator(active)
                    }
                }
            }
        )
    }

    private fun startLanRemoteServer(
        showDialog: Boolean,
        rotateToken: Boolean,
        preferredPortOverride: Int? = null,
        initialPreviousFocus: View? = null
    ) {
        val capturedFocus = initialPreviousFocus
            ?: activeRemoteDialog?.takeIf { it.isShowing }?.previousFocus
            ?: currentFocus
        val existing = lanRemoteServer
        val server = existing ?: createLanRemoteServer().also { lanRemoteServer = it }
        val preferredPort = preferredPortOverride ?: BrowserPreferences.getRemoteLastPort(this)
        val persistedToken = if (rotateToken) null else BrowserPreferences.getRemoteSessionToken(this)

        Thread({
            val result = server.start(preferredPort = preferredPort, existingToken = persistedToken)
            runOnUiThread {
                if (isFinishing || isDestroyed) {
                    releaseRemoteWifiLock()
                    server.stop()
                    return@runOnUiThread
                }
                if (lanRemoteServer !== server) {
                    server.stop()
                    return@runOnUiThread
                }
                result.onSuccess { info ->
                    if (lanRemoteServer?.isActuallyRunning() == true) {
                        acquireRemoteWifiLock()
                    } else {
                        releaseRemoteWifiLock()
                    }
                    BrowserPreferences.saveRemoteSession(this, enabled = true, token = info.token, port = info.port)
                    (remoteNsdAdvertiser ?: dev.veyra.tv.browser.remote.RemoteNsdAdvertiser(this).also {
                        remoteNsdAdvertiser = it
                    }).register(info.port)
                    updateRemoteIndicator(true)
                    if (showDialog) {
                        showRemoteOverlay(info = info, errorMessage = null, initialPreviousFocus = capturedFocus)
                    }
                }.onFailure { err ->
                    releaseRemoteWifiLock()
                    updateRemoteIndicator(false)
                    if (showDialog) {
                        showRemoteOverlay(
                            info = null,
                            errorMessage = err.message ?: "No Wi-Fi/Ethernet LAN connection detected.",
                            initialPreviousFocus = capturedFocus
                        )
                    }
                }
            }
        }, "LanRemote-Start").apply { isDaemon = true }.start()
    }

    private fun acquireRemoteWifiLock() {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.Q) return
        try {
            val lock = remoteWifiLock ?: run {
                val wm = applicationContext.getSystemService(android.content.Context.WIFI_SERVICE) as? android.net.wifi.WifiManager
                    ?: return
                wm.createWifiLock(
                    android.net.wifi.WifiManager.WIFI_MODE_FULL_LOW_LATENCY,
                    "StreamSurf:LanRemote"
                ).apply {
                    setReferenceCounted(false)
                    remoteWifiLock = this
                }
            }
            if (!lock.isHeld) {
                lock.acquire()
            }
        } catch (_: Throwable) {
            // Keep remote usable even if WifiLock acquisition fails on restricted boxes
        }
    }

    private fun releaseRemoteWifiLock() {
        try {
            val lock = remoteWifiLock
            if (lock != null && lock.isHeld) {
                lock.release()
            }
        } catch (_: Throwable) {
        }
    }

    private fun dismissRemoteDialogIfShowing() {
        val dlg = activeRemoteDialog ?: return
        activeRemoteDialog = null
        if (dlg.isShowing) {
            dlg.dismiss(restoreFocus = true)
        }
    }

    private fun stopLanRemoteServer(clearPersistence: Boolean = true, restoreFocus: Boolean = true) {
        val dlg = activeRemoteDialog
        activeRemoteDialog = null
        dlg?.dismiss(restoreFocus = restoreFocus)
        remoteNsdAdvertiser?.unregister()
        lanRemoteServer?.stop()
        lanRemoteServer = null
        releaseRemoteWifiLock()
        if (clearPersistence) {
            BrowserPreferences.clearRemoteSession(this)
        }
        updateRemoteIndicator(false)
    }

    private fun updateRemoteIndicator(active: Boolean) {
        val actuallyRunning = active && lanRemoteServer?.isActuallyRunning() == true
        if (::binding.isInitialized) {
            val dotVisibility = if (actuallyRunning) View.VISIBLE else View.GONE
            binding.dotRemoteActive.visibility = dotVisibility
            binding.dotTopRemoteActive.visibility = dotVisibility
            val tint = ContextCompat.getColorStateList(this, R.color.color_icon_button_tint)
            binding.btnNavPhoneRemote.imageTintList = tint
            binding.btnTopPhoneRemote.imageTintList = tint
        }
    }

    private fun loadRemoteHtmlAsset(): String {
        return try {
            assets.open("remote.html").bufferedReader(Charsets.UTF_8).use { it.readText() }
        } catch (_: Throwable) {
            "<!DOCTYPE html><html><body>StreamSurf Remote asset missing.</body></html>"
        }
    }

    private fun activeNativeEditText(): android.widget.EditText? {
        if (::searchModalController.isInitialized && searchModalController.isOpen) {
            searchModalController.activeEditText()?.let { return it }
        }
        return currentFocus as? android.widget.EditText
    }

    private fun isPasswordEditText(et: android.widget.EditText): Boolean {
        val variation = et.inputType and android.text.InputType.TYPE_MASK_VARIATION
        val cls = et.inputType and android.text.InputType.TYPE_MASK_CLASS
        return when (cls) {
            android.text.InputType.TYPE_CLASS_TEXT ->
                variation == android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                    variation == android.text.InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD ||
                    variation == android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            android.text.InputType.TYPE_CLASS_NUMBER ->
                variation == android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD
            else -> false
        }
    }

    private fun buildRemoteQuickJson(): String {
        val fallback = """{"bookmarks":[],"continueWatching":[],"tabs":[],"inputMode":"POINTER","zoomPercent":100,"canUndoTab":false}"""
        val out = java.util.concurrent.atomic.AtomicReference(fallback)
        val latch = java.util.concurrent.CountDownLatch(1)
        runOnUiThread {
            try {
                if (!isFinishing && !isDestroyed) {
                    val bookmarksArr = org.json.JSONArray()
                    BrowserPreferences.getBookmarks(this).take(12).forEach { bm ->
                        bookmarksArr.put(org.json.JSONObject().apply {
                            put("title", bm.title.ifBlank { UrlHandler.extractDisplayHost(bm.url) })
                            put("url", bm.url)
                        })
                    }
                    val cwArr = org.json.JSONArray()
                    BrowserPreferences.getContinueWatchingItems(this).take(8).forEach { item ->
                        cwArr.put(org.json.JSONObject().apply {
                            put("title", item.cleanedTitle.ifBlank { item.domain })
                            put("url", item.url)
                            put("site", item.domain)
                        })
                    }
                    val tabsArr = org.json.JSONArray()
                    BrowserPreferences.getTabs(this).forEach { tab ->
                        tabsArr.put(org.json.JSONObject().apply {
                            put("id", tab.id)
                            put("title", tab.title.ifBlank { UrlHandler.extractDisplayHost(tab.url) })
                            put("url", tab.url)
                            put("active", tab.isActive)
                        })
                    }
                    val currentUrl = controller.webView?.url
                    val siteZoom = BrowserPreferences.getSiteMemory(this, currentUrl)?.zoomPercent ?: 100
                    val json = org.json.JSONObject().apply {
                        put("bookmarks", bookmarksArr)
                        put("continueWatching", cwArr)
                        put("tabs", tabsArr)
                        put("inputMode", currentInputMode.name)
                        put("zoomPercent", siteZoom)
                        put("canUndoTab", closedTabsRing.isNotEmpty())
                    }
                    out.set(json.toString())
                }
            } catch (_: Throwable) {
            } finally {
                latch.countDown()
            }
        }
        try {
            latch.await(300L, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {}
        return out.get()
    }

    private fun handleRemoteTabAction(action: String, tabId: String?): Boolean {
        val result = java.util.concurrent.atomic.AtomicBoolean(false)
        val latch = java.util.concurrent.CountDownLatch(1)
        runOnUiThread {
            try {
                if (isFinishing || isDestroyed) return@runOnUiThread
                dismissRemoteDialogIfShowing()
                when (action) {
                    "switch" -> {
                        val target = tabId?.let { BrowserPreferences.setActiveTab(this, it) }
                        if (target != null) {
                            loadWebPage(target.url)
                            result.set(true)
                        }
                    }
                    "close" -> {
                        val tabs = BrowserPreferences.getTabs(this)
                        val target = tabId?.let { id -> tabs.firstOrNull { it.id == id } }
                        if (target != null) {
                            pushClosedTab(target.url, target.title)
                            val remaining = BrowserPreferences.closeTab(this, target.id)
                            if (isTabsPageVisible()) renderTabsPage()
                            if (target.isActive && remaining.isNotEmpty()) {
                                loadWebPage(remaining.firstOrNull { it.isActive }?.url ?: remaining.first().url)
                            }
                            result.set(true)
                        }
                    }
                    "new" -> {
                        val newTab = BrowserPreferences.addTab(this, "https://www.google.com", "New Tab")
                        loadWebPage(newTab.url)
                        result.set(true)
                    }
                    "undo" -> {
                        result.set(reopenLastClosedTab() != null)
                    }
                }
            } catch (_: Throwable) {
            } finally {
                latch.countDown()
            }
        }
        try {
            latch.await(350L, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {}
        return result.get()
    }

    private fun buildRemoteStateJson(): String {
        val fallback = """{"title":"","url":"","isHome":true,"toolbarOpen":false,"fullscreen":false,"playing":false,"muted":false,"inputFocused":false,"inputTarget":"none","inputText":""}"""
        val out = java.util.concurrent.atomic.AtomicReference(fallback)
        val latch = java.util.concurrent.CountDownLatch(1)
        runOnUiThread {
            try {
                if (!isFinishing && !isDestroyed && ::binding.isInitialized) {
                    val activePlayer = PlayerActivity.activeInstance?.get()
                    if (activePlayer != null && !activePlayer.isFinishing && !activePlayer.isDestroyed) {
                        val json = org.json.JSONObject().apply {
                            put("title", activePlayer.getDisplayTitleNow())
                            put("url", parkedPlayerPageUrl ?: controller.currentUrl ?: "")
                            put("isHome", false)
                            put("toolbarOpen", activePlayer.isOverlayOpenNow())
                            put("menuOpen", false)
                            put("fullscreen", true)
                            put("playing", activePlayer.isPlayingNow())
                            put("muted", activePlayer.isMutedNow())
                            put("inputFocused", false)
                            put("inputTarget", "none")
                            put("inputText", "")
                        }
                        out.set(json.toString())
                        latch.countDown()
                        return@runOnUiThread
                    }
                    val isHome = binding.browserContainer.visibility != View.VISIBLE
                    val nativeEt = activeNativeEditText()
                    val inputFocused: Boolean
                    val inputTarget: String
                    val inputText: String
                    if (nativeEt != null) {
                        inputFocused = true
                        inputTarget = "native"
                        inputText = if (isPasswordEditText(nativeEt)) {
                            ""
                        } else {
                            nativeEt.text?.toString().orEmpty().take(200)
                        }
                    } else if (isHome) {
                        remoteVideoPlaying = false
                        remoteVideoMuted = false
                        remoteInputFocused = false
                        remoteInputText = ""
                        remoteWasMirroringWebInput = false
                        lastMirroredWebUrl = null
                        inputFocused = false
                        inputTarget = "none"
                        inputText = ""
                    } else {
                        refreshRemoteMediaStateIfNeeded()
                        inputFocused = remoteInputFocused
                        inputTarget = if (remoteInputFocused) "web" else "none"
                        inputText = remoteInputText
                    }
                    val url = if (isHome) "" else (controller.currentUrl ?: "")
                    val title = if (isHome) "Home" else (controller.webView?.title?.takeIf { it.isNotBlank() } ?: UrlHandler.extractHost(url))
                    val json = org.json.JSONObject().apply {
                        put("title", title)
                        put("url", url)
                        put("isHome", isHome)
                        put("toolbarOpen", !isHome && isNavToolbarVisible)
                        put("menuOpen", ::sideDrawerController.isInitialized && sideDrawerController.isOpen)
                        put("fullscreen", webChromeClient.isFullscreen)
                        put("playing", remoteVideoPlaying)
                        put("muted", remoteVideoMuted)
                        put("inputFocused", inputFocused)
                        put("inputTarget", inputTarget)
                        put("inputText", inputText)
                    }
                    out.set(json.toString())
                }
            } catch (_: Throwable) {
            } finally {
                latch.countDown()
            }
        }
        try {
            latch.await(250L, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {}
        return out.get()
    }

    private fun refreshRemoteMediaStateIfNeeded() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastRemoteProbeMs < 1_500L) return
        val wv = controller.webView ?: return
        lastRemoteProbeMs = now
        val js = """
            (function(){
                try {
                    var a = document.activeElement;
                    if (a && a.tagName === 'IFRAME') {
                        try {
                            var cd = a.contentDocument || (a.contentWindow && a.contentWindow.document);
                            if (cd && cd.activeElement) a = cd.activeElement;
                        } catch(e) {}
                    }
                    var tag = a && a.tagName ? a.tagName.toUpperCase() : '';
                    var t = a && a.getAttribute ? (a.getAttribute('type') || '').toLowerCase() : '';
                    var role = a && a.getAttribute ? (a.getAttribute('role') || '').toLowerCase() : '';
                    var ce = !!(a && (a.isContentEditable || (a.getAttribute && (a.getAttribute('contenteditable') === '' || a.getAttribute('contenteditable') === 'true'))));
                    var f = !!(a && (
                        (tag === 'INPUT' && t !== 'button' && t !== 'submit' && t !== 'checkbox' && t !== 'radio' && t !== 'range' && t !== 'file') ||
                        tag === 'TEXTAREA' || ce || role === 'searchbox' || role === 'textbox'
                    ));
                    var txt = '';
                    if (f && t !== 'password') {
                        txt = (ce ? (a.textContent || '') : (a.value || '')).slice(0, 200);
                    }
                    var vs = document.getElementsByTagName('video');
                    var v = null;
                    for (var i = 0; i < vs.length; i++) {
                        var c = vs[i];
                        if (c.currentSrc || c.src || c.readyState > 0) { v = c; if (!c.paused) break; }
                    }
                    if (!v && vs.length > 0) v = vs[0];
                    return JSON.stringify({p:!!(v && !v.paused),m:!!(v && v.muted),f:f,t:txt});
                } catch(e) { return ''; }
            })();
        """.trimIndent()
        wv.evaluateJavascript(js) { raw ->
            val unquoted = raw?.trim()?.takeIf { it.length >= 2 && it != "null" } ?: return@evaluateJavascript
            try {
                val jsonStr = if (unquoted.startsWith("\"")) org.json.JSONTokener(unquoted).nextValue() as? String ?: return@evaluateJavascript else unquoted
                if (jsonStr.isBlank()) return@evaluateJavascript
                val obj = org.json.JSONObject(jsonStr)
                val wasPlaying = remoteVideoPlaying
                remoteVideoPlaying = obj.optBoolean("p", false)
                remoteVideoMuted = obj.optBoolean("m", false)
                remoteInputFocused = obj.optBoolean("f", false)
                remoteInputText = obj.optString("t", "")
                if (remoteVideoPlaying != wasPlaying) {
                    updateKeepScreenOn()
                }
            } catch (_: Throwable) {}
        }
    }

    private fun isRemoteMirroringCurrentWebPage(): Boolean {
        if (!remoteWasMirroringWebInput) return false
        val current = controller.currentUrl?.takeIf { it.isNotBlank() } ?: return false
        val last = lastMirroredWebUrl ?: return false
        return UrlHandler.extractHost(current).equals(UrlHandler.extractHost(last), ignoreCase = true)
    }

    private fun injectRemoteText(
        text: String,
        submit: Boolean,
        onComplete: (String) -> Unit
    ) {
        val nativeEt = activeNativeEditText()
        if (nativeEt != null) {
            nativeEt.setText(text)
            nativeEt.setSelection(text.length.coerceAtMost(nativeEt.text?.length ?: 0))
            if (submit) {
                if (::searchModalController.isInitialized && nativeEt === searchModalController.activeEditText()) {
                    searchModalController.submitCurrentText()
                } else {
                    val actionId = nativeEt.imeOptions and android.view.inputmethod.EditorInfo.IME_MASK_ACTION
                    val effectiveAction = if (actionId != android.view.inputmethod.EditorInfo.IME_ACTION_NONE &&
                        actionId != android.view.inputmethod.EditorInfo.IME_ACTION_UNSPECIFIED
                    ) actionId else android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
                    nativeEt.onEditorAction(effectiveAction)
                }
            }
            onComplete("native")
            return
        }

        val wv = controller.webView ?: run {
            onComplete("none")
            return
        }
        val wasMirroringSamePage = isRemoteMirroringCurrentWebPage()
        val escapedText = org.json.JSONObject.quote(text)
        val submitFlag = if (submit) "true" else "false"
        val allowLastEditable = if (wasMirroringSamePage) "true" else "false"
        val js = """
            (function() {
                try {
                    function isEditable(el) {
                        if (!el || !el.tagName) return false;
                        var tag = el.tagName.toUpperCase();
                        var t = el.getAttribute ? (el.getAttribute('type') || '').toLowerCase() : '';
                        var role = el.getAttribute ? (el.getAttribute('role') || '').toLowerCase() : '';
                        var ce = !!(el.isContentEditable || (el.getAttribute && (el.getAttribute('contenteditable') === '' || el.getAttribute('contenteditable') === 'true')));
                        if (tag === 'INPUT') {
                            return t !== 'button' && t !== 'submit' && t !== 'checkbox' && t !== 'radio' && t !== 'range' && t !== 'file' && t !== 'color' && t !== 'hidden' && t !== 'image' && t !== 'reset';
                        }
                        return tag === 'TEXTAREA' || ce || role === 'searchbox' || role === 'textbox';
                    }
                    function findActiveEditable(doc) {
                        if (!doc) return null;
                        var el = doc.activeElement;
                        if (el && el.tagName === 'IFRAME') {
                            try {
                                var cd = el.contentDocument || (el.contentWindow && el.contentWindow.document);
                                var inner = findActiveEditable(cd);
                                if (inner) return inner;
                            } catch(e) {}
                        }
                        if (isEditable(el)) return el;
                        return null;
                    }
                    var el = findActiveEditable(document);
                    if (!el && $allowLastEditable && window.__veyraLastRemoteInput && window.__veyraLastRemoteInput.isConnected && isEditable(window.__veyraLastRemoteInput)) {
                        el = window.__veyraLastRemoteInput;
                    }
                    if (!el) return 'none';
                    window.__veyraLastRemoteInput = el;
                    if (document.activeElement !== el && typeof el.focus === 'function') {
                        try { el.focus({ preventScroll: true }); } catch(e) { el.focus(); }
                    }
                    var val = $escapedText;
                    var tag = el.tagName ? el.tagName.toUpperCase() : '';
                    var ce = !!(el.isContentEditable || (el.getAttribute && (el.getAttribute('contenteditable') === '' || el.getAttribute('contenteditable') === 'true')));
                    if (ce) {
                        el.textContent = val;
                    } else if (tag === 'TEXTAREA' || tag === 'INPUT') {
                        var proto = tag === 'TEXTAREA' ? window.HTMLTextAreaElement.prototype : window.HTMLInputElement.prototype;
                        var setter = Object.getOwnPropertyDescriptor(proto, 'value');
                        if (setter && setter.set) {
                            setter.set.call(el, val);
                        } else {
                            el.value = val;
                        }
                    } else {
                        el.textContent = val;
                    }
                    el.dispatchEvent(new Event('input', { bubbles: true }));
                    el.dispatchEvent(new Event('change', { bubbles: true }));
                    if ($submitFlag) {
                        var kd = new KeyboardEvent('keydown', { key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true, cancelable: true });
                        var notCancelled = el.dispatchEvent(kd);
                        var ku = new KeyboardEvent('keyup', { key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true, cancelable: true });
                        el.dispatchEvent(ku);
                        if (notCancelled) {
                            if (el.form) {
                                if (typeof el.form.requestSubmit === 'function') {
                                    el.form.requestSubmit();
                                } else if (typeof el.form.submit === 'function') {
                                    el.form.submit();
                                }
                            } else {
                                return 'web_key';
                            }
                        }
                    }
                    return 'web';
                } catch(e) {
                    return 'none';
                }
            })();
        """.trimIndent()
        wv.evaluateJavascript(js) { res ->
            val rawTarget = res?.trim('"') ?: "none"
            when (rawTarget) {
                "web_key" -> {
                    wv.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
                    wv.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
                    remoteInputFocused = true
                    if (submit) {
                        remoteWasMirroringWebInput = false
                        lastMirroredWebUrl = null
                    } else {
                        remoteWasMirroringWebInput = true
                        lastMirroredWebUrl = controller.currentUrl
                    }
                    onComplete("web")
                }
                "web" -> {
                    remoteInputFocused = true
                    if (submit) {
                        remoteWasMirroringWebInput = false
                        lastMirroredWebUrl = null
                    } else {
                        remoteWasMirroringWebInput = true
                        lastMirroredWebUrl = controller.currentUrl
                    }
                    onComplete("web")
                }
                else -> {
                    if (submit && wasMirroringSamePage) {
                        // Hotstar / SPA live-filtered box may have closed after typing; never fall back to DuckDuckGo
                        remoteWasMirroringWebInput = false
                        lastMirroredWebUrl = null
                        onComplete("web")
                    } else {
                        remoteInputFocused = false
                        onComplete("none")
                    }
                }
            }
        }
    }

    private fun seekActiveVideo(deltaSeconds: Int) {
        val wv = controller.webView ?: return
        val js = """
            (function() {
                function seekInDoc(doc) {
                    if (!doc) return false;
                    var vs = doc.getElementsByTagName('video');
                    var target = null;
                    for (var i = 0; i < vs.length; i++) {
                        var v = vs[i];
                        if (v.currentSrc || v.src || v.readyState > 0) { target = v; if (!v.paused) break; }
                    }
                    if (!target && vs.length > 0) target = vs[0];
                    if (target && isFinite(target.currentTime)) {
                        var next = Math.max(0, target.currentTime + ($deltaSeconds));
                        if (isFinite(target.duration) && target.duration > 0) next = Math.min(target.duration, next);
                        target.currentTime = next;
                        return true;
                    }
                    var iframes = doc.getElementsByTagName('iframe');
                    for (var j = 0; j < iframes.length; j++) {
                        try {
                            var cd = iframes[j].contentDocument || (iframes[j].contentWindow && iframes[j].contentWindow.document);
                            if (seekInDoc(cd)) return true;
                        } catch(e) {}
                    }
                    return false;
                }
                return seekInDoc(document) ? 'ok' : 'none';
            })();
        """.trimIndent()
        wv.evaluateJavascript(js) { res ->
            if (res?.trim('"') == "ok") {
                showHudToast(if (deltaSeconds < 0) "${deltaSeconds}s" else "+${deltaSeconds}s")
            }
        }
    }

    private fun toggleActiveVideoMute() {
        val wv = controller.webView ?: return
        val js = """
            (function() {
                function toggleInDoc(doc) {
                    if (!doc) return null;
                    var vs = doc.getElementsByTagName('video');
                    var target = null;
                    for (var i = 0; i < vs.length; i++) {
                        var v = vs[i];
                        if (v.currentSrc || v.src || v.readyState > 0) { target = v; if (!v.paused) break; }
                    }
                    if (!target && vs.length > 0) target = vs[0];
                    if (target) {
                        target.muted = !target.muted;
                        return target.muted ? 'muted' : 'unmuted';
                    }
                    var iframes = doc.getElementsByTagName('iframe');
                    for (var j = 0; j < iframes.length; j++) {
                        try {
                            var cd = iframes[j].contentDocument || (iframes[j].contentWindow && iframes[j].contentWindow.document);
                            var r = toggleInDoc(cd);
                            if (r) return r;
                        } catch(e) {}
                    }
                    return null;
                }
                return toggleInDoc(document) || 'none';
            })();
        """.trimIndent()
        wv.evaluateJavascript(js) { res ->
            when (res?.trim('"')) {
                "muted" -> {
                    remoteVideoMuted = true
                    showHudToast("Muted")
                }
                "unmuted" -> {
                    remoteVideoMuted = false
                    showHudToast("Unmuted")
                }
            }
        }
    }

    private fun dispatchRemoteKey(keyCode: Int) {
        val now = SystemClock.uptimeMillis()
        val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0)
        val up = KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0)
        if (::sideDrawerController.isInitialized && sideDrawerController.isOpen) {
            if (sideDrawerController.handleKeyEvent(down)) {
                sideDrawerController.handleKeyEvent(up)
                return
            }
        }
        dispatchKeyEvent(down)
        dispatchKeyEvent(up)
    }

    private fun handleRemoteAction(action: String) {
        dismissRemoteDialogIfShowing()
        when (action) {
            "back" -> {
                if (dismissBrowserMenu()) return
                if (binding.browserContainer.visibility == View.VISIBLE) {
                    executeBackDecision(isLongPress = false)
                } else if (webChromeClient.isFullscreen) {
                    webChromeClient.onHideCustomView()
                } else {
                    showHomeScreen()
                }
            }
            "forward" -> {
                if (binding.browserContainer.visibility == View.VISIBLE && controller.canGoForward()) {
                    controller.goForward()
                }
            }
            "home" -> {
                dismissBrowserMenu()
                showHomeScreen()
            }
            "reload" -> {
                dismissBrowserMenu()
                if (binding.browserContainer.visibility == View.VISIBLE) {
                    if (isWebErrorOverlayVisible) {
                        currentFailedUrl?.let { loadWebPage(it) }
                    } else {
                        controller.reload()
                        showHudToast("Page reloaded")
                    }
                }
            }
            "toolbar" -> {
                if (dismissBrowserMenu()) {
                    if (binding.browserContainer.visibility == View.VISIBLE && isNavToolbarVisible) {
                        hideToolbar()
                    }
                    return
                }
                if (binding.browserContainer.visibility == View.VISIBLE) {
                    if (isNavToolbarVisible) {
                        hideToolbar()
                    } else {
                        showToolbar(autoHide = false)
                    }
                }
            }
            "tabs" -> {
                dismissBrowserMenu()
                showHomeScreen()
                showTabsPage()
            }
            "play_pause" -> toggleFullscreenVideoPlayPause()
            "seek_back" -> seekActiveVideo(-10)
            "seek_fwd" -> seekActiveVideo(10)
            "mute" -> toggleActiveVideoMute()
            "fullscreen" -> {
                dismissBrowserMenu()
                toggleFullscreen()
            }
            "vol_up" -> adjustMasterVolume(AudioManager.ADJUST_RAISE)
            "vol_down" -> adjustMasterVolume(AudioManager.ADJUST_LOWER)
            "dpad_up" -> dispatchRemoteKey(KeyEvent.KEYCODE_DPAD_UP)
            "dpad_down" -> dispatchRemoteKey(KeyEvent.KEYCODE_DPAD_DOWN)
            "dpad_left" -> dispatchRemoteKey(KeyEvent.KEYCODE_DPAD_LEFT)
            "dpad_right" -> dispatchRemoteKey(KeyEvent.KEYCODE_DPAD_RIGHT)
            "dpad_center" -> dispatchRemoteKey(KeyEvent.KEYCODE_DPAD_CENTER)
            "mode_dpad" -> applyInputMode(BrowserPreferences.SiteInputMode.DPAD, persistForCurrentSite = true, showToast = true)
            "mode_pointer" -> applyInputMode(BrowserPreferences.SiteInputMode.POINTER, persistForCurrentSite = true, showToast = true)
            "zoom_in" -> {
                val url = controller.webView?.url
                if (!url.isNullOrBlank() && url != "about:blank") {
                    val cur = BrowserPreferences.getSiteMemory(this, url)?.zoomPercent ?: 100
                    val next = (cur + 10).coerceIn(75, 150)
                    BrowserPreferences.updateSiteMemory(this, url, zoomPercent = next)
                    applySiteZoomCss(next)
                    showHudToast("Site Zoom: $next%")
                }
            }
            "zoom_out" -> {
                val url = controller.webView?.url
                if (!url.isNullOrBlank() && url != "about:blank") {
                    val cur = BrowserPreferences.getSiteMemory(this, url)?.zoomPercent ?: 100
                    val next = (cur - 10).coerceIn(75, 150)
                    BrowserPreferences.updateSiteMemory(this, url, zoomPercent = next)
                    applySiteZoomCss(next)
                    showHudToast("Site Zoom: $next%")
                }
            }
        }
    }

    private fun showBlockedDomainsInspector(siteDomain: String, pushToBackStack: Boolean = true) {
        val blockedHosts = ContentBlocker.getRecentBlockedHosts()
        val items = mutableListOf<TvSideDrawerController.DrawerItem>()

        if (blockedHosts.isEmpty()) {
            items.add(
                TvSideDrawerController.DrawerItem.Action(
                    iconRes = R.drawable.ic_ref_shield,
                    title = "No blocked domains on this page",
                    dismissOnClick = false
                ) {}
            )
        } else {
            items.add(
                TvSideDrawerController.DrawerItem.Action(
                    iconRes = R.drawable.ic_nav_reload,
                    title = "Reload page to apply changes"
                ) {
                    if (isWebErrorOverlayVisible) {
                        val target = lastRequestedUrl ?: currentFailedUrl ?: webViewClient.lastFailedUrl
                        if (!target.isNullOrBlank()) {
                            retryFailedUrl(target)
                        } else {
                            controller.reload()
                        }
                    } else {
                        controller.reload()
                    }
                }
            )
            val normalizedSite = siteDomain.lowercase()
            for (host in blockedHosts) {
                val isSameSiteRoot = normalizedSite.isNotBlank() && host.equals(normalizedSite, ignoreCase = true)
                val initiallyAllowed = ContentBlocker.isAllowlisted(host)
                val rowTitle = if (isSameSiteRoot) "$host (site root)" else host
                items.add(
                    TvSideDrawerController.DrawerItem.Action(
                        iconRes = R.drawable.ic_ref_shield,
                        title = rowTitle,
                        badge = if (initiallyAllowed) "Allowed" else "Blocked",
                        badgeActive = initiallyAllowed,
                        dismissOnClick = false
                    ) { handle ->
                        val currentlyAllowed = ContentBlocker.isAllowlisted(host)
                        if (currentlyAllowed) {
                            ContentBlocker.removeAllowlistedHost(host, this)
                            handle.updateBadge("Blocked", false)
                            showHudToast("Blocked $host")
                        } else {
                            ContentBlocker.allowlistHost(host, this)
                            handle.updateBadge("Allowed", true)
                            showHudToast(
                                if (isSameSiteRoot) "Allowed $host (disables Shield on site)"
                                else "Allowed $host (reload to apply)"
                            )
                        }
                    }
                )
            }
        }

        sideDrawerController.showMenu(
            title = "Blocked Domains",
            subtitle = siteDomain.ifBlank { "Current page" },
            items = items,
            pushToBackStack = pushToBackStack
        )
    }

    private fun showOttTileOptionsDrawer(
        platform: dev.veyra.tv.browser.ui.ott.OttPlatform,
        url: String
    ): Boolean {
        val nativeIntent = dev.veyra.tv.browser.media.ExternalMediaLauncher.resolveNativeOttLaunchIntent(this, platform)
        val items = mutableListOf<TvSideDrawerController.DrawerItem>()
        if (nativeIntent != null) {
            items.add(
                TvSideDrawerController.DrawerItem.Action(
                    iconRes = platform.iconResId,
                    title = "Open in ${platform.displayName} App",
                    subtitle = "Native L1 / HDR playback",
                    badge = "App",
                    badgeActive = true
                ) {
                    try {
                        startActivity(nativeIntent)
                    } catch (_: Throwable) {
                        showHudToast("Unable to launch ${platform.displayName} app")
                    }
                }
            )
        }
        items.add(
            TvSideDrawerController.DrawerItem.Action(
                iconRes = R.drawable.ic_ref_globe,
                title = "Open in Browser",
                badge = "Web"
            ) {
                loadWebPage(url)
            }
        )
        sideDrawerController.showMenu(
            title = platform.displayName,
            subtitle = if (nativeIntent != null) "Choose playback app" else "Native app not installed",
            items = items
        )
        return true
    }

    private fun cycleVideoQualityMode(
        handle: TvSideDrawerController.RowHandle,
        withReloadAction: Boolean
    ) {
        val nextMode = BrowserPreferences.getVideoQualityMode(this).next()
        BrowserPreferences.setVideoQualityMode(this, nextMode)
        SecurityPolicy.syncVideoQualityScripts(controller.webView)
        handle.updateBadge(
            nextMode.label,
            nextMode != BrowserPreferences.VideoQualityMode.CAP_1080P
        )
        val message = "Video Quality: ${nextMode.label} (reload to apply)"
        if (withReloadAction) {
            showActionHudPill(message = message, actionLabel = "Reload") {
                controller.reload()
            }
        } else {
            showHudToast(message)
        }
    }

    private fun launchBuiltInPlayer(
        streamUrl: String,
        pageUrl: String?,
        mime: String? = null,
        startPositionMs: Long = 0L,
        durationMs: Long = 0L
    ) {
        if (playerLaunchInFlight) return
        val safeUrl = dev.veyra.tv.browser.media.MediaPlayerHelper.validateStreamUrl(streamUrl)
        if (safeUrl == null) {
            showHudToast("Unsupported stream URL for built-in player")
            return
        }
        playerLaunchInFlight = true
        val title = controller.webView?.title?.takeIf { it.isNotBlank() }
        val ua = controller.webView?.settings?.userAgentString
        val audioFallback = dev.veyra.tv.browser.media.ExternalMediaLauncher.findAudioFallbackUrl(safeUrl)
        val subtitles = dev.veyra.tv.browser.media.ExternalMediaLauncher.getSubtitleCandidates()
        var effectiveStartMs = startPositionMs
        var effectiveDurationMs = durationMs
        if (!pageUrl.isNullOrBlank()) {
            val cleanPageUrl = pageUrl.substringBefore('#').substringBefore('?')
            val savedCw = BrowserPreferences.getContinueWatchingItems(this).firstOrNull { item ->
                val cleanItemUrl = item.url.substringBefore('#').substringBefore('?')
                item.url == pageUrl || cleanItemUrl == cleanPageUrl
            }
            if (savedCw != null && savedCw.progressSeconds >= 2L) {
                val savedMs = savedCw.progressSeconds * 1000L
                if (effectiveDurationMs <= 0L && savedCw.durationSeconds > 0L) {
                    effectiveDurationMs = savedCw.durationSeconds * 1000L
                }
                val nearEnd = effectiveDurationMs > 0L && savedMs >= effectiveDurationMs - 5_000L
                if (!nearEnd && savedMs > effectiveStartMs) {
                    effectiveStartMs = savedMs
                }
            }
        }
        val intent = PlayerActivity.createIntent(
            context = this,
            streamUrl = safeUrl,
            title = title,
            referer = pageUrl?.takeIf { it.startsWith("http", ignoreCase = true) },
            userAgent = ua,
            mimeType = mime ?: dev.veyra.tv.browser.media.MediaPlayerHelper.resolveMimeTypeHint(safeUrl),
            audioFallbackUrl = audioFallback,
            subtitleUrls = subtitles,
            pageUrl = pageUrl,
            startPositionMs = effectiveStartMs,
            durationMs = effectiveDurationMs
        )

        val am = getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
        val mi = android.app.ActivityManager.MemoryInfo()
        am?.getMemoryInfo(mi)
        // Always park WebView on native player handoff so open CDN sockets, MSE buffers, and Web Workers
        // terminate cleanly (prevents HTTP 429 concurrent-request limits and frees ~122 MB+ on 2 GB TVs).
        val wv = controller.webView
        if (!pageUrl.isNullOrBlank()) {
            android.util.Log.i("VeyraPlayer", "PARK_RELEASE availMb=${mi.availMem / (1024 * 1024)} host=${UrlHandler.extractHostForLog(pageUrl)}")
            parkedPlayerPageUrl = pageUrl
            if (wv != null) {
                try {
                    wv.evaluateJavascript(
                        "(function(){var v=document.querySelector('video');if(v){try{v.muted=true;v.pause();}catch(e){}}return 1;})();",
                        null
                    )
                } catch (_: Throwable) {}
                controller.destroyWebView(isDeadProcess = false)
            }
            playerActivityLauncher.launch(intent)
        } else {
            parkedPlayerPageUrl = null
            wv?.onPause()
            playerActivityLauncher.launch(intent)
        }
    }

    private fun openCurrentVideoInBuiltInPlayer(currentUrl: String, directMediaMime: String?) {
        if (directMediaMime != null && currentUrl.isNotBlank()) {
            launchBuiltInPlayer(currentUrl, currentUrl, directMediaMime)
            return
        }
        val wv = controller.webView
        if (wv == null) {
            showHudToast("No direct stream URL detected (MSE/extensionless streams need external player)")
            return
        }
        val probeJs = """
            (function() {
                var v = document.querySelector('video');
                var src = '';
                var cur = 0;
                var dur = 0;
                if (v) {
                    src = v.currentSrc || v.src || '';
                    if (!src) {
                        var s = v.querySelector('source[src]');
                        if (s) src = s.src || '';
                    }
                    cur = isFinite(v.currentTime) ? Math.floor(v.currentTime * 1000) : 0;
                    dur = isFinite(v.duration) ? Math.floor(v.duration * 1000) : 0;
                }
                if (!src || !/^https?:\/\//i.test(src)) src = '';
                return JSON.stringify({ src: src, cur: cur, dur: dur });
            })();
        """.trimIndent()
        wv.evaluateJavascript(probeJs) { raw ->
            var candidate = ""
            var curMs = 0L
            var durMs = 0L
            try {
                val unquoted = org.json.JSONTokener(raw ?: "{}").nextValue()
                val obj = when (unquoted) {
                    is org.json.JSONObject -> unquoted
                    is String -> org.json.JSONObject(unquoted)
                    else -> org.json.JSONObject()
                }
                candidate = obj.optString("src", "")
                curMs = obj.optLong("cur", 0L)
                durMs = obj.optLong("dur", 0L)
            } catch (_: Throwable) {
                // fallback to buffered candidates below
            }
            if (candidate.isBlank()) {
                val buffered = dev.veyra.tv.browser.media.ExternalMediaLauncher.getLatestDetectedStream()
                if (!buffered.isNullOrBlank()) {
                    launchBuiltInPlayer(
                        buffered,
                        currentUrl,
                        startPositionMs = curMs,
                        durationMs = durMs
                    )
                    return@evaluateJavascript
                }
                showHudToast("No direct stream URL detected (MSE/extensionless manifests aren't direct URLs)")
                return@evaluateJavascript
            }
            launchBuiltInPlayer(
                candidate,
                currentUrl,
                startPositionMs = curMs,
                durationMs = durMs
            )
        }
    }

    private fun showHomeSettingsDialog() {
        val cacheSize = CacheManager.formatSize(CacheManager.measureTotalCacheBytes(this))

        sideDrawerController.showMenu(
            title = "Settings",
            subtitle = "StreamSurf TV",
            items = listOf(
                TvSideDrawerController.DrawerItem.Action(
                    iconRes = R.drawable.ic_ref_shield,
                    title = "Ad & Tracker Shield",
                    badge = if (ContentBlocker.isEnabled) "ON" else "OFF",
                    badgeActive = ContentBlocker.isEnabled,
                    dismissOnClick = false
                ) { handle ->
                    toggleShield()
                    handle.updateBadge(
                        if (ContentBlocker.isEnabled) "ON" else "OFF",
                        ContentBlocker.isEnabled
                    )
                },
                TvSideDrawerController.DrawerItem.Action(
                    iconRes = R.drawable.ic_ref_shield,
                    title = "Shield Level",
                    badge = if (BrowserPreferences.getShieldLevel(this) == BrowserPreferences.ShieldLevel.AGGRESSIVE) "Aggressive" else "Standard",
                    badgeActive = BrowserPreferences.getShieldLevel(this) == BrowserPreferences.ShieldLevel.AGGRESSIVE,
                    dismissOnClick = false
                ) { handle ->
                    val nextLevel = if (BrowserPreferences.getShieldLevel(this) == BrowserPreferences.ShieldLevel.AGGRESSIVE) {
                        BrowserPreferences.ShieldLevel.STANDARD
                    } else {
                        BrowserPreferences.ShieldLevel.AGGRESSIVE
                    }
                    BrowserPreferences.setShieldLevel(this, nextLevel)
                    SecurityPolicy.syncThirdPartyCookiePolicy(controller.webView, nextLevel)
                    SecurityPolicy.syncShieldDocumentStartScript(controller.webView, ContentBlocker.isEnabled, nextLevel)
                    val isAgg = nextLevel == BrowserPreferences.ShieldLevel.AGGRESSIVE
                    handle.updateBadge(if (isAgg) "Aggressive" else "Standard", isAgg)
                    showHudToast(
                        if (isAgg) "Shield Level: Aggressive" else "Shield Level: Standard"
                    )
                },
                TvSideDrawerController.DrawerItem.Action(
                    iconRes = R.drawable.ic_ref_shield,
                    title = "HTTPS-First",
                    badge = if (BrowserPreferences.isHttpsFirstEnabled(this)) "ON" else "OFF",
                    badgeActive = BrowserPreferences.isHttpsFirstEnabled(this),
                    dismissOnClick = false
                ) { handle ->
                    val next = !BrowserPreferences.isHttpsFirstEnabled(this)
                    BrowserPreferences.setHttpsFirstEnabled(this, next)
                    handle.updateBadge(if (next) "ON" else "OFF", next)
                    showHudToast(if (next) "HTTPS-First: ON" else "HTTPS-First: OFF")
                },
                TvSideDrawerController.DrawerItem.Action(
                    iconRes = R.drawable.ic_ref_globe,
                    title = "Desktop Mode",
                    badge = if (BrowserPreferences.isDesktopMode(this)) "ON" else "OFF",
                    badgeActive = BrowserPreferences.isDesktopMode(this),
                    dismissOnClick = false
                ) { handle ->
                    val next = controller.toggleDesktopMode()
                    val currentUrl = controller.webView?.url
                    if (!currentUrl.isNullOrBlank() && currentUrl != "about:blank" &&
                        binding.browserContainer.visibility == View.VISIBLE
                    ) {
                        BrowserPreferences.setDomainDesktopMode(
                            this,
                            UrlHandler.extractHost(currentUrl),
                            next
                        )
                    }
                    handle.updateBadge(if (next) "ON" else "OFF", next)
                    showHudToast(if (next) "Desktop Mode: ON" else "Desktop Mode: OFF")
                },
                TvSideDrawerController.DrawerItem.Action(
                    iconRes = R.drawable.ic_ott_youtube,
                    title = "YouTube SponsorBlock",
                    badge = if (BrowserPreferences.isSponsorBlockEnabled(this)) "ON" else "OFF",
                    badgeActive = BrowserPreferences.isSponsorBlockEnabled(this),
                    dismissOnClick = false
                ) { handle ->
                    val next = !BrowserPreferences.isSponsorBlockEnabled(this)
                    BrowserPreferences.setSponsorBlockEnabled(this, next)
                    handle.updateBadge(if (next) "ON" else "OFF", next)
                    showHudToast(
                        if (next) "YouTube SponsorBlock: ON" else "YouTube SponsorBlock: OFF"
                    )
                    if (next && controller.currentUrl?.contains("youtube.com/tv", ignoreCase = true) == true) {
                        controller.webView?.evaluateJavascript(
                            dev.veyra.tv.browser.filter.SponsorBlockClient.buildYouTubeTvBridgeScript(),
                            null
                        )
                    }
                },
                TvSideDrawerController.DrawerItem.Action(
                    iconRes = R.drawable.ic_nav_fullscreen,
                    title = "Video Quality",
                    subtitle = dev.veyra.tv.browser.media.MediaCapabilityProbe.getCapability(this).formatCapabilityBadge(),
                    badge = BrowserPreferences.getVideoQualityMode(this).label,
                    badgeActive = BrowserPreferences.getVideoQualityMode(this) != BrowserPreferences.VideoQualityMode.CAP_1080P,
                    dismissOnClick = false
                ) { handle ->
                    cycleVideoQualityMode(handle, withReloadAction = false)
                },
                TvSideDrawerController.DrawerItem.Action(
                    iconRes = R.drawable.ic_nav_phone_remote,
                    title = "Phone Remote",
                    badge = if (lanRemoteServer?.isActuallyRunning() == true) "ON" else "OFF",
                    badgeActive = lanRemoteServer?.isActuallyRunning() == true
                ) {
                    openPhoneRemoteDialog()
                },
                TvSideDrawerController.DrawerItem.Action(
                    iconRes = R.drawable.ic_ref_pointer,
                    title = "Virtual Pointer Mode",
                    badge = if (pointerController.isPointerModeActive) "ON" else "OFF",
                    badgeActive = pointerController.isPointerModeActive,
                    dismissOnClick = false
                ) { handle ->
                    togglePointerMode()
                    handle.updateBadge(
                        if (pointerController.isPointerModeActive) "ON" else "OFF",
                        pointerController.isPointerModeActive
                    )
                },
                TvSideDrawerController.DrawerItem.Action(
                    iconRes = R.drawable.ic_ref_trash,
                    title = "Storage & Cache",
                    badge = cacheSize,
                    dismissOnClick = false
                ) {
                    showCacheManagerDialog(pushToBackStack = true)
                }
            )
        )
    }

    private fun showEasyTvSignInDrawer(pushToBackStack: Boolean = false) {
        sideDrawerController.showMenu(
            title = "Easy TV Sign-In",
            subtitle = "No typing required",
            pushToBackStack = pushToBackStack,
            items = listOf(
                TvSideDrawerController.DrawerItem.Action(
                    iconRes = R.drawable.ic_nav_qr_login,
                    title = "YouTube TV",
                    badge = "QR Code"
                ) { loadWebPage("https://www.youtube.com/tv") },
                TvSideDrawerController.DrawerItem.Action(
                    iconRes = R.drawable.ic_nav_qr_login,
                    title = "Amazon Prime Video",
                    badge = "Sign-In"
                ) { loadWebPage("https://www.primevideo.com/signin") },
                TvSideDrawerController.DrawerItem.Action(
                    iconRes = R.drawable.ic_nav_qr_login,
                    title = "Hotstar",
                    badge = "QR Code"
                ) { loadWebPage("https://www.hotstar.com/in/subscribe/sign-in") },
                TvSideDrawerController.DrawerItem.Action(
                    iconRes = R.drawable.ic_nav_qr_login,
                    title = "Disney+",
                    badge = "8-Digit"
                ) { loadWebPage("https://www.disneyplus.com/begin") },
                TvSideDrawerController.DrawerItem.Action(
                    iconRes = R.drawable.ic_nav_qr_login,
                    title = "Netflix TV",
                    badge = "TV Code"
                ) { loadWebPage("https://www.netflix.com/tv8") }
            )
        )
    }

    private fun showCacheManagerDialog(pushToBackStack: Boolean = false) {
        val currentSize = CacheManager.formatSize(CacheManager.measureTotalCacheBytes(this))
        sideDrawerController.showMenu(
            title = "Storage & Cache",
            subtitle = "Current usage: $currentSize",
            pushToBackStack = pushToBackStack,
            items = listOf(
                TvSideDrawerController.DrawerItem.Action(
                    iconRes = R.drawable.ic_ref_trash,
                    title = "Clear Cache (Keep Logins)",
                    badge = currentSize,
                    dismissOnClick = false
                ) { handle ->
                    CacheManager.clearSafeCache(
                        context = this,
                        webView = controller.webView,
                        isFullscreenPlaying = { webChromeClient.isFullscreen }
                    ) { freedBytes ->
                        val freedText = CacheManager.formatSize(freedBytes)
                        val remaining = CacheManager.formatSize(CacheManager.measureTotalCacheBytes(this))
                        handle.updateBadge(remaining, false)
                        updateHeroCard()
                        showHudToast("Cleared $freedText cache (logins preserved)")
                    }
                },
                TvSideDrawerController.DrawerItem.Action(
                    iconRes = R.drawable.ic_ref_trash,
                    title = "Reset All Site Data",
                    isDestructive = true,
                    dismissOnClick = false
                ) {
                    sideDrawerController.showConfirmation(
                        title = "Sign Out Everywhere?",
                        message = "This will sign you out of YouTube, Hotstar, Prime Video, and all other websites, and wipe all site data.",
                        confirmLabel = "Reset Everything",
                        cancelLabel = "Cancel",
                        isDestructive = true,
                        pushToBackStack = true
                    ) {
                        CacheManager.resetAllSiteData(
                            context = this,
                            webView = controller.webView,
                            isFullscreenPlaying = { webChromeClient.isFullscreen }
                        ) {
                            showHudToast("All site data and logins cleared")
                        }
                    }
                }
            )
        )
    }

    // --- Bookmarks Feature Implementation ---

    private fun updateBookmarkButtonState(url: String?) {
        val current = url ?: controller.webView?.url ?: ""
        val isBookmarked = BrowserPreferences.isBookmarked(this, current)
        if (isBookmarked) {
            binding.btnNavBookmark.setImageResource(R.drawable.ic_nav_bookmark_filled)
            binding.btnNavBookmark.setColorFilter(getColor(R.color.accent_primary))
        } else {
            binding.btnNavBookmark.setImageResource(R.drawable.ic_nav_bookmark)
            binding.btnNavBookmark.setColorFilter(getColor(R.color.icon_default))
        }
    }

    private fun toggleBookmarkCurrentPage() {
        if (binding.homeContainer.visibility == View.VISIBLE) {
            showHudToast("Open a website first to bookmark it")
            return
        }
        val url = controller.webView?.url?.takeIf { it.isNotBlank() } ?: controller.currentUrl ?: ""
        if (url.isBlank() || url == "about:blank") {
            showHudToast("No active web page to bookmark")
            return
        }
        val title = controller.webView?.title?.takeIf { it.isNotBlank() } ?: UrlHandler.extractHost(url)
        if (BrowserPreferences.isBookmarked(this, url)) {
            BrowserPreferences.removeBookmark(this, url)
            updateBookmarkButtonState(url)
            showHudToast(getString(R.string.bookmark_removed))
        } else {
            BrowserPreferences.addBookmark(this, url, title)
            updateBookmarkButtonState(url)
            showHudToast("${getString(R.string.bookmark_added)}: $title")
        }
        refreshBookmarksShelf()
    }

    private fun refreshBookmarksShelf() {
        val bookmarks = BrowserPreferences.getBookmarks(this)

        if (bookmarks.isEmpty()) {
            binding.tvHomeBookmarksCount.text = getString(R.string.home_bookmarks)
            binding.sectionBookmarksHeader.visibility = View.GONE
            binding.scrollShelfBookmarks.visibility = View.GONE
            binding.containerBookmarks.removeAllViews()
            updateDpadFocusGraph()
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

        for ((index, itemView) in bookmarkViews.withIndex()) {
            TvMotionHelper.attachTvFocusAnimation(
                itemView,
                scaleFactor = 1.05f,
                parentHorizontalScroll = binding.scrollShelfBookmarks,
                parentVerticalScroll = binding.homeContainer,
                onFocusChanged = { _, hasFocus ->
                    dev.veyra.tv.browser.engine.SpeculativeLoadManager.onTileFocusChanged(bookmarks[index].url, hasFocus)
                }
            )
        }

        updateDpadFocusGraph()
    }

    private fun toggleShield() {
        val enabled = !ContentBlocker.isEnabled
        ContentBlocker.isEnabled = enabled
        BrowserPreferences.setContentBlockerEnabled(this, enabled)
        SecurityPolicy.syncShieldDocumentStartScript(
            controller.webView,
            enabled,
            BrowserPreferences.getShieldLevel(this)
        )
        updateShieldStatusUI(enabled)
        val msg = if (enabled) "Ad & Tracker Shield: ACTIVE" else "Ad & Tracker Shield: PAUSED"
        showHudToast(msg)
    }

    private fun applyAutoPointerModeForUrl(url: String) {
        if (url.isBlank() || url == "about:blank") return
        val savedMode = BrowserPreferences.getSiteMemory(this, url)?.inputMode
        if (savedMode != null) {
            pointerOverrideHost = null
            applyInputMode(savedMode, persistForCurrentSite = false, showToast = false)
            if (savedMode == BrowserPreferences.SiteInputMode.DPAD &&
                !isTvAppUrl(url) &&
                binding.browserContainer.visibility == View.VISIBLE
            ) {
                val host = UrlHandler.extractHost(url).lowercase()
                if (host.isNotBlank() && host != lastDpadModeHintHost) {
                    lastDpadModeHintHost = host
                    showHudToast("D-Pad Mode • Hold OK for cursor")
                }
            }
            return
        }
        val host = UrlHandler.extractHost(url).lowercase()
        if (host.isNotBlank() && host == pointerOverrideHost) {
            updatePointerStatusUI(pointerController.isPointerModeActive)
            return
        }
        pointerOverrideHost = null
        val desiredMode = if (isTvAppUrl(url)) {
            BrowserPreferences.SiteInputMode.DPAD
        } else {
            BrowserPreferences.SiteInputMode.POINTER
        }
        applyInputMode(desiredMode, persistForCurrentSite = false, showToast = false)
    }

    private fun applyInputMode(
        mode: BrowserPreferences.SiteInputMode,
        persistForCurrentSite: Boolean,
        showToast: Boolean
    ) {
        currentInputMode = mode
        when (mode) {
            BrowserPreferences.SiteInputMode.POINTER -> {
                if (!pointerController.isPointerModeActive) {
                    pointerController.setPointerMode(true)
                }
            }
            BrowserPreferences.SiteInputMode.DPAD -> {
                if (pointerController.isPointerModeActive) {
                    pointerController.setPointerMode(false)
                }
                if (binding.browserContainer.visibility == View.VISIBLE) {
                    restoreNonCursorFocus()
                }
            }
        }
        updatePointerStatusUI(pointerController.isPointerModeActive)
        if (persistForCurrentSite) {
            val currentUrl = controller.webView?.url
            if (!currentUrl.isNullOrBlank() && currentUrl != "about:blank") {
                BrowserPreferences.updateSiteMemory(this, currentUrl, inputMode = mode)
            }
        }
        if (showToast) {
            val label = when (mode) {
                BrowserPreferences.SiteInputMode.DPAD -> "Input Mode: Native D-Pad"
                BrowserPreferences.SiteInputMode.POINTER -> "Input Mode: Virtual Pointer"
            }
            showHudToast(label)
        }
    }

    private fun applySiteZoomCss(zoomPercent: Int) {
        val wv = controller.webView ?: return
        val js = if (zoomPercent == 100) {
            "(function(){try{document.documentElement.style.zoom='';}catch(e){}})();"
        } else {
            "(function(){try{document.documentElement.style.zoom='${zoomPercent.coerceIn(75, 150)}%';}catch(e){}})();"
        }
        wv.evaluateJavascript(js, null)
    }

    private fun applyPerSitePageMemoryOnLoad(url: String) {
        val siteMem = BrowserPreferences.getSiteMemory(this, url)
        if (siteMem != null && siteMem.zoomPercent != 100) {
            applySiteZoomCss(siteMem.zoomPercent)
        }
        if (siteMem?.autoFullscreen == true) {
            val fsJs = """
                (function(){
                    try {
                        if (window.__veyraAutoFsHooked) return;
                        window.__veyraAutoFsHooked = true;
                        var triggered = false;
                        document.addEventListener('play', function(e) {
                            if (triggered) return;
                            var v = e && e.target;
                            if (!v || v.tagName !== 'VIDEO') return;
                            if (document.fullscreenElement || document.webkitFullscreenElement) return;
                            triggered = true;
                            var target = v.closest('.html5-video-player, #movie_player, [class*="player"], [data-testid*="player"]') || v;
                            if (target.requestFullscreen) {
                                Promise.resolve(target.requestFullscreen()).catch(function() {
                                    if (v.webkitEnterFullscreen) v.webkitEnterFullscreen();
                                });
                            } else if (v.webkitEnterFullscreen) {
                                v.webkitEnterFullscreen();
                            }
                        }, true);
                    } catch(e) {}
                })();
            """.trimIndent()
            controller.webView?.evaluateJavascript(fsJs, null)
        }
    }

    private fun restoreNonCursorFocus() {
        when {
            webChromeClient.isFullscreen -> {
                binding.fullscreenContainer.getChildAt(0)?.requestFocus()
            }
            isWebErrorOverlayVisible -> {
                btnWebErrorRetryView?.requestFocus()
            }
            binding.browserContainer.visibility == View.VISIBLE -> {
                controller.webView?.requestFocus()
            }
            binding.homeContainer.visibility == View.VISIBLE -> {
                val restoreTarget = lastFocusedHomeView?.takeIf { it.isShown && it.isFocusable }
                    ?: binding.btnTileSettings.takeIf { it.isShown && it.isFocusable }
                    ?: defaultHomeFocusTarget()
                restoreTarget.requestFocus()
            }
        }
    }

    private fun togglePointerMode() {
        val active = pointerController.togglePointerMode()
        currentInputMode = if (active) {
            BrowserPreferences.SiteInputMode.POINTER
        } else {
            BrowserPreferences.SiteInputMode.DPAD
        }
        if (binding.browserContainer.visibility == View.VISIBLE) {
            val currentHost = UrlHandler.extractHost(controller.webView?.url ?: "").lowercase()
            pointerOverrideHost = currentHost.takeIf { it.isNotBlank() }
        }
        updatePointerStatusUI(active)
        val message = if (active) {
            "Virtual Pointer: ON (D-pad cursor)"
        } else {
            "Virtual Pointer: OFF (Remote Focus Mode)"
        }
        showHudToast(message)
        if (!active) {
            restoreNonCursorFocus()
        }
    }

    private fun updatePointerStatusUI(active: Boolean) {
        binding.btnNavPointer.isSelected = active
        val tint = ContextCompat.getColorStateList(this, if (active) R.color.icon_active else R.color.icon_default)
        binding.btnNavPointer.imageTintList = tint
    }

    private fun updateShieldStatusUI(enabled: Boolean) {
        updateHeaderShieldIcon(enabled)
    }

    private fun showDeleteBookmarkDialog(bm: Bookmark) {
        sideDrawerController.showConfirmation(
            title = "Remove Bookmark?",
            message = "Do you want to delete bookmark for \"${bm.title}\"?",
            confirmLabel = "Remove",
            cancelLabel = "Cancel",
            isDestructive = true
        ) {
            BrowserPreferences.removeBookmark(this, bm.url)
            updateBookmarkButtonState(controller.webView?.url)
            refreshBookmarksShelf()
            showHudToast(getString(R.string.bookmark_removed))
        }
    }

    private fun showBookmarksDialog() {
        val bookmarks = BrowserPreferences.getBookmarks(this)
        if (bookmarks.isEmpty()) {
            showHudToast("No saved bookmarks yet")
            return
        }
        sideDrawerController.showMenu(
            title = "Saved Bookmarks",
            subtitle = "${bookmarks.size} saved",
            items = bookmarks.map { bm ->
                val host = UrlHandler.extractHost(bm.url)
                TvSideDrawerController.DrawerItem.Action(
                    iconRes = R.drawable.ic_nav_bookmark,
                    title = bm.title.ifBlank { host },
                    badge = host.take(16),
                    dismissOnClick = false
                ) {
                    sideDrawerController.showMenu(
                        title = bm.title.ifBlank { host },
                        subtitle = host,
                        pushToBackStack = true,
                        items = listOf(
                            TvSideDrawerController.DrawerItem.Action(
                                iconRes = R.drawable.ic_ref_globe,
                                title = "Open",
                                badge = "Go"
                            ) {
                                loadWebPage(bm.url)
                            },
                            TvSideDrawerController.DrawerItem.Action(
                                iconRes = R.drawable.ic_ref_trash,
                                title = "Remove Bookmark",
                                badge = "Delete",
                                isDestructive = true
                            ) {
                                showDeleteBookmarkDialog(bm)
                            }
                        )
                    )
                }
            }
        )
    }

    private var activeNavTabIndex: Int = 0
    private var lastFocusedHomeView: View? = null
    private var tabsOpenerView: View? = null
    private var historyOpenerView: View? = null

    private fun animateTabTransition(outgoing: View?, incoming: View, targetIndex: Int) {
        val slidePx = 24f * resources.displayMetrics.density
        val forward = targetIndex >= activeNavTabIndex
        val outOffset = if (forward) -slidePx else slidePx
        val inOffset = if (forward) slidePx else -slidePx
        val interp = android.view.animation.DecelerateInterpolator()

        if (outgoing != null && outgoing !== incoming && outgoing.visibility == View.VISIBLE) {
            outgoing.animate().cancel()
            outgoing.animate()
                .translationX(outOffset)
                .setDuration(150L)
                .setInterpolator(interp)
                .withEndAction {
                    outgoing.visibility = View.GONE
                    outgoing.translationX = 0f
                }
                .start()
        } else if (outgoing != null && outgoing !== incoming) {
            outgoing.visibility = View.GONE
        }

        incoming.animate().cancel()
        incoming.translationX = inOffset
        incoming.visibility = View.VISIBLE
        incoming.animate()
            .translationX(0f)
            .setDuration(150L)
            .setInterpolator(interp)
            .start()

        activeNavTabIndex = targetIndex
    }

    private fun isHistoryPageVisible(): Boolean = historyPageView?.visibility == View.VISIBLE

    private fun isTabsPageVisible(): Boolean = tabsPageView?.visibility == View.VISIBLE

    private fun ensureHistoryPageInflated(): View {
        historyPageView?.let { return it }
        val inflated = binding.stubHistoryPage.inflate()
        historyPageView = inflated
        tvHistoryCountView = inflated.findViewById(R.id.tvHistoryCount)
        btnClearHistoryView = inflated.findViewById(R.id.btnClearHistory)
        layoutHistoryEmptyView = inflated.findViewById(R.id.layoutHistoryEmpty)
        rvHistoryItemsView = inflated.findViewById(R.id.rvHistoryItems)

        val adapter = TvHistoryAdapter(
            bindIcon = { iconView, url -> applyOttOrFavicon(iconView, url, R.drawable.ic_ref_globe) },
            onOpenUrl = { url -> loadWebPage(url) },
            onDeleteItem = { item ->
                BrowserPreferences.removeHistoryItem(this, item.id)
                renderHistoryPage()
            }
        )
        historyAdapter = adapter
        rvHistoryItemsView?.apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            this.adapter = adapter
            itemAnimator = null
        }

        btnClearHistoryView?.let { btn ->
            TvMotionHelper.attachTvFocusAnimation(btn, scaleFactor = 1.05f, elevationDp = 0f)
            btn.setOnClickListener {
                sideDrawerController.showConfirmation(
                    title = "Clear Browsing History",
                    message = "Are you sure you want to delete all visited websites and streaming history?",
                    confirmLabel = "Clear All",
                    cancelLabel = "Cancel",
                    isDestructive = true
                ) {
                    BrowserPreferences.clearHistory(this)
                    renderHistoryPage()
                    showHudToast("History cleared")
                }
            }
        }
        return inflated
    }

    private fun ensureTabsPageInflated(): View {
        tabsPageView?.let { return it }
        val inflated = binding.stubTabsPage.inflate()
        tabsPageView = inflated
        tvTabsCountView = inflated.findViewById(R.id.tvTabsCount)
        btnTabsReopenClosedView = inflated.findViewById(R.id.btnTabsReopenClosed)
        btnTabsNewTabView = inflated.findViewById(R.id.btnTabsNewTab)
        btnTabsCloseAllView = inflated.findViewById(R.id.btnTabsCloseAll)
        rvTabCardsView = inflated.findViewById(R.id.rvTabCards)

        val adapter = TvTabsAdapter(
            bindFavicon = { favView, url -> applyOttOrFavicon(favView, url, R.drawable.ic_ref_globe) },
            onSwitchTab = { tab ->
                BrowserPreferences.setActiveTab(this, tab.id)
                loadWebPage(tab.url)
            },
            onTabOptions = { tab ->
                showTabOptionsDrawer(tab)
            }
        )
        tabsAdapter = adapter
        rvTabCardsView?.apply {
            layoutManager = LinearLayoutManager(this@MainActivity, LinearLayoutManager.HORIZONTAL, false)
            this.adapter = adapter
            itemAnimator = null
        }

        btnTabsReopenClosedView?.let { btn ->
            TvMotionHelper.attachTvFocusAnimation(btn, scaleFactor = 1.05f, elevationDp = 0f)
            btn.setOnClickListener {
                reopenLastClosedTab()
            }
        }
        btnTabsNewTabView?.let { btn ->
            TvMotionHelper.attachTvFocusAnimation(btn, scaleFactor = 1.05f, elevationDp = 0f)
            btn.setOnClickListener {
                searchModalController.show()
            }
        }
        btnTabsCloseAllView?.let { btn ->
            TvMotionHelper.attachTvFocusAnimation(btn, scaleFactor = 1.05f, elevationDp = 0f)
            btn.setOnClickListener {
                BrowserPreferences.saveTabs(this, listOf(TabSession(url = "https://www.google.com", title = "New Tab", isActive = true)))
                renderTabsPage()
                showHudToast("Closed all tabs")
            }
        }
        return inflated
    }

    private fun showTabOptionsDrawer(tab: TabSession) {
        val host = UrlHandler.extractDisplayHost(tab.url).ifBlank { tab.url }
        sideDrawerController.showMenu(
            title = tab.title.ifBlank { host },
            subtitle = host,
            items = listOf(
                TvSideDrawerController.DrawerItem.Action(
                    iconRes = R.drawable.ic_ref_play,
                    title = "Switch to Tab"
                ) {
                    BrowserPreferences.setActiveTab(this, tab.id)
                    loadWebPage(tab.url)
                },
                TvSideDrawerController.DrawerItem.Action(
                    iconRes = R.drawable.ic_ref_trash,
                    title = "Close Tab",
                    isDestructive = true
                ) {
                    pushClosedTab(tab.url, tab.title)
                    BrowserPreferences.closeTab(this, tab.id)
                    renderTabsPage()
                    val label = tab.title.ifBlank { UrlHandler.extractDisplayHost(tab.url) }.take(22)
                    showActionHudPill("Closed $label", "Undo", 5_000L) {
                        reopenLastClosedTab()
                    }
                }
            )
        )
    }

    fun showHomePage(restoreFocusTarget: View? = null) {
        selectNavPill(binding.btnNavPillHome)
        binding.imgHeroWatermark.visibility = View.VISIBLE
        restoreStreamingRowLayerIfUnfocused()
        val outgoing = when {
            isHistoryPageVisible() -> historyPageView
            isTabsPageVisible() -> tabsPageView
            else -> null
        }
        animateTabTransition(outgoing, binding.layoutHomeMainContent, 0)
        binding.homeContainer.scrollTo(0, 0)
        updateDpadFocusGraph()
        if (!pointerController.isPointerModeActive) {
            val target = restoreFocusTarget?.takeIf { it.isShown && it.isFocusable }
                ?: defaultHomeFocusTarget()
            target.requestFocus()
        }
    }

    fun showHistoryPage(opener: View? = binding.btnNavPillHistory) {
        historyOpenerView = opener ?: binding.btnNavPillHistory
        selectNavPill(binding.btnNavPillHistory)
        binding.imgHeroWatermark.visibility = View.GONE
        val page = ensureHistoryPageInflated()
        val outgoing = when {
            binding.layoutHomeMainContent.visibility == View.VISIBLE -> binding.layoutHomeMainContent
            isTabsPageVisible() -> tabsPageView
            else -> null
        }
        animateTabTransition(outgoing, page, 3)
        binding.homeContainer.scrollTo(0, 0)
        page.post {
            renderHistoryPage()
            updateDpadFocusGraph()
        }
    }

    fun showTabsPage(opener: View? = binding.btnNavPillTabs) {
        tabsOpenerView = opener ?: binding.btnNavPillTabs
        selectNavPill(binding.btnNavPillTabs)
        binding.imgHeroWatermark.visibility = View.GONE
        val page = ensureTabsPageInflated()
        val outgoing = when {
            binding.layoutHomeMainContent.visibility == View.VISIBLE -> binding.layoutHomeMainContent
            isHistoryPageVisible() -> historyPageView
            else -> null
        }
        animateTabTransition(outgoing, page, 4)
        binding.homeContainer.scrollTo(0, 0)
        page.post {
            renderTabsPage()
            updateDpadFocusGraph()
        }
    }

    private fun renderHistoryPage() {
        val page = historyPageView ?: return
        val history = BrowserPreferences.getHistory(this)
        tvHistoryCountView?.text = "${history.size} ${if (history.size == 1) "item" else "items"}"

        if (history.isEmpty()) {
            layoutHistoryEmptyView?.visibility = View.VISIBLE
            rvHistoryItemsView?.visibility = View.GONE
            btnClearHistoryView?.visibility = View.GONE
            historyAdapter?.submitList(emptyList())
            binding.btnNavPillHistory.requestFocus()
            return
        }

        layoutHistoryEmptyView?.visibility = View.GONE
        rvHistoryItemsView?.visibility = View.VISIBLE
        btnClearHistoryView?.visibility = View.VISIBLE
        val shouldFocusFirst = page.findFocus() == null
        historyAdapter?.submitList(history) {
            if (shouldFocusFirst) {
                rvHistoryItemsView?.post {
                    rvHistoryItemsView?.findViewHolderForAdapterPosition(0)?.itemView
                        ?.findViewById<View>(R.id.rowHistoryRoot)?.requestFocus()
                }
            }
        }
    }

    private fun renderTabsPage() {
        if (tabsPageView == null) return
        val tabs = BrowserPreferences.getTabs(this)
        updateTabsPillLabel()
        tvTabsCountView?.text = "${tabs.size} ${if (tabs.size == 1) "open tab" else "open tabs"}"
        btnTabsReopenClosedView?.visibility = if (closedTabsRing.isNotEmpty()) View.VISIBLE else View.GONE

        val activeIdx = tabs.indexOfFirst { it.isActive }.let { if (it >= 0) it else 0 }
        tabsAdapter?.submitList(tabs) {
            if (tabs.isNotEmpty()) {
                rvTabCardsView?.scrollToPosition(activeIdx)
                rvTabCardsView?.post {
                    rvTabCardsView?.findViewHolderForAdapterPosition(activeIdx)?.itemView?.requestFocus()
                }
            }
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

    private val continueWatchingRateLimiter =
        dev.veyra.tv.browser.storage.ContinueWatchingValidator.RateLimiter()

    @Keep
    private inner class ContinueWatchingBridge {
        @Keep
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
            val validated = dev.veyra.tv.browser.storage.ContinueWatchingValidator.validatePlaybackArgs(
                rawTitle = rawTitle,
                currentTimeSec = currentTimeSec,
                durationSec = durationSec,
                posterUrl = posterUrl,
                relX = relX,
                relY = relY,
                relW = relW,
                relH = relH
            ) ?: return
            if (!continueWatchingRateLimiter.allowGlobal()) return
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                val rawUrl = controller.webView?.url
                val candidateUrl = if (controller.isAuthOrTrapUrl(rawUrl) && !controller.lastTvEntryUrl.isNullOrBlank()) {
                    controller.lastTvEntryUrl
                } else {
                    rawUrl
                }
                val url = dev.veyra.tv.browser.storage.ContinueWatchingValidator.sanitizeHttpUrl(candidateUrl)
                    ?: return@runOnUiThread
                if (!continueWatchingRateLimiter.allowUrl(url)) return@runOnUiThread
                val host = UrlHandler.extractDomain(url)
                val genericPlayerTitles = setOf("streamvin", "vidsrc", "filemoon", "embed", "player", "video")
                val candidateTitle = validated.sanitizedTitle?.takeIf {
                    it.lowercase() !in genericPlayerTitles
                } ?: dev.veyra.tv.browser.storage.ContinueWatchingValidator.sanitizeTitleInput(controller.webView?.title)
                val title = UrlHandler.sanitizeTitle(
                    candidateTitle,
                    fallback = UrlHandler.extractDomain(url).ifEmpty { url }
                ).take(dev.veyra.tv.browser.storage.ContinueWatchingValidator.MAX_TITLE_LENGTH)
                val cur = validated.progressSeconds
                val dur = validated.durationSeconds
                android.util.Log.i("VeyraCW", "reportPlayback host=${UrlHandler.extractHostForLog(url)} cur=$cur dur=$dur title=$title")
                val resolvedThumbUrl = ContinueWatchingThumbCache.extractYouTubeThumbnailUrl(url)
                    ?: validated.posterUrl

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
                }
                if (binding.homeContainer.visibility == View.VISIBLE) {
                    refreshContinueWatchingShelf()
                }
            }
        }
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
        lastFocusedCwCard = null
        val container = binding.containerContinueWatching
        container.removeAllViews()

        binding.cardHeroContinue.visibility = View.VISIBLE

        if (items.isEmpty()) {
            lastFocusedCwPosition = -1
            binding.layoutContinueWatchingSection.visibility = View.GONE
            updateDpadFocusGraph()
            return
        }

        if (lastFocusedCwPosition >= items.size) {
            lastFocusedCwPosition = items.lastIndex
        }

        binding.layoutContinueWatchingSection.visibility = View.VISIBLE
        val density = resources.displayMetrics.density
        val cardMarginEndPx = (12 * density).toInt()
        val cardWidthPx = (200 * density).toInt()
        val cardHeightPx = (106 * density).toInt()

        items.forEachIndexed { index, item ->
            val card = createContinueWatchingCard(item, index, cardWidthPx, cardHeightPx, cardMarginEndPx, index == items.lastIndex)
            container.addView(card)
        }

        updateDpadFocusGraph()
    }

    private fun createContinueWatchingCard(
        item: BrowserPreferences.ContinueWatchingItem,
        index: Int,
        widthPx: Int,
        heightPx: Int,
        marginEndPx: Int,
        isLast: Boolean
    ): FrameLayout {
        val density = resources.displayMetrics.density
        val footerHeightPx = (48 * density).toInt()
        val card = FrameLayout(this).apply {
            id = View.generateViewId()
            layoutParams = LinearLayout.LayoutParams(widthPx, heightPx + footerHeightPx).apply {
                marginEnd = if (isLast) 0 else marginEndPx
            }
            isFocusable = true
            isFocusableInTouchMode = true
            isClickable = true
            nextFocusUpId = R.id.btnHeroResume
            nextFocusDownId = R.id.tileYoutube
            background = buildContinueWatchingCardBackground(density)
            foreground = buildContinueWatchingFocusBorder(density)
            clipToOutline = true
        }

        val cardColumn = LinearLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            orientation = LinearLayout.VERTICAL
        }

        val thumbContainer = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                heightPx
            )
        }

        val thumbView = ImageView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            scaleType = ImageView.ScaleType.CENTER_CROP
            visibility = View.GONE
        }
        thumbContainer.addView(thumbView)

        val cachedThumb = ContinueWatchingThumbCache.loadThumbnail(this@MainActivity, item) { loadedBmp ->
            if (!isFinishing && !isDestroyed && !loadedBmp.isRecycled) {
                thumbView.setImageBitmap(loadedBmp)
                thumbView.visibility = View.VISIBLE
                thumbContainer.background = null
            }
        }
        if (cachedThumb != null && !cachedThumb.isRecycled) {
            thumbView.setImageBitmap(cachedThumb)
            thumbView.visibility = View.VISIBLE
            thumbContainer.background = null
        } else {
            thumbContainer.background = buildDomainGradientDrawable(item.domain)
        }

        // Top row: favicon + domain inside a crisp #D90B0B0B micro-bar
        val topRow = LinearLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.START
            ).apply {
                val m = (8 * density).toInt()
                setMargins(m, m, m, 0)
            }
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val chipPadH = (6 * density).toInt()
            val chipPadV = (3 * density).toInt()
            setPadding(chipPadH, chipPadV, chipPadH, chipPadV)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#D90B0B0B"))
                cornerRadius = 3f * density
                setStroke((1 * density).toInt().coerceAtLeast(1), Color.parseColor("#2A2A2A"))
            }
        }

        val faviconSize = (16 * density).toInt()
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
            textSize = 12f
            includeFontPadding = false
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 3f * density
                setColor(ContextCompat.getColor(this@MainActivity, R.color.border_strong))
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

        val cached = FaviconCache.get(this@MainActivity, item.domain, faviconSize) { loadedBmp ->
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
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            maxWidth = (152 * density).toInt()
            text = item.domain.ifBlank { "web" }
            textSize = 12f
            includeFontPadding = false
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
        }

        topRow.addView(faviconSlot)
        topRow.addView(domainView)
        thumbContainer.addView(topRow)

        // 2dp progress bar pinned flush along the seam between thumbnail and footer band
        if (item.durationSeconds > 0L) {
            val pct = (item.progressSeconds.toFloat() / item.durationSeconds.toFloat()).coerceIn(0.03f, 1f)
            val barTrack = FrameLayout(this).apply {
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    (2 * density).toInt().coerceAtLeast(2),
                    Gravity.BOTTOM
                )
                setBackgroundColor(ContextCompat.getColor(this@MainActivity, R.color.border_subtle))
            }
            val barFill = View(this).apply {
                layoutParams = FrameLayout.LayoutParams(
                    (widthPx * pct).toInt().coerceAtLeast((6 * density).toInt()),
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
                setBackgroundColor(ContextCompat.getColor(this@MainActivity, R.color.accent_primary))
            }
            barTrack.addView(barFill)
            thumbContainer.addView(barTrack)
        }

        val restingTitleColor = Color.parseColor("#A8A8A8")
        val focusedTitleColor = Color.parseColor("#EAEAEA")
        val footerBand = LinearLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                footerHeightPx
            )
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            val padH = (10 * density).toInt()
            val padV = (4 * density).toInt()
            setPadding(padH, padV, padH, padV)
        }

        val titleView = TextView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            text = UrlHandler.sanitizeTitle(
                item.cleanedTitle,
                fallback = item.domain.ifBlank { item.url }
            )
            textSize = 14f
            includeFontPadding = false
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(restingTitleColor)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }

        footerBand.addView(titleView)
        cardColumn.addView(thumbContainer)
        cardColumn.addView(footerBand)
        card.addView(cardColumn)

        TvMotionHelper.attachTvFocusAnimation(
            view = card,
            scaleFactor = 1.02f,
            elevationDp = 0f,
            parentHorizontalScroll = binding.scrollShelfContinueWatching,
            parentVerticalScroll = binding.homeContainer,
            onFocusChanged = { focusedView, hasFocus ->
                dev.veyra.tv.browser.engine.SpeculativeLoadManager.onTileFocusChanged(item.url, hasFocus)
                titleView.setTextColor(if (hasFocus) focusedTitleColor else restingTitleColor)
                if (hasFocus) {
                    lastFocusedCwPosition = index
                    updateContinueWatchingFocusTransition(binding.containerContinueWatching, focusedView)
                    scheduleHeroSyncToItem(item)
                } else {
                    scheduleHeroRevertToRecent()
                }
            }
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
        sideDrawerController.showConfirmation(
            title = "Remove from Continue Watching",
            message = "Remove \"${item.cleanedTitle}\"?",
            confirmLabel = "Remove",
            cancelLabel = "Cancel",
            isDestructive = true
        ) {
            BrowserPreferences.removeContinueWatchingItem(this, item.url)
            refreshContinueWatchingShelf()
        }
    }

    private fun updateContinueWatchingFocusTransition(container: LinearLayout, incoming: View) {
        val outgoing = lastFocusedCwCard
        if (outgoing == null) {
            for (i in 0 until container.childCount) {
                val child = container.getChildAt(i)
                child.alpha = if (child === incoming) 1.0f else 0.78f
            }
        } else if (outgoing !== incoming) {
            outgoing.alpha = 0.78f
            incoming.alpha = 1.0f
        } else {
            incoming.alpha = 1.0f
        }
        lastFocusedCwCard = incoming
    }

    private fun resetContinueWatchingRowAlpha(container: LinearLayout) {
        if (lastFocusedCwCard == null) return
        lastFocusedCwCard = null
        for (i in 0 until container.childCount) {
            container.getChildAt(i).alpha = 1.0f
        }
    }

    private fun buildContinueWatchingCardBackground(density: Float): GradientDrawable {
        return GradientDrawable().apply {
            cornerRadius = 4f * density
            setColor(Color.parseColor("#141414"))
        }
    }

    private fun buildContinueWatchingFocusBorder(density: Float): StateListDrawable {
        val strokeFocusPx = (2 * density).toInt().coerceAtLeast(2)
        val strokeSubtlePx = (1 * density).toInt().coerceAtLeast(1)

        val focused = GradientDrawable().apply {
            cornerRadius = 4f * density
            setColor(Color.TRANSPARENT)
            setStroke(strokeFocusPx, ContextCompat.getColor(this@MainActivity, R.color.focus_ring))
        }
        val normal = GradientDrawable().apply {
            cornerRadius = 4f * density
            setColor(Color.TRANSPARENT)
            setStroke(strokeSubtlePx, ContextCompat.getColor(this@MainActivity, R.color.border_subtle))
        }

        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(intArrayOf(), normal)
        }
    }

    private fun buildDomainGradientDrawable(domain: String): GradientDrawable {
        val palettes = arrayOf(
            intArrayOf(Color.parseColor("#161616"), Color.parseColor("#0D0D0D")),
            intArrayOf(Color.parseColor("#1C1C1C"), Color.parseColor("#0D0D0D")),
            intArrayOf(Color.parseColor("#222222"), Color.parseColor("#0D0D0D")),
            intArrayOf(Color.parseColor("#1F1F1F"), Color.parseColor("#111111")),
            intArrayOf(Color.parseColor("#191919"), Color.parseColor("#0B0B0B"))
        )
        val idx = when {
            domain.contains("youtube") -> 0
            domain.contains("hotstar") -> 1
            else -> kotlin.math.abs(domain.hashCode()) % palettes.size
        }
        return GradientDrawable(GradientDrawable.Orientation.TL_BR, palettes[idx])
    }

    companion object {
        internal fun shouldAutoHideToolbar(
            drawerOpen: Boolean,
            searchOpen: Boolean,
            remoteOpen: Boolean,
            toolbarHasFocus: Boolean
        ): Boolean = !drawerOpen && !searchOpen && !remoteOpen && !toolbarHasFocus

        private const val MENU_AUTO_CLOSE_MS = 8_000L
        private const val HERO_SYNC_DELAY_MS = 180L
        private const val SHIELD_INACTIVE_ALPHA = 0.55f
        private const val TOP_UP_NAV_TRACKER_JS =
            "(function(){if(window.__veyraTopUpInstalled)return;window.__veyraTopUpInstalled=true;window.__veyraLastNavChange=Date.now();var mark=function(){window.__veyraLastNavChange=Date.now();};document.addEventListener('focusin',mark,true);document.addEventListener('scroll',mark,true);window.addEventListener('hashchange',mark,true);})();"
    }
}
