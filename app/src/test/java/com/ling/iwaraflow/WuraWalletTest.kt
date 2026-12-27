package com.ling.iwaraflow

import android.app.Application
import android.content.Intent
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class WuraWalletTest {
    private val server = MockWebServer().apply { start() }
    private val wallet = VoucherRedemption(AccountRequests(server.url("/").toString().trimEnd('/'), OkHttpClient()))
    private val owner = """{"user":{"id":"payer"},"balance":5000}"""
    private fun redeem() = wallet.redeem("payer", "test-token", "  TEST-ONLY  ") {}
    private fun enqueueOwner() = server.enqueue(MockResponse().setBody(owner))

    @After fun close() = server.shutdown()

    @Test fun onlyValidTopLevelBalancesAreDisplayed() {
        assertEquals(5000L, JSONObject(owner).wuraBalance())
        assertEquals(0L, JSONObject().put("balance", "0").wuraBalance())
        assertEquals("12,345,678", 12345678L.wuraNumber())
        assertNull(JSONObject("""{"user":{"balance":10}}""").wuraBalance())
        for (invalid in listOf(-1, 1.5, "", "unknown", JSONObject.NULL)) {
            assertNull(JSONObject().put("balance", invalid).wuraBalance())
        }
        val profile = MyProfile(IwaraAuthor("payer", "Test", "test"), 5000L, SecureSessionStore.accountRevision)
        assertTrue(profile.isCurrent("payer"))
        assertFalse(profile.isCurrent("other"))
        assertFalse(MyProfile(profile.author, 0L, profile.revision - 1).isCurrent("payer"))
    }

    @Test fun shopOnlyReceivesTheSelectedSize() {
        val sizes = listOf("Small", "Medium", "Large", "Bundle")
        assertEquals(listOf(10000L, 25000L, 50000L, 100000L), WuraPack.entries.map { it.amount })
        WuraPack.entries.forEachIndexed { i, pack ->
            val intent = pack.shopIntent()
            assertEquals(Intent.ACTION_VIEW, intent.action)
            assertEquals("https://iwara.shop/product/custom-bundle/?attribute_size=" + sizes[i], intent.dataString)
            assertFalse(intent.hasExtra(android.provider.Browser.EXTRA_HEADERS))
        }
        assertEquals(0, server.requestCount)
    }

    @Test fun verifiesOwnerThenSubmitsOnlyTheCode() {
        enqueueOwner()
        server.enqueue(MockResponse().setResponseCode(204))
        redeem()
        assertEquals(2, server.requestCount)
        val read = server.takeRequest()
        assertEquals("/user", read.path)
        assertEquals("GET", read.method)
        val write = server.takeRequest()
        assertEquals("/user/vouchers", write.path)
        assertEquals("Bearer test-token", write.getHeader("Authorization"))
        assertEquals("POST", write.method)
        assertEquals("""{"code":"TEST-ONLY"}""", write.body.readUtf8())
    }

    @Test fun invalidCodesAndAccountChangesNeverPost() {
        for (value in listOf("", "  ", "bad code", "a\nb", "x".repeat(257))) {
            assertThrows(AccountFailure::class.java) { wallet.redeem("payer", "fixture", value) {} }
        }
        assertEquals(0, server.requestCount)
        server.enqueue(MockResponse().setBody("""{"user":{"id":"different"}}"""))
        assertEquals(R.string.wallet_owner_changed, assertThrows(AccountFailure::class.java) { redeem() }.reason)
        enqueueOwner()
        var checks = 0
        assertThrows(AccountFailure::class.java) {
            wallet.redeem("payer", "fixture", "TEST-ONLY") {
                if (++checks == 2) throw AccountFailure(R.string.wallet_owner_changed)
            }
        }
        assertEquals(2, server.requestCount)
        repeat(2) { assertEquals("GET", server.takeRequest().method) }
    }

    @Test fun uncertainResultsNeverReplayOrExposeInput() {
        val replies = listOf(
            MockResponse().setResponseCode(307).setHeader("Location", server.url("/elsewhere")),
            MockResponse().setResponseCode(503).setHeader("Retry-After", "0"),
            MockResponse().setResponseCode(202).setBody("{}"),
            MockResponse().setBody("<html>TEST-ONLY</html>"),
            MockResponse().setBody("""{"success":false,"message":"TEST-ONLY"}""")
        )
        replies.forEachIndexed { index, response ->
            enqueueOwner()
            server.enqueue(response)
            val error = assertThrows(AccountFailure::class.java) { redeem() }
            assertEquals(R.string.wallet_unknown, error.reason)
            assertFalse(error.accountMessage(RuntimeEnvironment.getApplication()).contains("TEST-ONLY"))
            assertEquals(2 * (index + 1), server.requestCount)
        }
    }
}
