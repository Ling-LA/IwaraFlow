package com.ling.iwaraflow

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import java.io.Closeable

/** One pending read, retried only after the default connection becomes usable again. */
internal class NetworkRetry : Closeable {
    private var registration: Closeable? = null
    private var generation = 0

    fun await(context: Context, failure: Throwable, retry: () -> Unit) {
        close()
        if (generateSequence(failure) { it.cause }.take(8).none(IwaraApi::isTransportFailure)) return
        val manager = context.applicationContext.getSystemService(ConnectivityManager::class.java) ?: return
        val token = generation
        val current = runCatching { manager.activeNetwork }.getOrNull()
        var ignored = current?.takeIf { network ->
            runCatching { manager.getNetworkCapabilities(network)?.validated() == true }.getOrDefault(false)
        }
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onLost(network: Network) {
                if (network == ignored) ignored = null
            }

            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                if (token != generation) return
                if (!capabilities.validated()) {
                    if (network == ignored) ignored = null
                    return
                }
                // Registration reports the already connected network immediately.
                if (network == ignored) return
                close()
                retry()
            }
        }
        runCatching {
            manager.registerDefaultNetworkCallback(callback, Handler(Looper.getMainLooper()))
            registration = Closeable { manager.unregisterNetworkCallback(callback) }
        }
    }

    private fun NetworkCapabilities.validated() =
        hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) && hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)

    override fun close() {
        generation++
        runCatching { registration?.close() }
        registration = null
    }
}
