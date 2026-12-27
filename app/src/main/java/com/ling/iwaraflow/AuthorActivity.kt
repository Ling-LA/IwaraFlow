package com.ling.iwaraflow

import android.app.Activity
import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.view.View
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.activity.OnBackPressedCallback
import androidx.lifecycle.Lifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2

class AuthorActivity : AppCompatActivity(), PlaybackGuideHost {
    override val playbackGuideAdapter: VideoAdapter get() = feedAdapter
    override fun setPlaybackGuideFullscreen(enabled: Boolean) = setFullscreen(enabled)

    private lateinit var api: IwaraApi
    private lateinit var history: HistoryStore
    private lateinit var prefs: AppPrefs
    private lateinit var gate: PlayableVideoGate
    private lateinit var mediaCache: MediaPreloadCache
    private lateinit var listPage: View
    private lateinit var feedPage: View
    private lateinit var listView: RecyclerView
    private lateinit var pager: ViewPager2
    private lateinit var listAdapter: AuthorVideoListAdapter
    private lateinit var feedAdapter: VideoAdapter
    private lateinit var comments: CommentsHost
    private lateinit var nameView: TextView
    private lateinit var usernameView: TextView
    private lateinit var descriptionView: TextView
    private lateinit var statusView: TextView
    private lateinit var followButton: Button
    private lateinit var donation: DonationDialog
    private var followSubscription: java.io.Closeable? = null
    private lateinit var friendButton: Button

    private val works = mutableListOf<VideoItem>()
    /** 还有几批作品的可播放验证在后台跑，只用来写状态栏那行字。 */
    private var verifying = 0
    private var worksGeneration = 0

    /**
     * 可以进播放流的作品：**还没验到的也算**。
     *
     * 列表是元数据一回来就显示的，验证在后台慢慢跑（见 [loadNextPage]）；
     * 要求“验过且通过”才能点开，等于把加速又退回去了。验出来确实播不了的那些，
     * 下一次 [rebuildFeed] 自然会被筛掉。
     */
    private fun playableWorks(): List<VideoItem> = works.filter { it.playbackIssue == null }
    private var author: IwaraAuthor? = null
    private var page = 0
    private var worksBaseOffset = 0
    private var loadingPage = false
    private var noMore = false
    private var inFeed = false
    private var exiting = false
    private var descriptionExpanded = false
    private val pageSize = 36

    private fun setDescriptionExpanded(expanded: Boolean) {
        if (descriptionExpanded == expanded) return
        descriptionExpanded = expanded
        descriptionView.maxLines = if (expanded) Int.MAX_VALUE else DESCRIPTION_COLLAPSED_LINES
        descriptionView.ellipsize = if (expanded) null else android.text.TextUtils.TruncateAt.END
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_author)

        PageNavigation.install(this, findViewById(R.id.authorFeedPage)) { feedAdapter.suspendPlayback() }
        api = IwaraApi(this)
        followSubscription = api.listenFollowing { change ->
            author?.takeIf { it.id == change.key.author }?.let {
                it.following = change.following
                refreshRelationUi()
            }
        }
        history = HistoryStore(this)
        prefs = AppPrefs(this)
        gate = PlayableVideoGate(api)
        mediaCache = MediaPreloadCache(this)

        listPage = findViewById(R.id.authorListPage)
        feedPage = findViewById(R.id.authorFeedPage)
        listView = findViewById(R.id.authorVideos)
        pager = findViewById(R.id.authorPager)
        nameView = findViewById(R.id.authorName)
        usernameView = findViewById(R.id.authorUsername)
        descriptionView = findViewById(R.id.authorDescription)
        statusView = findViewById(R.id.authorStatus)
        followButton = findViewById(R.id.followButton)
        friendButton = findViewById(R.id.friendButton)
        donation = DonationDialog(this, api, prefs, findViewById(R.id.donateButton))

