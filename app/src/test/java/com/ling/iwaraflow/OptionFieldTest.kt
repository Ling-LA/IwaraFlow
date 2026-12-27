package com.ling.iwaraflow

import android.view.View
import android.view.ViewGroup
import androidx.appcompat.app.AlertDialog
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class OptionFieldTest {
    private fun views(root: View): List<View> = buildList {
        add(root)
        if (root is ViewGroup) repeat(root.childCount) { addAll(views(root.getChildAt(it))) }
    }

    @Test fun selectedQualityChangesOnlyAfterSave() {
        val controller = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        val host = controller.get()
        try {
            val prefs = AppPrefs(host)
            val original = prefs.defaultQuality
            val all = views(host.window.decorView)
            val field = all.filterIsInstance<OptionField>().single { it.titleRes == R.string.ui_1a974d873720 }
            field.performClick()
            val dialog = ShadowDialog.getLatestDialog() as AlertDialog
            assertTrue(dialog.listView.isItemChecked(field.selectedItemPosition))
            assertEquals("720p", dialog.listView.getItemAtPosition(3))
            dialog.listView.performItemClick(null, 3, 3L)
            assertFalse(dialog.isShowing)
            assertEquals(3, field.selectedItemPosition)
            field.performClick()
            ShadowDialog.getLatestDialog().cancel()
            assertEquals(3, field.selectedItemPosition)
            assertEquals(original, prefs.defaultQuality)
            host.findViewById<View>(R.id.settingsSave).performClick()
            assertEquals("720", prefs.defaultQuality)
        } finally { controller.pause().stop().destroy() }
    }
}
