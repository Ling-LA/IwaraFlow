package com.ling.iwaraflow

import android.content.Intent
import android.content.IntentFilter
import android.os.SystemClock
import android.view.View
import android.widget.Button
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Render neutral fixtures only. No store launch, credential entry or redemption. */
@RunWith(AndroidJUnit4::class)
class WuraProfileDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app get() = instrumentation.targetContext
    private val snapshots = ProfileUiDeviceTest()
    private val owner = MyProfile(IwaraAuthor("fixture", "晴空工作室", "sky_studio", "动画短片与音乐影像。"),
        12_580, SecureSessionStore.accountRevision)

    private fun main(block: () -> Unit) = instrumentation.runOnMainSync(block)
    private fun works(activity: MyActivity) {
        val titles = listOf("晴空下的城市", "夜航 · 光与影", "回到夏天", "旅行日记")
        val rows = titles.mapIndexed { index, title ->
            VideoItem("sample-$index", title, "晴空工作室", listOf("animation", "music"), 160 - index * 10,
                views = 4200 - index * 400, createdAt = 1791244800000L)
        }
        activity.findViewById<RecyclerView>(R.id.authorVideos).apply {
            layoutManager = LinearLayoutManager(activity)
            adapter = AuthorVideoListAdapter(rows) {}
        }
        activity.findViewById<TextView>(R.id.authorStatus).text = MyActivity.worksStatus(rows.size, false)
    }

    @Test fun profileAndCreatorHaveDistinctAlignedActions() {
        val activity = instrumentation.startActivitySync(Intent(app, MyActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MyActivity
        try {
            main {
                MyActivity::class.java.getDeclaredField("more").apply { isAccessible = true }.setBoolean(activity, false)
                activity.bindProfile(owner.author)
                activity.bindWallet(owner)
                works(activity)
            }
            snapshots.screenshot("wallet-profile")
            main {
                assertEquals(View.GONE, activity.findViewById<View>(R.id.donateButton).visibility)
                assertTrue(activity.findViewById<View>(R.id.walletCard).isShown)
                assertEquals("12,580", activity.findViewById<TextView>(R.id.walletAmount).text.toString())
                // Inflate the exact author layout in the test host without fetching an author's works.
                activity.setContentView(R.layout.activity_author)
                activity.bindProfile(owner.author.copy(description = ""))
                activity.findViewById<Button>(R.id.followButton).setText(R.string.ui_a3c7f74cf331)
                activity.findViewById<Button>(R.id.friendButton).setText(R.string.ui_2509a9f1586c)
                activity.findViewById<Button>(R.id.donateButton).visibility = View.VISIBLE
                works(activity)
            }
            snapshots.screenshot("wallet-creator")
            main {
                val actions = listOf(R.id.followButton, R.id.friendButton, R.id.donateButton)
                    .map { activity.findViewById<Button>(it) }
                assertTrue(actions.all { it.isShown && it.height == actions.first().height })
                assertTrue(actions.zipWithNext().all { (a, b) -> a.parent === b.parent && a.right < b.left })
                assertNotSame(activity.findViewById<View>(R.id.authorShare).parent, actions.last().parent)
                assertEquals(View.GONE, activity.findViewById<View>(R.id.authorDescription).visibility)
            }
        } finally { main { activity.finish() } }
    }

    private fun awaitInitialLoad(activity: WuraActivity) {
        // An idle UI thread can still have a pending worker reading Android Keystore.
        // Refresh is re-enabled only after that result has been applied to the screen.
        val deadline = SystemClock.elapsedRealtime() + 10_000
        while (SystemClock.elapsedRealtime() < deadline) {
            var ready = false
            main {
                assertFalse("Wallet closed during initial account check", activity.isFinishing)
                ready = activity.findViewById<Button>(R.id.walletAction).isEnabled
            }
            if (ready) return
            SystemClock.sleep(40)
        }
        fail("Initial account check did not complete")
    }

    @Test fun topUpScreenNeverLaunchesCheckoutOnSelection() {
        val activity = instrumentation.startActivitySync(Intent(app, WuraActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as WuraActivity
        val shop = instrumentation.addMonitor(IntentFilter(Intent.ACTION_VIEW).apply {
            addDataScheme("https")
            addCategory(Intent.CATEGORY_BROWSABLE)
        }, null, true)
        try {
            awaitInitialLoad(activity)
            main {
                assertFalse(activity.findViewById<Button>(R.id.walletShop).isEnabled)
                activity.bindProfile(owner)
                assertTrue(activity.findViewById<Button>(R.id.walletShop).isEnabled)
                val packs = activity.findViewById<android.widget.LinearLayout>(R.id.walletPacks)
                assertEquals(2, packs.childCount)
                (packs.getChildAt(0) as android.widget.LinearLayout).getChildAt(1).apply {
                    performClick()
                    assertTrue(isSelected)
                }
                assertFalse(activity.findViewById<Button>(R.id.walletRedeem).isEnabled)
                assertFalse(activity.findViewById<View>(R.id.walletCode).isSaveEnabled)
            }
            snapshots.screenshot("wallet-top-up")
            assertEquals("Pack selection must not launch the shop", 0, shop.hits)
            assertFalse(activity.isFinishing)
        } finally {
            instrumentation.removeMonitor(shop)
            main { activity.finish() }
        }
    }
}
