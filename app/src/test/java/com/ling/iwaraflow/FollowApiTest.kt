package com.ling.iwaraflow

import android.util.Base64
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = android.app.Application::class)
class FollowApiTest {
    private val context get() = RuntimeEnvironment.getApplication()
    @Before fun reset() {
        AppPrefs(context).accountId = "account-a"
        val token = "header." + Base64.encodeToString(
            JSONObject().put("exp", System.currentTimeMillis() / 1000 + 3600).toString().toByteArray(),
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING) + ".signature"
        SecureSessionStore(context).apply { refreshToken = "fixture-refresh"; accessToken = token }
    }
    private fun profile(following: Boolean, id: String = "creator") = MockResponse().setBody(
        """{"user":{"id":"$id","username":"creator-name","name":"Creator","following":$following}}""")
    private fun api(server: MockWebServer) = IwaraApi(context, server.url("/").toString().trimEnd('/'))
    private fun ensure(api: IwaraApi, username: String = "creator-name"): CompletableFuture<Result<Unit>> =
        CompletableFuture<Result<Unit>>().also { answer -> api.ensureUserFollowed("creator", username) { answer.complete(it) } }
    private fun CompletableFuture<Result<Unit>>.await() = get(5, TimeUnit.SECONDS)

    @Test fun followingUsesTheAuthenticatedSubscriptionFeedAndActualPageSize() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"limit":1,"count":2,"results":[
              {"id":"post","title":"Video","user":{"id":"a","avatar":{"id":"portrait","name":"face.png"}}}
            ]}"""))
            val api = api(server)
            try {
                val response = CompletableFuture<Result<VideoListPage>>()
                api.getBrowsePage("following", 0, 28) { response.complete(it) }
                val page = response.get(5, TimeUnit.SECONDS).getOrThrow()
                assertTrue(page.hasMore == true)
                assertTrue(page.videos.single().authorAvatarUrl.endsWith("/portrait/face.png"))
                val request = server.takeRequest()
                assertNotNull(request.getHeader("Authorization"))
                assertEquals("true", request.requestUrl!!.queryParameter("subscribed"))
                assertEquals("date", request.requestUrl!!.queryParameter("sort"))
                assertEquals("/videos", request.requestUrl!!.encodedPath)
            } finally { api.close() }
        }
    }

    @Test fun existingServerFollowNeedsNoWrite() {
        MockWebServer().use { server ->
            server.enqueue(profile(true))
            val api = api(server)
            try {
                assertTrue(ensure(api).await().isSuccess)
                assertEquals(1, server.requestCount)
                val read = server.takeRequest()
                assertEquals("/profile/creator-name", read.path)
                assertNotNull(read.getHeader("Authorization"))
            } finally { api.close() }
        }
    }

    @Test fun repeatedPagesShareAcknowledgement() {
        MockWebServer().use { server ->
            server.enqueue(profile(false)); server.enqueue(MockResponse().setResponseCode(204))
            val first = api(server); val second = api(server)
            try {
                assertTrue(ensure(first).await().isSuccess)
                assertTrue(ensure(second).await().isSuccess)
                assertEquals(2, server.requestCount)
                assertEquals("GET", server.takeRequest().method)
                val write = server.takeRequest()
                assertEquals("POST", write.method); assertEquals("/user/creator/followers", write.path)
            } finally { first.close(); second.close() }
        }
    }

    @Test fun twoBoundFeedsAndLateProfileReadsKeepTheLastConfirmedFollowAndUnfollow() {
        MockWebServer().use { server ->
            val writer = api(server)
            val reader = api(server)
            fun feed(api: IwaraApi, id: String): Pair<VideoAdapter, AuthorFollowButton> {
                val adapter = VideoAdapter(api, org.mockito.Mockito.mock(HistoryStore::class.java), AppPrefs(context),
                    org.mockito.Mockito.mock(MediaPreloadCache::class.java), { _, _ -> }, {}, {}, {})
                adapter.replace(listOf(VideoItem(id, "演示", "作者", emptyList(), 0, authorId = "creator", authorUsername = "creator-name")))
                val holder = adapter.onCreateViewHolder(android.widget.FrameLayout(context), 0)
                adapter.onBindViewHolder(holder, 0)
                return adapter to holder.itemView.findViewById(R.id.authorFollow)
            }
            val (first, firstButton) = feed(writer, "first")
            val (second, secondButton) = feed(reader, "second")
            try {
                for ((desired, buttonText) in listOf(true to "已关注", false to "关注")) {
                    server.enqueue(MockResponse().setResponseCode(204))
                    val write = CompletableFuture<Result<Unit>>()
                    writer.followUser("creator", desired, "creator-name") { write.complete(it) }
                    write.await().getOrThrow()
                    server.enqueue(profile(!desired))
                    val late = CompletableFuture<Result<IwaraAuthor>>()
                    reader.getAuthorProfile("creator-name") { late.complete(it) }
                    assertEquals(desired, late.get(5, TimeUnit.SECONDS).getOrThrow().following)
                    org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                    assertEquals(desired, first.items.single().authorFollowing)
                    assertEquals(desired, second.items.single().authorFollowing)
                    assertEquals(buttonText, firstButton.text.toString())
                    assertEquals(buttonText, secondButton.text.toString())
                }
                AppPrefs(context).accountId = "account-b"
                assertNull(reader.knownFollowing("creator"))
            } finally {
                first.releaseAll(); second.releaseAll(); writer.close(); reader.close()
            }
        }
    }

    @Test fun simultaneousPagesOnlyWriteOnce() {
        MockWebServer().use { server ->
            val entered = CountDownLatch(1); val release = CountDownLatch(1)
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.method == "GET") {
                        entered.countDown(); release.await(5, TimeUnit.SECONDS)
                        return profile(false)
                    }
                    return MockResponse().setResponseCode(204)
                }
            }
            val first = api(server); val second = api(server)
            try {
                val one = ensure(first)
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                val two = ensure(second)
                release.countDown()
                assertTrue(one.await().isSuccess); assertTrue(two.await().isSuccess)
                assertEquals(2, server.requestCount)
            } finally { release.countDown(); first.close(); second.close() }
        }
    }

    @Test fun explicitUnfollowAllowsNewFollow() {
        MockWebServer().use { server ->
            server.enqueue(profile(true))
            server.enqueue(MockResponse().setResponseCode(204))
            server.enqueue(MockResponse().setResponseCode(204))
            val api = api(server)
            try {
                assertTrue(ensure(api).await().isSuccess)
                val removed = CompletableFuture<Result<Unit>>()
                api.followUser("creator", false) { removed.complete(it) }
                assertTrue(removed.await().isSuccess)
                assertTrue(ensure(api).await().isSuccess)
                // A recently acknowledged DELETE must not be undone by a stale profile GET.
                assertEquals(listOf("GET", "DELETE", "POST"), List(3) { server.takeRequest().method })
            } finally { api.close() }
        }
    }

    @Test fun verifiedDuplicateResponseIsSuccess() {
        MockWebServer().use { server ->
            server.enqueue(profile(false))
            server.enqueue(MockResponse().setResponseCode(409).setBody("""{"message":"Already following"}"""))
            server.enqueue(profile(true))
            val api = api(server)
            try {
                assertTrue(ensure(api).await().isSuccess)
                assertTrue(ensure(api).await().isSuccess)
                assertEquals(3, server.requestCount)
            } finally { api.close() }
        }
    }

    @Test fun unconfirmedErrorRemainsRetryable() {
        MockWebServer().use { server ->
            server.enqueue(profile(false))
            server.enqueue(MockResponse().setResponseCode(403).setBody("""{"message":"Denied"}"""))
            server.enqueue(profile(false))
            server.enqueue(profile(false)); server.enqueue(MockResponse().setResponseCode(204))
            val api = api(server)
            try {
                assertTrue(ensure(api).await().isFailure)
                assertTrue(ensure(api).await().isSuccess)
                assertEquals(5, server.requestCount)
            } finally { api.close() }
        }
    }

    @Test fun anotherAccountCannotReuseFollow() {
        MockWebServer().use { server ->
            server.enqueue(profile(true))
            server.enqueue(profile(false)); server.enqueue(MockResponse().setResponseCode(204))
            val api = api(server)
            try {
                assertTrue(ensure(api).await().isSuccess)
                AppPrefs(context).accountId = "account-b"
                assertTrue(ensure(api).await().isSuccess)
                assertEquals(3, server.requestCount)
            } finally { api.close() }
        }
    }

    @Test fun accountChangeDuringReadPreventsWrite() {
        MockWebServer().use { server ->
            val entered = CountDownLatch(1); val release = CountDownLatch(1)
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    entered.countDown(); release.await(5, TimeUnit.SECONDS)
                    return profile(false)
                }
            }
            val api = api(server)
            try {
                val result = ensure(api)
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                AppPrefs(context).accountId = "account-b"
                release.countDown()
                assertTrue(result.await().isFailure)
                assertEquals(1, server.requestCount)
            } finally { release.countDown(); api.close() }
        }
    }

    @Test fun wrongProfileCannotConfirmFollow() {
        MockWebServer().use { server ->
            server.enqueue(profile(true, "different-author"))
            server.enqueue(MockResponse().setResponseCode(409))
            server.enqueue(profile(true, "different-author"))
            val api = api(server)
            try { assertTrue(ensure(api).await().isFailure) } finally { api.close() }
        }
    }

    @Test fun missingUsernameStillDeduplicatesWrites() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(204))
            val api = api(server)
            try {
                assertTrue(ensure(api, "").await().isSuccess)
                assertTrue(ensure(api, "").await().isSuccess)
                assertEquals(1, server.requestCount)
            } finally { api.close() }
        }
    }
}
