package com.ling.iwaraflow

import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2

/**
 * 搜索结果页。搜索不再直接把首页视频流换成搜索结果（那样只能看到一个视频），
 * 而是用和作者主页一样的浅蓝卡片列表分别展示视频名、标签和作者名的结果。
 */
class SearchActivity : AppCompatActivity(), PlaybackGuideHost {
    override val playbackGuideAdapter: VideoAdapter get() = feedAdapter
    override fun setPlaybackGuideFullscreen(enabled: Boolean) = setFullscreen(enabled)

    private enum class Tab { VIDEOS, TAGS, AUTHORS }

    /**
     * 一种写法的翻页进度。搜「克拉拉」时 Clara / クラーラ / 클라라 各是一条，
     * 轮流翻页，结果并进同一份列表。
     */
    private class Variant(val query: String) {
        var page = 0
        var attempted = false
        var failure: String? = null
        var loading = false
        var noMore = false
    }

    /** 三个结果页共用的翻页状态：几种写法轮着翻，谁都翻完了才算到底。 */
    private open class TabState {
        val variants = mutableListOf<Variant>()
        var cursor = 0
        var started = false
        var failure: String? = null
        /** 连着翻到的都是别的写法搜过的重复结果时，最多再自动翻这么多页。 */
        var chain = 0

        val loading: Boolean get() = variants.any { it.loading }
        val noMore: Boolean get() = variants.isNotEmpty() && variants.all { it.noMore }

        /** 轮到的下一条还能翻页的写法；都在翻或都翻完了返回 null。 */
        fun nextVariant(): Variant? {
            if (variants.isEmpty() || variants.any { it.loading }) return null
            // Fetch every selected spelling once before paging any single spelling again.
            variants.indexOfFirst { !it.attempted && !it.noMore }.takeIf { it >= 0 }?.let { index ->
                cursor = (index + 1) % variants.size
                return variants[index]
            }
            for (i in variants.indices) {
                val index = (cursor + i) % variants.size
                val variant = variants[index]
                if (!variant.noMore) {
                    cursor = (index + 1) % variants.size
                    return variant
                }
            }
            return null
        }

        open fun reset(queries: List<String>) {
            variants.clear()
            queries.forEach { variants += Variant(it) }
            cursor = 0; started = false; failure = null; chain = 0
        }
    }

    private class VideoTab : TabState() {
        /** 服务端给回来的原始顺序；[items] 是按当前排序重排后给列表看的那份。 */
        val loaded = mutableListOf<VideoItem>()
        val rawCandidates = LinkedHashMap<String, VideoItem>()
        val items = mutableListOf<VideoItem>()
        val playable = mutableListOf<VideoItem>()
        val seenIds = mutableSetOf<String>()
        var renderSerial = 0

        override fun reset(queries: List<String>) {
            super.reset(queries)
            loaded.clear(); items.clear(); playable.clear(); seenIds.clear(); rawCandidates.clear()
        }
    }

    private class AuthorTab : TabState() {
        val loaded = mutableListOf<IwaraAuthor>()
        val items = mutableListOf<IwaraAuthor>()
        val seenIds = mutableSetOf<String>()

        override fun reset(queries: List<String>) {
            super.reset(queries)
            loaded.clear(); items.clear(); seenIds.clear()
        }
    }

    private lateinit var api: IwaraApi
    private lateinit var history: HistoryStore
    private lateinit var prefs: AppPrefs
    private lateinit var gate: PlayableVideoGate
    private lateinit var mediaCache: MediaPreloadCache

    private lateinit var listPage: View
    private lateinit var feedPage: View
    private lateinit var refreshLayout: androidx.swiperefreshlayout.widget.SwipeRefreshLayout
    private var refreshingTab: Tab? = null
    private var refreshingSerial = -1
    private lateinit var resultList: RecyclerView
    private lateinit var pager: ViewPager2
    private lateinit var statusView: TextView
    private lateinit var input: EditText
    private lateinit var tabViews: Map<Tab, TextView>
    private lateinit var excludeSeen: android.widget.CheckBox
    private lateinit var sortRow: View
    private lateinit var sortChips: Map<SearchSort.Key, TextView>
    private lateinit var orderToggle: TextView

    private lateinit var videoAdapter: AuthorVideoListAdapter
    private lateinit var tagAdapter: AuthorVideoListAdapter
    private lateinit var authorAdapter: FollowingAuthorAdapter
    private lateinit var feedAdapter: VideoAdapter

    private val videoTab = VideoTab()
    private val tagTab = VideoTab()
    private val authorTab = AuthorTab()

    private var query = ""
    /** 这次搜索实际在用的几种写法：原词 + 中英日韩里另外三种的译法。 */
    private var queries = listOf<String>()
    private var matchingNote = ""
    private var expansionStarted = false
    private var searchPlan = SearchQuery(emptyList())
    private var availablePlan = SearchQuery(emptyList())
    private var authorPlan = SearchQuery(emptyList())
    private var querySerial = 0
    private var expansionSerial = 0
    private val translationTasks = mutableListOf<RequestCancellation>()
    private var originalOnly = false
    private var currentTab = Tab.VIDEOS
    private var sortKey = SearchSort.DEFAULT_KEY
    private var sortDescending = SearchSort.DEFAULT_DESCENDING
    private var feedTab: Tab? = null
    private var inFeed = false
    private var exiting = false
    private val resultWorker = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val pageSize = 24
    private lateinit var comments: CommentsHost

    private val authorLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        // 从作者页回来后停留在搜索结果，不自动恢复播放；关注状态同步给结果里的视频。
        AuthorActivity.readFollowResult(result.data)?.let { feedAdapter.applyFollowState(it) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_search)

        api = IwaraApi(this)
        history = HistoryStore(this)
        prefs = AppPrefs(this)
        gate = PlayableVideoGate(api)
        mediaCache = MediaPreloadCache(this)

