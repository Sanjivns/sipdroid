package org.sipdroid.sipua

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.util.concurrent.Executors

/**
 * Watches the default network and asks the Rust core to rebind and re-register
 * after a switch. Rebinding is blocking, so it always happens off the main
 * thread.
 */
object SipNetworkMonitor {

    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "sip-network")
    }
    private val handler = Handler(Looper.getMainLooper())
    private val debounce = Runnable {
        pending = false
        executor.execute { SipCallController.onNetworkChanged() }
    }

    private var manager: ConnectivityManager? = null
    private var callback: ConnectivityManager.NetworkCallback? = null

    @Volatile
    private var activeNetwork: Network? = null

    // Distinguishes "the callback fired its first onAvailable" from "the
    // network went away and came back", so a reconnect still triggers a
    // rebind while the very first callback after start() does not.
    @Volatile
    private var seenInitial = false

    @Volatile
    private var pending = false

    fun start(context: Context) {
        if (callback != null) return
        val manager =
            context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE)
                as? ConnectivityManager ?: return
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val previous = activeNetwork
                activeNetwork = network
                if (!seenInitial) {
                    seenInitial = true
                    // An offline launch may have failed before this callback;
                    // register as soon as connectivity appears.
                    if (!SipCallController.isRegistered()) {
                        schedule()
                    }
                    return
                }
                if (previous != network) {
                    schedule()
                }
            }

            override fun onLost(network: Network) {
                if (activeNetwork == network) {
                    activeNetwork = null
                    if (hasValidatedInternet()) {
                        schedule()
                    } else {
                        // Fully offline: keep the sockets and report it, then
                        // wait for onAvailable to drive the debounced
                        // rebind/re-register instead of tearing down while
                        // there is nothing to talk to.
                        executor.execute { SipCallController.onNetworkLost() }
                    }
                }
            }
        }
        this.manager = manager
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                manager.registerDefaultNetworkCallback(callback)
            } else {
                val request = NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build()
                manager.registerNetworkCallback(request, callback)
            }
        } catch (error: Exception) {
            android.util.Log.w("SipNetwork", "network callback unavailable: ${error.message}")
            return
        }
        this.callback = callback
    }

    fun stop() {
        activeNetwork = null
        seenInitial = false
        handler.removeCallbacks(debounce)
        pending = false
        val callback = this.callback ?: return
        try {
            manager?.unregisterNetworkCallback(callback)
        } catch (_: Exception) {
        }
        this.callback = null
        this.manager = null
    }

    private fun schedule() {
        if (pending) return
        pending = true
        handler.postDelayed(debounce, 1500)
    }

    /** True when the system still has a usable default data network. */
    fun hasValidatedInternet(): Boolean {
        val connectivity = manager ?: return false
        val current = connectivity.activeNetwork ?: return false
        val capabilities = connectivity.getNetworkCapabilities(current) ?: return false
        return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }
}
