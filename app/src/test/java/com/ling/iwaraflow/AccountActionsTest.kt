package com.ling.iwaraflow

import android.app.Activity
import android.app.Application
import android.graphics.Bitmap
import android.util.Base64
import android.view.View
import android.widget.Button
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class AccountActionsTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val server = MockWebServer()
    private val root get() = server.url("/").toString().trimEnd('/')
    private val base = OkHttpClient()
    private val prefs get() = AppPrefs(app)
    private val recipient = IwaraAuthor("creator", "Test Creator", "artist", creatorProgram = true)
    private val donations by lazy { DonationClient(root, base, prefs.likeStates) { "fixture" } }
    private val link = "https://www.iwara.tv/activate?userId=sample&hash=abc123&expires=2040000000"
    private fun user(balance: Long = 100) = MockResponse().setBody("""{"user":{"id":"payer"},"balance":$balance}""")
    private fun profile(flag: String = "true", id: String = "creator") = MockResponse()
        .setBody("""{"user":{"id":"$id","username":"artist","creatorProgram":$flag}}""")

    @Before fun setup() {
        server.start()
        prefs.accountId = "payer"
    }

    @After fun teardown() {
        server.shutdown()
        HttpClientCleanup.close(base)
    }

    @Test fun onlyExplicitlyEligibleProfilesShowTheButtonAndUnknownOrSelfRemainHidden() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val api = IwaraApi(app, root)
        val session = Mockito.mock(IwaraApi::class.java)
        Mockito.`when`(session.isLoggedIn()).thenReturn(true)
        val button = Button(activity)
        val dialog = DonationDialog(activity, session, prefs, button)
        try {
            for (flag in listOf("true", "false", "null", "\"true\"", "1")) {
                server.enqueue(profile(flag))
                dialog.bind(api.getAuthorProfileBlocking("artist"))
                assertEquals(flag, if (flag == "true") View.VISIBLE else View.GONE, button.visibility)
            }
            server.enqueue(MockResponse().setBody("""{"user":{"id":"creator","username":"artist","premium":true}}"""))
            dialog.bind(api.getAuthorProfileBlocking("artist"))
            assertEquals(View.GONE, button.visibility)
            dialog.bind(recipient.copy(id = "payer"))
            assertEquals(View.GONE, button.visibility)
            Mockito.`when`(session.isLoggedIn()).thenReturn(false)
            dialog.bind(recipient)
            assertEquals(View.GONE, button.visibility)
            Mockito.verify(session, Mockito.never()).prepareDonation(Mockito.any() ?: recipient, Mockito.any() ?: {})
        } finally { dialog.close(); controller.destroy(); api.close() }
    }

    @Test fun paymentChecksCurrentProfileAndPayerThenPostsExactlyOnceInWura() {
        server.enqueue(user())
        val offer = donations.prepare(recipient)
        assertEquals(100L, offer.balance)
        assertEquals(1, server.requestCount)
        for (invalid in listOf(-1L, 0L, 101L, Long.MAX_VALUE))
            assertThrows(AccountFailure::class.java) { donations.send(offer, invalid, "") }
        assertEquals(1, server.requestCount)
        server.enqueue(profile())
        server.enqueue(user())
        server.enqueue(MockResponse().setResponseCode(204))
        donations.send(offer, 25, " Thanks ")
        assertThrows(AccountFailure::class.java) { donations.send(offer, 25, "duplicate") }
        assertEquals(4, server.requestCount)
        assertEquals(listOf("/user", "/profile/artist", "/user"), List(3) { server.takeRequest().path })
        val post = server.takeRequest()
        assertEquals("/user/creator/donate", post.path)
        assertEquals("POST", post.method)
        assertEquals("Bearer fixture", post.getHeader("Authorization"))
        val json = JSONObject(post.body.readUtf8())
        assertEquals(25L, json.getLong("amount"))
        assertEquals("Thanks", json.getString("message"))
        assertEquals("user", json.getJSONObject("source").getString("type"))
        assertEquals("creator", json.getJSONObject("source").getString("id"))
    }

    @Test fun changedPermissionRecipientBalanceOrSessionNeverReachesPayment() {
        for (profile in listOf(profile("false"), profile(id = "different"))) {
            server.enqueue(user())
            val offer = donations.prepare(recipient)
            server.enqueue(profile)
            assertThrows(AccountFailure::class.java) { donations.send(offer, 10, "") }
        }
        server.enqueue(user())
        val offer = donations.prepare(recipient)
        server.enqueue(profile())
        server.enqueue(user(5))
        assertThrows(AccountFailure::class.java) { donations.send(offer, 10, "") }
        server.enqueue(user())
        val old = donations.prepare(recipient)
        prefs.accountId = "changed"
        assertThrows(AccountFailure::class.java) { donations.send(old, 10, "") }
        assertEquals(8, server.requestCount)
        repeat(8) { assertEquals("GET", server.takeRequest().method) }
    }

    @Test fun aPaymentIsNeverReplayedOnRedirectOrImmediateServerRetry() {
        for (status in listOf(307, 503)) {
            val start = server.requestCount
            server.enqueue(user())
            val offer = donations.prepare(recipient)
            server.enqueue(profile())
            server.enqueue(user())
            server.enqueue(MockResponse().setResponseCode(status).setHeader("Retry-After", "0")
                .setHeader("Location", server.url("/other")))
            val error = assertThrows(AccountFailure::class.java) { donations.send(offer, 10, "") }
            assertEquals(R.string.donation_unknown, error.reason)
            assertEquals(start + 4, server.requestCount)
            repeat(3) { server.takeRequest() }
            assertTrue(JSONObject(server.takeRequest().body.readUtf8()).isNull("message"))
        }
    }

    @Test fun userEnteredChallengeAndEmailActivationStayOnTheFixedApiWithoutLoginCredentials() {
        val png = ByteArrayOutputStream()
        Bitmap.createBitmap(8, 4, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, png)
        val image = Base64.encodeToString(png.toByteArray(), Base64.NO_WRAP)
        server.enqueue(MockResponse().setBody("""{"id":"example","data":"data:image/png;base64,$image"}"""))
        server.enqueue(MockResponse().setBody("""{"message":"sent"}"""))
        server.enqueue(MockResponse().setBody("""{"token":"test-response"}"""))
        RegistrationClient(root).use { client ->
            val captcha = client.captcha()
            assertEquals(8, captcha.bitmap.width)
            client.register("example@example.org", captcha, "userInput")
            val activation = ActivationLink.parse(link)!!
            assertThrows(AccountFailure::class.java) { client.activate(activation, "Display", "BAD NAME", "pass") }
            client.activate(activation, "Display", "valid_user", "example-only")
        }
        assertEquals(3, server.requestCount)
        val calls = List(3) { server.takeRequest() }
        assertEquals(listOf("/captcha", "/user/register", "/user/activate"), calls.map { it.path })
        assertTrue(calls.all { it.getHeader("Authorization") == null })
        assertEquals("example:userInput", calls[1].getHeader("X-Captcha"))
        assertNull(calls[2].getHeader("X-Captcha"))
        val signup = JSONObject(calls[1].body.readUtf8())
        assertEquals("example@example.org", signup.getString("email"))
        assertFalse(signup.has("password"))
        val form = JSONObject(calls[2].body.readUtf8())
        assertEquals("sample", form.getString("userId"))
        assertEquals("2040000000", form.getString("expires"))
        assertEquals("abc123", form.getString("hash"))
        assertEquals("valid_user", form.getString("username"))
        assertEquals("Display", form.getString("name"))
        assertEquals("example-only", form.getString("password"))
    }

    @Test fun invalidEmailLinksAndHtmlChallengesDoNotCountAsActivation() {
        for (invalid in listOf(link.replace("www.", "bad"), link.replace("https:", "http:"),
                link.replace("iwara.tv", "iwara.tv.other.test"), link.replace("activate", "login"),
                link.replace("userId", "x"), "$link&hash=duplicate", link.replace("www.", "person@www."))) {
            assertNull(invalid, ActivationLink.parse(invalid))
        }
        RegistrationClient(root).use { client ->
            server.enqueue(MockResponse().setResponseCode(403).setBody("<html>Challenge</html>"))
            assertEquals(R.string.signup_web_required, assertThrows(AccountFailure::class.java) { client.captcha() }.reason)
            server.enqueue(MockResponse().setBody("<html>Challenge</html>"))
            assertThrows(AccountFailure::class.java) { client.activate(ActivationLink.parse(link)!!, "Test", "valid", "example-only") }
        }
        assertEquals(2, server.requestCount)
    }
}