        listPage = findViewById(R.id.searchListPage)
        feedPage = findViewById(R.id.searchFeedPage)
        resultList = findViewById(R.id.searchResults)
        refreshLayout = findViewById(R.id.searchRefresh)
        refreshLayout.isEnabled = false
        refreshLayout.setColorSchemeColors(UiPalette.resolve(this, 0xFF285C7B.toInt()))
        refreshLayout.setOnRefreshListener { refreshResults() }
        refreshLayout.contentDescription = UiText.text(R.string.ui_7282a62f8bd1, "下拉刷新搜索结果")
        pager = findViewById(R.id.searchPager)
        statusView = findViewById(R.id.searchStatus)
        findViewById<View>(R.id.searchMatchOptions).setOnClickListener { showMatchOptions() }
        statusView.setOnClickListener {
            videoTab.chain = 0; tagTab.chain = 0; authorTab.chain = 0
            loadNextPage(currentTab)
        }
        input = findViewById(R.id.searchInput)
        // Keep the short visual hint, but announce the complete search scope without
        // replacing the editable text or masking the user's current query.
        input.accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: android.view.accessibility.AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                val description = getString(R.string.ui_3f0bdd710851)
                info.hintText = description
                if (info.isShowingHintText) info.text = description
            }
        }
        tabViews = mapOf(
            Tab.VIDEOS to findViewById<TextView>(R.id.tabVideos),
            Tab.TAGS to findViewById<TextView>(R.id.tabTags),
            Tab.AUTHORS to findViewById<TextView>(R.id.tabAuthors)
        )
        sortRow = findViewById(R.id.searchSortRow)
        sortChips = mapOf(
            SearchSort.Key.DATE to findViewById<TextView>(R.id.sortDate),
            SearchSort.Key.VIEWS to findViewById<TextView>(R.id.sortViews),
            SearchSort.Key.LIKES to findViewById<TextView>(R.id.sortLikes)
        )
        orderToggle = findViewById(R.id.sortOrder)

        videoAdapter = AuthorVideoListAdapter(videoTab.items) { item -> openWork(Tab.VIDEOS, item) }
        tagAdapter = AuthorVideoListAdapter(tagTab.items) { item -> openWork(Tab.TAGS, item) }
        authorAdapter = FollowingAuthorAdapter(authorTab.items, emptyDescription = UiText.text(R.string.ui_8fc9e82f204e, "查看作者主页"), onClick = ::openAuthor)
        excludeSeen = findViewById(R.id.searchExcludeSeen)
        excludeSeen.isChecked = prefs.searchExcludeSeen
        excludeSeen.setOnCheckedChangeListener { _, checked ->
            prefs.searchExcludeSeen = checked
            videoTab.chain = 0; tagTab.chain = 0
            resort(videoTab, Tab.VIDEOS); resort(tagTab, Tab.TAGS)
            resultList.scrollToPosition(0); updateStatus()
            if (currentTab != Tab.AUTHORS && currentCount() < 6) loadNextPage(currentTab)
        }
        resultList.layoutManager = LinearLayoutManager(this)
        resultList.adapter = videoAdapter
        resultList.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                val lm = recyclerView.layoutManager as? LinearLayoutManager ?: return
                if (lm.findLastVisibleItemPosition() >= currentCount() - 6) loadNextPage(currentTab)
            }
        })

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
            // 左上角的返回按钮：16dp 边距 + 44dp 高。
            topBarHeight = { (60 * density).toInt() },
            gapPx = (20 * density).toInt(),
            onNeedLogin = { Toast.makeText(this, UiText.text(R.string.ui_1ff82bfd157a, "请先在主页登录 Iwara"), Toast.LENGTH_SHORT).show() },
            onOpenAuthor = ::openAuthor,
            onCommentPosted = { history.recordInteractionAsync(it, "comment", 1.5) },
            // 已经在搜索页了：点标签直接在本页重搜，落在「标签」那一栏。
            onOpenTag = { tag ->
                comments.close()
                input.setText(tag)
                showTab(Tab.TAGS)
                runSearch(tag)
            }
        )
        pager.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
            override fun onPageSelected(position: Int) {
                if (FullscreenMode.isChangingViewport(pager)) return
                comments.close()
                feedAdapter.setActive(position)
                if (position >= feedAdapter.itemCount - 5) feedTab?.let { loadNextPage(it) }
            }
        })

        findViewById<View>(R.id.searchBack).setOnClickListener { handleBack() }
        findViewById<View>(R.id.searchFeedBack).setOnClickListener { handleBack() }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = handleBack()
        })
        val submit = findViewById<Button>(R.id.searchSubmit)
        submit.setOnClickListener { runSearch(input.text.toString()) }
        input.doAfterTextChanged { text ->
            val link = IwaraSharedLink.parse(text.toString())
            submit.text = if (link == null) UiText.text(R.string.ui_44ce7ae909bb, "搜索") else UiText.text(R.string.ui_c771248e511f, "打开")
            submit.contentDescription = when (link?.kind) {
                IwaraSharedLink.Kind.VIDEO -> UiText.text(R.string.ui_a70c0641899f, "打开 Iwara 视频")
                IwaraSharedLink.Kind.AUTHOR -> UiText.text(R.string.ui_6c64d4d5ee47, "打开 Iwara 作者主页")
                null -> UiText.text(R.string.ui_c00a21fdf784, "搜索关键词")
            }
            input.error = null
        }
        input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) { runSearch(input.text.toString()); true } else false
        }
        tabViews.forEach { (tab, view) -> view.setOnClickListener { showTab(tab) } }
        sortChips.forEach { (key, view) -> view.setOnClickListener { chooseSort(key) } }
        orderToggle.setOnClickListener { toggleOrder() }
        styleTabs()
        styleSort()

        val restored = PagePlaybackState.read(savedInstanceState, prefs)
        if (restored != null && savedInstanceState != null) {
            query = savedInstanceState.getString("search_query").orEmpty()
            currentTab = runCatching { Tab.valueOf(savedInstanceState.getString("search_tab").orEmpty()) }.getOrDefault(Tab.VIDEOS)
            sortKey = runCatching { SearchSort.Key.valueOf(savedInstanceState.getString("search_sort").orEmpty()) }.getOrDefault(SearchSort.DEFAULT_KEY)
            sortDescending = savedInstanceState.getBoolean("search_desc", true)
            originalOnly = savedInstanceState.getBoolean("search_literal")
            searchPlan = runCatching {
                val groups = org.json.JSONArray(savedInstanceState.getString("search_plan"))
                SearchQuery((0 until groups.length()).map { i -> groups.getJSONArray(i).let { a -> (0 until a.length()).map(a::getString) } })
            }.getOrDefault(SearchQuery.local(query))
            availablePlan = searchPlan; authorPlan = SearchQuery.literal(query); queries = searchPlan.seeds
            videoTab.reset(queries); tagTab.reset(queries); authorTab.reset(authorPlan.seeds)
            input.setText(query); styleTabs(); styleSort()
            val state = videoState(currentTab)
            if (state != null) {
                state.loaded += restored.items; state.items += restored.items; state.playable += restored.items
                state.seenIds += restored.items.map { it.id }
                resultList.adapter = adapterFor(currentTab)
                if (savedInstanceState.getBoolean("page_in_feed")) openWork(currentTab, restored.items[restored.currentIndex])
                else resultList.scrollToPosition(restored.currentIndex)
            }
            updateStatus()
            if (!inFeed) loadNextPage(currentTab)
            return
        }
        val validSavedQuery = !prefs.privateBrowsing && savedInstanceState?.getString("search_owner") == prefs.accountId
        if (validSavedQuery) {
            currentTab = runCatching { Tab.valueOf(savedInstanceState!!.getString("search_tab")!!) }.getOrDefault(Tab.VIDEOS)
            sortKey = runCatching { SearchSort.Key.valueOf(savedInstanceState!!.getString("search_sort")!!) }.getOrDefault(SearchSort.Key.DATE)
            sortDescending = savedInstanceState!!.getBoolean("search_desc", true)
            originalOnly = savedInstanceState.getBoolean("search_literal")
            resultList.adapter = if (currentTab == Tab.AUTHORS) authorAdapter else adapterFor(currentTab)
            styleTabs(); styleSort()
        }
        val initial = if (validSavedQuery) savedInstanceState!!.getString("search_query").orEmpty() else intent.getStringExtra(EXTRA_QUERY).orEmpty()
        input.setText(initial)
        // 从简介页的标签点进来的：直接落在「标签」那一页。
        if (intent.getBooleanExtra(EXTRA_AS_TAG, false)) showTab(Tab.TAGS)
        if (initial.isNotBlank()) runSearch(initial) else statusView.text = UiText.text(R.string.ui_f455d8ecd5b4, "输入关键词搜索，或粘贴 Iwara 视频 / 作者链接后打开")
    }

    private fun runSearch(raw: String) {
        if (exiting) return
        val trimmed = raw.trim()
        // Resolve links before keyword expansion, so share text never becomes a search or interest signal.
        IwaraSharedLink.parse(trimmed)?.let { link ->
            hideKeyboard()
            comments.close()
            exiting = true
            feedAdapter.pauseAll()
            api.cancelPendingRequests(); gate.cancelPending()
            translationTasks.forEach { it.cancel() }; translationTasks.clear()
            startActivity(Intent(this, MainActivityV3::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(IwaraSharedLink.EXTRA_URL, link.url))
            finish()
            return
        }
        if (trimmed.contains(Regex("https?://", RegexOption.IGNORE_CASE))) {
            input.error = UiText.text(R.string.ui_7bcc1d54db5a, "请输入有效的 Iwara 视频或作者主页链接")
            return
        }
        if (SearchQuery.terms(trimmed).isEmpty()) {
            Toast.makeText(this, UiText.text(R.string.ui_2f9b3109e1df, "请输入关键词或 Iwara 链接"), Toast.LENGTH_SHORT).show()
            return
        }
        hideKeyboard()
        if (inFeed) showList()
        query = trimmed
        expansionStarted = false
        translationTasks.forEach { it.cancel() }; translationTasks.clear()
        expansionSerial++
        api.cancelPendingRequests(); gate.cancelPending()
        querySerial++
        // 主动搜什么就是对什么感兴趣：关键词按标签记进画像。
        val terms = SearchQuery.terms(trimmed).take(6)
        if (terms.isNotEmpty()) history.recordInteractionAsync(VideoItem("search:$trimmed", trimmed, "", terms, 0), HistoryStore.ACTION_SEARCH, HistoryStore.SEARCH_WEIGHT)
        // 已经翻过的词直接用四种写法开搜；没翻过的先按原词搜着，译文回来再补进去。
        // 作者名只按输入的原词搜：作者的用户名就是他自己起的那一个，翻成别的语言反而搜偏。
        matchingNote = if (!originalOnly && prefs.aiSearchMatching) {
            if (Translator.aiReady()) UiText.text(R.string.ui_24b0388358f7, "AI 正在核对匹配词…") else UiText.text(R.string.ui_20117056fae4, "AI 精准匹配需先在设置配置 AI 翻译")
        } else ""
        searchPlan = if (originalOnly) SearchQuery.literal(trimmed) else ManualSearchTerms(this).merge(SearchQuery.local(trimmed, prefs.aiSearchMatching))
        availablePlan = searchPlan
        authorPlan = SearchQuery.literal(trimmed)
        val start = searchPlan.seeds
        queries = start
        resetResults(start)
        feedTab = null
        feedAdapter.replace(emptyList())
        loadNextPage(currentTab)
        updateStatus()
        if (!originalOnly && currentTab != Tab.AUTHORS) expandQuery(trimmed)
    }

    private fun resetResults(words: List<String>, authors: Boolean = true) {
        fun reset(state: TabState, adapter: RecyclerView.Adapter<*>, seeds: List<String>) {
            val previous = adapter.itemCount
            state.reset(seeds)
            if (previous > 0) adapter.notifyItemRangeRemoved(0, previous)
        }
        reset(videoTab, videoAdapter, words)
        reset(tagTab, tagAdapter, words)
        if (authors) reset(authorTab, authorAdapter, authorPlan.seeds)
    }

    /** Reload submitted search criteria without re-translating or recording another interest action. */
    private fun refreshResults() {
        if (query.isBlank() || inFeed || exiting) { finishRefresh(); return }
        if (refreshingTab != null) return
        querySerial++
        api.cancelPendingRequests(); gate.cancelPending()
        refreshingTab = currentTab; refreshingSerial = querySerial
        refreshLayout.isRefreshing = true
        resetResults(queries)
        feedTab = null; feedAdapter.replace(emptyList())
        resultList.scrollToPosition(0)
        loadNextPage(currentTab)
        updateStatus()
    }

    private fun finishRefresh() {
        refreshingTab = null; refreshingSerial = -1
        refreshLayout.isRefreshing = false
    }

    /** Expand each AND term independently, then restart validation with the complete plan. */
    private fun expandQuery(raw: String) {
        expansionStarted = true
        val serial = ++expansionSerial
        val terms = SearchQuery.terms(raw)
        val groups = searchPlan.groups.toMutableList()
        var remaining = terms.size
        terms.forEachIndexed { index, term ->
            translationTasks += QueryTranslator.expand(term, { !exiting && query == raw && serial == expansionSerial },
                aiPrecision = prefs.aiSearchMatching, context = raw,
                onWarning = { matchingNote = it; updateStatus() }) { expanded ->
                if (exiting || isFinishing || isDestroyed || query != raw || serial != expansionSerial) return@expand
                groups[index] = expanded.ifEmpty { listOf(term) }
                remaining--
                if (remaining != 0) return@expand
                val automatic = SearchQuery.automatic(groups)
                if (matchingNote == UiText.text(R.string.ui_24b0388358f7, "AI 正在核对匹配词…")) {
                    matchingNote = if (automatic.groups.any { it.size > 1 && SearchQuery.knownAliases(it.first()) == null })
                        UiText.text(R.string.ui_4d04183a45f9, "AI 建议匹配词，请在调整匹配词中核对") else ""
                }
                updateStatus()
                val updated = ManualSearchTerms(this).merge(automatic)
                if (updated == searchPlan) return@expand
                availablePlan = updated
                searchPlan = updated
                queries = updated.seeds
                listOf(Tab.VIDEOS, Tab.TAGS).forEach { tab ->
                    val state = videoState(tab) ?: return@forEach
                    queries.filter { q -> state.variants.none { it.query == q } }.forEach { state.variants += Variant(it) }
                    revalidateCandidates(tab, state)
                }
                if (!inFeed) loadNextPage(currentTab)
                updateStatus()
            }
        }
    }

    private fun showMatchOptions() {
        if (query.isBlank()) return
        val terms = SearchQuery.terms(query)
        val optionPlan = availablePlan
        val entries = optionPlan.groups.flatMapIndexed { index, aliases -> aliases.drop(1).map { index to it } }
        val checked = BooleanArray(entries.size) { i ->
            val (group, word) = entries[i]
            word in searchPlan.groups[group]
        }
        val extra = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(24, 8, 24, 8)
        }
        extra.addView(TextView(this).apply { text = UiText.text(R.string.ui_a39c789b8f2c, "以下为词库、翻译或 AI 建议；可取消错误词。手动补充的别名会保存在本机。") })
        val groupChoice = OptionField(this, R.string.option_term, terms)
        val customWord = EditText(this).apply {
            hint = UiText.text(R.string.ui_b559fb37f847, "补充该关键词的别名，用逗号分隔")
            setBackgroundResource(R.drawable.bg_input)
            val inset = (12 * resources.displayMetrics.density).toInt()
            setPadding(inset, inset, inset, inset)
            setHintTextColor(getColor(R.color.page_secondary))
            textSize = 14f; setSingleLine()
        }
        extra.addView(groupChoice); extra.addView(customWord)
        androidx.appcompat.app.AlertDialog.Builder(this).setTitle(UiText.text(R.string.ui_f2151cb86790, "匹配词：同组任一，不同关键词全部匹配"))
            .setView(extra)
            .setMultiChoiceItems(entries.map { (index, word) -> "${terms[index]} → $word" }.toTypedArray(), checked) { _, which, enabled -> checked[which] = enabled }
            .setNeutralButton(if (originalOnly) UiText.text(R.string.ui_a8b30e3ecb09, "启用多语言") else UiText.text(R.string.ui_3a0d7b01dbff, "仅使用原词")) { _, _ -> originalOnly = !originalOnly; runSearch(query) }
            .setNegativeButton(UiText.text(R.string.ui_2cd0f3be8738, "取消"), null).setPositiveButton(UiText.text(R.string.ui_63c73c4730f4, "应用")) { _, _ ->
                expansionSerial++; translationTasks.forEach { it.cancel() }; translationTasks.clear()
                val removed = entries.filterIndexed { index, _ -> !checked[index] }.toSet()
                querySerial++; api.cancelPendingRequests(); gate.cancelPending()
                authorTab.variants.forEach { it.loading = false }
                val custom = ManualSearchTerms(this)
                val selectedGroup = groupChoice.selectedItemPosition.coerceAtLeast(0)
                val added = customWord.text.toString().split(',', '，', '、').map(String::trim).filter { it.isNotBlank() && it.length <= 80 }.take(10)
                searchPlan = SearchQuery(optionPlan.groups.mapIndexed { index, aliases ->
                    val selected = aliases.filterIndexed { aliasIndex, word -> aliasIndex == 0 || (index to word) !in removed }
                    val additions = if (index == selectedGroup) added else emptyList()
                    custom.set(terms[index], custom.get(terms[index]).filter { it in selected } + additions)
                    (selected + additions).distinctBy(SearchQuery::normalize)
                })
                availablePlan = SearchQuery(optionPlan.groups.mapIndexed { index, aliases ->
                    (aliases + custom.get(terms[index])).distinctBy(SearchQuery::normalize)
                })
                queries = searchPlan.seeds
                listOf(Tab.VIDEOS, Tab.TAGS).forEach { tab -> videoState(tab)?.let { state ->
                    // Keep successful cursor positions, but stop querying disabled aliases.
                    state.variants.forEach {
                        if (it.loading && it.page == 0) it.attempted = false
                        it.loading = false
                    }
                    state.variants.removeAll { it.query !in queries }
                    queries.filter { q -> state.variants.none { it.query == q } }.forEach { state.variants += Variant(it) }
                    state.failure = state.variants.firstNotNullOfOrNull { it.failure }
                    state.cursor = 0; state.chain = 0; revalidateCandidates(tab, state)
                } }
                loadNextPage(currentTab)
                updateStatus()
            }.show()
    }

    private fun showTab(tab: Tab) {
        if (currentTab == tab && resultList.adapter != null) return
        currentTab = tab
        styleTabs()
        styleSort()
        resultList.adapter = when (tab) {
            Tab.VIDEOS -> videoAdapter
            Tab.TAGS -> tagAdapter
            Tab.AUTHORS -> authorAdapter
        }
        resultList.scrollToPosition(0)
        loadIfNeeded(tab)
        if (query.isNotBlank() && tab != Tab.AUTHORS && !originalOnly && !expansionStarted) expandQuery(query)
        updateStatus()
    }

    /** 切回已经加载过的标签页时不再重复请求下一页。 */
    private fun loadIfNeeded(tab: Tab) {
        val started = when (tab) {
            Tab.VIDEOS -> videoTab.started
            Tab.TAGS -> tagTab.started
            Tab.AUTHORS -> authorTab.started
        }
        if (!started) loadNextPage(tab)
    }

    private fun styleTabs() {
        tabViews.forEach { (tab, view) ->
            val selected = tab == currentTab
            view.setTextColor(UiPalette.resolve(this, if (selected) 0xFF17324A.toInt() else 0xFF607D93.toInt()))
            view.setTypeface(null, if (selected) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
        }
    }

    private fun styleSort() {
        // 作者名一栏固定按关注数多的优先，没有可调的排序。
        sortRow.visibility = if (currentTab == Tab.AUTHORS) View.GONE else View.VISIBLE
        excludeSeen.visibility = if (currentTab == Tab.AUTHORS) View.GONE else View.VISIBLE
        sortChips.forEach { (key, view) ->
            val selected = key == sortKey
            view.setBackgroundResource(if (selected) R.drawable.bg_sort_chip_active else R.drawable.bg_sort_chip)
            view.setTextColor(getColor(if (selected) R.color.page_surface else R.color.page_accent))
            view.setTypeface(null, if (selected) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
        }
        orderToggle.text = if (sortDescending) UiText.text(R.string.ui_a3ccfd5be651, "倒序 ↓") else UiText.text(R.string.ui_ececd4de66e3, "顺序 ↑")
    }

    /**
     * 换排序键。排序键会带给服务端，所以整批结果都要按新规则重新翻一次页，
     * 不然「按播放量」只会把已经加载的那几十条换个次序。
     */
    private fun chooseSort(key: SearchSort.Key) {
        if (sortKey == key) return
        sortKey = key
        styleSort()
        if (inFeed) showList()
        if (query.isBlank()) { updateStatus(); return }
        querySerial++
        api.cancelPendingRequests(); gate.cancelPending()
        // 几种写法（中英日韩）保持不变，只是各自从第一页按新排序重新翻。
        authorTab.variants.forEach { it.loading = false }
        val words = queries.ifEmpty { listOf(query) }
        resetResults(words, authors = false)
        feedTab = null
        feedAdapter.replace(emptyList())
        resultList.scrollToPosition(0)
        if (currentTab != Tab.AUTHORS) loadNextPage(currentTab)
        updateStatus()
    }

    /** 顺序 / 倒序。Iwara 没有升序参数，所以这一下只把已加载的结果换个方向。 */
    private fun toggleOrder() {
        sortDescending = !sortDescending
        styleSort()
        resort(videoTab, Tab.VIDEOS)
        resort(tagTab, Tab.TAGS)
        if (currentTab != Tab.AUTHORS) resultList.scrollToPosition(0)
        updateStatus()
    }

    /** 按当前排序重建展示用的列表；适配器和 playable 都指着这两个 list。 */
    private fun resort(state: VideoTab, tab: Tab, complete: (() -> Unit)? = null) {
        val currentId = if (inFeed && feedTab == tab) feedAdapter.items.getOrNull(pager.currentItem)?.id else null
        val keep = if (inFeed && feedTab == tab) feedAdapter.items.map { it.id }.toSet() else emptySet()
        val snapshot = state.loaded.toList()
        val previous = state.items.toList()
        val serial = querySerial
        val render = ++state.renderSerial
        val key = sortKey; val descending = sortDescending; val exclude = prefs.searchExcludeSeen
        resultWorker.execute {
            val statuses = runCatching { history.loadStatuses(snapshot.map { it.id }) }
                .getOrDefault(VideoStatuses(emptySet(), emptySet()))
            val sorted = SearchSort.sorted(snapshot.filter { !exclude || it.id !in statuses.seen || it.id in keep }, key, descending)
            val changes = sortedPageDiff(previous, sorted) { it.id }
            runOnUiThread {
                if (isStale(serial) || render != state.renderSerial) return@runOnUiThread
                val lm = resultList.layoutManager as? LinearLayoutManager
                val anchor = lm?.findFirstVisibleItemPosition() ?: -1
                val anchorId = if (currentTab == tab) state.items.getOrNull(anchor)?.id else null
                val top = lm?.findViewByPosition(anchor)?.top ?: 0
                sorted.forEach { it.localFavorite = it.id in statuses.favorites }
                state.items.clear(); state.items += sorted
                state.playable.clear(); state.playable += sorted.filter { it.playbackIssue == null }
                if (currentTab == tab) {
                    changes.dispatchUpdatesTo(adapterFor(tab))
                    val index = state.items.indexOfFirst { it.id == anchorId }
                    if (index >= 0) lm?.scrollToPositionWithOffset(index, top)
                }
                if (inFeed && feedTab == tab) rebuildFeed(currentId)
                updateStatus()
                complete?.invoke()
            }
        }
    }

    private fun currentCount(): Int = when (currentTab) {
        Tab.VIDEOS -> videoTab.items.size
        Tab.TAGS -> tagTab.items.size
        Tab.AUTHORS -> authorTab.items.size
    }

    private fun videoState(tab: Tab): VideoTab? = when (tab) {
        Tab.VIDEOS -> videoTab
        Tab.TAGS -> tagTab
        Tab.AUTHORS -> null
    }

    private fun loadNextPage(tab: Tab) {
        if (exiting || query.isBlank()) return
        if (tab == Tab.AUTHORS) loadAuthorPage() else loadVideoPage(tab)
    }

    private fun refreshAvailability(state: VideoTab, tab: Tab, serial: Int, item: VideoItem) {
        if (isStale(serial)) return
        state.playable.clear()
        state.playable += state.items.filter { it.playbackIssue == null }
        if (currentTab == tab) adapterFor(tab).availabilityChanged(item)
        updateStatus()
    }

    private fun revalidateCandidates(tab: Tab, state: VideoTab) {
        val plan = searchPlan
        val serial = querySerial
        val raw = synchronized(state.rawCandidates) { state.rawCandidates.values.toList() }
        val matched = raw.filter { if (tab == Tab.TAGS) plan.matchesTags(it.tags) else plan.matchesTitle(it.title) }
        gate.preview(matched, prefs.defaultQuality, changed = { refreshAvailability(state, tab, serial, it) }) { checked -> runOnUiThread {
            if (isStale(serial) || searchPlan != plan) return@runOnUiThread
            val merged = (state.loaded + checked).distinctBy { it.id }.filter {
                if (tab == Tab.TAGS) plan.matchesTags(it.tags) else plan.matchesTitle(it.title)
            }
            state.loaded.clear(); state.seenIds.clear()
            merged.forEach { item -> if (state.seenIds.add(item.id)) state.loaded += item }
            resort(state, tab); updateStatus()
        } }
    }

    private fun loadVideoPage(tab: Tab) {
        val state = videoState(tab) ?: return
        val variant = state.nextVariant() ?: return
        val tagQuery = SearchQuery.tagKey(variant.query)
        variant.loading = true
        variant.attempted = true
        variant.failure = null
        state.started = true
        state.failure = state.variants.firstNotNullOfOrNull { it.failure }
        val serial = querySerial
        val handler: (Result<List<VideoItem>>) -> Unit = { result ->
            if (!isStale(serial)) result.onSuccess { raw ->
                if (raw.isEmpty()) {
                    runOnUiThread {
                        if (isStale(serial)) return@runOnUiThread
                        variant.loading = false
                        variant.noMore = true
                        updateStatus()
                        loadVideoPage(tab)
                    }
                } else {
                    synchronized(state.rawCandidates) {
                        raw.forEach { state.rawCandidates[it.id] = it }
                        while (state.rawCandidates.size > 2000) state.rawCandidates.remove(state.rawCandidates.keys.first())
                    }
                    val matched = raw.filter {
                        if (tab == Tab.TAGS) searchPlan.matchesTags(it.tags) else searchPlan.matchesTitle(it.title)
                    }
                    gate.preview(matched, prefs.defaultQuality, changed = { refreshAvailability(state, tab, serial, it) }) { checked ->
                        if (isStale(serial)) return@preview
                        runOnUiThread {
                            if (isStale(serial)) return@runOnUiThread
                            val fresh = checked.filter { state.seenIds.add(it.id) }
                            state.loaded += fresh
                            if (state.loaded.size > 2000) state.loaded.subList(0, state.loaded.size - 2000).clear()
                            if (state.seenIds.size > 5000) { state.seenIds.clear(); state.seenIds.addAll(state.loaded.map { it.id }) }
                            variant.page += 1
                            variant.noMore = raw.size < pageSize
                            variant.loading = false
                            // 新一页进来后整份结果重排一次，排序才是对整批结果生效的。
                            resort(state, tab) {
                                // 这一页全是别的写法搜过的重复结果：接着翻，别让列表停在原地。
                                val visibleIds = state.items.map { it.id }.toSet()
                                val noVisibleNew = fresh.none { it.id in visibleIds }
                                state.chain = if (noVisibleNew) state.chain + 1 else 0
                                if (state.variants.any { !it.attempted } ||
                                    (noVisibleNew && !state.noMore && state.chain <= MAX_CHAINED_PAGES)) loadVideoPage(tab)
                            }
                        }
                    }
                }
            }.onFailure { e ->
                runOnUiThread {
                    if (isStale(serial)) return@runOnUiThread
                    variant.loading = false
                    // 状态栏里写原因，不是 errors.serverError 这种码。
                    variant.failure = "${variant.query}：${IwaraApi.explainError(e)}"
                    state.failure = state.variants.firstNotNullOfOrNull { it.failure }
                    updateStatus()
                    // A failed spelling must not prevent the other selected languages being searched.
                    if (state.variants.any { !it.attempted }) loadVideoPage(tab)
                }
            }
        }
        updateStatus()
        if (tab == Tab.TAGS) api.getVideosByTag(tagQuery, variant.page, pageSize, sortKey.api, handler)
        else api.searchVideos(variant.query, variant.page, pageSize, sortKey.api, handler)
    }

    private fun loadAuthorPage() {
        val state = authorTab
        val variant = state.nextVariant() ?: return
        variant.loading = true
        variant.attempted = true
        state.started = true
        state.failure = null
        val serial = querySerial
        updateStatus()
        api.searchUsers(variant.query, variant.page, pageSize) { result ->
            if (isStale(serial)) return@searchUsers
            runOnUiThread {
                if (isStale(serial)) return@runOnUiThread
                variant.loading = false
                result.onSuccess { users ->
                    val fresh = users.filter { authorPlan.matchesAuthor(it) && state.seenIds.add(it.id.ifBlank { it.username }) }
                    state.loaded += fresh
                    if (state.loaded.size > 2000) state.loaded.subList(0, state.loaded.size - 2000).clear()
                    if (state.seenIds.size > 5000) { state.seenIds.clear(); state.seenIds.addAll(state.loaded.map { it.id }) }
                    // 作者名固定按关注数多的优先：每来一页都把整份结果重排。
                    if (fresh.isNotEmpty()) {
                        val sorted = SearchSort.sortedAuthors(state.loaded)
                        val changes = if (currentTab == Tab.AUTHORS) sortedPageDiff(state.items.toList(), sorted) {
                            it.id.ifBlank { it.username }
                        } else null
                        state.items.clear()
                        state.items += sorted
                        changes?.dispatchUpdatesTo(authorAdapter)
                    }
                    variant.page += 1
                    variant.noMore = users.size < pageSize
                    state.chain = if (fresh.isEmpty()) state.chain + 1 else 0
                    if (fresh.isEmpty() && !state.noMore && state.chain <= MAX_CHAINED_PAGES) loadAuthorPage()
                }.onFailure { state.failure = IwaraApi.explainError(it) }
                updateStatus()
            }
        }
    }

    private fun adapterFor(tab: Tab): AuthorVideoListAdapter =
        if (tab == Tab.TAGS) tagAdapter else videoAdapter

    private fun isStale(serial: Int): Boolean =
        exiting || isFinishing || isDestroyed || serial != querySerial

    private fun updateStatus() {
        refreshLayout.isEnabled = query.isNotBlank() && !inFeed
        if (query.isBlank()) { finishRefresh(); return }
        if (refreshingTab != null && (refreshingSerial != querySerial || refreshingTab != currentTab)) finishRefresh()
        val label = when (currentTab) {
            Tab.VIDEOS -> UiText.text(R.string.ui_a48323d55d7a, "视频名")
            Tab.TAGS -> UiText.text(R.string.ui_1d0fd5f9336d, "标签")
            Tab.AUTHORS -> UiText.text(R.string.ui_8dec2a269991, "作者名")
        }
        val loading = when (currentTab) {
            Tab.VIDEOS -> videoTab.loading
            Tab.TAGS -> tagTab.loading
            Tab.AUTHORS -> authorTab.loading
        }
        val failure = when (currentTab) {
            Tab.VIDEOS -> videoTab.failure
            Tab.TAGS -> tagTab.failure
            Tab.AUTHORS -> authorTab.failure
        }
        val noMore = when (currentTab) {
            Tab.VIDEOS -> videoTab.noMore
            Tab.TAGS -> tagTab.noMore
            Tab.AUTHORS -> authorTab.noMore
        }
        val state: TabState = when (currentTab) { Tab.VIDEOS -> videoTab; Tab.TAGS -> tagTab; Tab.AUTHORS -> authorTab }
        if (refreshingTab == currentTab && !loading && state.variants.all { it.attempted }) finishRefresh()
        val count = currentCount()
        // 几种写法一起搜：把实际在搜的词都写出来，看得见中英日韩都覆盖到了。
        // 作者名只搜原词，就只写原词。
        val plan = if (currentTab == Tab.AUTHORS) authorPlan else searchPlan
        val subject = plan.groups.joinToString(" AND ") { aliases ->
            aliases.joinToString(" / ", prefix = "(", postfix = ")") { "“$it”" }
        }
        val sortHint = if (currentTab == Tab.AUTHORS) UiText.text(R.string.ui_82a729d0725b, "关注数优先") else SearchSort.label(sortKey, sortDescending)
        statusView.text = buildString {
            append("$subject · $label · $sortHint")
            if (currentTab != Tab.AUTHORS && prefs.searchExcludeSeen) append(UiText.text(R.string.ui_b04e7b771e8b, " · 已排除看过的视频"))
            if (currentTab != Tab.AUTHORS && matchingNote.isNotBlank()) append(" · $matchingNote")
            if (currentTab != Tab.AUTHORS) append(UiText.text(R.string.ui_95f6089e52de, " · 按已加载结果排序"))
            when {
                failure != null && count == 0 -> append(UiText.text(R.string.ui_bfb7b25f4a9a, "  ·  加载失败：%1\$s", failure))
                failure != null -> append(UiText.text(R.string.ui_dca9f983309a, "  ·  %1\$s 条 · 后续加载失败：%2\$s", count, failure))
                loading && count == 0 -> append(UiText.text(R.string.ui_91f27b70ed44, "  ·  正在搜索…"))
                count == 0 && noMore -> append(if (currentTab == Tab.TAGS) UiText.text(R.string.ui_ef8adc67b602, "  ·  没有找到带这个标签的视频") else UiText.text(R.string.ui_70e28d785c6f, "  ·  没有找到结果"))
                count == 0 -> append(UiText.text(R.string.ui_faa0cec287d8, "  ·  暂无匹配，点击继续搜索"))
                else -> {
                    append(UiText.text(R.string.ui_8766e74c83ab, "  ·  %1\$s 条", count))
                    if (currentTab != Tab.AUTHORS) {
                        append(PlaybackProblem.summary(this@SearchActivity, videoState(currentTab)!!.items))
                    }
                    if (loading) append(UiText.text(R.string.ui_677b9f94f58c, "  ·  正在加载更多…")) else if (!noMore) append(UiText.text(R.string.ui_df9c9ada7e27, "  ·  下滑或点击继续加载"))
                }
            }
        }
    }

    private fun openWork(tab: Tab, item: VideoItem) {
        if (exiting) return
        val state = videoState(tab) ?: return
        if (item.playbackIssue != null) {
            if (!gate.prepareOpen(item, prefs.defaultQuality)) {
                PlaybackProblem.from(item.playbackIssue)?.let { Toast.makeText(this, it.label, Toast.LENGTH_SHORT).show() }
                return
            }
            refreshAvailability(state, tab, querySerial, item)
        }
        val index = state.playable.indexOfFirst { it.id == item.id }
        // 从搜索结果里点开的：比刷到的更能说明兴趣。
        history.recordInteractionAsync(item, "search_open", HistoryStore.SEARCH_OPEN_WEIGHT)
        if (index < 0) return
        // Keep this result set stable while the user is watching it.
        expansionSerial++
        inFeed = true
        feedTab = tab
        listPage.visibility = View.GONE
        feedPage.visibility = View.VISIBLE
        feedAdapter.replace(state.playable.toList())
        pager.setCurrentItem(index, false)
        feedAdapter.setActive(index)
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) feedAdapter.resumeActive()
    }

    private fun rebuildFeed(currentId: String?) {
        val state = videoState(feedTab ?: return) ?: return
        // Keep the current playback session and its queue order; new search pages only append.
        if (feedAdapter.items.any { it.id == currentId }) {
            feedAdapter.append(state.playable)
            val current = pager.currentItem
            val removed = feedAdapter.trimConsumed(current)
            if (removed > 0) pager.setCurrentItem(current - removed, false)
            return
        }
        feedAdapter.savePlaybackPosition()
        val list = state.playable.toList()
        feedAdapter.replace(list)
        if (list.isEmpty()) return
        val position = list.indexOfFirst { it.id == currentId }.coerceAtLeast(0)
        pager.setCurrentItem(position, false)
        feedAdapter.setActive(position)
    }

    private fun nextWork(position: Int) {
        if (exiting) return
        if (position + 1 < feedAdapter.itemCount) pager.setCurrentItem(position + 1, true)
        else feedTab?.let { loadNextPage(it) }
    }

    private fun showList() {
        if (!inFeed || exiting) return
        comments.close()
        feedAdapter.pauseAll()
        inFeed = false
        feedPage.visibility = View.GONE
        listPage.visibility = View.VISIBLE
        if (prefs.searchExcludeSeen) {
            resort(videoTab, Tab.VIDEOS); resort(tagTab, Tab.TAGS); updateStatus()
            if (currentCount() < 6) loadNextPage(currentTab)
        }
        updateStatus()
    }

    private fun setFullscreen(enabled: Boolean) {
        if (exiting || isFinishing || isDestroyed) return
        comments.close()
        FullscreenMode.apply(this, feedAdapter, listOf(findViewById<View>(R.id.searchFeedBack)), enabled)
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
        finish()
    }

    private fun openAuthor(author: IwaraAuthor) {
        if (exiting) return
        if (author.id.isBlank() && author.username.isBlank()) {
            Toast.makeText(this, UiText.text(R.string.ui_5ef923104036, "该作者没有资料"), Toast.LENGTH_SHORT).show()
            return
        }
        // 全 App 单一播放所有权：进入作者页前先停下搜索结果页的播放器。
        feedAdapter.pauseAll()
        authorLauncher.launch(Intent(this, AuthorActivity::class.java).apply {
            putExtra(AuthorActivity.EXTRA_ID, author.id)
            putExtra(AuthorActivity.EXTRA_NAME, author.name)
            putExtra(AuthorActivity.EXTRA_USERNAME, author.username)
            putExtra(AuthorActivity.EXTRA_AVATAR_URL, author.avatarUrl)
        })
    }

    /** item_video.xml 里作者名的 onClick 绑定。 */
    @Suppress("UNUSED_PARAMETER")
    fun openAuthorProfile(view: View) {
        val item = feedAdapter.items.getOrNull(pager.currentItem) ?: return
        openAuthor(IwaraAuthor(item.authorId, item.author, item.authorUsername))
    }

    private fun hideKeyboard() {
        val manager = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        manager.hideSoftInputFromWindow(input.windowToken, 0)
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
            (getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager).enqueue(request)
            Toast.makeText(this, UiText.text(R.string.ui_146e9302fed6, "已加入下载"), Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(this, UiText.text(R.string.ui_42fb22bc6277, "下载失败：%1\$s", e.message), Toast.LENGTH_SHORT).show()
        }
    }

    override fun onResume() {
        super.onResume()
        leavingForShare = false
        if (inFeed && !exiting) feedAdapter.resumeActive()
        else if (!exiting && ::excludeSeen.isInitialized && prefs.searchExcludeSeen) {
            resort(videoTab, Tab.VIDEOS); resort(tagTab, Tab.TAGS); updateStatus()
        }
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
        findViewById<View>(R.id.searchFeedBack).visibility =
            if (isInPictureInPictureMode || feedAdapter.isFullscreen) View.GONE else View.VISIBLE
        feedAdapter.setPipMode(isInPictureInPictureMode)
        when {
            isInPictureInPictureMode -> { comments.close(); PipRegistry.enter(this) }
            // 被展开成全屏：回到了正常页面，登记撤掉。
            lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) -> PipRegistry.leave(this)
            // 退出小窗时页面停在后台：用户把小窗关掉了。onStop 那会儿还算在小窗里没停播，这里必须停。
            // 页面本身不结束、登记也保留：下次打开应用时主页靠这条登记把它拉回前台，
            // 用户回到的还是刚才小窗里那条视频。
            else -> { feedAdapter.pauseAll(); NavigationDiagnostics.note(this, "搜索页小窗被关闭：停播，页面留在后台") }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        feedAdapter.savePlaybackPosition()
        val state = videoState(currentTab)
        val index = if (inFeed) pager.currentItem else
            (resultList.layoutManager as? LinearLayoutManager)?.findFirstVisibleItemPosition()?.coerceAtLeast(0) ?: 0
        PagePlaybackState.save(outState, prefs, if (inFeed) feedAdapter.items else state?.items.orEmpty(), index, inFeed)
        if (!prefs.privateBrowsing) {
            outState.putString("search_owner", prefs.accountId)
            outState.putString("search_query", query); outState.putString("search_tab", currentTab.name)
            outState.putString("search_sort", sortKey.name); outState.putBoolean("search_desc", sortDescending)
            outState.putBoolean("search_literal", originalOnly)
            outState.putString("search_plan", org.json.JSONArray(searchPlan.groups.map { org.json.JSONArray(it) }).toString())
        }
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        translationTasks.forEach { it.cancel() }; translationTasks.clear()
        PipRegistry.leave(this)
        if (::comments.isInitialized) comments.release()
        exiting = true
        feedAdapter.releaseAll()
        gate.close()
        resultWorker.shutdownNow()
        mediaCache.close()
        api.close()
        history.close()
        super.onDestroy()
    }

    companion object {
        /** 一页全是重复结果时最多接着自动翻几页，免得几种写法互相撞出一串空转。 */
        private const val MAX_CHAINED_PAGES = 8

        const val EXTRA_QUERY = "search_query"
        /** 关键词是一个标签：打开时直接停在「标签」那一页。 */
        const val EXTRA_AS_TAG = "search_as_tag"
    }
}
