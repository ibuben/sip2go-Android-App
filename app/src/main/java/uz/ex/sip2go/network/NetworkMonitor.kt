package uz.ex.sip2go.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import android.os.Looper

/**
 * Tracks the system default network — the right signal for LTE ↔ Wi‑Fi handoff.
 *
 * A network counts as usable when it has INTERNET and is not a captive portal;
 * Android's VALIDATED flag is NOT required. VALIDATED only means the phone
 * reached Google's connectivity-check servers, which fails on networks that
 * block them (censorship, corporate firewalls, some VPNs) even though our
 * gateway on 443 is reachable. Whether the gateway actually answers is decided
 * by the WebSocket connect/ping watchdogs, not here.
 */
class NetworkMonitor(
    context: Context,
    private val onNetworkAvailable: () -> Unit,
    private val onNetworkLost: () -> Unit = {},
) {
    private val connectivityManager =
        context.applicationContext.getSystemService(ConnectivityManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var registered = false
    private var callback: ConnectivityManager.NetworkCallback? = null

    @Volatile
    var usableNetwork: Network? = null
        private set

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            // Android delivers onAvailable for the current network right after
            // registration. That is not a network change: notifying it would
            // start a needless reconnect (and call recovery) on every start.
            // A real switch is a different Network object, or comes after a loss.
            considerNetwork(network, forceNotify = false)
        }

        override fun onLost(network: Network) {
            if (usableNetwork == network) {
                usableNetwork = null
            }
            val replacement = findUsableNetwork()
            if (replacement != null) {
                usableNetwork = replacement
                notifyAvailable()
            } else {
                notifyLost()
            }
        }

        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            if (isUsable(caps)) {
                considerNetwork(network, forceNotify = false)
            } else if (usableNetwork == network) {
                usableNetwork = findUsableNetwork()
                if (usableNetwork == null) {
                    notifyLost()
                } else {
                    notifyAvailable()
                }
            }
        }
    }

    private fun considerNetwork(network: Network, forceNotify: Boolean) {
        val caps = connectivityManager.getNetworkCapabilities(network) ?: return
        if (!isUsable(caps)) {
            return
        }
        val changed = forceNotify || usableNetwork == null || usableNetwork != network
        usableNetwork = network
        if (changed) {
            notifyAvailable()
        }
    }

    private fun notifyAvailable() {
        mainHandler.post { onNetworkAvailable() }
    }

    private fun notifyLost() {
        mainHandler.post { onNetworkLost() }
    }

    fun start() {
        if (registered) return
        // Know the current network before callbacks arrive, so the initial
        // onAvailable for it is recognised as "no change".
        usableNetwork = findUsableNetwork()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            connectivityManager.registerDefaultNetworkCallback(networkCallback)
        } else {
            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            connectivityManager.registerNetworkCallback(request, networkCallback)
        }
        callback = networkCallback
        registered = true
    }

    fun stop() {
        if (!registered) return
        callback?.let { connectivityManager.unregisterNetworkCallback(it) }
        callback = null
        registered = false
        usableNetwork = null
    }

    fun hasInternet(): Boolean = findUsableNetwork() != null

    fun preferredNetwork(): Network? = usableNetwork ?: findUsableNetwork()

    private fun findUsableNetwork(): Network? {
        usableNetwork?.let { network ->
            val caps = connectivityManager.getNetworkCapabilities(network)
            if (caps != null && isUsable(caps)) {
                return network
            }
        }
        val active = connectivityManager.activeNetwork ?: return null
        val caps = connectivityManager.getNetworkCapabilities(active) ?: return null
        return active.takeIf { isUsable(caps) }
    }

    private fun isUsable(caps: NetworkCapabilities): Boolean {
        if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return false
        // A captive portal (hotel/airport login page) intercepts all traffic.
        if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED)
        ) {
            // Mobile data suspended (e.g. during a GSM call on some devices).
            return false
        }
        return true
    }
}
