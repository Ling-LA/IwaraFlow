package com.ling.iwaraflow

import java.util.Random
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 推荐候选的来源。
 *
 * 全站约 32.5 万个视频（网页端按发布时间翻到底是第 10147 页、一页 32 条），
 * 按 App 的 36 条一页算约 9000 页，最早的投稿在 2014 年 3 月。所以“没有可推荐的视频”
 * 从来不是片源不够，而是取片源的方式不对：以前每次刷新都从各个榜单的**第 0 页**开始拿，
 * 于是每次拿到的都是同一批最新的一两百条，看过一遍就真的没了。
 *
 * 现在每一轮都在整个存档里随机抽页——靠前的页抽中概率高（新内容仍然优先），
 * 但尾巴足够长，能摸到几个月甚至几年前的视频。一共有多少页不写死：列表接口本来就回传
 * 总条数，读出来算一下就是准的（见 noteTotal），服务端不给才退回用空页去试。候选来自四处：
 *
 * - **关注作者的更新**（订阅流）：首页 + 往前翻的存量；
 * - **最新投稿**：第 0 页保证新鲜，再随机抽存档里的若干页；
 * - **热门 / 流行榜**：保证质量，同样不只看第一页；
 *
 * 排序由本地口味（作者 / 标签偏好）、点赞量、播放量、新鲜度共同决定。关注的作者
 * 不参与加分——那样会整屏都是已关注的人；它们改成按固定间隔插进结果里，见 interleave。
 */
