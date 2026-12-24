package com.ling.iwaraflow

import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = android.app.Application::class)
class PlaybackSourceCancellationTest {
    @Test fun transientSourceFailureRetriesOnlyTheFailedRead() {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setBody("""{"id":"retry","fileUrl":"${server.url("/source/retry?expires=123")}"}"""))
            server.enqueue(MockResponse().setResponseCode(502))
            server.enqueue(MockResponse().setBody("""[{"name":"720","src":{"view":"https://media.example.test/video.mp4"}}]"""))
            val api = IwaraApi(RuntimeEnvironment.getApplication(), server.url("/").toString().trimEnd('/'))
            try {
                val result = java.util.concurrent.CompletableFuture<Result<List<VideoSource>>>()
                api.resolveSources("retry") { result.complete(it) }
                assertEquals("720", result.get(5, TimeUnit.SECONDS).getOrThrow().single().name)
                assertEquals(listOf("/video/retry", "/source/retry?expires=123", "/source/retry?expires=123"),
                    List(3) { server.takeRequest(1, TimeUnit.SECONDS)?.path })
            } finally { api.close() }
        }
    }

    @Test fun browseRetriesOnceButRespectsPermissionAndServerBackoff() {
        MockWebServer().use { server ->
            server.start()
            val api = IwaraApi(RuntimeEnvironment.getApplication(), server.url("/").toString().trimEnd('/'))
            fun requestPage(): Result<VideoListPage> {
                val result = java.util.concurrent.CompletableFuture<Result<VideoListPage>>()
                api.getBrowsePage("date", 0, 28) { result.complete(it) }
                return result.get(5, TimeUnit.SECONDS)
            }
            try {
                server.enqueue(MockResponse().setResponseCode(504))
                server.enqueue(MockResponse().setBody("""{"results":[{"id":"ok"}]}"""))
                assertEquals("ok", requestPage().getOrThrow().videos.single().id)
                server.enqueue(MockResponse().setResponseCode(403))
                assertTrue(requestPage().isFailure)
                server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "90"))
                assertTrue(requestPage().isFailure)
                server.enqueue(MockResponse().setResponseCode(502))
                server.enqueue(MockResponse().setResponseCode(502))
                assertTrue(requestPage().isFailure)
                assertEquals(6, server.requestCount)
            } finally { api.close() }
        }
    }

    @Test fun cancellingABrowsePageReleasesItsSocketAndSuppressesTheOldResult() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            server.enqueue(MockResponse().setBody("""{"results":[{"id":"latest"}]}"""))
            val api = IwaraApi(RuntimeEnvironment.getApplication(), server.url("/").toString().trimEnd('/'))
            val stale = AtomicBoolean(false)
            try {
                val old = api.getBrowsePage("trending", 0, 28) { stale.set(true) }
                assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))
                old.close()
                val result = java.util.concurrent.CompletableFuture<Result<VideoListPage>>()
                api.getBrowsePage("date", 0, 28) { result.complete(it) }
                assertEquals("latest", result.get(3, TimeUnit.SECONDS).getOrThrow().videos.single().id)
                assertFalse(stale.get())
                assertEquals(2, server.requestCount)
            } finally { api.close() }
        }
    }

    @Test fun swipingCancelsOldSocketsAndSkipsObsoleteQueuedSources() {
        MockWebServer().use { server ->
            val occupied = CountDownLatch(2)
            val obsoleteReceived = AtomicBoolean(false)
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when {
                    request.path.orEmpty().startsWith("/video/slow-") -> {
                        occupied.countDown(); MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
                    }
                    request.path == "/video/obsolete" -> { obsoleteReceived.set(true); MockResponse().setResponseCode(500) }
                    request.path == "/video/current" -> MockResponse().setBody("""{"id":"current","fileUrl":"${server.url("/source/current?expires=123")}"}""")
                    else -> MockResponse().setBody("""[{"name":"720","src":{"view":"https://media.example.test/current.mp4"}}]""")
                }
            }
            server.start()
            val api = IwaraApi(RuntimeEnvironment.getApplication(), server.url("/").toString().trimEnd('/'))
            val cancelledCallback = AtomicBoolean(false)
            val complete = CountDownLatch(1)
            var current: Result<List<VideoSource>>? = null
            val first = api.resolveSources("slow-a") { cancelledCallback.set(true) }
            val second = api.resolveSources("slow-b") { cancelledCallback.set(true) }
            try {
                assertTrue(occupied.await(5, TimeUnit.SECONDS))
                api.resolveSources("obsolete") { cancelledCallback.set(true) }.close()
                api.resolveSources("current") { current = it; complete.countDown() }
                first.close(); second.close()
                assertTrue("The current video must not wait for old 35-second read timeouts", complete.await(5, TimeUnit.SECONDS))
                assertEquals("720", current!!.getOrThrow().single().name)
                assertFalse(obsoleteReceived.get())
                assertFalse(cancelledCallback.get())
            } finally { first.close(); second.close(); api.close() }
        }
    }
}
