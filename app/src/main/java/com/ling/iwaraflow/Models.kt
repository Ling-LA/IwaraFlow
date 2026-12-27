package com.ling.iwaraflow

data class VideoSource(
    val name: String,
    val url: String,
    val score: Int
)

data class IwaraAuthor(
    val id: String,
    val name: String,
    val username: String,
    val description: String = "",
    val avatarUrl: String = "",
    var following: Boolean = false,
    var friend: Boolean = false,
    var friendStatus: String = "none",
    /** 关注（粉丝）数；服务端没给就是 -1，搜索结果按这个排序时排在后面。 */
    val followers: Int = -1,
    val creatorProgram: Boolean = false
)

/** 关注列表的一页；[total] 是服务端回报的关注总数，[hasMore] 表示后面还有整页数据。 */
data class FollowingPage(
    val users: List<IwaraAuthor>,
    val total: Int,
    val hasMore: Boolean
)

/**
 * 视频列表的一页；[total] 是服务端回报的该列表总条数，没回报时是 -1。
 * 推荐算法靠它算出列表一共有多少页，不用再去猜或者试。
 */
data class VideoListPage(
    val videos: List<VideoItem>,
    val total: Int,
    val hasMore: Boolean? = null
)

/**
 * 推荐质量的本地诊断指标，见 [HistoryStore.recommendationMetrics]。
 * 只算本机数据，不上传；设置里的「诊断信息」会把它打印出来。
 */
/**
 * 一个召回来源在最近的曝光里表现如何：出现过几次、被划走的比例、平均看了多久。
 * 只算本机数据，用来回答“标签召回到底有没有用”“探索位成功率多少”。
 */
data class SourceStat(
    val source: String,
    val samples: Int,
    val skipRate: Double,
    val averageWatchMs: Long
) {
    /** 诊断页里的一行。 */
    fun line(): String =
        "$source：$samples 条 · 划走 ${"%.0f%%".format(skipRate * 100)} · 平均 ${averageWatchMs / 1000} 秒"
}

data class RecommendationMetrics(
    /** 最近统计了多少条观看行为（看过的 + 划走的）。 */
    val samples: Int,
    /** 快速划走率：最直接能看出推荐跑没跑偏。 */
    val quickSkipRate: Double,
    /** 平均有效播放时长。 */
    val averageWatchMs: Long,
    /** 播放完成率。 */
    val completionRate: Double,
    /** 点赞 / 收藏率：强正反馈。 */
    val reactionRate: Double,
    /** 同作者重复率：作者多样性。 */
    val authorRepeatRate: Double,
    /** 标签重复率：内容多样性。 */
    val tagRepeatRate: Double
) {
    fun summary(): String = buildString {
        if (samples == 0) { append("最近没有足够的观看记录"); return@buildString }
        fun percent(value: Double) = "%.0f%%".format(value * 100)
        append("最近 $samples 条：")
        append("快速划走 ${percent(quickSkipRate)}")
        append(" · 平均播放 ${averageWatchMs / 1000} 秒")
        append(" · 完成率 ${percent(completionRate)}")
        append(" · 点赞收藏 ${percent(reactionRate)}")
        append(" · 同作者重复 ${percent(authorRepeatRate)}")
        append(" · 同标签重复 ${percent(tagRepeatRate)}")
    }
}

/** 一批视频的本地状态，一次查库问清，见 [HistoryStore.loadStatuses]。 */
data class VideoStatuses(val seen: Set<String>, val favorites: Set<String>)

/** 一条 Iwara 官方评论。[parentId] 非空表示这是某条评论下的回复。 */
data class IwaraComment(
    val id: String,
    val body: String,
    val author: IwaraAuthor,
    val createdAt: Long,
    val replyCount: Int = 0,
    val parentId: String = ""
)

/** 评论列表的一页；[total] 是服务端回报的总条数（回复列表时是该评论的回复总数）。 */
data class CommentPage(
    val comments: List<IwaraComment>,
    val total: Int,
    val hasMore: Boolean
)

/** 官方点赞列表的一页；[total] 是服务端回报的点赞总数。 */
data class FavoritesPage(
    val videos: List<VideoItem>,
    val total: Int,
    val hasMore: Boolean
)

