package dev.veyra.tv.browser.engine

import android.content.Context
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.webkit.PrefetchException
import androidx.webkit.Profile
import androidx.webkit.ProfileStore
import androidx.webkit.SpeculativeLoadingConfig
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import androidx.webkit.WebViewOutcomeReceiver
import androidx.webkit.WebViewStartUpConfig
import dev.veyra.tv.browser.navigation.UrlHandler
import java.net.URI
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Coordinates async Chromium startup and RAM-safe speculative loading on Android TV:
 * - Asynchronous WebView initialization off the main thread (`startUpWebView`)
 * - Immediate origin-level preconnect + QUIC hint on D-pad focus
 * - Debounced (~400 ms), HTTPS-only, capped HTML prefetch (`maxPrefetches = 2`, `prefetchTtlSeconds = 30`)
 *
 * Explicitly avoids `prerenderUrlAsync()` and unrestricted BFCache to protect the 1-2 GB TV RAM budget.
 */
object SpeculativeLoadManager {
    private const val TAG = "VeyraSpecLoad"
    const val PRECONNECT_DEBOUNCE_MS = 200L
    const val PREFETCH_DEBOUNCE_MS = 400L
    const val MAX_PREFETCHES = 2
    const val PREFETCH_TTL_SECONDS = 30

    private val startUpInvoked = AtomicBoolean(false)
    private val speculativeConfigApplied = AtomicBoolean(false)
    private val quicHintedOrigins: MutableSet<String> = Collections.synchronizedSet(HashSet())

