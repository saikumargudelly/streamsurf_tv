package dev.veyra.tv.browser.navigation

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper

/**
 * Lifecycle-safe, GMS-free network connectivity monitor using ConnectivityManager.
 * Debounces offline transitions by 800ms to ignore brief Wi-Fi micro-drops and emits
 * Online/Offline callbacks on the main thread only when validated connectivity changes.
 */
class NetworkMonitor(
    context: Context,
    private val onStateChanged: (isOnline: Boolean) -> Unit
) {
    private val connectivityManager =
        context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var isRegistered = false
    private var lastEmittedOnline: Boolean? = null
    private var pendingOnlineCallback: (() -> Unit)? = null

    fun scheduleOneShotOnlineRetry(callback: () -> Unit) {
        mainHandler.post {
            pendingOnlineCallback = callback
        }
    }

    private val offlineDebounceRunnable = Runnable {
        if (!isCurrentlyOnline()) {
            emitIfChanged(false)
        }
    }

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val caps = try {
                connectivityManager?.getNetworkCapabilities(network)
            } catch (_: Throwable) {
                null
            }
            if (hasValidatedInternet(caps)) {
                mainHandler.post {
                    mainHandler.removeCallbacks(offlineDebounceRunnable)
                    emitIfChanged(true)
                }
            }
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            val validated = hasValidatedInternet(networkCapabilities)
            mainHandler.post {
                if (validated) {
                    mainHandler.removeCallbacks(offlineDebounceRunnable)
                    emitIfChanged(true)
                } else {
                    scheduleOfflineCheck()
                }
            }
        }

        override fun onLost(network: Network) {
            mainHandler.post {
                scheduleOfflineCheck()
            }
        }

        override fun onUnavailable() {
            mainHandler.post {
                scheduleOfflineCheck()
            }
        }
    }

    fun isCurrentlyOnline(): Boolean {
        val cm = connectivityManager ?: return true
        return try {
            val activeNetwork = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(activeNetwork) ?: return false
            hasValidatedInternet(caps)
        } catch (_: Throwable) {
            true
        }
    }

    fun start() {
        if (isRegistered) return
        val cm = connectivityManager ?: return
        try {
            cm.registerDefaultNetworkCallback(networkCallback)
            isRegistered = true
        } catch (_: Throwable) {
            isRegistered = false
        }

        val initialOnline = isCurrentlyOnline()
        if (lastEmittedOnline == null) {
            if (!initialOnline) {
                emitIfChanged(false)
            } else {
                lastEmittedOnline = true
            }
        } else {
            emitIfChanged(initialOnline)
        }
    }

    fun stop() {
        mainHandler.removeCallbacksAndMessages(null)
        if (!isRegistered) return
        try {
            connectivityManager?.unregisterNetworkCallback(networkCallback)
        } catch (_: Throwable) {
        } finally {
            isRegistered = false
        }
    }

    private fun scheduleOfflineCheck() {
        mainHandler.removeCallbacks(offlineDebounceRunnable)
        mainHandler.postDelayed(offlineDebounceRunnable, OFFLINE_DEBOUNCE_MS)
    }

    private fun emitIfChanged(online: Boolean) {
        if (online) {
            pendingOnlineCallback?.let { cb ->
                pendingOnlineCallback = null
                cb()
            }
        }
        if (lastEmittedOnline == online) return
        lastEmittedOnline = online
        onStateChanged(online)
    }

    private fun hasValidatedInternet(caps: NetworkCapabilities?): Boolean {
        if (caps == null) return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    companion object {
        private const val OFFLINE_DEBOUNCE_MS = 800L
    }
}