class RecommendationEngine(
    private val api: IwaraApi,
    private val history: HistoryStore,
    private val listBudgetMs: Long = DEFAULT_LIST_BUDGET_MS,
    private val random: Random = Random(),
    private val nowMs: () -> Long = System::currentTimeMillis
) {
    private val io = Executors.newSingleThreadExecutor()
    private val followingIo = Executors.newSingleThreadExecutor()
    @Volatile private var followingIds: Set<String> = emptySet()
    @Volatile private var followingSyncedAt = 0L
    @Volatile private var followingRunning = false
    /**
     * 这份关注名单是**哪个 Iwara 账号**的。
     *
     * 名单以前没挂账号：登录 A、同步完 A 的关注，退出再登录 B，缓存没到 6 小时，
     * B 看到的“你关注的作者更新了”其实全是 A 关注的人。账号对不上就作废重来。
     */
    @Volatile private var followingAccountId: String = ""
    /** 每个榜单实际能翻到第几页：优先由服务端回报的总条数算出，见 noteTotal。 */
    private val depthCeiling = java.util.concurrent.ConcurrentHashMap<String, Int>()

    /**
     * 每多少条推荐里穿插一条老片，0 = 不穿插。引擎自己的默认是 0，页面按设置写进来。
     *
     * 抽页已经保证新片源源不断，但反过来也有问题：短时间刷得多，新的很快刷完，
     * 后面越刷越旧；刷得少，又一直碰不到历史上那些点赞很高的老作品。
     * 所以单独开一条“老片”流——按总点赞排序、往后翻到几十上百页去抽，
     * 那里全是有年头又受欢迎的作品——按固定间隔、随机位置塞进结果里。
     */
    var classicsEvery: Int
        get() = ranker.classicsEvery
        set(value) { ranker.classicsEvery = value }

    /** 最近一次榜单请求失败的原因，只在全部失败时拿来充实错误信息。 */
    @Volatile private var lastFailure: Throwable? = null

    /** 本次刷新在存档里抽到的页码，只用于诊断。 */
    @Volatile var sampledPages: List<Int> = emptyList()
        private set

    /** 本次刷新用到的个性化召回（标签 / 作者）和“当月点赞榜”，只用于诊断。 */
    @Volatile var recallNote: String = ""
        private set

    /** 服务端支不支持按月过滤：第一次拿到明显是全站量的总数就关掉，不再白请求。 */
    @Volatile private var monthFilterSupported = true

    /**
     * 本地学到的来源权重（见 [HistoryStore.learnedSourceWeights]）。每轮刷新开始时读一次，
     * 这一轮里所有请求共用；数据还不够时是空表，照旧用写死的权重。
     */
    @Volatile private var learnedWeights: Map<String, Double> = emptyMap()

    private fun learnedWeight(label: String): Double = learnedWeights[label] ?: 1.0

    /** 排序那一半：打分、多样性、探索位、老片穿插、关注插入，见 [RecommendationRanker]。 */
    private val ranker = RecommendationRanker(random, nowMs)

    /** 这一轮的口味画像。召回（按标签 / 作者拉页）和排序共用一份。 */
    private var profile: PreferenceProfile
        get() = ranker.profile
        set(value) { ranker.profile = value }

    private val loads = java.util.concurrent.ConcurrentHashMap.newKeySet<RequestCancellation>()

    fun cancelPending() {
        loads.forEach { it.cancel() }
    }

    fun load(skipSeen: Boolean, callback: (Result<List<VideoItem>>) -> Unit) {
        val scope = RequestCancellation()
        loads.add(scope)
        try {
            io.execute {
                try {
                    if (scope.cancelled) return@execute
                    refreshFollowingInBackground()
                    val result = runCatching { scope.run { loadBlocking(skipSeen) } }
                    if (!scope.cancelled) callback(result)
                } finally {
                    loads.remove(scope)
                    scope.cancel()
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            loads.remove(scope)
        }
    }

    /**
     * 实时重排：不重新请求，只按**此刻**的画像把还没展示的候选重新排一遍。
     * 点赞、收藏、发评论、不感兴趣之后，或者连着翻了几页，画像已经变了，
     * 队列里排在后面的旧顺序却还是刷新那一刻算的——重排一次，用户就能感觉到推荐在跟着学。
     * 失败（比如页面已关）就原样回传。
     */
    fun rerank(items: List<VideoItem>, callback: (List<VideoItem>) -> Unit) {
        if (items.size < 2) { callback(items); return }
        runCatching {
            io.execute {
                val taste = runCatching { history.preferenceProfile() }.getOrNull()
                callback(if (taste == null) items else rerankBlocking(items, taste, System.currentTimeMillis()))
            }
        }.onFailure { callback(items) }
    }

    /** 重排：口径和第一次排序完全一致（来源分照旧算），只有口味跟着新画像变。 */
    internal fun rerankBlocking(items: List<VideoItem>, taste: PreferenceProfile, now: Long): List<VideoItem> =
        ranker.rerank(items, taste, now)

    /** 「为什么推荐给我」：这条视频是怎么被选出来的。没记录就返回 null。 */
    fun reasonFor(videoId: String): String? = ranker.reasonFor(videoId)

    /** 推荐调试信息：这条视频的分是怎么算出来的，见 [RecommendationRanker.explain]。 */
    fun explain(videoId: String): String? = ranker.explain(videoId)

    /** 这条视频的候选信息（来源、分数、推荐理由），记曝光时要用。 */
    fun candidateFor(videoId: String): RecommendationCandidate? = ranker.candidateFor(videoId)

    /**
     * 回退到官方榜单时，官方候选也要走本地这一套：排除已看 → 本地评分 → 作者打散。
     * 原样把 trending 首页贴上来，就是“越刷越不懂你”的由来。
     */
    fun rankOfficial(items: List<VideoItem>, skipSeen: Boolean, callback: (List<VideoItem>) -> Unit) {
        if (items.isEmpty()) { callback(items); return }
        runCatching {
            io.execute {
                val taste = runCatching { history.preferenceProfile() }.getOrNull()
                val kept = if (!skipSeen) items else {
                    val unseen = items.filter { runCatching { !history.isSeen(it.id) }.getOrDefault(true) }
                    // 全看过就别把这一页也扔了，不然只剩空页可翻。
                    if (unseen.isNotEmpty()) unseen else items
                }
                kept.forEach { item ->
                    ranker.remember(item) { it.sources += RecommendationCandidate.Source.OFFICIAL }
                }
                callback(if (taste == null) spreadAuthors(kept) else rerankBlocking(kept, taste, System.currentTimeMillis()))
            }
        }.onFailure { callback(items) }
    }

    /** 候选按“没看过 / 看过但没点赞 / 已点赞收藏”分三档，前面不够时才用后面的。 */
    private class Buckets {
        val fresh = ArrayList<VideoItem>()
        val watched = ArrayList<VideoItem>()
        val liked = ArrayList<VideoItem>()
        fun all(): List<VideoItem> = fresh + watched + liked
    }

    private fun loadBlocking(skipSeen: Boolean): List<VideoItem> {
        lastFailure = null
        // 新的一轮：这一轮记下的候选不再沿用上一轮的来源分和标记，见 RecommendationCandidate.generation。
        ranker.startGeneration()
        learnedWeights = runCatching { history.learnedSourceWeights() }.getOrDefault(emptyMap())
        // 一轮最多同时发这么多请求：卡住的那个不能把后面排队的也拖住。
        val pool = Executors.newFixedThreadPool(MAX_PARALLEL_REQUESTS)
        val scope = RequestCancellation.current.get() ?: RequestCancellation()
        try {
            // 测试里的 mock 可能给 null，兜一下。
            profile = runCatching { history.preferenceProfile() }.getOrNull() ?: PreferenceProfile(emptyMap(), emptyMap())
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(listBudgetMs)
            val merged = LinkedHashMap<String, RecommendationCandidate>()
            // 哪些视频来自关注作者的订阅流——最后按位置插进结果里要用。
            val subscribed = HashSet<String>()
            val likedFuture = if (skipSeen && api.isLoggedIn()) {
                // Iwara 官方点赞只存在服务端，列表接口不一定回传 liked，
                // 所以刷新推荐时顺带同步一次点赞记录，让它们真正算作已看。
                pool.submit<List<VideoItem>> { scope.run { api.getFavoriteVideosBlocking() } }
            } else null

            val classicsFuture = if (classicsEvery > 0) pool.submit<List<VideoItem>> { scope.run { fetchClassics() } } else null

            mergeRound(pool, merged, subscribed, round = 0, deadline = deadline, scope = scope)
            val optionalDeadline = minOf(deadline, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(OPTIONAL_WAIT_MS))
            if (merged.isEmpty()) {
                // 把底下那个真正的错误带出来。诊断里只写“全部失败”等于什么都没说：
                // 两份国内机器的报告就是靠 date 榜单单独记的 "Connection reset" 才看出是网络被掐。
                val cause = lastFailure?.message?.takeIf { it.isNotBlank() }
                throw IllegalStateException(
                    if (cause != null) "所有推荐榜单请求均失败（$cause）" else "所有推荐榜单请求均失败", lastFailure)
            }

            likedFuture?.let { f ->
                val remaining = (optionalDeadline - System.nanoTime()).coerceAtLeast(0L)
                val liked = runCatching { f.get(remaining, TimeUnit.NANOSECONDS) }.getOrNull()
                // 官方点赞是账号级的：这批已看只对当前账号算数，换账号不该跟着走。
                liked?.let { runCatching { history.markSeen(it.map { v -> v.id }, account = history.accountId) } }
            }

            if (!skipSeen) {
                val classics = classicsFuture?.let { awaitClassics(it, optionalDeadline, skipSeen = false) }.orEmpty()
                return assemble(rank(merged), subscribed, classics)
            }

            var buckets = split(rank(merged))
            // 没看过的不够就再抽几轮。每轮抽的都是存档里别的页，不是往后走一页——
            // 存量有好几千页，挪一页解决不了任何问题。
            var round = 1
            while (!scope.cancelled && round <= MAX_EXTRA_ROUNDS && (buckets.fresh.size < MIN_FRESH_CANDIDATES ||
                    (round == 1 && System.nanoTime() < deadline && needsPersonalizedRefill(merged, buckets.fresh)))) {
                // Refills share the first load budget. Optional ranking work gets a shorter cap.
                val extraDeadline = if (buckets.fresh.size >= MIN_FRESH_CANDIDATES) minOf(deadline,
                    System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(REFILL_WAIT_MS))
                else deadline
                if (extraDeadline <= System.nanoTime()) break
                val before = merged.size
                mergeRound(pool, merged, subscribed, round = round, deadline = extraDeadline, scope = scope)
                round += 1
                if (merged.size == before) break
                buckets = split(rank(merged))
            }

            val result = when {
                buckets.fresh.size >= MIN_FRESH_CANDIDATES -> buckets.fresh
                buckets.fresh.isNotEmpty() || buckets.watched.isNotEmpty() -> buckets.fresh + buckets.watched
                else -> buckets.all()
            }
            val classics = classicsFuture?.let { awaitClassics(it, optionalDeadline, skipSeen = true) }.orEmpty()
            return assemble(result, subscribed, classics)
        } finally {
            pool.shutdownNow()
        }
    }

    /** 装配最终推荐流：主体 + 探索位 + 关注插入 + 老片穿插，见 [RecommendationRanker.assemble]。 */
    internal fun assemble(ranked: List<VideoItem>, subscribed: Set<String>, classics: List<VideoItem>): List<VideoItem> =
        ranker.assemble(ranked, subscribed, followingIds, classics)

    internal fun rankClassics(items: List<VideoItem>): List<VideoItem> = ranker.rankClassics(items)

    internal fun similarity(a: VideoItem, b: VideoItem): Double = ranker.similarity(a, b)

    internal fun diversify(items: List<VideoItem>, window: Int = SIMILARITY_WINDOW): List<VideoItem> =
        ranker.diversify(items, window)

    internal fun exploreDisliked(feed: List<VideoItem>): List<VideoItem> = ranker.exploreDisliked(feed)

    /** 测试用：直接给定画像。 */
    internal fun useProfile(taste: PreferenceProfile) { ranker.profile = taste }

    internal fun spreadAuthors(items: List<VideoItem>, window: Int = AUTHOR_WINDOW): List<VideoItem> =
        ranker.spreadAuthors(items, window)

    internal fun qualityScore(likes: Int, views: Int): Double = ranker.qualityScore(likes, views)

    /** 按月点赞榜要抽的月份：本月和上月（`yyyy-MM`）。 */
    internal fun monthsToSample(now: Long = System.currentTimeMillis()): List<String> {
        val format = java.text.SimpleDateFormat("yyyy-MM", java.util.Locale.ROOT)
        val calendar = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC"), java.util.Locale.ROOT)
        calendar.timeInMillis = now
        val current = format.also { it.timeZone = calendar.timeZone }.format(calendar.time)
        calendar.add(java.util.Calendar.MONTH, -1)
        return listOf(current, format.format(calendar.time))
    }

    internal fun splitByAge(items: List<VideoItem>, now: Long): Pair<List<VideoItem>, List<VideoItem>> =
        ranker.splitByAge(items, now)

    internal fun ageBucket(item: VideoItem, now: Long): String = ranker.ageBucket(item, now)

    /**
     * 老片候选：按总点赞排序的列表，跳过最前面那几页（那是常年霸榜的），
     * 在后面均匀抽一页。这一页里的视频点赞都不低，而且大多有些年头。
     */
    private fun fetchClassics(): List<VideoItem> {
        val ceiling = ceilingFor(CLASSICS_SORT, CLASSICS_DEPTH)
        val page = if (ceiling <= CLASSICS_MIN_PAGE) ceiling
        else CLASSICS_MIN_PAGE + random.nextInt(ceiling - CLASSICS_MIN_PAGE + 1)
        sampledPages = sampledPages + page
        val response = api.getVideoListPageBlocking(CLASSICS_SORT, page = page, limit = PAGE_SIZE)
        noteTotal(CLASSICS_SORT, response.total)
        if (response.videos.isEmpty()) noteEmptyPage(CLASSICS_SORT, page)
        return response.videos
    }

    /** 老片流失败或超时就当没有，不能拖住首屏。 */
    private fun awaitClassics(
        future: java.util.concurrent.Future<List<VideoItem>>,
        deadline: Long,
        skipSeen: Boolean
    ): List<VideoItem> {
        val remaining = (deadline - System.nanoTime()).coerceAtLeast(0L)
        val videos = runCatching { future.get(remaining, TimeUnit.NANOSECONDS) }.getOrNull() ?: return emptyList()
        val cutoff = System.currentTimeMillis() - CLASSIC_MIN_AGE_MS
        val statuses = runCatching { history.loadStatuses(videos.map { it.id }) }.getOrNull()
        return videos.filter { item ->
            // 发布时间不明（接口没给）就不按年龄筛：抽到的页本身已经够靠后了。
            val oldEnough = item.createdAt <= 0L || item.createdAt < cutoff
            val favourite = statuses?.favorites?.contains(item.id) ?: history.isLocalFavorite(item.id)
            val seen = statuses?.seen?.contains(item.id) ?: history.isSeen(item.id)
            oldEnough && !item.liked && !favourite && !(skipSeen && seen)
        }
    }

    internal fun weaveClassics(feed: List<VideoItem>, classics: List<VideoItem>): List<VideoItem> =
        ranker.weaveClassics(feed, classics)

    /**
     * 一次请求：某个榜单（或订阅流 / 标签召回 / 作者召回）的某一页。
     * [sort] 以 [TAG_PREFIX] / [AUTHOR_PREFIX] 开头时是个性化召回；[month] 非空时是按月点赞榜。
     */
    internal data class PageRequest(val sort: String, val page: Int, val weight: Double,
        val month: String = "", val tagSort: String = "date")

    private fun needsPersonalizedRefill(merged: Map<String, RecommendationCandidate>, fresh: List<VideoItem>): Boolean {
        val personalized = merged.values.filter { it.matchedTags.isNotEmpty() || it.matchedAuthorId.isNotBlank() }
            .mapTo(HashSet()) { it.item.id }
        // A long-time user can exhaust the first interest pages while global charts
        // still supply plenty of unseen, unrelated videos. Refill once in that case.
        // Failed/empty personalized sources do not trigger an additional startup wait.
        return personalized.size >= MIN_FRESH_CANDIDATES && fresh.count { it.id in personalized } < 6
    }

    /**
     * 这一轮抓哪几页。第 0 轮保证有各榜单的首页（新内容还是要优先，冷启动也要快），
     * 每一轮都额外在存档深处随机抽几页，所以连着刷新两次拿到的不是同一批视频。
     *
     * 第 0 轮还带上：本月 / 上月的点赞榜（近期里真正受欢迎的作品，不然近期候选大多是
     * 按时间随机抽到的、点赞很少的视频）、热门榜首页之外再抽一页，以及按画像做的
     * 个性化召回——按权重抽取标签，分别拉高赞和近期作品，同时补充高分作者。
     */
    internal fun requestsFor(round: Int): List<PageRequest> {
        val requests = ArrayList<PageRequest>()
        val loggedIn = api.isLoggedIn()
        if (round == 0) { sampledPages = emptyList(); recallNote = "" }
        val currentTaste = SeasonalInterest.withoutExpiredLearning(profile, nowMs())
        val tags = currentTaste.topTags(RECALL_TAGS, RECALL_TAG_MIN_WEIGHT, random)
        val authors = currentTaste.topAuthorIds(RECALL_AUTHORS, RECALL_AUTHOR_MIN_WEIGHT, random)
        val seasonal = SeasonalInterest.active(nowMs()).firstOrNull { SeasonalInterest.eligible(currentTaste, it) }
        tags.forEach { tag ->
            // Both recent uploads and well-liked work within the actual interest.
            // Later rounds leave the two latest pages instead of falling back only
            // to unrelated global archives after those pages have been watched.
            listOf("likes", "date").forEach { order ->
                val page = if (round == 0) random.nextInt(2) else 2 + random.nextInt(6)
                requests += PageRequest(TAG_PREFIX + tag, page, 2.8, tagSort = order)
            }
        }
        authors.forEach { requests += PageRequest(AUTHOR_PREFIX + it, if (round == 0) 0 else round, 2.5) }
        // Replace one broad archive request, keeping the same connection/time budget.
        // Only one seasonal source is admitted, and it still passes all normal filters.
        if (seasonal != null) requests += PageRequest(SEASONAL_PREFIX + seasonal.tag, round, 1.8,
            tagSort = if (round == 0) "date" else "likes")
        if (round == 0) {
            if (loggedIn) requests += PageRequest(SUBSCRIBED, 0, SUBSCRIBED_WEIGHT)
            RANKINGS.forEach { (sort, weight) -> requests += PageRequest(sort, 0, weight) }
            requests += PageRequest("trending", samplePage("trending", TRENDING_DEPTH), 2.6)
            if (monthFilterSupported) {
                monthsToSample().forEachIndexed { index, month ->
                    requests += PageRequest("likes", random.nextInt(MONTH_TOP_PAGES), if (index == 0) 2.8 else 2.4, month = month)
                }
            }
            if (tags.isNotEmpty() || authors.isNotEmpty()) {
                recallNote = "标签 ${tags.size} 个 作者 ${authors.size} 位"
            }
            if (seasonal != null) recallNote += " · 节日 ${seasonal.name}"
            if (learnedWeights.isNotEmpty()) {
                val learned = learnedWeights.entries.sortedByDescending { it.value }
                    .joinToString("，") { "${it.key}×%.2f".format(it.value) }
                recallNote = (recallNote + " · 自学习来源权重 " + learned).trim()
            }
        } else if (loggedIn) {
            // 关注的作者不是只有最新那一页作品，往前翻同样是没看过的更新。
            // 放在补抽轮里，免得给冷启动再加一次请求。
            requests += PageRequest(SUBSCRIBED, samplePage(SUBSCRIBED, SUBSCRIBED_DEPTH), SUBSCRIBED_WEIGHT * 0.85)
        }
        requests += PageRequest("date", samplePage("date", ARCHIVE_DEPTH), 2.2)
        if (seasonal == null) requests += PageRequest("popularity", samplePage("popularity", POPULAR_DEPTH), 2.4)
        if (round > 0) {
            // Use at most one existing refill slot. Only known public catalogue tags can
            // be requested; never send a user's free-text keywords to a search service.
            val topic = if (round == 1) currentTaste.textWeights.entries
                .filter { (term, weight) -> weight >= .45 && SearchQuery.knownAliases(term) != null &&
                    term !in tags && term !in currentTaste.mutedTags &&
                    (currentTaste.manualTagPreferences[term] ?: 0) >= 0 && (currentTaste.tagWeights[term] ?: 0.0) >= 0.0 }
                .maxByOrNull { it.value }?.key else null
            requests += if (topic == null) PageRequest("date", samplePage("date", ARCHIVE_DEPTH), 2.0)
                else PageRequest(TEXT_PREFIX + topic, 0, 1.5, tagSort = "likes")
        }
        return requests
    }

    /**
     * 从 1..[depth] 里抽一页，概率偏向靠前（立方分布），但尾巴够长。
     *
     * 上限取“策略上限”和“服务端说的真实页数”里小的那个，见 [ceilingFor]。
     * 按 36 条一页、近期每月约六千个视频算，167 页约合一个月，1000 页约合半年。
     */
    private fun samplePage(sort: String, depth: Int): Int {
        val ceiling = ceilingFor(sort, depth)
        val u = random.nextDouble()
        val page = (1 + u * u * u * (ceiling - 1)).toInt().coerceIn(1, ceiling)
        // 诊断信息里带上抽到的页，下次再有“推荐不出视频”的报告就能一眼看出是不是又卡在首页。
        sampledPages = sampledPages + page
        return page
    }

    private fun ceilingFor(sort: String, depth: Int) = minOf(depth, depthCeiling[sort] ?: depth)

    /**
     * 列表接口本来就回传总条数，那就不用猜也不用试——直接算出最后一页。
     * 这个值是权威的，会覆盖之前靠空页探出来的上限：存量每天都在长，只降不升是不对的。
     * 每轮的第 0 页请求都会带回它，所以一次刷新之后抽页范围就是准的。
     */
    private fun noteTotal(sort: String, total: Int) {
        if (total < 0) return
        val lastPage = ((total + PAGE_SIZE - 1) / PAGE_SIZE - 1).coerceAtLeast(1)
        depthCeiling[sort] = lastPage
    }

    /**
     * 服务端没回报总条数时的退路：抽到的页请求成功却一条都没有，说明列表没那么长，
     * 把上限压到它下面一页。只有“成功但空”才算数，超时和失败不改上限。
     */
    private fun noteEmptyPage(sort: String, page: Int) {
        if (page <= 1) return
        val lowered = (page - 1).coerceAtLeast(MIN_DEPTH)
        depthCeiling.merge(sort, lowered) { old, new -> minOf(old, new) }
    }

    /** 这一路召回叫什么名字，用来回答「为什么推荐给我」。 */
    private fun sourceLabel(request: PageRequest): String = when {
        request.sort.startsWith(SEASONAL_PREFIX) -> RecommendationCandidate.Source.SEASONAL
        request.sort == SUBSCRIBED -> RecommendationCandidate.Source.SUBSCRIBED
        request.month.isNotBlank() -> RecommendationCandidate.Source.MONTH_TOP
        request.sort.startsWith(TEXT_PREFIX) -> RecommendationCandidate.Source.TEXT
        request.sort.startsWith(TAG_PREFIX) -> RecommendationCandidate.Source.TAG
        request.sort.startsWith(AUTHOR_PREFIX) -> RecommendationCandidate.Source.AUTHOR
        request.sort == "trending" -> RecommendationCandidate.Source.TRENDING
        request.sort == "popularity" -> RecommendationCandidate.Source.POPULARITY
        else -> RecommendationCandidate.Source.DATE
    }

    private fun mergeRound(
        pool: ExecutorService,
        merged: LinkedHashMap<String, RecommendationCandidate>,
        subscribed: MutableSet<String>,
        round: Int,
        deadline: Long,
        scope: RequestCancellation
    ) {
        val completed = ExecutorCompletionService<VideoListPage>(pool)
        val sources = requestsFor(round).map { request ->
            request to completed.submit {
                scope.run {
                    if (scope.cancelled) throw java.util.concurrent.CancellationException()
                    when {
                        request.sort == SUBSCRIBED -> api.getSubscribedVideoPageBlocking(request.page, PAGE_SIZE)
                        request.sort.startsWith(SEASONAL_PREFIX) ->
                            VideoListPage(api.getVideosByTagBlocking(request.sort.removePrefix(SEASONAL_PREFIX), request.page, PAGE_SIZE, request.tagSort), -1)
                        request.sort.startsWith(TEXT_PREFIX) -> {
                            val topic = request.sort.removePrefix(TEXT_PREFIX)
                            val matches = api.getVideosByTagBlocking(topic, request.page, PAGE_SIZE, request.tagSort)
                                .filter { item -> !profile.isMuted(item) && item.tags.any { SearchQuery.canonicalTag(it) == topic } }
                                .distinctBy { it.authorId.ifBlank { it.author.lowercase() } }.take(4)
                            VideoListPage(matches, -1)
                        }
                        request.month.isNotBlank() -> api.getMonthTopBlocking(request.month, request.page, PAGE_SIZE)
                        request.sort.startsWith(TAG_PREFIX) ->
                            VideoListPage(api.getVideosByTagBlocking(request.sort.removePrefix(TAG_PREFIX), request.page, PAGE_SIZE, request.tagSort), -1)
                        request.sort.startsWith(AUTHOR_PREFIX) ->
                            VideoListPage(api.getAuthorVideosBlocking(request.sort.removePrefix(AUTHOR_PREFIX), request.page, PAGE_SIZE), -1)
                        else -> api.getVideoListPageBlocking(request.sort, page = request.page, limit = PAGE_SIZE)
                    }
                }
            }
        }
        // Wait in completion order, then merge in ranking order. Give slower sources
        // a grace period once several independent pages can already fill the first screen.
        var waiting = sources.size
        var until = deadline
        var usefulPages = 0
        val candidates = HashSet<String>()
        while (waiting > 0 && !scope.cancelled) {
            val remaining = until - System.nanoTime()
            if (remaining <= 0L) break
            val done = completed.poll(minOf(remaining, TimeUnit.MILLISECONDS.toNanos(100)), TimeUnit.NANOSECONDS)
                ?: continue
            waiting--
            val page = runCatching { done.get() }.getOrNull() ?: continue
            if (page.videos.isEmpty()) continue
            usefulPages++
            if (candidates.size < PAGE_SIZE) {
                for (video in page.videos) {
                    if (!profile.isMuted(video)) candidates += video.id
                    if (candidates.size >= PAGE_SIZE) break
                }
            }
            if (usefulPages >= 3 && candidates.size >= PAGE_SIZE && waiting <= sources.size / 2) {
                until = minOf(until, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(SOURCE_GRACE_MS))
            }
        }
        if (waiting > 0 && !scope.cancelled) lastFailure = java.util.concurrent.TimeoutException()
        sources.forEach { (_, future) -> if (!future.isDone) future.cancel(true) }
        if (scope.cancelled) return
        sources.forEach { (request, future) ->
            if (future.isCancelled) return@forEach
            val response = runCatching { future.get() }
                .onFailure {
                    // A later timeout or generic error must not hide a confirmed restriction.
                    if (IwaraApi.httpStatus(lastFailure) != 451) {
                        lastFailure = (it as? java.util.concurrent.ExecutionException)?.cause ?: it
                    }
                }
                .getOrNull() ?: return@forEach
            if (request.month.isNotBlank()) {
                // 过滤没生效时回来的是全站总榜（几十万条），那批常年霸榜的老片不能混进来。
                if (response.total < 0 || response.total > MONTH_FILTER_MAX_TOTAL) { monthFilterSupported = false; return@forEach }
            } else {
                noteTotal(request.sort, response.total)
            }
            val videos = if (request.sort.startsWith(SEASONAL_PREFIX)) {
                val occasion = SeasonalInterest.active(nowMs()).firstOrNull {
                    it.tag == request.sort.removePrefix(SEASONAL_PREFIX)
                }
                response.videos.filter { item ->
                    occasion != null && item.tags.any { SearchQuery.canonicalTag(it) in occasion.aliases }
                }
            } else response.videos
            if (videos.isEmpty()) { if (request.month.isBlank()) noteEmptyPage(request.sort, request.page); return@forEach }
            if (request.sort == SUBSCRIBED) videos.forEach { subscribed += it.id }
            val label = sourceLabel(request)
            videos.forEachIndexed { index, item ->
                val rankBonus = (PAGE_SIZE - index).coerceAtLeast(0) / PAGE_SIZE.toDouble()
                // 后面几轮补进来的稍微让一让，但不按页码衰减——存档深处的页不比首页差，
                // 只是更老，老不老交给下面的新鲜度去评。
                val roundDecay = 1.0 / (1.0 + round * 0.18)
                // 来源权重乘上本地学到的系数：这个用户实际上更吃哪一路召回，见 learnedWeights。
                val sourceBoost = (request.weight * learnedWeight(label) + rankBonus * 0.8) * roundDecay
                val previous = merged[item.id]
                val candidate = previous ?: RecommendationCandidate(item).also { merged[item.id] = it }
                if (previous != null) {
                    candidate.item.mergeTextFrom(item)
                    if (item.likes > candidate.item.likes) candidate.item.likes = item.likes
                    if (item.liked) candidate.item.liked = true
                }
                // 同一分组里只留最高分，不叠加，见 RecommendationCandidate.noteSource。
                candidate.noteSource(label, sourceBoost)
                when {
                    request.sort.startsWith(SEASONAL_PREFIX) -> candidate.seasonalTag = request.sort.removePrefix(SEASONAL_PREFIX)
                    request.sort.startsWith(TAG_PREFIX) -> candidate.matchedTags += request.sort.removePrefix(TAG_PREFIX)
                    request.sort.startsWith(AUTHOR_PREFIX) -> candidate.matchedAuthorId = request.sort.removePrefix(AUTHOR_PREFIX)
                    request.sort == SUBSCRIBED -> candidate.subscribed = true
                }
            }
        }
    }

    private fun rank(merged: Map<String, RecommendationCandidate>): List<VideoItem> = ranker.rank(merged)

    private fun split(ranked: List<VideoItem>): Buckets {
        val buckets = Buckets()
        // 一次问清这一批的已看 / 收藏：以前每条候选各查两次库，几百条就是上千次查询。
        val statuses = runCatching { history.loadStatuses(ranked.map { it.id }) }.getOrNull()
        val newlySeen = ArrayList<String>()
        ranked.forEach { item ->
            val favourite = item.liked ||
                (statuses?.favorites?.contains(item.id) ?: history.isLocalFavorite(item.id))
            if (favourite) newlySeen += item.id
            when {
                favourite -> buckets.liked += item
                statuses?.seen?.contains(item.id) ?: history.isSeen(item.id) -> buckets.watched += item
                else -> buckets.fresh += item
            }
        }
        if (newlySeen.isNotEmpty()) runCatching { history.markSeen(newlySeen) }
        return buckets
    }

    /**
     * 关注列表只用来加分，慢一点没关系，别挡着首屏。
     *
     * **同步成功但一个都没有**（全部取关了）和**同步失败**必须分开：以前只有
     * `ids.isNotEmpty()` 才写回缓存，于是取关之后旧的关注名单还留着，那些作者仍被
     * 当成“已关注”。现在只要这一次同步真的跑通了，空名单也照样写回去。
     */
    private fun refreshFollowingInBackground() {
        if (followingRunning || !api.isLoggedIn()) return
        if (followingSyncedAt > 0L && System.currentTimeMillis() - followingSyncedAt < FOLLOWING_TTL_MS) return
        followingRunning = true
        runCatching {
            followingIo.execute {
                try {
                    val me = runCatching { api.getCurrentUserBlocking() }.getOrNull()
                    val ids = LinkedHashSet<String>()
                    var synced = false
                    if (me != null && me.id.isNotBlank()) {
                        // 换账号了：上一个账号的名单先作废，别在这一轮里混着用。
                        if (me.id != followingAccountId) {
                            followingAccountId = me.id
                            followingIds = emptySet()
                        }
                        synced = true
                        var page = 0
                        while (page < MAX_FOLLOWING_PAGES) {
                            val result = runCatching { api.getFollowingPageBlocking(me.id, page) }.getOrNull()
                            if (result == null) { synced = false; break }
                            result.users.forEach { author -> if (author.id.isNotBlank()) ids += author.id }
                            if (!result.hasMore) break
                            page += 1
                        }
                    }
                    if (synced) {
                        followingIds = ids
                        followingSyncedAt = System.currentTimeMillis()
                    }
                } finally {
                    followingRunning = false
                }
            }
        }.onFailure { followingRunning = false }
    }

    /**
     * 刚在作者页 / 视频流里点了关注 / 取关：立刻改名单，不用等最长 6 小时的缓存过期。
     * 下一次装配推荐流时这位作者就按新状态处理。
     */
    fun noteFollowChanged(authorId: String, following: Boolean) {
        if (authorId.isBlank()) return
        val next = LinkedHashSet(followingIds)
        if (following) next += authorId else next -= authorId
        followingIds = next
    }

    /**
     * 换了登录账号：关注名单是账号级的，立刻丢掉，下一次刷新重新同步。
     * 不能等 6 小时的缓存过期——那段时间里新账号看到的是上一个账号关注的人。
     */
    fun noteAccountChanged(accountId: String) {
        if (accountId == followingAccountId) return
        followingAccountId = accountId
        followingIds = emptySet()
        followingSyncedAt = 0L
    }

    private val followListener: (String, Boolean) -> Unit = ::noteFollowChanged
    private val accountListener: (String) -> Unit = ::noteAccountChanged

    init {
        followListeners += followListener
        accountListeners += accountListener
    }

    /** 测试用：当前认定的已关注作者。 */
    internal fun followedAuthorIds(): Set<String> = followingIds

    fun close() {
        followListeners.remove(followListener)
        accountListeners.remove(accountListener)
        cancelPending()
        io.shutdownNow()
        followingIo.shutdownNow()
    }

    companion object {
        /**
         * 关注状态变了就喊一声：作者页、视频流里的关注按钮、从作者页带回来的结果都走这里，
         * 正在活着的推荐引擎立刻更新自己的关注名单（原来要等最长 6 小时的缓存过期）。
         */
        private val followListeners = java.util.concurrent.CopyOnWriteArrayList<(String, Boolean) -> Unit>()

        fun notifyFollowChanged(authorId: String, following: Boolean) {
            if (authorId.isBlank()) return
            followListeners.forEach { runCatching { it(authorId, following) } }
        }

        /** 登录 / 退出 / 换账号时喊一声：关注名单是账号级的，活着的引擎立刻作废自己那份。 */
        private val accountListeners = java.util.concurrent.CopyOnWriteArrayList<(String) -> Unit>()

        fun notifyAccountChanged(accountId: String) {
            accountListeners.forEach { runCatching { it(accountId) } }
        }

        /** 首轮一定会取的榜单首页。 */
        private val RANKINGS = listOf(
            "trending" to 3.0,
            "popularity" to 2.6,
            "date" to 2.4
        )
        internal const val SUBSCRIBED = "__subscribed__"
        /** 个性化召回的请求：标签 / 作者 id 接在前缀后面。 */
        internal const val TEXT_PREFIX = "__text__:"
        internal const val TAG_PREFIX = "__tag__:"
        internal const val AUTHOR_PREFIX = "__author__:"
        internal const val SEASONAL_PREFIX = "__seasonal__:"
        internal const val RECALL_TAGS = 2
        internal const val RECALL_AUTHORS = 1
        /** 标签 / 作者权重至少到这里才值得专门拉一页（一次本地点赞给作者 2.0、给每个标签 0.9）。 */
        internal const val RECALL_TAG_MIN_WEIGHT = 1.5
        internal const val RECALL_AUTHOR_MIN_WEIGHT = 2.5
        /** 热门榜除了首页再抽一页的范围。 */
        internal const val TRENDING_DEPTH = 6
        /** 按月点赞榜在前几页里抽。 */
        internal const val MONTH_TOP_PAGES = 3
        /** 按月过滤生效时总数是一个月的量（不到一万）；超过这个数就是全站总榜。 */
        internal const val MONTH_FILTER_MAX_TOTAL = 60_000
        /** 质量分的先验：假设每条视频先有 400 次播放、5% 的点赞率。 */
        internal const val QUALITY_PRIOR_VIEWS = RecommendationRanker.QUALITY_PRIOR_VIEWS
        internal const val QUALITY_PRIOR_RATE = RecommendationRanker.QUALITY_PRIOR_RATE
        /** 同一作者两条视频之间至少隔这么多条。 */
        internal const val AUTHOR_WINDOW = RecommendationRanker.AUTHOR_WINDOW
        /** 画像分低于这个值算“明显不喜欢”，只以探索位的形式偶尔出现。 */
        internal const val EXPLORE_NEGATIVE_THRESHOLD = RecommendationRanker.EXPLORE_NEGATIVE_THRESHOLD
        /** 每这么多条正常推荐配一条探索位。 */
        internal const val EXPLORE_EVERY = RecommendationRanker.EXPLORE_EVERY
        /** 订阅流只是候选来源之一，不再比别的榜单重——占比由插入间隔决定。 */
        private const val SUBSCRIBED_WEIGHT = 2.8
        /** 每这么多条“发现”配一条关注作者的更新，插在这一组里的随机位置。 */
        internal const val DISCOVERY_RUN = RecommendationRanker.DISCOVERY_RUN
        /** 老片流：按总点赞排序，跳过最前面常年霸榜的几页，在后面均匀抽。 */
        internal const val CLASSICS_SORT = "likes"
        internal const val CLASSICS_MIN_PAGE = 8
        internal const val CLASSICS_DEPTH = 300
        /**
         * 年龄软分桶：90 天内是「近期」，90 天～1 年是「中期」（仍在推荐流主体里，
         * 只是新鲜度分自然更低），超过 1 年才是「经典」，进老片池按间隔穿插。
         */
        internal const val RECENT_MAX_AGE_MS = RecommendationRanker.RECENT_MAX_AGE_MS
        internal const val CLASSIC_MIN_AGE_MS = RecommendationRanker.CLASSIC_MIN_AGE_MS
        /** 老片与主流采用一致的兴趣系数，由排序器统一维护。 */
        internal const val CLASSIC_TASTE_WEIGHT = RecommendationRanker.CLASSIC_TASTE_WEIGHT
        /** 多样性重排：和最近几条比、最多往后看几条、名次代价、相似度惩罚。 */
        internal const val SIMILARITY_WINDOW = RecommendationRanker.SIMILARITY_WINDOW
        internal const val DIVERSITY_LOOKAHEAD = RecommendationRanker.DIVERSITY_LOOKAHEAD
        internal const val POSITION_COST = RecommendationRanker.POSITION_COST
        internal const val SIMILARITY_PENALTY = RecommendationRanker.SIMILARITY_PENALTY
        /** 近期视频至少凑到这么多条，不够才拿老的补。 */
        internal const val MIN_RECENT_FEED = RecommendationRanker.MIN_RECENT_FEED
        /** 设置里的默认：每 12 条穿插一条。 */
        const val DEFAULT_CLASSICS_EVERY = 12
        private const val PAGE_SIZE = 36
        /** 首轮榜单 + 按月榜 + 召回约 12 个请求，再加点赞同步和老片，留一点余量。 */
        private const val MAX_PARALLEL_REQUESTS = 16
        /**
         * 最新投稿的抽页上限。推荐流主体收的是**一年以内**的视频（更老的转进老片池，见 assemble），
         * 按每月约 6000 条、36 条一页算，一年约 2000 页。
         *
         * 以前这里是 1100 页（约半年），而年龄分桶已经放宽到一年，于是 6～12 个月那一段
         * 既抽不到、又够不上经典池，成了最难被推荐到的一段。真实页数仍由服务端回报的
         * 总条数算出（noteTotal），取两者中小的，所以调大不会白抽空页。
         */
        internal const val ARCHIVE_DEPTH = 2200
        /**
         * 流行榜排的是同一批视频，越往后越老、越没人看；主体只要近期的，抽前几十页就够。
         */
        internal const val POPULAR_DEPTH = 60
        internal const val SUBSCRIBED_DEPTH = 200
        /** 上限再怎么收也不低于这里，免得一次异常的空页把抽页缩回首页附近。 */
        internal const val MIN_DEPTH = 50
        /** 低于这个数量就认为“排除已看”把候选榨干了，需要再抽几轮或者放宽。 */
        const val MIN_FRESH_CANDIDATES = 12
        /** 最多再抽几轮找没看过的视频。 */
        const val MAX_EXTRA_ROUNDS = 3
        private const val MAX_FOLLOWING_PAGES = 40
        private const val FOLLOWING_TTL_MS = 6L * 60L * 60L * 1000L
        private const val SOURCE_GRACE_MS = 550L
        private const val OPTIONAL_WAIT_MS = 350L
        private const val REFILL_WAIT_MS = 1_500L
        private const val DEFAULT_LIST_BUDGET_MS = 9_000L
    }
}