data class VideoItem(
    val id: String,
    var title: String,
    val author: String,
    val tags: List<String>,
    var likes: Int,
    val views: Int = 0,
    val createdAt: Long = 0L,
    var liked: Boolean = false,
    var localFavorite: Boolean = false,
    var streamUrl: String? = null,
    var sources: List<VideoSource>? = null,
    var selectedQuality: String? = null,
    /** 作者 id / 用户名。本地下载记录里没有，播放时补拉详情再填，所以是 var。 */
    var authorId: String = "",
    var authorUsername: String = "",
    var authorFollowing: Boolean = false,
    val isPrivate: Boolean = false,
    val status: String = "",
    val thumbnailUrl: String = "",
    var playbackIssue: String? = null,
    var resumePositionMs: Long = 0L,
    /** 作者写的简介（Iwara 的 `body`）；列表接口就带，本地表里存的视频为空，看时再补拉。 */
    var description: String = "",
    /** Playback intent survives temporary page suspension and player recreation. */
    var resumePlayWhenReady: Boolean = true,
    /** Which account supplied this personal status; prevents restoring another account's heart. */
    var likeStateAccount: String? = null,
    /** Warm startup can use cached bytes immediately; choices refresh their signed URLs on demand. */
    var refreshSourcesForSelection: Boolean = false,
    val authorAvatarUrl: String = ""
) {
    internal fun mergeTextFrom(detail: VideoItem) {
        if (id != detail.id) return
        if (title.isBlank() || title == "Untitled") title = detail.title.ifBlank { title }
        if (description.isBlank()) description = detail.description
    }
}

data class LoginResult(
    val success: Boolean,
    val message: String
)

/**
 * 本地口味画像：作者（按名字和 id 两套键）、标签各自的权重。权重可以为负——
 * 起播后很快划走会往下压，所以既有“喜欢什么”也有“不喜欢什么”。
 */
