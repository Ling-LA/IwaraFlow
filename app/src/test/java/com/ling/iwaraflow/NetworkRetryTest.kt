package com.ling.iwaraflow

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities
import java.net.UnknownHostException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class NetworkRetryTest {
    @Test fun validatedNetworkRetriesOnceAndOldCallbacksAreIgnored() {
        val app = RuntimeEnvironment.getApplication()
        val manager = shadowOf(app.getSystemService(ConnectivityManager::class.java)!!)
        val before = manager.networkCallbacks.toSet()
        val restored = ShadowNetwork.newInstance(901)
        val capabilities = ShadowNetworkCapabilities.newInstance()
        shadowOf(capabilities).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        var retries = 0
        val retry = NetworkRetry()
        retry.await(app, UnknownHostException()) { retries++ }
        val callback = (manager.networkCallbacks - before).single()
        callback.onCapabilitiesChanged(restored, capabilities)
        assertEquals(0, retries)
        shadowOf(capabilities).addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        callback.onCapabilitiesChanged(restored, capabilities)
        callback.onCapabilitiesChanged(restored, capabilities)
        assertEquals(1, retries)
        assertEquals(before, manager.networkCallbacks)
        retry.await(app, UnknownHostException()) { retries++ }
        val cancelled = (manager.networkCallbacks - before).single()
        retry.close()
        cancelled.onCapabilitiesChanged(restored, capabilities)
        assertEquals(1, retries)
        retry.await(app, java.io.IOException("HTTP 403")) { fail("Permanent failure retried") }
        assertEquals(before, manager.networkCallbacks)
    }
}
