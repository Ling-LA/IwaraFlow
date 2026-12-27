package com.ling.iwaraflow

import android.view.View
import androidx.viewpager2.widget.ViewPager2
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mockConstruction
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@LooperMode(LooperMode.Mode.PAUSED)
class BrowseNavigationTest {
    private fun field(target: Any, name: String) = target.javaClass.getDeclaredField(name).apply { isAccessible = true }
    private fun invoke(target: Any, name: String, vararg args: Any) = target.javaClass.declaredMethods
        .single { it.name == name }.apply { isAccessible = true }.invoke(target, *args)

    @Before fun skipUnrelatedFirstLaunchOverlays() {
        RuntimeEnvironment.getApplication().getSharedPreferences(AppPrefs.FILE, 0).edit()
            .putBoolean(PlaybackGuide.key(false), true).putBoolean(PlaybackGuide.key(true), true)
            .putBoolean(OverlayPermissionPrompt.KEY_SHOWN, true).commit()
    }

    @Test fun systemBackRestoresEveryCatalogWithoutAnOverlayButton() {
        mockConstruction(IwaraApi::class.java) { api, _ ->
            org.mockito.Mockito.`when`(api.isLoggedIn()).thenReturn(true)
        }.use {
            mockConstruction(UpdateManager::class.java).use {
                val controller = Robolectric.buildActivity(MainActivityV3::class.java).setup()
                val activity = controller.get()
                try {
                    @Suppress("UNCHECKED_CAST")
                    val states = field(activity, "browseStates").get(activity) as MutableMap<String, BrowseCatalogState>
                    for (source in listOf("following", "trending", "date", "popularity")) {
                        field(activity, "mode").set(activity, source)
                        val item = VideoItem("entry-$source", "Item", "Creator", emptyList(), 1, resumePlayWhenReady = false)
                        val state = BrowseCatalogState().apply { accept(0, listOf(item), 1, 28) }
                        states[source] = state
                        invoke(activity, "showBrowseGrid")
                        invoke(activity, "openBrowseVideo", 0)
                        assertFalse(field(activity, "showingBrowseGrid").getBoolean(activity))
                        assertNull(activity.window.decorView.findViewWithTag<View>("return_to_category_cards"))
                        activity.onBackPressedDispatcher.onBackPressed()
                        assertTrue(source, field(activity, "showingBrowseGrid").getBoolean(activity))
                        assertEquals(source, field(activity, "mode").get(activity))
                        assertFalse(activity.isFinishing)
                    }
                } finally { controller.pause().stop().destroy() }
            }
        }
    }

