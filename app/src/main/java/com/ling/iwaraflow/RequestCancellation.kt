package com.ling.iwaraflow

import okhttp3.Call

/** Cancels the HTTP calls and pending backoff of a single operation. */
internal class RequestCancellation {
    @Volatile var cancelled = false
        private set
    private val calls = java.util.concurrent.ConcurrentHashMap.newKeySet<Call>()
    private val stopped = java.util.concurrent.CountDownLatch(1)
    fun cancel() { cancelled = true; stopped.countDown(); calls.forEach(Call::cancel) }
    fun waitForRetry(delayMs: Long): Boolean =
        !stopped.await(delayMs, java.util.concurrent.TimeUnit.MILLISECONDS)
    fun register(call: Call) { calls.add(call); if (cancelled) call.cancel() }
    fun unregister(call: Call) { calls.remove(call) }
    fun <T> run(block: () -> T): T {
        val previous = current.get(); current.set(this)
        try { return block() } finally { current.set(previous) }
    }
    companion object { val current = ThreadLocal<RequestCancellation>() }
}
