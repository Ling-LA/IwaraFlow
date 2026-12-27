package com.ling.iwaraflow

import android.app.Activity
import android.app.Application
import android.graphics.Bitmap
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Answers
import org.mockito.Mockito.mock
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class AccountUiTest {
    private fun views(root: View): Sequence<View> = sequence {
        yield(root)
        if (root is ViewGroup) for (i in 0 until root.childCount) yieldAll(views(root.getChildAt(i)))
    }

    @Test fun onlyTheSecondConfirmationMaySendMoney() {
        val controller = Robolectric.buildActivity(Activity::class.java)
        val activity = controller.get().apply { setTheme(R.style.Theme_IwaraFlow) }
        controller.setup()
        val prefs = AppPrefs(activity).apply { accountId = "payer" }
        val recipient = IwaraAuthor("creator", "Creator", "artist", creatorProgram = true)
        val offer = DonationOffer(prefs.likeStates.snapshot(), recipient, 50)
        val payments = mutableListOf<Long>()
        val api = mock(IwaraApi::class.java) { call ->
            when (call.method.name.substringBefore('$')) {
                "isLoggedIn" -> true
                "prepareDonation" -> {
                    call.getArgument<(Result<DonationOffer>) -> Unit>(1)(Result.success(offer))
                    null
                }
                "sendDonation" -> { payments.add(call.getArgument(1)); null }
                else -> Answers.RETURNS_DEFAULTS.answer(call)
            }
        }
        val button = Button(activity)
        val ui = DonationDialog(activity, api, prefs, button)
        try {
            ui.bind(recipient)
            button.performClick()
            val form = ShadowDialog.getLatestDialog() as AlertDialog
            val amount = views(form.window!!.decorView).filterIsInstance<EditText>().first()
            amount.setText("51")
            form.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            assertNotNull(amount.error)
            amount.setText("12")
            form.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            val confirm = ShadowDialog.getLatestDialog() as AlertDialog
            assertNotSame(form, confirm)
            assertTrue(views(confirm.window!!.decorView).filterIsInstance<TextView>().any {
                "@artist" in it.text && "12 Wura" in it.text && "38 Wura" in it.text
            })
            assertTrue(payments.isEmpty())
            val send = confirm.getButton(AlertDialog.BUTTON_POSITIVE)
            send.performClick()
            assertFalse(send.isEnabled)
            assertEquals(listOf(12L), payments)
        } finally { ui.close(); controller.pause().stop().destroy() }
    }

    @Test fun nativeSignupCompletesBothStepsWithoutOpeningAWebsite() {
        val controller = Robolectric.buildActivity(RegisterActivity::class.java)
        val activity = controller.get()
        val calls = mutableListOf<String>()
        val fake = mock(RegistrationClient::class.java) { call ->
            when (call.method.name) {
                "captcha" -> RegistrationClient.Captcha("example", Bitmap.createBitmap(8, 4, Bitmap.Config.ARGB_8888))
                "register", "activate" -> { calls.add(call.method.name); null }
                else -> Answers.RETURNS_DEFAULTS.answer(call)
            }
        }
        RegisterActivity::class.java.getDeclaredField("client").apply {
            isAccessible = true
            (get(activity) as RegistrationClient).close()
            set(activity, fake)
        }
        val io = RegisterActivity::class.java.getDeclaredField("io").apply { isAccessible = true }.get(activity) as ExecutorService
        fun idle() { io.submit {}.get(5, TimeUnit.SECONDS); shadowOf(Looper.getMainLooper()).idle() }
        fun controls() = views(activity.window.decorView).filterIsInstance<TextView>()
        fun click(id: Int) = controls().single { it.text.toString() == activity.getString(id) }.performClick()
        controller.setup()
        try {
            idle()
            val fields = controls().filterIsInstance<EditText>().toList()
            fields[0].setText("example@example.org")
            fields[1].setText("sample")
            click(R.string.signup_send)
            idle()
            assertEquals(listOf("register"), calls)
            val profile = controls().filterIsInstance<EditText>().toList()
            assertEquals(5, profile.size)
            assertTrue(profile.all { !it.isSaveEnabled })
            profile[0].setText("https://www.iwara.tv/activate?userId=sample&hash=test&expires=2040000000")
            profile[1].setText("Example")
            profile[2].setText("example")
            profile[3].setText("sample-pass")
            profile[4].setText("different")
            click(R.string.signup_activate)
            assertNotNull(profile[4].error)
            profile[4].setText("sample-pass")
            click(R.string.signup_activate)
            idle()
            assertEquals(listOf("register", "activate"), calls)
            assertTrue(activity.isFinishing)
            assertNull(shadowOf(activity).nextStartedActivity)
        } finally { controller.pause().stop().destroy() }
    }
}
