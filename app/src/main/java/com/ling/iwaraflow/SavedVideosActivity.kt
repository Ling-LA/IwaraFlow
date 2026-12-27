package com.ling.iwaraflow

import androidx.core.net.toUri
import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Environment
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.lifecycle.Lifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2

/**
 * 浏览历史 / 我的收藏 / 已下载。列表页点一条进入竖滑播放页：上滑是列表里的下一条，
 * 滑到底提示没有更多；已下载的视频直接放本地文件，其它照常在线播放。
 * 播放页和作者作品页是同一套：评论、简介、小窗、分享、下载都在。
 */
class SavedVideosActivity : AdaptiveActivity(), PlaybackGuideHost {
    override val playbackGuideAdapter: VideoAdapter get() = feedAdapter
    override fun setPlaybackGuideFullscreen(enabled: Boolean) = setFullscreen(enabled)

    private lateinit var api: IwaraApi
    private lateinit var history: HistoryStore
    private lateinit var prefs: AppPrefs
    private lateinit var playlistFavorites: PlaylistFavorites
    private lateinit var mediaCache: MediaPreloadCache
    private lateinit var listPage: View
    private lateinit var feedPage: View
    private lateinit var listView: RecyclerView
    private lateinit var pager: ViewPager2
    private lateinit var adapter: SavedVideoListAdapter
    private lateinit var feedAdapter: VideoAdapter
    private lateinit var comments: CommentsHost
    private val items = mutableListOf<VideoItem>()
    private val downloads = mutableMapOf<String, DownloadLibrary.Entry>()
    private var closed = false
    private var inFeed = false
    private var kind = KIND_HISTORY
    private var listTotal = 0
    private var listLoading = false
    private var listSerial = 0
    private var listOffset = 0
    private var listBaseOffset = 0
    private var listQuery = ""
    private var ascending = false
    private var likedOnly = false
    private var playlistId = ""
    private var playlistTitle = ""
    private var playlistPageSession: PlaylistStore.Snapshot? = null
    private var playlistNextPage = 0
    private var playlistOffline = false
    private var likesChanged = false
    private var likedFilterIds = emptySet<String>()
    private var likeSubscription: java.io.Closeable? = null
    private var advanceAfterLoad = false
    private val listWorker = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val listHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var searchTask: Runnable? = null
    private var restoringVideo: VideoItem? = null
    private var restoredListIndex = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_saved_videos)

        PageNavigation.install(this, findViewById(R.id.savedFeedPage)) { feedAdapter.suspendPlayback() }
        api = IwaraApi(this)
        history = HistoryStore(this)
        prefs = AppPrefs(this)
        playlistFavorites = PlaylistFavorites(this, api, history)
        mediaCache = MediaPreloadCache(this)
        listPage = findViewById(R.id.savedListPage)
        feedPage = findViewById(R.id.savedFeedPage)
        listView = findViewById(R.id.savedVideos)
        pager = findViewById(R.id.savedPager)
        adapter = SavedVideoListAdapter(items, ::openVideo) { item -> downloads[item.id]?.note() }
        listView.layoutManager = LinearLayoutManager(this)
        listView.adapter = adapter

        findViewById<View>(R.id.savedBack).setOnClickListener { finish() }
        findViewById<View>(R.id.savedFeedBack).setOnClickListener { handleBack() }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = handleBack()
        })
        kind = intent.getStringExtra(EXTRA_KIND) ?: KIND_HISTORY
        playlistId = intent.getStringExtra(EXTRA_PLAYLIST_ID).orEmpty()
        playlistTitle = intent.getStringExtra(EXTRA_PLAYLIST_TITLE).orEmpty()
        if (kind == KIND_PLAYLIST) playlistPageSession = if (savedInstanceState?.containsKey("playlist_page_account") == true) {
            PlaylistStore.Snapshot(savedInstanceState.getString("playlist_page_account").orEmpty(),
                savedInstanceState.getLong("playlist_page_session"))
        } else playlistFavorites.store.snapshot()
        if (kind == KIND_PLAYLIST) adapter.onLongClick = { item ->
            if (currentPlaylistPage()) {
                val folder = playlistFavorites.store.folders().firstOrNull { it.id == playlistId }
                    ?: PlaylistFolder(playlistId, playlistTitle)
                PlaylistManagement.videoMenu(this, playlistFavorites, folder, item) { result ->
                    if (currentPlaylistPage()) {
                        result.onSuccess {
                            item.localFavorite = it.saved
                            if (it.changed && !it.saved) history.recordInteractionAsync(item, "unfavorite", -0.9)
                        }
                        // Re-read the actual source even on partial failure; never optimistically
                        // hide a video that the server has kept in this folder.
                        loadLibraryPage(reset = true)
                    }
                }
            }
        }
        findViewById<TextView>(R.id.savedTitle).text = pageTitle()
        findViewById<TextView>(R.id.savedFeedBack).text = getString(R.string.back_to_page, pageTitle())

        feedAdapter = VideoAdapter(
            api = api,
            history = history,
            prefs = prefs,
            mediaCache = mediaCache,
            onDownload = ::download,
            onEnterPip = { FloatingVideoService.request(this, feedAdapter, ::enterPip) },
            onShare = ::shareVideo,
            onEnded = ::nextVideo,
            onNeedLogin = { Toast.makeText(this, UiText.text(R.string.ui_1ff82bfd157a, "请先在主页登录 Iwara"), Toast.LENGTH_SHORT).show() },
            onComments = { comments.open(it) },
            onInfo = { comments.open(it, CommentsPanel.Tab.INFO) },
            onFullscreen = { _, enabled -> setFullscreen(enabled) }
        )
        pager.adapter = feedAdapter
        pager.offscreenPageLimit = 1
        val density = resources.displayMetrics.density
        comments = CommentsHost(
            pager = pager,
            panelRoot = findViewById(R.id.commentsPanel),
            scrim = findViewById(R.id.commentsScrim),
            adapter = feedAdapter,
            api = api,
            topBarHeight = { (60 * density).toInt() },
            gapPx = (20 * density).toInt(),
            onNeedLogin = { Toast.makeText(this, UiText.text(R.string.ui_1ff82bfd157a, "请先在主页登录 Iwara"), Toast.LENGTH_SHORT).show() },
            onOpenAuthor = ::openAuthor,
            onCommentPosted = { history.recordInteractionAsync(it, "comment", 1.5) },
            onOpenTag = ::openTagSearch
        )
        pager.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
            override fun onPageSelected(position: Int) {
                if (FullscreenMode.isChangingViewport(pager)) return
                comments.close()
                feedAdapter.setActive(position)
                if (position >= items.size - 5) loadLibraryPage()
            }
        })
        EndOfFeedHint.install(pager) { listLoading || listOffset < listTotal }
        val restored = PagePlaybackState.read(savedInstanceState, prefs)
        listQuery = savedInstanceState?.getString("library_query").orEmpty()
        ascending = savedInstanceState?.getBoolean("library_ascending") ?: false
        likedOnly = savedInstanceState?.getBoolean("library_liked_only") ?: false
        if (restored != null) {
            listOffset = PagePlaybackState.start(savedInstanceState!!)
            listBaseOffset = listOffset
            if (kind == KIND_PLAYLIST) { listOffset = 0; listBaseOffset = 0 }
            listTotal = Int.MAX_VALUE
            restoredListIndex = restored.currentIndex
            if (savedInstanceState!!.getBoolean("page_in_feed")) restoringVideo = restored.items[restored.currentIndex]
        }
        installLibraryControls()
        likedFilterIds = prefs.likeStates.likedIds()
        likeSubscription = prefs.likeStates.listen {
            if (kind == KIND_HISTORY && likedOnly) {
                val next = prefs.likeStates.likedIds()
                if (next == likedFilterIds) return@listen
                likedFilterIds = next
                likesChanged = true
                if (!inFeed && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                    likesChanged = false
                    loadLibraryPage(reset = true)
                }
            }
        }
        loadLibraryPage(reset = restored == null)
    }

    private fun installLibraryControls() {
        val header = findViewById<TextView>(R.id.savedSubtitle).parent as android.widget.LinearLayout
        if (kind == KIND_PLAYLIST) {
            installLibraryPagination()
            return
        }
        val controls = android.widget.LinearLayout(this).apply { gravity = android.view.Gravity.CENTER_VERTICAL }
        val input = android.widget.EditText(this).apply {
            hint = UiText.text(R.string.ui_0114777cbaaf, "搜索标题、作者或标签"); textSize = 14f; setSingleLine()
            contentDescription = UiText.text(R.string.ui_c76755097242, "搜索本地列表"); setText(listQuery)
        }
        val sort = android.widget.Button(this).apply {
            text = if (ascending) UiText.text(R.string.ui_c7a4163933cf, "最早在前") else UiText.text(R.string.ui_c2fb4c34d471, "最新在前"); setOnClickListener {
                ascending = !ascending; text = if (ascending) UiText.text(R.string.ui_c7a4163933cf, "最早在前") else UiText.text(R.string.ui_c2fb4c34d471, "最新在前")
                loadLibraryPage(reset = true)
            }
        }
        controls.addView(input, android.widget.LinearLayout.LayoutParams(0, -2, 1f))
        controls.addView(sort); header.addView(controls)
        if (kind == KIND_HISTORY) header.addView(android.widget.CheckBox(this).apply {
            text = UiText.text(R.string.ui_c6b2e225a045, "仅显示已点赞视频"); tag = "history_liked_only"; isChecked = likedOnly
            setTextColor(UiPalette.resolve(this@SavedVideosActivity, 0xFF17324A.toInt()))
            setOnCheckedChangeListener { _, enabled ->
                likedOnly = enabled; likedFilterIds = prefs.likeStates.likedIds()
                likesChanged = false; loadLibraryPage(reset = true)
            }
        })
        input.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                listQuery = s?.toString().orEmpty()
                searchTask?.let(listHandler::removeCallbacks)
                searchTask = Runnable { loadLibraryPage(reset = true) }.also { listHandler.postDelayed(it, 250) }
            }
            override fun afterTextChanged(s: android.text.Editable?) {}
        })
        installLibraryPagination()
    }

    private fun installLibraryPagination() {
        listView.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(view: RecyclerView, dx: Int, dy: Int) {
                if ((view.layoutManager as LinearLayoutManager).findLastVisibleItemPosition() >= items.size - 8)
                    loadLibraryPage()
            }
        })
    }

    private fun clearRows() {
        val count = items.size
        items.clear()
        downloads.clear()
        if (count > 0) adapter.notifyItemRangeRemoved(0, count)
    }

    /** An old account's public playlist must never become the new account's saved library. */
    private fun currentPlaylistPage(): Boolean {
        if (kind != KIND_PLAYLIST) return true
        if (playlistPageSession?.let(playlistFavorites.store::current) == true) return true
        if (!closed) {
            closed = true; listSerial++; listLoading = false
            clearRows()
            if (::comments.isInitialized) comments.close()
            if (::feedAdapter.isInitialized) feedAdapter.suspendPlayback()
            playlistFavorites.close()
            Toast.makeText(this, UiText.text(R.string.ui_e213f78627c3, "账号已切换，请重新打开收藏夹"), Toast.LENGTH_SHORT).show()
            finish()
        }
        return false
    }

    private fun loadLibraryPage(reset: Boolean = false) {
        if (closed || !currentPlaylistPage()) return
        if (reset) { listSerial++; listOffset = 0; listBaseOffset = 0; playlistNextPage = 0; listLoading = false; listTotal = Int.MAX_VALUE }
        if (listLoading || listOffset >= listTotal) return
        val serial = listSerial
        val offset = listOffset
        val query = listQuery
        val order = ascending
        val filterLikes = likedOnly && kind == KIND_HISTORY
        listLoading = true
        val complete: (Result<Triple<SavedLibrary.Page, List<DownloadLibrary.Entry>, Boolean>>) -> Unit = { result ->
            runOnUiThread {
                if (closed || !currentPlaylistPage() || serial != listSerial) return@runOnUiThread
                listLoading = false
                result.onSuccess { (page, entries, downloaded) ->
                    val previous = items.size
                    val from = if (reset) 0 else previous
                    if (reset) { items.clear(); downloads.clear() }
                    entries.forEach { downloads[it.item.id] = it }
                    val known = items.mapTo(HashSet()) { it.id }
                    val added = page.items.filter { known.add(it.id) }
                    items += added
                    listOffset = offset + page.items.size
                    listTotal = page.total
                    if (reset) adapter.replaceRange(previous, added.size)
                    else if (added.isNotEmpty()) adapter.notifyItemRangeInserted(from, added.size)
                    if (inFeed && !reset) feedAdapter.append(added.map { it.copy() })
                    findViewById<TextView>(R.id.savedSubtitle).text = if (downloaded) downloadsSubtitle()
                        else UiText.text(R.string.ui_b15546463b1f, "共 %1\$s 条 · 已加载 %2\$s 条", page.total, items.size) + if (items.size < page.total) UiText.text(R.string.ui_b42c236a7065, " · 下滑继续") else ""
                    if (kind == KIND_PLAYLIST && playlistOffline) findViewById<TextView>(R.id.savedSubtitle).append(UiText.text(R.string.ui_6577ea6a94c6, " · 离线缓存"))
                    val current = if (inFeed) pager.currentItem else
                        (listView.layoutManager as LinearLayoutManager).findFirstVisibleItemPosition()
                    val remove = minOf((items.size - 2000).coerceAtLeast(0), (current - 80).coerceAtLeast(0))
                    if (remove > 0) {
                        items.take(remove).forEach { downloads.remove(it.id) }
                        items.subList(0, remove).clear(); listBaseOffset += remove
                        adapter.notifyItemRangeRemoved(0, remove)
                        if (inFeed) { feedAdapter.discardConsumed(remove); pager.setCurrentItem(current - remove, false) }
                        else listView.scrollToPosition(current - remove)
                    }
                    if (kind != KIND_PLAYLIST) enrichMissingVideoDetails((from - remove).coerceAtLeast(0))
                    val restore = restoringVideo
                    if (restore != null) {
                        val found = items.firstOrNull { it.id == restore.id }
                        if (found != null) {
                            restoringVideo = null
                            found.resumePositionMs = restore.resumePositionMs
                            found.resumePlayWhenReady = restore.resumePlayWhenReady
                            openVideo(found)
                        } else if (kind == KIND_PLAYLIST && listOffset < listTotal) {
                            loadLibraryPage()
                        } else if (kind == KIND_PLAYLIST) {
                            restoringVideo = null
                        }
                    } else if (restoredListIndex > 0) {
                        listView.scrollToPosition(restoredListIndex); restoredListIndex = 0
                    }
                    if (advanceAfterLoad) {
                        advanceAfterLoad = false
                        if (pager.currentItem + 1 < feedAdapter.itemCount) pager.setCurrentItem(pager.currentItem + 1, true)
                    }
                }.onFailure {
                    if (kind == KIND_PLAYLIST && it is PlaylistHttpException && it.status in setOf(400, 401, 403, 404)) {
                        clearRows(); listTotal = 0
                    }
                    findViewById<TextView>(R.id.savedSubtitle).apply {
                        text = UiText.text(R.string.ui_db092fa9115c, "读取失败，点击重试"); setOnClickListener { loadLibraryPage(reset) }
                    }
                }
            }
        }
        if (kind == KIND_PLAYLIST) {
            playlistFavorites.getFolderPage(playlistId, playlistNextPage) { result ->
                if (closed || !currentPlaylistPage() || serial != listSerial) return@getFolderPage
                complete(result.map { page ->
                    playlistNextPage++
                    playlistOffline = page.offline
                    playlistTitle = page.folder.title
                    findViewById<TextView>(R.id.savedTitle).text = pageTitle()
                    findViewById<TextView>(R.id.savedFeedBack).text = getString(R.string.back_to_page, pageTitle())
                    val total = if (page.hasMore) maxOf(page.total, offset + page.items.size + 1) else offset + page.items.size
                    page.items.forEach(prefs.likeStates::apply)
                    Triple(SavedLibrary.Page(page.items, total), emptyList(), false)
                })
            }
        } else listWorker.execute {
            complete(runCatching {
                if (kind == KIND_DOWNLOADS) {
                    val entries = DownloadLibrary.entries(this, history, offset, 48, query, order)
                    Triple(SavedLibrary.Page(entries.map { it.item }, history.downloadCount(query)), entries, true)
                } else Triple(SavedLibrary.page(history.libraryDatabase, kind == KIND_FAVORITES,
                    offset, 48, query, order, if (filterLikes) prefs.likeStates.likedIds() else null), emptyList<DownloadLibrary.Entry>(), false)
            }.mapCatching { triple ->
                val statuses = history.loadStatuses(triple.first.items.map { it.id })
                triple.first.items.forEach { it.localFavorite = it.id in statuses.favorites; prefs.likeStates.apply(it) }
                triple
            })
        }
    }

    private fun pageTitle(): String = when (kind) {
        KIND_FAVORITES -> UiText.text(R.string.ui_c670e07b45a1, "旧版本地收藏")
        KIND_PLAYLIST -> playlistTitle.ifBlank { UiText.text(R.string.ui_796d20e91588, "收藏夹") }
        KIND_DOWNLOADS -> UiText.text(R.string.ui_e2f12da7faa6, "已下载")
        else -> UiText.text(R.string.ui_648de25583ea, "浏览历史")
    }

    private fun downloadsSubtitle(): String {
        if (items.isEmpty()) return UiText.text(R.string.ui_655e10b86d49, "还没有下载过视频")
        val ready = downloads.values.filter { it.state == DownloadLibrary.State.READY }
        val size = DownloadLibrary.formatSize(ready.sumOf { it.sizeBytes })
        return buildString {
            append(UiText.text(R.string.ui_5f4815e8c371, "共 %1\$s 个 · 已加载 %2\$s 个", listTotal, items.size))
            if (ready.size < items.size) append(UiText.text(R.string.ui_e91358d1a1e5, " · %1\$s 个可播放", ready.size))
            if (size.isNotEmpty()) append(UiText.text(R.string.ui_df49756dd8f5, " · 本页 %1\$s", size))
        }
    }

    private fun enrichMissingVideoDetails(from: Int = 0) {
        val serial = listSerial
        items.drop(from).forEachIndexed { relative, original ->
            val index = from + relative
            api.getVideo(original.id) { result ->
                result.onSuccess { fresh ->
                    if (closed) return@onSuccess
                    runOnUiThread {
                        if (closed || serial != listSerial || index !in items.indices || items[index].id != original.id) return@runOnUiThread
                        val keepFavorite = original.localFavorite
                        val keepPosition = original.resumePositionMs
                        items[index] = fresh.copy(localFavorite = keepFavorite, resumePositionMs = keepPosition, resumePlayWhenReady = original.resumePlayWhenReady)
                        adapter.notifyItemChanged(index)
                        // 播放页里已经放着这条的话，把作者 id、点赞数这些补进去。
                        feedAdapter.items.firstOrNull { it.id == original.id }?.let { shown ->
                            if (shown.authorId.isBlank()) shown.authorId = fresh.authorId
                            if (shown.authorUsername.isBlank()) shown.authorUsername = fresh.authorUsername
                            if (shown.description.isBlank()) shown.description = fresh.description
                            shown.likes = maxOf(shown.likes, fresh.likes)
                            shown.liked = fresh.liked
                            shown.authorFollowing = fresh.authorFollowing
                            feedAdapter.refreshItem(shown.id)
                        }
                    }
                }
            }
        }
    }

    /**
     * 进入竖滑播放页，从点中的那条开始，整份列表都能上下滑。
     * 下好的视频直接放本地那一份——下载就是为了这个；还没下完 / 文件不在了的照常在线播。
     */
    private fun openVideo(item: VideoItem) {
        if (!currentPlaylistPage()) return
        if (closed) return
        val index = items.indexOfFirst { it.id == item.id }
        if (index < 0) return
        val feed = items.map { entry ->
            val local = downloads[entry.id]?.takeIf { it.state == DownloadLibrary.State.READY }?.localUri?.toString()
            entry.copy().also { copy ->
                copy.localFavorite = entry.localFavorite
                if (local != null) {
                    copy.sources = listOf(VideoSource(MainActivityV3.LOCAL_SOURCE_NAME, local, 10_000))
                    copy.streamUrl = local
                    copy.selectedQuality = MainActivityV3.LOCAL_SOURCE_NAME
                }
            }
        }
        inFeed = true
        listPage.visibility = View.GONE
        feedPage.visibility = View.VISIBLE
        feedAdapter.replace(feed)
        pager.setCurrentItem(index, false)
        feedAdapter.setActive(index)
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) feedAdapter.resumeActive()
    }

    private fun showList() {
        if (!inFeed || closed) return
        comments.close()
        feedAdapter.pauseAll()
        inFeed = false
        feedPage.visibility = View.GONE
        listPage.visibility = View.VISIBLE
        if (likesChanged) { likesChanged = false; loadLibraryPage(reset = true) }
        else if (kind == KIND_PLAYLIST) loadLibraryPage(reset = true)
    }

    private fun setFullscreen(enabled: Boolean) {
        window.decorView.findViewWithTag<View>("page_navigation_menu")?.visibility = if (enabled) View.GONE else View.VISIBLE
        if (closed || isFinishing || isDestroyed) return
        comments.close()
        FullscreenMode.apply(this, feedAdapter, listOf(findViewById<View>(R.id.savedFeedBack)), enabled)
    }

    private fun handleBack() {
        if (closed) return
        when {
            comments.isOpen -> comments.close()
            feedAdapter.isFullscreen -> setFullscreen(false)
            inFeed -> showList()
            else -> finish()
        }
    }

    /** 一条播完自动下一条；最后一条播完停在这里并提示。 */
    private fun nextVideo(position: Int) {
        if (closed) return
        if (position + 1 < feedAdapter.itemCount) pager.setCurrentItem(position + 1, true)
        else if (listOffset < listTotal || listLoading) { advanceAfterLoad = true; loadLibraryPage() }
        else EndOfFeedHint.show(this)
    }

    /** 卡片上的作者名（item_video.xml 里的 onClick）。 */
    @Suppress("UNUSED_PARAMETER")
    fun openAuthorProfile(view: View) {
        if (!inFeed) return
        val item = feedAdapter.items.getOrNull(pager.currentItem) ?: return
        if (item.authorId.isBlank() && item.authorUsername.isBlank()) {
            Toast.makeText(this, UiText.text(R.string.ui_f8b0611758b4, "正在读取作者资料…"), Toast.LENGTH_SHORT).show()
            api.getVideo(item.id) { result ->
                runOnUiThread {
                    if (closed) return@runOnUiThread
                    result.onSuccess { detail ->
                        item.authorId = detail.authorId
                        item.authorUsername = detail.authorUsername
                        history.updateDownloadDetail(item.id, detail.authorId, detail.authorUsername, detail.description)
                        openAuthor(IwaraAuthor(detail.authorId, item.author, detail.authorUsername))
                    }.onFailure {
                        Toast.makeText(this, UiText.text(R.string.ui_02bf2c213dd2, "读取作者资料失败：%1\$s", IwaraApi.explainError(it)), Toast.LENGTH_LONG).show()
                    }
                }
            }
            return
        }
        openAuthor(IwaraAuthor(item.authorId, item.author, item.authorUsername))
    }

    /** 简介页点了标签：开搜索页搜这个标签。 */
    private fun openTagSearch(tag: String) {
        if (tag.isBlank() || closed) return
        history.recordInteractionAsync(VideoItem("tag:$tag", tag, "", listOf(tag), 0), HistoryStore.ACTION_SEARCH, HistoryStore.SEARCH_WEIGHT)
        comments.close()
        feedAdapter.pauseAll()
        startActivity(Intent(this, SearchActivity::class.java)
            .putExtra(SearchActivity.EXTRA_QUERY, tag)
            .putExtra(SearchActivity.EXTRA_AS_TAG, true))
    }

    private fun openAuthor(target: IwaraAuthor) {
        if (closed) return
        if (target.id.isBlank() && target.username.isBlank()) {
            Toast.makeText(this, UiText.text(R.string.ui_65930809a367, "该视频没有作者资料"), Toast.LENGTH_SHORT).show(); return
        }
        feedAdapter.pauseAll()
        startActivity(Intent(this, AuthorActivity::class.java).apply {
            putExtra(AuthorActivity.EXTRA_ID, target.id)
            putExtra(AuthorActivity.EXTRA_NAME, target.name)
            putExtra(AuthorActivity.EXTRA_USERNAME, target.username)
            putExtra(AuthorActivity.EXTRA_AVATAR_URL, target.avatarUrl)
        })
    }

    private fun download(item: VideoItem, source: VideoSource) {
        DownloadPrompt.confirmIfDuplicate(this, history, item, source) { startDownload(item, source) }
    }

    private fun startDownload(item: VideoItem, source: VideoSource) {
        try {
            val fileName = item.title.replace(Regex("[\\\\/:*?\"<>|]"), "_").take(80) + "_${source.name}.mp4"
            val request = DownloadManager.Request(source.url.toUri())
                .setTitle(item.title).setMimeType("video/mp4")
                .addRequestHeader("Referer", "https://www.iwara.tv/")
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, "IwaraFlow/$fileName")
            val downloadId = (getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager).enqueue(request)
            history.recordDownloadAsync(item, source.name, downloadId)
            Toast.makeText(this, UiText.text(R.string.ui_146e9302fed6, "已加入下载"), Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(this, UiText.text(R.string.ui_42fb22bc6277, "下载失败：%1\$s", e.message), Toast.LENGTH_SHORT).show()
        }
    }

    // ---------------------------------------------------------------- 生命周期 / 小窗 / 分享

    private var leavingForShare = false

    override fun onResume() {
        super.onResume()
        if (!currentPlaylistPage()) return
        leavingForShare = false
        if (inFeed && !closed) feedAdapter.resumeActive()
        else if (kind == KIND_PLAYLIST && !closed && !listLoading) loadLibraryPage(reset = true)
        else if (likesChanged && !closed) { likesChanged = false; loadLibraryPage(reset = true) }
    }

    override fun onPause() {
        if (!isInPictureInPictureMode) feedAdapter.suspendPlayback()
        super.onPause()
    }

    override fun onStop() {
        if (!isInPictureInPictureMode) feedAdapter.pauseAll()
        super.onStop()
    }

    private fun shareVideo(item: VideoItem) {
        if (item.id.isBlank()) { Toast.makeText(this, UiText.text(R.string.ui_0099c344771f, "这个视频没有可分享的链接"), Toast.LENGTH_SHORT).show(); return }
        SharePanel.show(this, VideoShare.shareText(item), item.title, UiText.text(R.string.ui_64a47947b19a, "分享视频链接"), item.thumbnailUrl) { intent ->
            leavingForShare = true
            runCatching { startActivity(intent) }.onFailure {
                leavingForShare = false
                Toast.makeText(this, UiText.text(R.string.ui_14c08712a70e, "没有可用的分享应用"), Toast.LENGTH_SHORT).show()
            }
        }
    }


    private fun enterPip() {
        if (FloatingVideoService.open(this, feedAdapter)) return
        if (!inFeed || closed) return
        comments.close()
        PipRegistry.enter(this)
        val entered = runCatching { enterPictureInPictureMode(feedAdapter.pictureInPictureParams()) }.getOrDefault(false)
        if (!entered) {
            PipRegistry.leave(this)
            Toast.makeText(this, UiText.text(R.string.ui_e8412d85bb3e, "画中画启动失败"), Toast.LENGTH_SHORT).show()
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (leavingForShare || closed) return
        if (inFeed && prefs.autoPip && feedAdapter.isActivePlaying() && !isInPictureInPictureMode) enterPip()
    }

    @Suppress("DEPRECATION")
    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode)
        findViewById<View>(R.id.savedFeedBack).visibility =
            if (isInPictureInPictureMode || feedAdapter.isFullscreen) View.GONE else View.VISIBLE
        window.decorView.findViewWithTag<View>("page_navigation_menu")?.visibility =
            if (isInPictureInPictureMode || feedAdapter.isFullscreen) View.GONE else View.VISIBLE
        feedAdapter.setPipMode(isInPictureInPictureMode)
        when {
            isInPictureInPictureMode -> { comments.close(); PipRegistry.enter(this) }
            lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) -> PipRegistry.leave(this)
            else -> { feedAdapter.pauseAll(); NavigationDiagnostics.note(this, "${pageTitle()}小窗被关闭：停播，页面留在后台") }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        feedAdapter.savePlaybackPosition()
        val index = if (inFeed) pager.currentItem else
            (listView.layoutManager as? LinearLayoutManager)?.findFirstVisibleItemPosition()?.coerceAtLeast(0) ?: 0
        PagePlaybackState.save(outState, prefs, if (inFeed) feedAdapter.items else items, index, inFeed, base = listBaseOffset)
        outState.putString("library_query", listQuery); outState.putBoolean("library_ascending", ascending)
        outState.putBoolean("library_liked_only", likedOnly)
        playlistPageSession?.let {
            outState.putString("playlist_page_account", it.account)
            outState.putLong("playlist_page_session", it.session)
        }
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        closed = true
        likeSubscription?.close()
        listSerial++
        listHandler.removeCallbacksAndMessages(null)
        listWorker.shutdownNow()
        PipRegistry.leave(this)
        if (::comments.isInitialized) comments.release()
        if (::feedAdapter.isInitialized) feedAdapter.releaseAll()
        if (::mediaCache.isInitialized) mediaCache.close()
        if (::playlistFavorites.isInitialized) playlistFavorites.close()
        api.close()
        history.close()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_KIND = "saved_kind"
        const val EXTRA_VIDEO_ID = "video_id"
        /** 已下载视频的本地地址（content:// 或 file://），主页据此直接播本地文件。 */
        const val EXTRA_LOCAL_URI = "local_uri"
        const val EXTRA_TITLE = "video_title"
        const val KIND_HISTORY = "history"
        const val KIND_FAVORITES = "favorites"
        const val KIND_PLAYLIST = "playlist"
        const val EXTRA_PLAYLIST_ID = "playlist_id"
        const val EXTRA_PLAYLIST_TITLE = "playlist_title"
        const val KIND_DOWNLOADS = "downloads"
    }
}