    @Test fun discoverRetainsItsSubpageAndGuestFollowingCannotShowAnotherCatalog() {
        mockConstruction(IwaraApi::class.java).use {
            mockConstruction(UpdateManager::class.java).use {
                val controller = Robolectric.buildActivity(MainActivityV3::class.java).setup()
                val activity = controller.get()
                try {
                    fun click(id: Int) = activity.findViewById<View>(id).performClick()
                    val subpages = activity.findViewById<View>(R.id.discoverTabs)
                    val grid = field(activity, "browseGrid").get(activity) as androidx.recyclerview.widget.RecyclerView
                    click(R.id.tabPopular)
                    assertEquals("popularity", field(activity, "mode").get(activity))
                    assertEquals(View.VISIBLE, subpages.visibility)
                    for (width in listOf(320, 667, 1080)) {
                        subpages.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(96, View.MeasureSpec.EXACTLY))
                        subpages.layout(0, 0, width, 96)
                        val popular = activity.findViewById<View>(R.id.subPopular)
                        val latest = activity.findViewById<View>(R.id.tabLatest)
                        assertEquals(width * 0.25f, latest.x + latest.width / 2f, 1f)
                        assertEquals(width * 0.75f, popular.x + popular.width / 2f, 1f)
                        assertEquals(latest.right, popular.left)
                    }
                    click(R.id.tabLatest)
                    assertEquals("date", field(activity, "mode").get(activity))
                    val refresh = field(activity, "browseRefresh").get(activity) as androidx.swiperefreshlayout.widget.SwipeRefreshLayout
                    refresh.isRefreshing = true
                    click(R.id.tabFollowing)
                    assertEquals("following", field(activity, "mode").get(activity))
                    assertFalse(refresh.isRefreshing)
                    assertEquals(View.GONE, subpages.visibility)
                    assertTrue(grid.adapter is FollowingFeedAdapter)
                    assertEquals(0, grid.adapter!!.itemCount)
                    assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.error).visibility)
                    click(R.id.tabPopular)
                    assertEquals("date", field(activity, "mode").get(activity))
                    assertTrue(activity.findViewById<View>(R.id.tabLatest).isSelected)
                    assertTrue(grid.adapter is BrowseVideoAdapter)
                    click(R.id.subPopular)
                    assertEquals("popularity", field(activity, "mode").get(activity))
                } finally { controller.pause().stop().destroy() }
            }
        }
    }

    @Test fun lateSubscriptionPageCannotLeakIntoAnotherAccountOrCategory() {
        val prefs = AppPrefs(RuntimeEnvironment.getApplication()).apply { accountId = "viewer" }
        val replies = mutableListOf<(Result<VideoListPage>) -> Unit>()
        mockConstruction(IwaraApi::class.java) { api, _ ->
            org.mockito.Mockito.`when`(api.isLoggedIn()).thenReturn(true)
            org.mockito.Mockito.`when`(api.recentFollowing("creator")).thenReturn(null)
            org.mockito.Mockito.`when`(api.recentFollowing("removed")).thenReturn(false)
            org.mockito.Mockito.doAnswer { call ->
                replies += call.getArgument<(Result<VideoListPage>) -> Unit>(3)
                null
            }.`when`(api).getBrowsePage(org.mockito.Mockito.eq("following") ?: "", org.mockito.Mockito.anyInt(),
                org.mockito.Mockito.anyInt(), org.mockito.Mockito.any<(Result<VideoListPage>) -> Unit>() ?: {})
        }.use {
            mockConstruction(UpdateManager::class.java).use {
                val controller = Robolectric.buildActivity(MainActivityV3::class.java).setup()
                val activity = controller.get()
                try {
                    fun click(id: Int) = activity.findViewById<View>(id).performClick()
                    val videos = listOf(VideoItem("post", "Post", "Creator", emptyList(), 0, authorId = "creator"))
                    val removed = videos.single().copy(id = "removed-post", authorId = "removed")
                    val result = Result.success(VideoListPage(videos + removed, 2, false))
                    val grid = field(activity, "browseGrid").get(activity) as androidx.recyclerview.widget.RecyclerView
                    click(R.id.tabFollowing)
                    click(R.id.tabTrending)
                    replies.first()(result)
                    assertEquals(0, grid.adapter!!.itemCount)
                    click(R.id.tabFollowing)
                    replies.last()(result)
                    assertEquals(2, grid.adapter!!.itemCount)
                    assertTrue(videos.single().authorFollowing)
                    invoke(activity, "openBrowseVideo", 0)
                    activity.onBackPressedDispatcher.onBackPressed()
                    assertTrue(field(activity, "showingBrowseGrid").getBoolean(activity))
                    assertEquals(2, grid.adapter!!.itemCount)
                    prefs.accountId = "new-viewer"
                    invoke(activity, "checkFollowingAccount")
                    assertEquals(1, grid.adapter!!.itemCount)
                    replies[1](result)
                    assertEquals(1, grid.adapter!!.itemCount)
                } finally { controller.pause().stop().destroy() }
            }
        }
    }

    @Test fun fullySeenPageAdvancesWithoutShowingWatchedCardsOrSkippingTheNextPage() {
        val app = RuntimeEnvironment.getApplication()
        AppPrefs(app).skipSeenEverywhere = true
        HistoryStore(app).use { it.markSeen("seen") }
        val requests = mutableListOf<Int>()
        mockConstruction(IwaraApi::class.java) { api, _ ->
            org.mockito.Mockito.doAnswer { call ->
                val page = call.getArgument<Int>(1)
                requests += page
                val item = VideoItem(if (page == 0) "seen" else "new", "Post", "Creator", emptyList(), 1)
                call.getArgument<(Result<VideoListPage>) -> Unit>(3)(Result.success(VideoListPage(listOf(item), 2, page == 0)))
                null
            }.`when`(api).getBrowsePage(org.mockito.Mockito.eq("popularity") ?: "", org.mockito.Mockito.anyInt(),
                org.mockito.Mockito.anyInt(), org.mockito.Mockito.any<(Result<VideoListPage>) -> Unit>() ?: {})
        }.use {
            mockConstruction(UpdateManager::class.java).use {
                val controller = Robolectric.buildActivity(MainActivityV3::class.java).setup()
                val activity = controller.get()
                try {
                    activity.findViewById<View>(R.id.tabPopular).performClick()
                    assertEquals(listOf(0, 1), requests)
                    @Suppress("UNCHECKED_CAST")
                    val states = field(activity, "browseStates").get(activity) as Map<String, BrowseCatalogState>
                    assertEquals(listOf("new"), states.getValue("popularity").items.map { it.id })
                    assertFalse(states.getValue("popularity").canLoadMore)
                } finally { controller.pause().stop().destroy() }
            }
        }
    }

    @Test fun categoryOpensAsCardsAndReturningFromSettingsDoesNotAutoplay() {
        mockConstruction(IwaraApi::class.java).use {
            mockConstruction(UpdateManager::class.java).use {
                val controller = Robolectric.buildActivity(MainActivityV3::class.java).setup()
                val activity = controller.get()
                try {
                    activity.findViewById<View>(R.id.tabPopular).performClick()
                    activity.findViewById<View>(R.id.tabLatest).performClick()
                    assertTrue(field(activity, "showingBrowseGrid").getBoolean(activity))
                    assertEquals(View.GONE, activity.findViewById<View>(R.id.pager).visibility)
                    controller.pause().stop().restart().start().resume()
                    val adapter = field(activity, "adapter").get(activity) as VideoAdapter
                    assertFalse(field(adapter, "playbackEnabled").getBoolean(adapter))
                } finally { controller.pause().stop().destroy() }
            }
        }
    }

    @Test fun cardOpensOrderedSwipeFeedAndBackKeepsSameCategoryItems() {
        mockConstruction(IwaraApi::class.java).use {
            mockConstruction(UpdateManager::class.java).use {
                val controller = Robolectric.buildActivity(MainActivityV3::class.java).setup()
                val activity = controller.get()
                try {
                    activity.findViewById<View>(R.id.tabTrending).performClick()
                    @Suppress("UNCHECKED_CAST")
                    val states = field(activity, "browseStates").get(activity) as MutableMap<String, BrowseCatalogState>
                    val state = states.getValue("trending")
                    val videos = (0..7).map { VideoItem("v-$it", "Video $it", "Example", emptyList(), it) }
                    state.accept(0, videos, videos.size, 28)
                    invoke(activity, "showBrowseGrid")
                    invoke(activity, "openBrowseVideo", 3)
                    val pager = activity.findViewById<ViewPager2>(R.id.pager)
                    assertFalse(field(activity, "showingBrowseGrid").getBoolean(activity))
                    assertEquals(3, pager.currentItem)
                    assertEquals(videos.map { it.id }, (pager.adapter as VideoAdapter).items.map { it.id })
                    pager.setCurrentItem(4, false)
                    assertFalse("Fixture must not dismiss first-launch onboarding instead of navigating", PlaybackGuide.isActive(activity))
                    activity.onBackPressedDispatcher.onBackPressed()
                    assertFalse(activity.isFinishing)
                    assertTrue(field(activity, "showingBrowseGrid").getBoolean(activity))
                    assertSame(state, states.getValue("trending"))
                    assertEquals(8, state.items.size)
                    assertFalse(field(pager.adapter!!, "playbackEnabled").getBoolean(pager.adapter))
                } finally { controller.pause().stop().destroy() }
            }
        }
    }

    @Test fun guideTemporarilyRevealsPlayerAndRestoresPausedGrid() {
        mockConstruction(IwaraApi::class.java).use {
            mockConstruction(UpdateManager::class.java).use {
                val controller = Robolectric.buildActivity(MainActivityV3::class.java).setup()
                val activity = controller.get()
                try {
                    activity.findViewById<View>(R.id.tabPopular).performClick()
                    @Suppress("UNCHECKED_CAST")
                    val states = field(activity, "browseStates").get(activity) as MutableMap<String, BrowseCatalogState>
                    val video = VideoItem("guide", "Neutral fixture", "Example", emptyList(), 1, resumePlayWhenReady = false)
                    states.getValue("popularity").accept(0, listOf(video), 1, 28)
                    invoke(activity, "showBrowseGrid")
                    PlaybackGuide.show(activity, false)
                    val adapter = field(activity, "adapter").get(activity) as VideoAdapter
                    assertFalse(field(activity, "showingBrowseGrid").getBoolean(activity))
                    assertTrue(field(adapter, "guideVisible").getBoolean(adapter))
                    assertSame(video, adapter.items.single())
                    activity.onBackPressedDispatcher.onBackPressed()
                    assertFalse(PlaybackGuide.isActive(activity))
                    assertTrue(field(activity, "showingBrowseGrid").getBoolean(activity))
                    assertFalse(field(adapter, "playbackEnabled").getBoolean(adapter))
                    assertFalse(video.resumePlayWhenReady)
                } finally { PlaybackGuide.dismiss(activity); controller.pause().stop().destroy() }
            }
        }
    }

    @Test fun guideInvalidatesPendingGridLoadAndRetriesItAfterDismissal() {
        mockConstruction(IwaraApi::class.java).use {
            mockConstruction(UpdateManager::class.java).use {
                val controller = Robolectric.buildActivity(MainActivityV3::class.java).setup()
                val activity = controller.get()
                try {
                    activity.findViewById<View>(R.id.tabPopular).performClick()
                    activity.findViewById<View>(R.id.tabLatest).performClick()
                    val requestSerial = field(activity, "requestSerial")
                    val beforeGuide = requestSerial.getInt(activity)
                    assertTrue(field(activity, "loadingMore").getBoolean(activity))
                    PlaybackGuide.show(activity, false)
                    assertTrue(requestSerial.getInt(activity) > beforeGuide)
                    assertFalse(field(activity, "loadingMore").getBoolean(activity))
                    activity.onBackPressedDispatcher.onBackPressed()
                    assertTrue(field(activity, "showingBrowseGrid").getBoolean(activity))
                    assertTrue("First category page must be retried after the guide", field(activity, "loadingMore").getBoolean(activity))
                    val adapter = field(activity, "adapter").get(activity) as VideoAdapter
                    assertFalse(field(adapter, "playbackEnabled").getBoolean(adapter))
                } finally { PlaybackGuide.dismiss(activity); controller.pause().stop().destroy() }
            }
        }
    }
}
