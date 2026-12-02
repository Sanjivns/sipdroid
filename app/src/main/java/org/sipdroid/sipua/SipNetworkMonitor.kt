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
    private var pending = false

    fun start(context: Context) {
        if (callback != null) return
        val manager =
            context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE)
                as? ConnectivityManager ?: return
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = schedule()
            override fun onLost(network: Network) = schedule()
        }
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
        this.manager = manager
        this.callback = callback
    }

    fun stop() {
        val callback = this.callback ?: return
        try {
            manager?.unregisterNetworkCallback(callback)
        } catch (_: Exception) {
        }
        this.callback = null
        this.manager = null
        handler.removeCallbacks(debounce)
        pending = false
    }

    private fun schedule() {
        if (pending) return
        pending = true
        handler.postDelayed(debounce, 1500)
    }
}