    private val mainHandler = Handler(Looper.getMainLooper())
    private val backgroundExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "VeyraWebViewStartup").apply { isDaemon = true }
    }

    private var pendingPreconnectRunnable: Runnable? = null
    private var pendingPreconnectUrl: String? = null
    private var pendingPrefetchRunnable: Runnable? = null
    private var pendingPrefetchUrl: String? = null
    private var activeCancellationSignal: CancellationSignal? = null
    private var activePrefetchUrl: String? = null

    /**
     * Pure policy check: only non-blank HTTPS URLs with a valid host are eligible for prefetch.
     */
    fun isEligibleForPrefetch(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        return try {
            val uri = URI(url.trim())
            uri.scheme.equals("https", ignoreCase = true) && !uri.host.isNullOrBlank()
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Extracts canonical origin (`scheme://host[:port]`) for preconnect/QUIC hints.
     */
    fun extractOrigin(url: String?): String? {
        if (url.isNullOrBlank()) return null
        return try {
            val uri = URI(url.trim())
            val scheme = uri.scheme?.lowercase() ?: return null
            if (scheme != "https" && scheme != "http") return null
            val host = uri.host?.lowercase() ?: return null
            if (uri.port > 0 && !((scheme == "https" && uri.port == 443) || (scheme == "http" && uri.port == 80))) {
                "$scheme://$host:${uri.port}"
            } else {
                "$scheme://$host"
            }
        } catch (_: Throwable) {
            null
        }
    }

    fun markStarted() {
        startUpInvoked.set(true)
    }

    /**
     * Triggers Chromium initialization asynchronously off the main thread in Application.onCreate().
     */
    fun startUpAsync(context: Context) {
        if (!startUpInvoked.compareAndSet(false, true)) return
        val appContext = context.applicationContext
        val startMs = SystemClock.elapsedRealtime()
        try {
            val config = WebViewStartUpConfig.Builder(backgroundExecutor)
                .setShouldRunUiThreadStartUpTasks(false)
                .build()
            WebViewCompat.startUpWebView(
                appContext,
                config,
                WebViewCompat.WebViewStartUpCallback { result ->
                    val elapsed = SystemClock.elapsedRealtime() - startMs
                    Log.i(
                        "VeyraPerf",
                        "startUpWebView complete in ${elapsed}ms (totalUi=${result.totalTimeInUiThreadMillis}ms, maxBlocking=${result.maxTimePerTaskInUiThreadMillis}ms)"
                    )
                    ensureSpeculativeConfig()
                }
            )
        } catch (t: Throwable) {
            Log.w(TAG, "Async startUpWebView unavailable, falling back to lazy init: ${t.message}")
        }
    }

    private fun getDefaultProfileOrNull(): Profile? {
        return try {
            if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) return null
            ProfileStore.getInstance().getProfile(Profile.DEFAULT_PROFILE_NAME)
        } catch (_: Throwable) {
            null
        }
    }

    private fun ensureSpeculativeConfig() {
        if (speculativeConfigApplied.get()) return
        try {
            if (!WebViewFeature.isFeatureSupported(WebViewFeature.SPECULATIVE_LOADING_CONFIG)) return
            val profile = getDefaultProfileOrNull() ?: return
            if (speculativeConfigApplied.compareAndSet(false, true)) {
                val config = SpeculativeLoadingConfig.Builder()
                    .setMaxPrefetches(MAX_PREFETCHES)
                    .setPrefetchTtlSeconds(PREFETCH_TTL_SECONDS)
                    .build()
                profile.setSpeculativeLoadingConfig(config)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to apply SpeculativeLoadingConfig: ${t.message}")
        }
    }

    /**
     * Handles D-pad focus changes for OTT tiles, Continue Watching cards, and Bookmarks.
     * Debounces preconnect/QUIC by 200ms off the UI thread and HTML prefetch by 400ms
     * so rapid D-pad navigation never competes with RenderThread frame submission.
     */
    fun onTileFocusChanged(url: String?, hasFocus: Boolean) {
        if (url.isNullOrBlank()) return
        if (!hasFocus) {
            cancelIfMatching(url)
            return
        }

        // 1. Only speculate once WebView/Chromium has actually been started (never spawn on cold Home)
        if (!startUpInvoked.get()) return

        // 2. Debounced (200ms) origin-level preconnect + QUIC hint off the main thread
        cancelPendingPreconnect()
        val preconnectRun = Runnable {
            pendingPreconnectRunnable = null
            pendingPreconnectUrl = null
            backgroundExecutor.execute { preconnect(url) }
        }
        pendingPreconnectUrl = url
        pendingPreconnectRunnable = preconnectRun
        mainHandler.postDelayed(preconnectRun, PRECONNECT_DEBOUNCE_MS)

        // 3. Debounced (400ms), HTTPS-only HTML prefetch
        cancelPendingPrefetch()
        if (!isEligibleForPrefetch(url)) return

        val runnable = Runnable {
            pendingPrefetchRunnable = null
            pendingPrefetchUrl = null
            startPrefetch(url)
        }
        pendingPrefetchUrl = url
        pendingPrefetchRunnable = runnable
        mainHandler.postDelayed(runnable, PREFETCH_DEBOUNCE_MS)
    }

    fun preconnect(url: String?) {
        val origin = extractOrigin(url) ?: return
        try {
            val profile = getDefaultProfileOrNull() ?: return
            if (origin.startsWith("https://") &&
                WebViewFeature.isFeatureSupported(WebViewFeature.ADD_QUIC_HINTS_V1) &&
                quicHintedOrigins.add(origin)
            ) {
                profile.preferQuicFor(setOf(origin))
            }
            when {
                WebViewFeature.isFeatureSupported(WebViewFeature.PRECONNECT) -> {
                    profile.preconnect(origin)
                }
                WebViewFeature.isFeatureSupported(WebViewFeature.ENQUEUE_PRECONNECT) -> {
                    profile.enqueuePreconnect(origin)
                }
            }
        } catch (t: Throwable) {
            Log.d(TAG, "Preconnect skipped for host=${UrlHandler.extractHostForLog(origin)}: ${t.message}")
        }
    }

    private fun startPrefetch(url: String) {
        try {
            if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROFILE_URL_PREFETCH)) return
            val profile = getDefaultProfileOrNull() ?: return
            ensureSpeculativeConfig()

            val signal = CancellationSignal()
            activeCancellationSignal = signal
            activePrefetchUrl = url

            profile.prefetchUrlAsync(
                url,
                signal,
                backgroundExecutor,
                object : WebViewOutcomeReceiver<Void, PrefetchException> {
                    override fun onResult(result: Void?) {
                        if (activeCancellationSignal === signal) {
                            activeCancellationSignal = null
                            activePrefetchUrl = null
                        }
                    }

                    override fun onError(error: PrefetchException) {
                        if (activeCancellationSignal === signal) {
                            activeCancellationSignal = null
                            activePrefetchUrl = null
                        }
                    }
                }
            )
        } catch (t: Throwable) {
            Log.d(TAG, "Prefetch skipped for host=${UrlHandler.extractHostForLog(url)}: ${t.message}")
        }
    }

    private fun cancelIfMatching(url: String) {
        if (pendingPreconnectUrl == url) {
            pendingPreconnectRunnable?.let { mainHandler.removeCallbacks(it) }
            pendingPreconnectRunnable = null
            pendingPreconnectUrl = null
        }
        if (pendingPrefetchUrl == url) {
            pendingPrefetchRunnable?.let { mainHandler.removeCallbacks(it) }
            pendingPrefetchRunnable = null
            pendingPrefetchUrl = null
        }
        if (activePrefetchUrl == url) {
            try {
                activeCancellationSignal?.cancel()
            } catch (_: Throwable) {}
            activeCancellationSignal = null
            activePrefetchUrl = null
        }
    }

    private fun cancelPendingPreconnect() {
        pendingPreconnectRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingPreconnectRunnable = null
        pendingPreconnectUrl = null
    }

    /**
     * Cancels any scheduled debounce and in-flight prefetch request.
     * Call when navigating to a page, pausing, or destroying the Activity.
     */
    fun cancelPendingPrefetch() {
        cancelPendingPreconnect()
        pendingPrefetchRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingPrefetchRunnable = null
        pendingPrefetchUrl = null
        try {
            activeCancellationSignal?.cancel()
        } catch (_: Throwable) {}
        activeCancellationSignal = null
        activePrefetchUrl = null
    }
}