data class PreferenceProfile(
    val authorWeights: Map<String, Double>,
    val tagWeights: Map<String, Double>,
    val authorIdWeights: Map<String, Double> = emptyMap(),
    /**
     * 视频级反馈。「不感兴趣：当前视频」只压这一条视频，不碰作者也不碰它的标签——
     * 用户说的是“我不想看这一条”，不是“我不喜欢这个作者和这十个标签”。
     */
    val videoWeights: Map<String, Double> = emptyMap(),
    /** 用户明确点过「不感兴趣：作者」的作者名。 */
    val mutedAuthors: Set<String> = emptySet(),
    val mutedAuthorIds: Set<String> = emptySet(),
    /** 用户明确点过「不感兴趣：标签」的标签。 */
    val mutedTags: Set<String> = emptySet(),
    val manualTagPreferences: Map<String, Int> = emptyMap(),
    val positiveTagWeights: Map<String, Double> = emptyMap(),
    val textWeights: Map<String, Double> = emptyMap()
) {
    fun score(item: VideoItem): Double {
        val byId = item.authorId.takeIf { it.isNotBlank() }?.let { authorIdWeights[it] }
        val author = byId ?: authorWeights[item.author.lowercase()] ?: 0.0
        return author + matchedTagScore(item) + ContentInterest.score(item, this) + (videoWeights[item.id] ?: 0.0)
    }

    private fun manualChoices(item: VideoItem): List<Int> = item.tags.map(SearchQuery::canonicalTag).distinct()
        .mapNotNull { manualTagPreferences[it] }

    fun matchesManualInterest(item: VideoItem): Boolean = manualChoices(item).any { it > 0 }

    fun matchesManualDisinterest(item: VideoItem): Boolean = manualChoices(item).any { it < 0 }

    fun manualTagScore(item: VideoItem): Double {
        val choices = manualChoices(item)
        // A manual interest is a modest boost, not a filter. Matching more chosen tags must
        // not multiply it beyond the entire learned-profile budget or reward tag stuffing.
        val positive = if (choices.any { it > 0 }) MANUAL_POSITIVE_BOOST else 0.0
        val negative = if (choices.any { it < 0 }) MANUAL_NEGATIVE_WEIGHT else 0.0
        return positive - negative
    }

    /** Keep explicit choices effective even when years of learned signals saturate the cap. */
    fun rankingScore(item: VideoItem, text: Double = ContentInterest.score(item, this)): Double {
        val manual = manualTagScore(item)
        val video = (videoWeights[item.id] ?: 0.0).coerceIn(-6.0, 8.0)
        val author = item.authorId.takeIf { it.isNotBlank() }?.let { authorIdWeights[it] }
            ?: authorWeights[item.author.lowercase()] ?: 0.0
        val (positive, negative) = learnedTagComponents(item)
        // A saturated author/tag preference must not swallow explicit feedback about
        // this particular video. Apply it after the learned category budget is capped.
        // Cap positive and negative category evidence separately for the same reason.
        return (positive + author.coerceAtLeast(0.0) + text.coerceAtLeast(0.0)).coerceAtMost(8.0) +
            (negative + author.coerceAtMost(0.0) + text.coerceAtMost(0.0)).coerceAtLeast(-6.0) + manual + video
    }

    /**
     * 只算命中最强的几个标签，而不是把所有标签的权重直接相加：
     * 标签有 15 个的视频只要沾到几个正兴趣标签，就会无脑压过只有 3 个标签的视频。
     * 正负方向各取最强 [TOP_TAGS] 个，强负反馈不会被更多的正标签挤掉。
     */
    private fun matchedTagScore(item: VideoItem): Double = learnedTagComponents(item).let {
        it.first + it.second + manualTagScore(item)
    }

    private fun learnedTagComponents(item: VideoItem): Pair<Double, Double> {
        val strongest = item.tags.distinctBy(SearchQuery::canonicalTag)
            .mapNotNull { tag ->
                (tagWeights[SearchQuery.canonicalTag(tag)] ?: tagWeights[tag.lowercase()])?.coerceIn(-6.0, 8.0)
            }
            .sortedByDescending { kotlin.math.abs(it) }
        // Diminishing returns within each direction: a strong positive match must
        // never shrink the strongest negative signal (or vice versa).
        fun combine(weights: List<Double>) = weights.mapIndexed { index, weight ->
            weight * if (index == 0) 1.0 else 0.2
        }.sum()
        // Select in each direction: four strong positive tags must not evict the
        // strongest negative tag from the score simply because its absolute cap is lower.
        return combine(strongest.filter { it > 0 }.take(TOP_TAGS)) to
            combine(strongest.filter { it < 0 }.take(TOP_TAGS))
    }

    /** 用户明确说过不想看这个作者 / 标签。这类内容连探索位都不该给。 */
    fun isMuted(item: VideoItem): Boolean =
        (item.authorId.isNotBlank() && item.authorId in mutedAuthorIds) ||
            (item.author.isNotBlank() && item.author.lowercase() in mutedAuthors) ||
            (item.authorUsername.isNotBlank() && item.authorUsername.lowercase() in mutedAuthors) ||
            item.tags.any { tag -> mutedTags.any { SearchQuery.canonicalTag(it) == SearchQuery.canonicalTag(tag) } }

    /**
     * 权重最高的几个标签（至少 [minWeight]），给个性化召回用。
     * **拉黑的直接排除**：一个标签既被点过「不感兴趣」、又因为看过几条同类视频攒了正权重，
     * 是完全可能的；不排掉的话召回还会专门去抓它，抓回来再被硬过滤掉，白跑一趟请求。
     */
    fun topTags(count: Int, minWeight: Double, random: java.util.Random? = null): List<String> {
        val muted = mutedTags.map(SearchQuery::canonicalTag).toSet()
        val explicit = manualTagPreferences.filter { it.value > 0 && it.key !in muted }.keys.sorted()
        val learned = tagWeights.entries.filter {
            it.value >= minWeight && SearchQuery.canonicalTag(it.key) !in muted &&
                (manualTagPreferences[SearchQuery.canonicalTag(it.key)] ?: 0) >= 0
        }.sortedByDescending { it.value }.map { it.key }
        val pool = (explicit + learned).distinctBy(SearchQuery::canonicalTag)
        if (random == null) return pool.take(count)
        // Sample the whole pool. Neither lexical order nor one saturated tag owns recall slots.
        // Draw once per tag: a sort selector is evaluated repeatedly during comparisons.
        // Drawing inside it changes the ordering mid-sort and can make TimSort throw.
        return pool.map { tag ->
            val affinity = (tagWeights[tag] ?: 0.0).coerceIn(0.0, 8.0) / 4.0
            val weight = (1.0 + affinity) * (1.0 + affinity) +
                if (tag in explicit) MANUAL_POSITIVE_BOOST else 0.0
            tag to (kotlin.math.ln(random.nextDouble().coerceAtLeast(1e-12)) / weight)
        }.sortedByDescending { it.second }.take(count).map { it.first }
    }

    fun topAuthorIds(count: Int, minWeight: Double, random: java.util.Random? = null): List<String> {
        val pool = authorIdWeights.entries.filter { it.key.isNotBlank() && it.value >= minWeight && it.key !in mutedAuthorIds }
            .sortedByDescending { it.value }
        if (random == null) return pool.take(count).map { it.key }
        // The single author recall slot otherwise gets stuck on the same saturated
        // author forever. Sample all positive authors with bounded preference weights.
        return pool.map { entry ->
            val weight = 1.0 + entry.value.coerceIn(0.0, 8.0)
            entry.key to kotlin.math.ln(random.nextDouble().coerceAtLeast(1e-12)) / weight
        }.sortedByDescending { it.second }.take(count).map { it.first }
    }

    companion object {
        /** 一条视频最多按几个标签算分。 */
        const val TOP_TAGS = 4
        const val MANUAL_POSITIVE_BOOST = 1.5
        const val MANUAL_NEGATIVE_WEIGHT = 3.0
    }
}
