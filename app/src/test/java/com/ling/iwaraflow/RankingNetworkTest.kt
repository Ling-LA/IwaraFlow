package com.ling.iwaraflow

import android.app.Activity
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.net.InetAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.URI
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class RankingNetworkTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val original = ProxySelector.getDefault()
    private val first = MockWebServer()
    private val second = MockWebServer()

    @Before fun start() {
        first.start()
        second.start()
    }

    @After fun stop() {
        ProxySelector.setDefault(original)
        first.shutdown()
        second.shutdown()
    }

    private fun useProxy(port: Int, type: String = NetworkProxy.TYPE_HTTP) {
        NetworkProxy.apply(AppPrefs(app).apply {
            proxyType = type
            proxyHost = "127.0.0.1"
            proxyPort = port
        })
    }

    @Test fun liveApiAndForegroundClientChangePortsWithoutReusingTheOldConnection() {
        val api = IwaraApi(app, "http://fixture.invalid")
        try {
            useProxy(first.port)
            first.enqueue(MockResponse().setBody("""{"results":[]}"""))
            api.getVideosBlocking("trending")
            useProxy(second.port)
            second.enqueue(MockResponse().setResponseCode(451).setBody("""{"message":"timeout private-body"}"""))
            val pending = CompletableFuture<Result<VideoListPage>>()
            api.getBrowsePage("date", 0, 24) { pending.complete(it) }
            val error = pending.get(5, TimeUnit.SECONDS).exceptionOrNull()!!
            assertEquals(451, IwaraApi.httpStatus(error))
            assertEquals(IwaraApi.restrictedMessage(), error.message)
            assertFalse(IwaraApi.isTransportFailure(error))
            second.enqueue(MockResponse().setResponseCode(403).setBody("""{"message":"private-body"}"""))
            val other = runCatching { api.getVideosByTagBlocking("private-tag") }.exceptionOrNull()!!
            assertEquals(403, IwaraApi.httpStatus(other))
            assertEquals(1, first.requestCount)
            assertEquals(2, second.requestCount)
            val controller = Robolectric.buildActivity(Activity::class.java).setup()
            val report = try { NavigationDiagnostics.buildReport(controller.get()) } finally { controller.destroy() }
            assertTrue(report.contains("trending · [域名已隐藏] · 代理=HTTP · HTTP 200"))
            assertTrue(report.contains("date · [域名已隐藏] · 代理=HTTP · HTTP 451"))
            assertTrue(report.contains("标签/date · [域名已隐藏] · 代理=HTTP · HTTP 403"))
            for (secret in listOf("private-tag", "private-body", "fixture.invalid", "127.0.0.1", "sort=")) {
                assertFalse(secret, report.contains(secret))
            }
        } finally { api.close() }
    }

    @Test fun sameFactoryHonorsProxyChangesAndPooledDirectRoutesWithoutLeakingQueries() {
        val client = OkHttpClient.Builder().eventListenerFactory(RankingDiagnostics)
            .dns(object : Dns {
                override fun lookup(hostname: String) = listOf(InetAddress.getByName("127.0.0.1"))
            }).build()
        val calls = client.routedFactory()
        val request = Request.Builder()
            .url("http://apiq.iwara.tv:${first.port}/videos?sort=likes&date=private-month&token=private-query")
            .header("Authorization", "Bearer private-token").build()
        fun read(server: MockWebServer, value: String) {
            server.enqueue(MockResponse().setBody(value))
            calls.newCall(request).execute().use { assertEquals(value, it.body!!.string()) }
        }
        try {
            useProxy(0, NetworkProxy.TYPE_NONE)
            read(first, "direct")
            useProxy(second.port)
            read(second, "proxy")
            read(second, "pooled")
            useProxy(0, NetworkProxy.TYPE_NONE)
            read(first, "restored")
            val lines = RankingDiagnostics.summary().lines().takeLast(4)
            assertEquals(listOf("DIRECT", "HTTP", "HTTP", "DIRECT"), lines.map {
                it.substringAfter("代理=").substringBefore(" ·")
            })
            assertTrue(lines.all { "月榜/likes · apiq.iwara.tv ·" in it && "HTTP 200" in it })
            assertFalse(lines.any { "private" in it || "Bearer" in it || ":" + first.port in it })
        } finally { HttpClientCleanup.close(client) }
    }

    @Test fun loopbackBypassReportsTheActualDirectConnectionEvenWithSocksConfigured() {
        val api = IwaraApi(app, first.url("/").toString().trimEnd('/'))
        try {
            useProxy(second.port, NetworkProxy.TYPE_SOCKS)
            val selector = ProxySelector.getDefault()
            assertEquals(Proxy.Type.SOCKS, selector.select(URI("https://fixture.invalid")).single().type())
            assertEquals(Proxy.NO_PROXY, selector.select(URI("http://[::1]")).single())
            first.enqueue(MockResponse().setResponseCode(451).setBody("<html>Unavailable</html>"))
            val error = runCatching { api.getAuthorVideosBlocking("private-author") }.exceptionOrNull()!!
            assertEquals(IwaraApi.restrictedMessage(), IwaraApi.explainError(error))
            assertEquals(0, second.requestCount)
            assertTrue(RankingDiagnostics.summary().endsWith("作者 · [域名已隐藏] · 代理=DIRECT · HTTP 451"))
        } finally { api.close() }
    }

    @Test fun preflightDistinguishesRestrictedMediaFromAnUnreachableHost() {
        val api = IwaraApi(app)
        val gate = PlayableVideoGate(api)
        try {
            first.enqueue(MockResponse().setResponseCode(451))
            val candidate = VideoItem("restricted-media", "Fixture", "", emptyList(), 0).apply {
                sources = listOf(VideoSource("720", first.url("/video").toString(), 720))
            }
            val done = CompletableFuture<List<VideoItem>>()
            gate.inspectAll(listOf(candidate), "highest") { done.complete(it) }
            assertEquals(IwaraApi.restrictedMessage(), done.get(5, TimeUnit.SECONDS).single().playbackIssue)
        } finally { gate.close(); api.close() }
    }

    @Test fun failedRequestsAreBoundedAndNeverExposeUnknownHostsOrExceptionText() {
        val client = OkHttpClient()
        val call = client.newCall(Request.Builder().url("https://private.invalid/videos?sort=private-sort").build())
        repeat(65) {
            RankingDiagnostics.create(call).callFailed(call, java.net.UnknownHostException("private-dns"))
        }
        val lines = RankingDiagnostics.summary().lines()
        assertEquals(64, lines.size)
        assertTrue(lines.all { "private" !in it && it.endsWith("其他 · [域名已隐藏] · 代理=未知 · DNS 失败") })
    }
}
