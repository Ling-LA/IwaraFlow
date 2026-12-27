package com.ling.iwaraflow

import androidx.recyclerview.widget.RecyclerView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class LintPerformanceTest {
    private fun item(id: String) = VideoItem(id, id, "guest", emptyList(), 0)

    private class Observer : RecyclerView.AdapterDataObserver() {
        val changes = mutableListOf<String>()
        override fun onChanged() { fail("Unexpected full refresh") }
        override fun onItemRangeInserted(start: Int, count: Int) { changes += "+$start/$count" }
        override fun onItemRangeRemoved(start: Int, count: Int) { changes += "-$start/$count" }
        override fun onItemRangeChanged(start: Int, count: Int, payload: Any?) {
            changes += if (payload == null) "bind$start/$count" else "partial$start/$count"
        }
    }

    @Test fun appendAndLikesDoNotReloadExistingCovers() {
        val adapter = BrowseVideoAdapter {}
        val items = mutableListOf(item("a"), item("b"))
        val observer = Observer()
        adapter.registerAdapterDataObserver(observer)
        adapter.submit(items)
        items += item("c")
        adapter.submit(items)
        adapter.likeChanged("b")
        adapter.submit(items)
        assertEquals(listOf("+0/2", "+2/1", "partial1/1"), observer.changes)
        adapter.submit(emptyList())
        assertEquals("-0/3", observer.changes.last())
    }

    @Test fun currentProbeOnlyUpdatesItsOwnCard() {
        val rows = listOf(item("one"), item("two"))
        val adapter = AuthorVideoListAdapter(rows) {}
        val observer = Observer()
        adapter.registerAdapterDataObserver(observer)
        adapter.availabilityChanged(item("two"))
        adapter.availabilityChanged(rows[1])
        assertEquals(listOf("partial1/1"), observer.changes)
    }

    @Test fun mergingAnIntermediateResultKeepsOldRows() {
        val before = listOf(item("a"), item("c"))
        val after = listOf(before[0], item("b"), before[1])
        val adapter = AuthorVideoListAdapter(after) {}
        val observer = Observer()
        adapter.registerAdapterDataObserver(observer)
        sortedPageDiff(before, after) { it.id }.dispatchUpdatesTo(adapter)
        assertEquals(listOf("+1/1"), observer.changes)
        sortedPageDiff(after, after.map { it.copy() }) { it.id }.dispatchUpdatesTo(adapter)
        assertEquals("bind0/3", observer.changes.last())
    }

    @Test fun pictureInPictureUsesVideoBoundsAndSafeFallback() {
        val viewport = android.graphics.Rect(10, 50, 1090, 2450)
        val portrait = PipRegistry.params(9f / 16, viewport)
        assertEquals(android.util.Rational(9, 16), portrait.aspectRatio)
        assertEquals(android.graphics.Rect(10, 290, 1090, 2210), portrait.sourceRectHint)
        assertEquals(android.graphics.Rect(10, 50, 1090, 2450), viewport)
        val missing = PipRegistry.params(Float.NaN, null)
        assertNull(missing.sourceRectHint)
        assertEquals(android.util.Rational(16, 9), missing.aspectRatio)
        assertTrue(PipRegistry.params(4f, viewport).aspectRatio!!.toFloat() <= 2.35f)
    }

    @Test fun diskChecksAreBoundedButRecheckAtTheReserve() {
        var time = 1000L
        var free = MediaPreloadCache.MIN_FREE_BYTES + 8192
        var calls = 0
        val guard = MediaPreloadCache.SpaceGuard({ time }) { calls++; free }
        assertTrue(guard.canWrite())
        repeat(1000) { assertTrue(guard.canWrite(8)) }
        assertEquals(1, calls)
        free -= 8192
        assertFalse(guard.canWrite(192))
        assertEquals(2, calls)
        free += 10_000_000
        time += 1000
        assertTrue(guard.canWrite())
        assertEquals(3, calls)
        free = 0
        assertFalse(guard.canWrite(4L * 1024 * 1024))
        assertFalse(MediaPreloadCache.SpaceGuard({ time }) { error("unmounted") }.canWrite())
    }
}