        listAdapter = AuthorVideoListAdapter(works, ::openWork)
        listView.layoutManager = LinearLayoutManager(this)
        listView.adapter = listAdapter
        listView.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                // 一滑作品列表就把展开的简介收回去，给列表让地方。
                if (dy != 0) setDescriptionExpanded(false)
                val lm = recyclerView.layoutManager as? LinearLayoutManager ?: return
                if (!noMore && !loadingPage && lm.findLastVisibleItemPosition() >= works.size - 6) loadNextPage()
            }
        })
        // 简介默认只显示三行，点一下展开全文，再点收起。
        descriptionView.setOnClickListener { setDescriptionExpanded(!descriptionExpanded) }

        feedAdapter = VideoAdapter(
            api = api,
            history = history,
            prefs = prefs,
            mediaCache = mediaCache,
            onDownload = ::download,
            onEnterPip = { FloatingVideoService.request(this, feedAdapter, ::enterPip) },
            onShare = ::shareVideo,
            onEnded = ::nextWork,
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
            // 左上角的“‹ 作者作品”按钮：16dp 边距 + 44dp 高。
            topBarHeight = { (60 * density).toInt() },
            gapPx = (20 * density).toInt(),
            onNeedLogin = { Toast.makeText(this, UiText.text(R.string.ui_1ff82bfd157a, "请先在主页登录 Iwara"), Toast.LENGTH_SHORT).show() },
            onOpenAuthor = ::openAnotherAuthor,
            onCommentPosted = { history.recordInteractionAsync(it, "comment", 1.5) },
            onOpenTag = ::openTagSearch
        )
        pager.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
            override fun onPageSelected(position: Int) {
                if (FullscreenMode.isChangingViewport(pager)) return
                comments.close()
                feedAdapter.setActive(position)
                if (!noMore && !loadingPage && position >= feedAdapter.itemCount - 5) loadNextPage()
            }
        })
        // 最后一条再往上拉：明确提示没有更多作品，而不是绕回第一条。
        EndOfFeedHint.install(pager) { !noMore }

        findViewById<View>(R.id.authorBack).setOnClickListener { handleBack() }
        findViewById<View>(R.id.authorShare).setOnClickListener { shareAuthor() }
        findViewById<View>(R.id.feedBack).setOnClickListener { handleBack() }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = handleBack()
        })
        followButton.setOnClickListener { toggleFollow() }
        friendButton.setOnClickListener { toggleFriend() }

        PagePlaybackState.read(savedInstanceState, prefs)?.let { restored ->
            works += restored.items
            worksBaseOffset = PagePlaybackState.start(savedInstanceState!!)
            page = PagePlaybackState.end(savedInstanceState!!) / pageSize
            listAdapter.notifyItemRangeInserted(0, restored.items.size)
            if (savedInstanceState.getBoolean("page_in_feed")) openWork(works[restored.currentIndex])
            else listView.scrollToPosition(restored.currentIndex)
        }
        val username = intent.getStringExtra(EXTRA_USERNAME).orEmpty()
        val id = intent.getStringExtra(EXTRA_ID).orEmpty()
        val display = intent.getStringExtra(EXTRA_NAME).orEmpty()
        AvatarImages.bind(findViewById(R.id.authorAvatar), intent.getStringExtra(EXTRA_AVATAR_URL).orEmpty())
        nameView.text = display.ifBlank { username }
        usernameView.text = if (username.isBlank()) "" else "@$username"

        if (username.isNotBlank()) loadProfile(username)
        else if (id.isNotBlank()) {
            author = IwaraAuthor(id, display, "")
            refreshRelationUi()
            loadNextPage()
        } else {
            Toast.makeText(this, UiText.text(R.string.ui_bffa83e7e0c2, "缺少作者信息"), Toast.LENGTH_SHORT).show()
            finishSafely()
        }
    }

    private fun loadProfile(username: String) {
        statusView.text = UiText.text(R.string.ui_f8b0611758b4, "正在读取作者资料…")
        api.getAuthorProfile(username) { result ->
            if (isFinishing || isDestroyed || exiting) return@getAuthorProfile
            runOnUiThread {
                if (isFinishing || isDestroyed || exiting) return@runOnUiThread
                result.onSuccess { loaded ->
                    author = loaded
                    donation.bind(loaded)
                    nameView.text = loaded.name
                    usernameView.text = "@${loaded.username}"
                    descriptionView.text = loaded.description
                    descriptionView.visibility = if (loaded.description.isBlank()) View.GONE else View.VISIBLE
                    AvatarImages.bind(findViewById(R.id.authorAvatar), loaded.avatarUrl)
                    refreshRelationUi()
                    if (api.isLoggedIn()) {
                        api.getFriendStatus(loaded.id) { statusResult ->
                            if (isFinishing || isDestroyed || exiting) return@getFriendStatus
                            runOnUiThread {
                                if (isFinishing || isDestroyed || exiting) return@runOnUiThread
                                statusResult.onSuccess {
                                    loaded.friendStatus = it
                                    loaded.friend = it == "friends"
                                }
                                refreshRelationUi()
                            }
                        }
                    }
                    loadNextPage()
                }.onFailure { statusView.text = UiText.text(R.string.ui_8b9cbf0ae8d2, "作者资料加载失败：%1\$s", IwaraApi.explainError(it)) }
            }
        }
    }

    private fun loadNextPage() {
        val a = author ?: return
        if (loadingPage || noMore || a.id.isBlank() || exiting) return
        val generation = worksGeneration
        loadingPage = true
        statusView.text = if (works.isEmpty()) UiText.text(R.string.ui_cd3659d6617b, "正在加载作者作品…") else UiText.text(R.string.ui_1ec13d220714, "正在加载更多作品…")
        api.getAuthorVideoPage(a.id, page, pageSize) { result ->
            if (isFinishing || isDestroyed || exiting) return@getAuthorVideoPage
            result.onSuccess { batch ->
                val raw = batch.videos
                if (raw.isEmpty()) {
                    runOnUiThread {
                        if (isFinishing || isDestroyed || exiting || generation != worksGeneration) return@runOnUiThread
                        loadingPage = false
                        noMore = true
                        if (inFeed) rebuildFeedKeepingCurrent()
                        updateStatus()
                    }
                    return@onSuccess
                }
                // 元数据回来就先把列表显示出来：缩略图和标题不需要知道视频能不能播。
                // 以前要等整页 36 条全部“解析源 + 探测”完才进列表，弱网上点进作者页
                // 要干等好几秒。验证改到后台跑，跑完再刷新这一批卡片上的不可播放标记。
                runOnUiThread {
                    if (isFinishing || isDestroyed || exiting || generation != worksGeneration) return@runOnUiThread
                    val start = works.size
                    val existing = works.mapTo(HashSet()) { it.id }
                    val fresh = raw.filter { existing.add(it.id) }
                    works += fresh
                    val current = if (inFeed) works.indexOfFirst { it.id == feedAdapter.items.getOrNull(pager.currentItem)?.id }
                        else (listView.layoutManager as? LinearLayoutManager)?.findFirstVisibleItemPosition() ?: 0
                    val remove = minOf((works.size - 2000).coerceAtLeast(0), (current - 80).coerceAtLeast(0))
                    if (remove > 0) {
                        works.subList(0, remove).clear(); worksBaseOffset += remove
                        listAdapter.notifyItemRangeRemoved(0, remove)
                        if (fresh.isNotEmpty()) listAdapter.notifyItemRangeInserted(start - remove, fresh.size)
                        if (!inFeed) listView.scrollToPosition(current - remove)
                    } else if (fresh.isNotEmpty()) listAdapter.notifyItemRangeInserted(start, fresh.size)
                    page++
                    noMore = fresh.isEmpty() || (batch.total >= 0 && worksBaseOffset + works.size >= batch.total)
                    loadingPage = false
                    verifying += 1
                    updateStatus()
                    val requested = intent.getStringExtra("open_work_id")
                    if (requested != null) {
                        val work = works.firstOrNull { it.id == requested }
                        if (work != null) { intent.removeExtra("open_work_id"); openWork(work) }
                        else if (!noMore) loadNextPage()
                    }

                    gate.inspectAll(fresh, prefs.defaultQuality) { checked ->
                        if (isFinishing || isDestroyed || exiting) return@inspectAll
                        runOnUiThread {
                            if (isFinishing || isDestroyed || exiting || generation != worksGeneration) return@runOnUiThread
                            val results = checked.associateBy { it.id }
                            fresh.forEach { item ->
                                val verified = results[item.id] ?: return@forEach
                                val changed = item.playbackIssue != verified.playbackIssue
                                item.playbackIssue = verified.playbackIssue
                                item.sources = verified.sources
                                item.streamUrl = verified.streamUrl
                                item.selectedQuality = verified.selectedQuality
                                if (changed) listAdapter.availabilityChanged(item)
                            }
                            verifying = (verifying - 1).coerceAtLeast(0)
                            if (inFeed) rebuildFeedKeepingCurrent()
                            updateStatus()
                        }
                    }
                }
            }.onFailure {
                runOnUiThread {
                    if (isFinishing || isDestroyed || exiting || generation != worksGeneration) return@runOnUiThread
                    loadingPage = false
                    statusView.text = UiText.text(R.string.ui_0ec1e618fb3b, "作品加载失败：%1\$s", IwaraApi.explainError(it))
                }
            }
        }
    }

    private fun updateStatus() {
        // 从评论区点进来的用户不一定发过视频：资料照常显示，作品列表就明说没有。
        if (works.isEmpty() && noMore) { statusView.text = UiText.text(R.string.ui_3503f69d93f0, "该用户没有作品"); return }
        statusView.text = buildString {
            append(UiText.text(R.string.ui_c61bfd9412a0, "作品 %1\$s 条", works.size))
            append(PlaybackProblem.summary(this@AuthorActivity, works))
            if (verifying > 0) append(UiText.text(R.string.ui_3ea84c4a6732, "  ·  正在后台检查可播放性"))
            if (!noMore) append(UiText.text(R.string.ui_da9eeeb7312d, "  ·  下滑继续加载"))
        }
    }

    private fun rebuildFeed(currentId: String?) {
        val list = playableWorks()
        if (feedAdapter.items.map { it.id } == list.take(feedAdapter.itemCount).map { it.id }) {
            feedAdapter.append(list.drop(feedAdapter.itemCount))
            return
        }
        feedAdapter.savePlaybackPosition()
        feedAdapter.replace(list)
        if (list.isEmpty()) return
        val desiredId = currentId ?: list.first().id
        val position = list.indexOfFirst { it.id == desiredId }.coerceIn(0, list.lastIndex)
        pager.setCurrentItem(position, false)
        feedAdapter.setActive(position)
    }

    private fun rebuildFeedKeepingCurrent() {
        val currentId = feedAdapter.items.getOrNull(pager.currentItem)?.id
        rebuildFeed(currentId)
    }

    private fun openWork(item: VideoItem) {
        if (exiting) return
        // 已经验出确定播不了的才拦住；还没轮到验证的照常打开。
        if (item.playbackIssue != null) {
            if (!gate.prepareOpen(item, prefs.defaultQuality)) {
                PlaybackProblem.from(item.playbackIssue)?.let { Toast.makeText(this, it.label, Toast.LENGTH_SHORT).show() }
                return
            }
            listAdapter.availabilityChanged(item)
            updateStatus()
        }
        val list = playableWorks()
        val index = list.indexOfFirst { it.id == item.id }
        if (index < 0) return
        inFeed = true
        listPage.visibility = View.GONE
        feedPage.visibility = View.VISIBLE
        feedAdapter.replace(list)
        pager.setCurrentItem(index, false)
        feedAdapter.setActive(index)
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) feedAdapter.resumeActive()
    }

    /** 简介页点了标签：开搜索页搜这个标签。 */
    private fun openTagSearch(tag: String) {
        if (tag.isBlank() || exiting) return
        history.recordInteractionAsync(VideoItem("tag:$tag", tag, "", listOf(tag), 0), HistoryStore.ACTION_SEARCH, HistoryStore.SEARCH_WEIGHT)
        comments.close()
        feedAdapter.pauseAll()
        startActivity(Intent(this, SearchActivity::class.java)
            .putExtra(SearchActivity.EXTRA_QUERY, tag)
            .putExtra(SearchActivity.EXTRA_AS_TAG, true))
    }

    /** 评论区里点了别的用户：另开一个作者页；点的就是当前作者就回到作品列表。 */
    private fun openAnotherAuthor(target: IwaraAuthor) {
        if (exiting) return
        val current = author
        val same = current != null && (
            (target.id.isNotBlank() && target.id == current.id) ||
                (target.username.isNotBlank() && target.username == current.username)
        )
        if (same) { comments.close(); showList(); return }
        feedAdapter.pauseAll()
        startActivity(Intent(this, AuthorActivity::class.java).apply {
            putExtra(EXTRA_ID, target.id)
            putExtra(EXTRA_NAME, target.name)
            putExtra(EXTRA_USERNAME, target.username)
            putExtra(EXTRA_AVATAR_URL, target.avatarUrl)
        })
    }

    private fun showList() {
        if (!inFeed || exiting) return
        if (feedAdapter.isFullscreen) setFullscreen(false)
        comments.close()
        feedAdapter.pauseAll()
        inFeed = false
        feedPage.visibility = View.GONE
        listPage.visibility = View.VISIBLE
    }

    private fun setFullscreen(enabled: Boolean) {
        window.decorView.findViewWithTag<View>("page_navigation_menu")?.visibility = if (enabled) View.GONE else View.VISIBLE
        if (exiting || isFinishing || isDestroyed) return
        comments.close()
        FullscreenMode.apply(this, feedAdapter, listOf(findViewById<View>(R.id.feedBack)), enabled)
    }

    private fun handleBack() {
        if (exiting) return
        when {
            feedAdapter.isFullscreen -> setFullscreen(false)
            comments.isOpen -> comments.close()
            inFeed -> showList()
            else -> finishSafely()
        }
    }

    private fun finishSafely() {
        if (exiting) return
        exiting = true
        feedAdapter.pauseAll()
        val data = Intent().putExtra(EXTRA_RETURN_FROM_AUTHOR, true)
        // 把这一趟的关注状态带回去，调用方的关注按钮不用再查一次接口。
        author?.let { loaded ->
            data.putExtra(EXTRA_ID, loaded.id)
                .putExtra(EXTRA_USERNAME, loaded.username)
                .putExtra(EXTRA_FOLLOWING, loaded.following)
        }
        setResult(Activity.RESULT_OK, data)
        finish()
    }

    /** 一条播完自动下一条；已经是最后一条就停在这里并提示，不绕回开头。 */
    private fun nextWork(position: Int) {
        if (exiting) return
        if (position + 1 < feedAdapter.itemCount) pager.setCurrentItem(position + 1, true)
        else if (!noMore) loadNextPage()
        else EndOfFeedHint.show(this)
    }

    /** 分享作者名片：资料还没回来时先用进入本页时带过来的名字和用户名。 */
    private fun shareAuthor() {
        val loaded = author
        val fallbackName = intent.getStringExtra(EXTRA_NAME).orEmpty()
        val fallbackUsername = intent.getStringExtra(EXTRA_USERNAME).orEmpty()
        val card = loaded?.takeIf { it.username.isNotBlank() || it.name.isNotBlank() }
            ?: IwaraAuthor(intent.getStringExtra(EXTRA_ID).orEmpty(), fallbackName, fallbackUsername)
        VideoShare.shareAuthor(this, card)
    }

    private fun toggleFollow() {
        val a = author ?: return
        if (!api.isLoggedIn()) { Toast.makeText(this, UiText.text(R.string.ui_b8f65691f992, "请先登录 Iwara"), Toast.LENGTH_SHORT).show(); return }
        followButton.isEnabled = false
        val desired = !a.following
        api.followUser(a.id, desired, a.username) { result ->
            if (isFinishing || isDestroyed || exiting) return@followUser
            runOnUiThread {
                if (isFinishing || isDestroyed || exiting) return@runOnUiThread
                followButton.isEnabled = true
                result.onSuccess {
                    a.following = desired
                    refreshRelationUi()
                    // 推荐引擎立刻更新关注名单，不用等缓存过期。
                    RecommendationEngine.notifyFollowChanged(a.id, desired)
                    // 关注是很强的兴趣信号（取关则反过来压一点）。
                    val card = VideoItem("author:${a.id}", a.name, a.name, emptyList(), 0, authorId = a.id)
                    history.recordInteractionAsync(card, if (desired) "follow" else "unfollow", if (desired) 1.5 else -1.0)
                }
                    .onFailure { Toast.makeText(this, it.message ?: UiText.text(R.string.ui_81c13adcedb3, "关注操作失败"), Toast.LENGTH_SHORT).show() }
            }
        }
    }

    private fun toggleFriend() {
        val a = author ?: return
        if (!api.isLoggedIn()) { Toast.makeText(this, UiText.text(R.string.ui_b8f65691f992, "请先登录 Iwara"), Toast.LENGTH_SHORT).show(); return }
        friendButton.isEnabled = false
        val remove = a.friendStatus == "pending" || a.friendStatus == "friends"
        api.setFriend(a.id, !remove) { result ->
            if (isFinishing || isDestroyed || exiting) return@setFriend
            runOnUiThread {
                if (isFinishing || isDestroyed || exiting) return@runOnUiThread
                friendButton.isEnabled = true
                result.onSuccess {
                    api.getFriendStatus(a.id) { refreshed ->
                        if (isFinishing || isDestroyed || exiting) return@getFriendStatus
                        runOnUiThread {
                            if (isFinishing || isDestroyed || exiting) return@runOnUiThread
                            a.friendStatus = refreshed.getOrDefault(if (remove) "none" else "pending")
                            a.friend = a.friendStatus == "friends"
                            refreshRelationUi()
                            if (a.friend) refreshWorksAfterRelationshipChange()
                        }
                    }
                }.onFailure { Toast.makeText(this, it.message ?: UiText.text(R.string.ui_e69812378f35, "好友操作失败"), Toast.LENGTH_SHORT).show() }
            }
        }
    }

    private fun refreshWorksAfterRelationshipChange() {
        worksGeneration++
        val previous = works.size
        works.clear()
        verifying = 0
        if (previous > 0) listAdapter.notifyItemRangeRemoved(0, previous)
        feedAdapter.replace(emptyList())
        page = 0; worksBaseOffset = 0; noMore = false; loadingPage = false; loadNextPage()
    }

    private fun refreshRelationUi() {
        val a = author ?: return
        api.recentFollowing(a.id)?.let { a.following = it }
        followButton.text = if (a.following) UiText.text(R.string.ui_a3c7f74cf331, "✓ 已关注") else UiText.text(R.string.ui_68b61ae1eb6a, "+ 关注")
        friendButton.text = when (a.friendStatus) {
            "friends" -> UiText.text(R.string.ui_9b50be63de55, "✓ 已是好友")
            "pending" -> UiText.text(R.string.ui_4a1ec4bef7e3, "⏳ 取消好友申请")
            else -> UiText.text(R.string.ui_2509a9f1586c, "+ 添加好友")
        }
    }

    private fun download(item: VideoItem, source: VideoSource) {
        DownloadPrompt.confirmIfDuplicate(this, history, item, source) { startDownload(item, source) }
    }

    private fun startDownload(item: VideoItem, source: VideoSource) {
        try {
            val fileName = item.title.replace(Regex("[\\\\/:*?\"<>|]"), "_").take(80) + "_${source.name}.mp4"
            val request = DownloadManager.Request(Uri.parse(source.url))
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

    @Suppress("UNUSED_PARAMETER")
    fun openAuthorProfile(view: View) { if (inFeed) showList() }

    override fun onResume() {
        super.onResume()
        if (::donation.isInitialized) donation.refresh()
        leavingForShare = false
        if (inFeed && !exiting) feedAdapter.resumeActive()
    }

    override fun onPause() {
        // 半透明界面盖上来只会走到 onPause，这时释放播放器画面会变黑。
        // 小窗里更不能停。
        if (!isInPictureInPictureMode) feedAdapter.suspendPlayback()
        super.onPause()
    }

    override fun onStop() {
        if (!isInPictureInPictureMode) feedAdapter.pauseAll()
        super.onStop()
    }

    // ---------------------------------------------------------------- 小窗 / 分享

    /** 正在把链接交给别的应用：这段时间不要因为 onUserLeaveHint 自动进小窗。 */
    private var leavingForShare = false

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
        if (!inFeed || exiting) return
        comments.close()
        // 先登记再进：系统把本页挪进独立任务时主页会被顶上来，那一刻它就得知道有小窗。
        PipRegistry.enter(this)
        val entered = runCatching { enterPictureInPictureMode(feedAdapter.pictureInPictureParams()) }.getOrDefault(false)
        if (!entered) {
            PipRegistry.leave(this)
            Toast.makeText(this, UiText.text(R.string.ui_e8412d85bb3e, "画中画启动失败"), Toast.LENGTH_SHORT).show()
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (leavingForShare || exiting) return
        if (inFeed && prefs.autoPip && feedAdapter.isActivePlaying() && !isInPictureInPictureMode) enterPip()
    }

    @Suppress("DEPRECATION")
    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode)
        findViewById<View>(R.id.feedBack).visibility =
            if (isInPictureInPictureMode || feedAdapter.isFullscreen) View.GONE else View.VISIBLE
        window.decorView.findViewWithTag<View>("page_navigation_menu")?.visibility =
            if (isInPictureInPictureMode || feedAdapter.isFullscreen) View.GONE else View.VISIBLE
        feedAdapter.setPipMode(isInPictureInPictureMode)
        when {
            isInPictureInPictureMode -> { comments.close(); PipRegistry.enter(this) }
            // 被展开成全屏：回到了正常页面，登记撤掉。
            lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) -> PipRegistry.leave(this)
            // 退出小窗时页面停在后台：用户把小窗关掉了。onStop 那会儿还算在小窗里没停播，这里必须停。
            // 页面本身不结束、登记也保留：下次打开应用时主页靠这条登记把它拉回前台，
            // 用户回到的还是刚才小窗里那条视频。
            else -> { feedAdapter.pauseAll(); NavigationDiagnostics.note(this, "作者页小窗被关闭：停播，页面留在后台") }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        feedAdapter.savePlaybackPosition()
        val index = if (inFeed) pager.currentItem else
            (listView.layoutManager as? LinearLayoutManager)?.findFirstVisibleItemPosition()?.coerceAtLeast(0) ?: 0
        PagePlaybackState.save(outState, prefs, if (inFeed) feedAdapter.items else works, index, inFeed, page, worksBaseOffset)
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        if (::donation.isInitialized) donation.close()
        followSubscription?.close()
        PipRegistry.leave(this)
        if (::comments.isInitialized) comments.release()
        feedAdapter.releaseAll()
        gate.close()
        mediaCache.close()
        api.close()
        history.close()
        super.onDestroy()
    }

    /** 作者页回传的关注状态。 */
    data class FollowResult(val authorId: String, val username: String, val following: Boolean)

    companion object {
        /** 简介折叠时显示几行。 */
        const val DESCRIPTION_COLLAPSED_LINES = 3
        const val EXTRA_ID = "author_id"
        const val EXTRA_NAME = "author_name"
        const val EXTRA_USERNAME = "author_username"
        const val EXTRA_AVATAR_URL = "author_avatar_url"
        const val EXTRA_FOLLOWING = "author_following"
        const val EXTRA_RETURN_FROM_AUTHOR = "return_from_author"

        fun readFollowResult(data: Intent?): FollowResult? {
            data ?: return null
            if (!data.hasExtra(EXTRA_FOLLOWING)) return null
            val id = data.getStringExtra(EXTRA_ID).orEmpty()
            val username = data.getStringExtra(EXTRA_USERNAME).orEmpty()
            if (id.isBlank() && username.isBlank()) return null
            return FollowResult(id, username, data.getBooleanExtra(EXTRA_FOLLOWING, false))
        }
    }
}
