package com.ling.iwaraflow

import android.content.SharedPreferences
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.*
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PlatformBehaviorTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Test fun portraitPreferenceIsRestrictedToCompactPhones() {
        val phone = android.content.res.Configuration.UI_MODE_TYPE_NORMAL
        val free = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        for (width in listOf(320, 411, 599)) {
            assertEquals(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT,
                AdaptiveActivity.browsingOrientation(width, false, phone))
            assertEquals(free, AdaptiveActivity.browsingOrientation(width, true, phone))
        }
        for (width in listOf(0, 600, 720, 1280))
            assertEquals(free, AdaptiveActivity.browsingOrientation(width, false, phone))
        assertEquals(free, AdaptiveActivity.browsingOrientation(480, false, android.content.res.Configuration.UI_MODE_TYPE_DESK))
    }

    @Test @Config(qualifiers = "sw720dp-w1024dp-h720dp-land")
    fun tabletKeepsLandscapeAndUnsavedSettingsOnResize() {
        val host = org.robolectric.Robolectric.buildActivity(SettingsActivity::class.java).setup()
        try {
            val activity = host.get()
            assertEquals(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, activity.requestedOrientation)
            val save = activity.findViewById<View>(R.id.settingsSave)
            val config = android.content.res.Configuration(activity.resources.configuration).apply {
                screenWidthDp = 720
                screenHeightDp = 1024
                orientation = android.content.res.Configuration.ORIENTATION_PORTRAIT
            }
            host.configurationChange(config)
            assertSame(activity, host.get())
            assertSame(save, activity.findViewById<View>(R.id.settingsSave))
        } finally { host.pause().stop().destroy() }
    }

    @Test fun clockPreservesRoundingAndSigns() {
        assertEquals("0:00 / 1:00", PlaybackClock.preview(-1, 59_500))
        assertEquals("-0:59", PlaybackClock.remaining(59_499))
        assertEquals("-1:00:00", PlaybackClock.remaining(3_599_500))
        assertEquals("1:01:05 / 1:02:00   -0:02", PlaybackClock.preview(3_665_001, 3_720_000, -1500))
        assertEquals("0:00 / 0:09   +0:00", PlaybackClock.preview(0, 9000, 0))
    }

    @Test fun failedDurableWriteIsNotAcknowledged() {
        val store = mock(SharedPreferences::class.java)
        val editor = mock(SharedPreferences.Editor::class.java)
        `when`(store.edit()).thenReturn(editor)
        `when`(editor.commit()).thenReturn(false, true)
        assertFalse(store.commitChanges { putString("entry", "one") })
        assertTrue(store.commitChanges { remove("entry") })
        verify(editor, times(2)).commit()
        verify(editor, never()).apply()
    }

    @Test fun queueRebindsRetainedSlotsAndOnlyResizesTheTail() {
        val adapter = VideoAdapter(mock(IwaraApi::class.java), mock(HistoryStore::class.java), AppPrefs(context),
            mock(MediaPreloadCache::class.java), { _, _ -> }, {}, {}, {})
        val events = mutableListOf<String>()
        adapter.registerAdapterDataObserver(object : androidx.recyclerview.widget.RecyclerView.AdapterDataObserver() {
            override fun onChanged() = fail("Unexpected full refresh")
            override fun onItemRangeInserted(start: Int, count: Int) { events += "+$start/$count" }
            override fun onItemRangeRemoved(start: Int, count: Int) { events += "-$start/$count" }
            override fun onItemRangeChanged(start: Int, count: Int, payload: Any?) {
                assertNotNull(payload)
                events += "bind$start/$count"
            }
        })
        val first = VideoItem("first", "video", "", emptyList(), 0)
        try {
            adapter.replace(listOf(first))
            adapter.replace(listOf(first, first.copy(id = "next")))
            adapter.replace(listOf(first))
            adapter.replace(emptyList())
            assertEquals(listOf("+0/1", "bind0/1", "+1/1", "bind0/1", "-1/1", "-0/1"), events)
        } finally { adapter.releaseAll() }
    }

    @Test fun selectorKeyboardHasOneCallbackPerChange() {
        val field = OptionField(context, R.string.option_ai, listOf("one", "two"))
        val changes = mutableListOf<Int>()
        field.onSelectionChanged = { changes += it }
        field.setSelection(0)
        assertTrue(field.onKeyDown(KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT)))
        assertEquals(listOf(1), changes)
        assertEquals("two", field.text.toString())
        assertTrue(field.contentDescription.contains("two"))
    }

    @Test fun swipePanelsSupportAccessiblePageChanges() {
        val pages = SwipeTabsLayout(context)
        repeat(3) { pages.addView(View(context)) }
        pages.layout(0, 0, 300, 600)
        assertFalse(pages.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD, null))
        assertTrue(pages.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, null))
        assertEquals(1, pages.currentPage)
        assertTrue(pages.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD, null))
        assertEquals(0, pages.currentPage)
    }

    @Test fun draggingOrCancellingNeverClicksTheHeader() {
        val header = View(context)
        val drag = SheetDragToDismiss(View(context)) {}
        var taps = 0
        header.setOnClickListener { taps++ }
        fun touch(action: Int, y: Float) {
            val event = MotionEvent.obtain(0L, 100L, action, 0f, y, 0)
            try { drag.onTouch(header, event) } finally { event.recycle() }
        }
        touch(MotionEvent.ACTION_DOWN, 0f)
        touch(MotionEvent.ACTION_MOVE, -200f)
        touch(MotionEvent.ACTION_UP, 0f)
        touch(MotionEvent.ACTION_DOWN, 0f)
        touch(MotionEvent.ACTION_CANCEL, 0f)
        assertEquals(0, taps)
        touch(MotionEvent.ACTION_DOWN, 0f)
        touch(MotionEvent.ACTION_UP, 0f)
        assertEquals(1, taps)
    }

    @Test fun pageTapsAndSwipesAreDeliveredOnlyOnce() {
        val host = org.robolectric.Robolectric.buildActivity(android.app.Activity::class.java).setup()
        val pages = SwipeTabsLayout(host.get())
        host.get().setContentView(pages, android.view.ViewGroup.LayoutParams(600, 600))
        try {
            checkPageInput(pages)
        } finally { host.pause().stop().destroy() }
    }

    private fun checkPageInput(pages: SwipeTabsLayout) {
        var taps = 0
        var switches = 0
        repeat(2) { pages.addView(View(pages.context).apply { setOnClickListener { taps++ } }) }
        val size = View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY)
        pages.measure(size, size)
        pages.layout(0, 0, 600, 600)
        pages.onPageSettled = { switches++ }
        val down = android.os.SystemClock.uptimeMillis()
        var clock = down
        fun event(action: Int, x: Float) {
            val e = MotionEvent.obtain(down, clock, action, x, 150f, 0)
            clock += 100
            try { pages.dispatchTouchEvent(e) } finally { e.recycle() }
        }
        event(MotionEvent.ACTION_DOWN, 500f)
        event(MotionEvent.ACTION_UP, 500f)
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(1, taps)
        event(MotionEvent.ACTION_DOWN, 500f)
        event(MotionEvent.ACTION_MOVE, 300f)
        event(MotionEvent.ACTION_MOVE, 90f)
        event(MotionEvent.ACTION_UP, 40f)
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(1, taps)
        assertEquals(1, switches)
        assertEquals(1, pages.currentPage)
    }
}
