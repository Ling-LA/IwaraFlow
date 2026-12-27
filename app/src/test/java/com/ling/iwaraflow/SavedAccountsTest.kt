package com.ling.iwaraflow

import android.app.Activity
import android.app.Application
import android.view.View
import android.view.ViewGroup
import android.widget.*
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
import org.robolectric.shadows.ShadowDialog
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class SavedAccountsTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val server = MockWebServer()
    private lateinit var api: IwaraApi
    private val session get() = SecureSessionStore(app)
    private val prefs get() = AppPrefs(app)

    @Before fun setup() {
        session.clear()
        server.start()
        api = IwaraApi(app, server.url("/").toString().trimEnd('/'))
    }
    @After fun close() {
        api.close()
        server.shutdown()
        session.clear()
    }
    private fun reply(id: String, fromPassword: Boolean = true) {
        if (fromPassword) server.enqueue(MockResponse().setBody("""{"token":"refresh-$id"}"""))
        server.enqueue(MockResponse().setBody("""{"accessToken":"access-$id"}"""))
        server.enqueue(MockResponse().setBody("""{"user":{"id":"$id","username":"name-$id","name":"User $id"}}"""))
    }
    private fun login(saved: String? = null, remember: Boolean = true, auto: Boolean = false): Result<IwaraAuthor> {
        val done = CompletableFuture<Result<IwaraAuthor>>()
        api.loginAccount(saved, "example@example.org", "fixture-pass", remember, auto) { done.complete(it) }
        return done.get(6, TimeUnit.SECONDS)
    }

    @Test fun savedAccountsSurviveLogoutAndSwitchOnlyAfterIdentityVerification() {
        reply("one")
        assertEquals("one", login().getOrThrow().id)
        assertEquals("refresh-one", session.refreshToken)
        assertFalse(api.automaticLogin())
        api.logout()
        assertFalse(api.isLoggedIn())
        assertEquals(listOf("one"), api.savedAccounts.list().map { it.id })
        reply("two")
        assertEquals("two", login().getOrThrow().id)
        repeat(6) { server.takeRequest() }
        reply("one", false)
        assertEquals("one", login("one", auto = true).getOrThrow().id)
        assertEquals(listOf("one", "two"), api.savedAccounts.list().map { it.id })
        assertEquals(session.isEncrypted(), api.automaticLogin())
        val token = server.takeRequest()
        assertEquals("/user/token", token.path)
        assertEquals("Bearer refresh-one", token.getHeader("Authorization"))
        assertEquals(0L, token.bodySize)
        assertEquals("Bearer access-one", server.takeRequest().getHeader("Authorization"))
        assertEquals("one", prefs.accountId)
        reply("other", false)
        assertTrue(login("two").isFailure)
        assertEquals("one", api.currentLoginId())
        assertEquals("access-one", session.accessToken)
        api.savedAccounts.forget("two")
        assertTrue(login("two").isFailure)
        assertEquals(listOf("one"), api.savedAccounts.list().map { it.id })
    }

    @Test fun failedOrUnsavedLoginDoesNotStoreCredentialsOrDisplaceTheActiveAccount() {
        reply("first")
        login(remember = false).getOrThrow()
        assertTrue(api.savedAccounts.list().isEmpty())
        assertFalse(api.automaticLogin())
        server.enqueue(MockResponse().setResponseCode(401))
        assertTrue(login().isFailure)
        assertEquals("first", api.currentLoginId())
        assertNull(server.takeRequest().getHeader("Authorization"))
        repeat(2) { server.takeRequest() }
        assertNull(server.takeRequest().getHeader("Authorization"))
        val plain = app.getSharedPreferences(AppPrefs.FILE, 0).all.toString()
        listOf("fixture-pass", "example@example.org", "refresh-first", "access-first").forEach {
            assertFalse(plain.contains(it))
        }
        SecureSessionStore.resetTemporaryOwner(app)
        assertEquals("", prefs.accountId)
    }

    @Test fun invalidSavedTokenNeverSignsOutAnotherUserOrRetriesThePassword() {
        reply("one")
        login().getOrThrow()
        api.savedAccounts.remember(IwaraAuthor("two", "Two", "second"), "refresh-two")
        server.enqueue(MockResponse().setResponseCode(401))
        assertEquals(R.string.account_expired, (login("two").exceptionOrNull() as AccountFailure).reason)
        assertEquals("one", api.currentLoginId())
        assertEquals(4, server.requestCount)
    }

    private fun tree(v: View): Sequence<View> = sequence {
        yield(v)
        if (v is ViewGroup) for (i in 0 until v.childCount) yieldAll(tree(v.getChildAt(i)))
    }

    @Test fun pickerPresentsSavedAvatarsPlusManualAndManageOptionsWithoutLoggingInOnSelection() {
        val controller = Robolectric.buildActivity(Activity::class.java)
        val activity = controller.get().apply { setTheme(R.style.Theme_IwaraFlow) }
        controller.setup()
        api.savedAccounts.remember(IwaraAuthor("a", "Alpha", "alpha"), "refresh-a")
        api.savedAccounts.remember(IwaraAuthor("b", "Beta", "beta"), "refresh-b")
        val picker = LoginPicker(activity, api, {}, { fail("Unexpected sign in") }, {})
        try {
            picker.show()
            val root = ShadowDialog.getLatestDialog().window!!.decorView
            fun label(text: String) = tree(root).filterIsInstance<TextView>().first { it.text.toString() == text && it.isShown }
            fun tap(res: Int) = label(activity.getString(res)).performClick()
            assertTrue((label("Beta").parent as View).isSelected)
            (label("Alpha").parent as View).performClick()
            assertTrue((label("Alpha").parent as View).isSelected)
            (label("+").parent.parent as View).performClick()
            assertEquals(2, tree(root).filterIsInstance<EditText>().count { it.isShown })
            val auto = label(activity.getString(R.string.login_auto)) as CheckBox
            val save = label(activity.getString(R.string.login_save)) as CheckBox
            assertFalse(save.isChecked)
            auto.performClick()
            assertTrue(save.isChecked)
            save.performClick()
            assertFalse(auto.isChecked)
            tap(R.string.login_manage)
            (label("Alpha").parent as View).performClick()
            val confirmation = ShadowDialog.getLatestDialog() as android.app.AlertDialog
            confirmation.getButton(android.app.AlertDialog.BUTTON_POSITIVE).performClick()
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            assertEquals(listOf("b"), api.savedAccounts.list().map { it.id })
            assertEquals(0, server.requestCount)
        } finally { picker.close(); controller.pause().stop().destroy() }
    }
}
