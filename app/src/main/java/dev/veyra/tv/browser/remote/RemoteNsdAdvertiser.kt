package dev.veyra.tv.browser.remote

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo

/**
 * Lifecycle-safe NSD (_http._tcp) advertiser for the on-demand Phone Web Remote.
 * Registers only while LanRemoteServer is running and unregisters cleanly in stop()/onStop().
 */
class RemoteNsdAdvertiser(context: Context) {

    private val nsdManager: NsdManager? =
        context.applicationContext.getSystemService(Context.NSD_SERVICE) as? NsdManager

    @Volatile
    private var activeListener: NsdManager.RegistrationListener? = null

    @Synchronized
    fun register(port: Int) {
        unregister()
        val mgr = nsdManager ?: return
        if (port <= 0) return

        val info = NsdServiceInfo().apply {
            serviceName = SERVICE_NAME
            serviceType = SERVICE_TYPE
            setPort(port)
        }

        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo?) {
                // Intentional no-op
            }
            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo?, errorCode: Int) {
                synchronized(this@RemoteNsdAdvertiser) {
                    if (activeListener === this) {
                        activeListener = null
                    }
                }
            }
            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo?) {
                // Intentional no-op
            }
            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo?, errorCode: Int) {
                // Intentional no-op
            }
        }

        activeListener = listener
        try {
            mgr.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (_: Throwable) {
            activeListener = null
        }
    }

    @Synchronized
    fun unregister() {
        val listener = activeListener ?: return
        activeListener = null
        try {
            nsdManager?.unregisterService(listener)
        } catch (_: Throwable) {
            // Ignore IllegalArgumentException if already unregistered
        }
    }

    companion object {
        const val SERVICE_NAME = "StreamSurf TV"
        const val SERVICE_TYPE = "_http._tcp."
    }
}
