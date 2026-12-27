package com.ling.iwaraflow

import android.content.Intent
import android.graphics.Rect
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class OptionUiDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val snapshots = ProfileUiDeviceTest()
    private fun main(block: () -> Unit) = instrumentation.runOnMainSync(block)
    private fun fields(view: View): List<OptionField> = when (view) {
        is OptionField -> listOf(view)
        is ViewGroup -> (0 until view.childCount).flatMap { fields(view.getChildAt(it)) }
        else -> emptyList()
    }

    @Test fun settingsDialogsAndGuide() {
        val activity = instrumentation.startActivitySync(Intent(instrumentation.targetContext, SettingsActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as SettingsActivity
        try {
            lateinit var choices: List<OptionField>
            main {
                choices = fields(activity.window.decorView)
                assertEquals(8, choices.size)
            }
            fun open(id: Int, name: String) {
                val choice = choices.single { it.titleRes == id }
                var original = 0
                main {
                    original = choice.selectedItemPosition
                    assertTrue(choice.isShown)
                    choice.requestRectangleOnScreen(Rect(0, 0, choice.width, choice.height), true)
                }
                snapshots.screenshot("options-$name-field")
                main { assertTrue(choice.performClick()) }
                snapshots.screenshot("options-$name")
                instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                instrumentation.waitForIdleSync()
                main { assertEquals(original, choice.selectedItemPosition) }
                assertFalse(activity.isFinishing)
            }
            open(R.string.ui_1a974d873720, "quality")
            open(R.string.option_translation, "translation")
            main {
                choices.single { it.titleRes == R.string.option_translation }
                    .setSelection(Translator.PROVIDERS.indexOfFirst { it.first == Translator.PROVIDER_OPENAI })
            }
            instrumentation.waitForIdleSync()
            open(R.string.option_ai, "ai")
            main { ActivityGuide.show(activity) }
            snapshots.screenshot("options-guide")
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        } finally { main { activity.finish() } }
    }
}
