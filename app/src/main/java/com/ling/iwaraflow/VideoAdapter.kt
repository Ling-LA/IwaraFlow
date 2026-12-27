@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.ling.iwaraflow

import android.content.res.ColorStateList
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import androidx.recyclerview.widget.RecyclerView
import java.lang.ref.WeakReference
import kotlin.math.abs

class VideoAdapter(
    internal val api: IwaraApi,
    private val history: HistoryStore,
    internal val prefs: AppPrefs,
    private val mediaCache: MediaPreloadCache,
    private val onDownload: (VideoItem, VideoSource) -> Unit,
    private val onEnterPip: () -> Unit,
    private val onEnded: (Int) -> Unit,
    private val onNeedLogin: () -> Unit,
    /**
     * 交给页面去分享。带播放器和小窗的页面要自己管这件事：分享面板弹出来的时候
     * 不能自动缩进小窗，回来之后也要接上播放。不传就按老样子直接拉起选择器。
     */
    private val onShare: ((VideoItem) -> Unit)? = null,
    /** 点了评论按钮。不传就不显示评论按钮（没有评论面板的页面）。 */
    private val onComments: ((VideoItem) -> Unit)? = null,
    /** 点了视频标题：打开简介。不传标题就只是文字。 */
    private val onInfo: ((VideoItem) -> Unit)? = null,
    /** 记下了一条明确的行为（like / favorite / comments / share）：页面可据此重排剩余候选。 */
    private val onSignal: ((VideoItem, String) -> Unit)? = null,
    /** 长按画面上半区选了“不感兴趣”并已写进画像：页面可以跳过这条、重排候选。 */
    private val onDisliked: ((VideoItem, DislikeSheet.Kind) -> Unit)? = null,
    /** 点了全屏 / 退出全屏。页面负责转屏和收起自己的顶栏，不传就没有全屏按钮。 */
    private val onFullscreen: ((VideoItem, Boolean) -> Unit)? = null,
    private var favoriteController: PlaylistFavorites? = null
) : RecyclerView.Adapter<VideoAdapter.Holder>() {

    var onQuickComment: ((VideoItem) -> Unit)? = null
    var onFirstFrame: ((VideoItem, Int) -> Unit)? = null
    var onUpcomingChanged: ((List<VideoItem>) -> Unit)? = null
    fun appendDanmaku(videoId: String, comment: IwaraComment) {
        holders.forEach { it.appendDanmaku(videoId, comment) }
    }
    val items = mutableListOf<VideoItem>()
    private val holders = mutableSetOf<Holder>()
    private val preloadHandler = Handler(Looper.getMainLooper())
    private val likeStates = prefs.likeStates
    private val followSubscription = api.listenFollowing { change ->
        if (!released) applyFollowState(AuthorActivity.FollowResult(change.key.author, change.username, change.following))
    }
    private val likeSubscription = likeStates.listen { videoId ->
        if (!released) {
            items.filter { videoId == null || it.id == videoId }.forEach(likeStates::apply)
            holders.toList().forEach { it.refreshLikeState(videoId) }
            if (videoId == null) {
                items.forEach { it.authorFollowing = api.knownFollowing(it.authorId) ?: false }
                holders.toList().forEach { it.rebindFollowButton() }
                favoriteController?.migrateLegacyIfNeeded()
            }
        }
    }
    private var preloadTask: Runnable? = null
    private var favoriteSubscription: java.io.Closeable? = null
    private var activePosition = RecyclerView.NO_POSITION
    private var pipMode = false
    private var fullscreenMode = false
    private var overlayTopInset = 0
    fun setOverlayTopInset(height: Int) {
        overlayTopInset = height.coerceAtLeast(0)
        holders.toList().forEach { it.applyVideoInsets() }
    }
    @Volatile private var released = false
    // Selecting/binding a card is independent from granting a visible page playback.
    @Volatile private var playbackEnabled = false
    private var guideVisible = false

    /** Keep the current frame during the guide, including sources that finish loading after it opens. */
    fun setGuideVisible(visible: Boolean) {
        if (guideVisible == visible) return
        guideVisible = visible
        if (visible) cancelIdlePreload()
        holders.toList().forEach { it.setGuideVisible(visible) }
        if (!visible) scheduleIdlePreload(activePosition)
    }

    /**
     * 这批卡片属于哪一轮曝光会话，页面写进来（见 [HistoryStore.recordImpression]）。
     * 留空表示这个页面不记曝光——作者页、搜索页、收藏和历史都不该算进推荐质量。
     */
    var impressionSession: String = ""

    fun replace(newItems: List<VideoItem>) {
        if (released) return
        val previous = items.size
        cancelIdlePreload()
        holders.toList().forEach { it.release() }
        val updated = newItems.map(likeStates::apply)
        items.clear()
        items.addAll(updated)
        activePosition = if (items.isEmpty()) RecyclerView.NO_POSITION else 0
        // A complete session replacement releases all players, including any retained id.
        // ViewPager2 must bind its active holder again, even if the first video is unchanged.
        if (previous == 0 || items.isEmpty()) replaceRange(previous, items.size) else notifyDataSetChanged()
    }

    fun append(newItems: List<VideoItem>) {
        if (released) return
        val existing = items.asSequence().map { it.id }.toHashSet()
        val unique = newItems.filter { existing.add(it.id) }
        if (unique.isEmpty()) return
        val start = items.size
        items.addAll(unique.map(likeStates::apply))
        notifyItemRangeInserted(start, unique.size)
    }

    fun trimConsumed(current: Int): Int {
        val remove = FeedWindow.removable(items.size, current)
        return discardConsumed(remove)
    }

    fun discardConsumed(remove: Int): Int {
        if (remove <= 0 || remove >= items.size) return 0
        savePlaybackPosition()
        activePosition -= remove
        items.subList(0, remove).clear()
        notifyItemRangeRemoved(0, remove)
        return remove
    }

    fun releaseAll() {
        if (released) return
        playbackEnabled = false
        released = true
        likeSubscription.close()
        followSubscription?.close()
        favoriteSubscription?.close()
        favoriteController?.close()
        cancelIdlePreload()
        holders.toList().forEach { it.release() }
        holders.clear()
        unregister(this)
    }

    fun setActive(position: Int) {
        if (released) return
        if (position != activePosition && playbackEnabled) {
            // 翻页离开的那张卡片：在停播之前先记下“看了多久 / 是不是很快划走”。
            //
            // 只有**页面还在前台、用户真的划到了下一条**才算划走。关掉应用、切到后台、
            // 进小窗、换榜单重新加载、恢复上次会话都会把 playbackEnabled 关掉或者先
            // replace 一次，那些位置变化只记正面信号，绝不能被判成“不感兴趣”。
            holders.toList().forEach { if (it.bindingAdapterPosition == activePosition) it.noteSwipedAway() }
        }
        if (position != activePosition) {
            holders.toList().forEach { if (it.bindingAdapterPosition == position) it.restartDanmaku() }
        }
        activePosition = position
        onUpcomingChanged?.invoke(upcomingAfter(position))
        if (!playbackEnabled) return
        claimPlaybackOwnership(this)
        holders.toList().forEach { holder ->
            holder.setActive(activePosition in items.indices && holder.bindingAdapterPosition == activePosition)
        }
        scheduleIdlePreload(position)
    }

    /** 彻底停下并释放播放器：真的切到后台时用，解码器要还给系统。 */
    fun pauseAll() {
        playbackEnabled = false
        cancelIdlePreload()
        holders.toList().forEach { it.setActive(false) }
    }

    /**
     * 只暂停，不释放播放器。
     *
     * 系统分享面板这类半透明界面盖上来时，本页只会走到 onPause（还看得见，不会走 onStop）。
     * 这时如果按 [pauseAll] 把播放器释放掉，`playerView` 的 surface 一空画面就是纯黑的，
     * 而面板根本没盖住上半屏——看上去就是“视频莫名其妙黑了”。留着播放器，画面就停在最后一帧。
     */
    fun suspendPlayback() {
        playbackEnabled = false
        cancelIdlePreload()
        holders.toList().forEach { it.suspend() }
    }

    fun savePlaybackPosition() {
        holders.toList().forEach { it.savePlaybackPosition() }
    }

    fun resumeActive() {
        if (released) return
        val restored = FloatingVideoService.restorePlayback(activeItem()?.id)
        if (restored != null) {
            activeItem()?.apply {
                resumePositionMs = restored.positionMs
                resumePlayWhenReady = restored.playWhenReady
            }
            holders.toList().forEach { if (it.bindingAdapterPosition == activePosition) it.restorePosition(restored.positionMs) }
        }
        playbackEnabled = true
        items.forEach(likeStates::apply)
        holders.toList().forEach { it.refreshLikeState() }
        applyDisplayPrefs()
        claimPlaybackOwnership(this)
        holders.toList().forEach { holder ->
            holder.setActive(activePosition in items.indices && holder.bindingAdapterPosition == activePosition)
        }
        scheduleIdlePreload(activePosition)
    }

    /**
     * 只影响显示的设置改了，推给已经绑好的卡片。
     *
     * 走这里而不是 notifyDataSetChanged：重新绑定会先 release 再重建播放器，
     * 正在看的视频会顿一下、还得重新缓冲——只是换个图标显不显示，不值当。
     */
    fun applyDisplayPrefs() {
        holders.toList().forEach { it.applyDisplayPrefs() }
    }

    /** 某条视频的数据在外面被补全了（点赞数、作者、关注状态），刷新已绑定卡片的显示。 */
    fun refreshItem(videoId: String) {
        holders.toList().forEach { it.refreshIfBound(videoId) }
    }

    /**
     * 评论面板开着时画面要让出的上下留白（像素）。上面留顶栏，下面留面板高度，
     * 画面缩进中间那块，面板不遮画面。两个都传 0 就是关掉，卡片回到各自的默认摆法
     * （横屏略偏上、竖屏铺满）。
     */
    fun setVideoInsets(top: Int, bottom: Int, right: Int = 0) {
        topInset = top.coerceAtLeast(0)
        bottomInset = bottom.coerceAtLeast(0)
        rightInset = right.coerceAtLeast(0)
        holders.toList().forEach { it.applyVideoInsets() }
    }

    private var topInset = 0
    private var bottomInset = 0
    private var rightInset = 0

    /** 上一条被快速划走的视频；连着划走两条同类的（同作者 / 有共同标签）就加压共同的那一维。 */
    private var lastSkipped: VideoItem? = null

    private fun noteSkipStreak(item: VideoItem) {
        val last = lastSkipped
        lastSkipped = item
        if (last == null || last.id == item.id) return
        val sameAuthor = item.author.isNotBlank() && last.author.equals(item.author, ignoreCase = true)
        val shared = item.tags.filter { tag -> last.tags.any { it.equals(tag, ignoreCase = true) } }
        if (!sameAuthor && shared.isEmpty()) return
        history.recordInteractionAsync(
            VideoItem(item.id, item.title, if (sameAuthor) item.author else "", shared, 0, authorId = if (sameAuthor) item.authorId else ""),
            "skip_streak", WatchInteractionTracker.SKIP_STREAK_WEIGHT
        )
    }

    /** 当前正在播的那一条；小窗里的分享按钮要靠它知道分享谁。 */
    fun activeItem(): VideoItem? = items.getOrNull(activePosition)

    /** 当前这条视频的宽高比（宽 / 高）；播放器还没解出画面尺寸时为 null。 */
    fun activeVideoAspect(): Float? = holders.firstOrNull {
        it.bindingAdapterPosition == activePosition
    }?.videoAspect()

    internal fun pictureInPictureParams(): android.app.PictureInPictureParams {
        val holder = holders.firstOrNull { it.bindingAdapterPosition == activePosition && it.itemView.isShown }
        val bounds = android.graphics.Rect()
        val visible = holder?.itemView?.findViewById<View>(R.id.playerView)?.getGlobalVisibleRect(bounds) == true
        return PipRegistry.params(holder?.videoAspect(), bounds.takeIf { visible })
    }

    fun isActivePlaying(): Boolean = holders.any {
        it.bindingAdapterPosition == activePosition && it.isPlaying()
    }

    fun setPipMode(enabled: Boolean) {
        pipMode = enabled
        holders.forEach {
            it.cancelSurfaceGesture()
            it.setChromeVisible(!enabled)
            // 小窗里画面要铺满整个小窗，任何留白都不能有。
            it.applyVideoInsets()
        }
    }

    /**
     * 全屏：卡片上的信息栏和操作栏全部收起，画面铺满（横屏视频不再上移）。
     * 暂停时进度条那一套照常出现，见 [PauseSeekBar]。
     */
    fun setFullscreen(enabled: Boolean, resumeOnExit: Boolean = true) {
        if (fullscreenMode == enabled) return
        fullscreenMode = enabled
        holders.toList().forEach {
            it.cancelSurfaceGesture()
            it.setChromeVisible(!enabled)
            it.applyVideoInsets()
            // 信息栏刚从 GONE 回到 VISIBLE，得重新量一次，进度条才知道该停在哪一行。
            it.itemView.requestLayout()
        }
        // 退出全屏时接着播：退出按钮只有暂停时才露出来，用户是为了够到它才按的暂停。
        // 不接着播的话会停在“只有进度条、没有信息栏”的样子，像是卡住了。
        if (!enabled && resumeOnExit) holders.toList().forEach { holder ->
            if (holder.bindingAdapterPosition == activePosition) holder.resumePlayback()
        }
    }

    val isFullscreen: Boolean get() = fullscreenMode

    private fun upcomingAfter(position: Int): List<VideoItem> {
        val start = (position + 1).coerceIn(0, items.size)
        return items.subList(start, minOf(items.size, start + 2)).toList()
    }

    private fun cancelIdlePreload() {
        preloadTask?.let { preloadHandler.removeCallbacks(it) }
        preloadTask = null
        mediaCache.keepPreloads(emptySet())
    }

    private fun scheduleIdlePreload(position: Int) {
        preloadTask?.let { preloadHandler.removeCallbacks(it) }
        if (!playbackEnabled || guideVisible || released || position !in items.indices) return
        val task = object : Runnable {
            override fun run() {
                if (!playbackEnabled || guideVisible || released || position != activePosition || preloadTask !== this) return
                val current = items.getOrNull(position) ?: return
                for (item in items.subList(position, minOf(items.size, position + 3))) mediaCache.registerSources(item.id, item.sources.orEmpty())
                val currentUrl = current.streamUrl
                val allowed = linkedSetOf<String>()
                if (currentUrl != null) {
                    allowed += currentUrl
                }
                val holder = holders.firstOrNull { it.bindingAdapterPosition == position }
                if (holder?.needsPlaybackBandwidth() == true) {
                    mediaCache.keepPreloads(allowed)
                    preloadHandler.postDelayed(this, 1000L)
                    return
                }
                val progress = mediaCache.progress(currentUrl)
                val stable = holder?.readyForIdlePreload() == true &&
                    (prefs.preloadOnMetered || !NetworkProfile.isMetered(itemContext ?: return)) &&
                    holder.hasPreloadHeadroom(progress, mediaCache.measuredBytesPerSecond())
                val nextUrl = items.getOrNull(position + 1)?.streamUrl
                val desired = PreloadPolicy.ahead(prefs.preloadNext, stable, progress.fraction, mediaCache.progress(nextUrl).fraction)
                val ahead = if (desired > 1 && holder != null) minOf(desired, NetworkProfile.prefetchCount(holder.context())) else desired
                for (offset in 1..ahead) {
                    val item = items.getOrNull(position + offset) ?: continue
                    val url = item.streamUrl
                    if (url != null) {
                        allowed += url
                    } else if (resolvingPreloads.add(item.id)) {
                        api.resolvePreloadSources(item.id, item) { result ->
                            preloadHandler.post {
                                resolvingPreloads.remove(item.id)
                                if (!released && playbackEnabled && position == activePosition) result.onSuccess { sources ->
                                    item.sources = sources
                                    item.streamUrl = api.chooseSource(sources, item.selectedQuality ?: prefs.defaultQuality)?.url
                                }
                            }
                        }
                    }
                }
                mediaCache.keepPreloads(allowed)
                currentUrl?.let { mediaCache.prefetchFull(it) }
                for (offset in 1..ahead) {
                    items.getOrNull(position + offset)?.streamUrl?.takeIf { it in allowed }?.let {
                        mediaCache.prefetchFull(it, primary = progress.fraction >= 1.0 && offset == 1)
                    }
                }
                onUpcomingChanged?.invoke(upcomingAfter(position))
                preloadHandler.postDelayed(this, 1000L)
            }
        }
        preloadTask = task
        preloadHandler.post(task)
    }

    private val resolvingPreloads = mutableSetOf<String>()

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        ensureFavorites(parent.context)
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_video, parent, false)
        return Holder(view).also { holders += it }
    }

    fun syncPlaylistFavorites(context: android.content.Context) {
        if (released) return
        ensureFavorites(context)
        favoriteController?.migrateLegacyIfNeeded()
    }

    private fun ensureFavorites(context: android.content.Context) {
        if (favoriteController == null) favoriteController = PlaylistFavorites(context, api, history)
        if (favoriteSubscription == null) favoriteSubscription = favoriteController!!.listen { videoId ->
            if (!released) {
                items.filter { videoId == null || it.id == videoId }.forEach { it.localFavorite = favoriteController!!.isFavorite(it.id) }
                holders.toList().forEach { it.refreshLikeState(videoId) }
            }
        }
    }

    override fun onViewRecycled(holder: Holder) {
        holder.release()
        holders -= holder
        super.onViewRecycled(holder)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: Holder, position: Int) {
        if (released) return
        // RecyclerView reuses holders after onViewRecycled; onCreateViewHolder is not called again.
        holders += holder
        holder.bind(items[position])
        holder.setChromeVisible(!pipMode && !fullscreenMode)
        holder.setActive(!released && playbackEnabled && position == activePosition)
    }

    inner class Holder(view: View) : RecyclerView.ViewHolder(view) {
        private val playerView = view.findViewById<PlayerView>(R.id.playerView)
        private val infoPanel = view.findViewById<View>(R.id.infoPanel)
        private val actionPanel = view.findViewById<View>(R.id.actionPanel)
        private val author = view.findViewById<TextView>(R.id.author)
        private val fullscreenAuthor = view.findViewById<TextView>(R.id.fullscreenAuthor)
        private val fullscreenDescription = view.findViewById<TextView>(R.id.fullscreenDescription)
        private var requestedFullscreenDescription = false
        private val title = view.findViewById<TextView>(R.id.title)
        private val tags = view.findViewById<TextView>(R.id.tags)
        private val like = view.findViewById<ImageView>(R.id.like)
        private val likeCount = view.findViewById<TextView>(R.id.likeCount)
        private val favorite = view.findViewById<ImageView>(R.id.favorite)
        private val quality = view.findViewById<TextView>(R.id.quality)
        private val download = view.findViewById<TextView>(R.id.download)
        private val fullscreen = view.findViewById<TextView>(R.id.fullscreen)
        private val pausePip = view.findViewById<View>(R.id.pausePip)
        private val pauseDownload = view.findViewById<View>(R.id.pauseDownload)
        private val pauseFullscreenExit = view.findViewById<View>(R.id.pauseFullscreenExit)
        private val seekPreview = view.findViewById<TextView>(R.id.seekPreview)
        private val share = view.findViewById<TextView>(R.id.share)
        private val comments = view.findViewById<TextView>(R.id.comments)
        private val fullscreenComments = view.findViewById<TextView>(R.id.fullscreenComments)
        private val fullscreenLikeCount = view.findViewById<TextView>(R.id.fullscreenLikeCount)
        private val reactionBurst = view.findViewById<ReactionBurstView>(R.id.reactionBurst)
        private val speedIndicator = view.findViewById<TextView>(R.id.speedIndicator)
        private val pauseIndicator = view.findViewById<PauseIndicatorView>(R.id.pauseIndicator)
        private val pauseSeekBar = view.findViewById<PauseSeekBar>(R.id.pauseSeekBar)
        private val skipBack = view.findViewById<View>(R.id.skipBack)
        private val skipForward = view.findViewById<View>(R.id.skipForward)
        private val skipBackLabel = view.findViewById<TextView>(R.id.skipBackLabel)
        private val skipForwardLabel = view.findViewById<TextView>(R.id.skipForwardLabel)

        private val danmaku = DanmakuView(view.context).also {
            (view as android.widget.FrameLayout).addView(it, 1, android.widget.FrameLayout.LayoutParams(-1, -1))
        }
        private val networkHint = NetworkQualityHint(view.context).apply {
            onVisibilityChange = { itemView.post { applyVideoInsets() } }
        }.also { (view as android.widget.FrameLayout).addView(it,
            android.widget.FrameLayout.LayoutParams(-2, -2, android.view.Gravity.BOTTOM or android.view.Gravity.CENTER_HORIZONTAL)) }
        private val sourceRetry = androidx.appcompat.widget.AppCompatTextView(view.context).apply {
            val density = resources.displayMetrics.density
            tag = "playback_retry"; textSize = 14f; gravity = android.view.Gravity.CENTER
            setTextColor(0xFF285C7B.toInt()); setPadding((18*density).toInt(), (12*density).toInt(), (18*density).toInt(), (12*density).toInt())
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(0xEEE4E9ED.toInt()); cornerRadius = 22*density
            }
            isFocusable = true; visibility = View.GONE
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            setOnClickListener {
                val item = bound
                if (item != null && active && playbackEnabled && !released && sourceRequest == null) {
                    recoveryAttempts = 0
                    refreshSourceAfterError(item, UiText.text(R.string.ui_2a00db0959dd, "手动重试"))
                }
            }
        }.also { (view as android.widget.FrameLayout).addView(it,
            android.widget.FrameLayout.LayoutParams(-2, -2, android.view.Gravity.CENTER)) }
        private val likeHold = HoldReaction(like, 0xFFFF365D.toInt(), favorite, 0xFFFFD54F.toInt()) { tripleReaction() }
        private val favoriteHold = CommentHold(favorite) { openFavoritePicker() }
        private val screenReactionHold: ScreenReactionHold = ScreenReactionHold(view) {
            if (active && !pipMode) { touchMoved = true; tripleReaction(downX, downY) }
        }
        private val accessibilityActions = mutableListOf<Int>()
        private var downAction = FullscreenGesture.Action.SPEED
        private var bufferingSince = 0L
        private var stableSince = 0L
        private val commentHold = CommentHold(comments) {
            bound?.takeIf { active }?.let { onQuickComment?.invoke(it) }
        }
        private val fullscreenCommentHold = CommentHold(fullscreenComments) {
            bound?.takeIf { active }?.let { onQuickComment?.invoke(it) }
        }
        fun appendDanmaku(videoId: String, comment: IwaraComment) {
            if (bound?.id == videoId) danmaku.appendComment(comment)
        }
        fun restartDanmaku() = danmaku.restart()
        private var danmakuLoaded = false
        private var player: ExoPlayer? = null
        private var sourceRequest: java.io.Closeable? = null
        private var choiceRequest: java.io.Closeable? = null
        private var choiceGeneration = 0L
        private var playbackMetrics: PlaybackMetrics.Session? = null
        private var resumeAfterGuide = false
        fun setGuideVisible(visible: Boolean) {
            if (visible) {
                resumeAfterGuide = if (active) player?.playWhenReady ?: (bound?.resumePlayWhenReady == true)
                    else bound?.resumePlayWhenReady == true
                cancelSurfaceGesture()
                player?.pause()
            } else {
                val resume = resumeAfterGuide
                resumeAfterGuide = false
                if (resume && playbackEnabled) resumePlayback()
            }
        }
        private var bound: VideoItem? = null
        /** 当前视频是横屏的吗。播放器解出画面尺寸后才知道，绑定时先当成不是。 */
        private var landscape = false
        /** 画面宽高比（宽 / 高），0 表示还不知道。 */
        private var aspect = 0f
        private var active = false
        private var generation = 0
        private var likeBusy = false
        private var reactionFollowBusy = false
        private var recoveryAttempts = 0
        private val networkRetry = NetworkRetry()
        private val tapHandler = Handler(Looper.getMainLooper())
        private val watchdogHandler = Handler(Looper.getMainLooper())
        private var lastWatchdogPosition = -1L
        private var stalledChecks = 0
        private var pendingSingleTap: Runnable? = null
        private var lastTap = 0L
        private var surfaceDownAt = 0L
        /** 播放控件是被点出来的（没暂停也显示）。 */
        private var controlsPinned = false
        private var pausedControlsHidden = false

        private val touchSlop = ViewConfiguration.get(itemView.context).scaledTouchSlop
        /** 加速进行中允许手指挪动的距离：约 48dp，比点按阈值宽得多。 */
        private val boostSlop = touchSlop * 6
        private var downX = 0f
        private var downY = 0f
        private var touchMoved = false
        private var speedBoosting = false

        // ------------------------------------------------------- 按住左右滑动调进度

        /** 正在用手指拖进度。 */
        private var seeking = false
        /** 按下那一刻的播放位置，滑动都是相对它算的。 */
        private var seekFrom = 0L
        /** 上一次真正发出去的跳转位置，避免每个触摸事件都让播放器重新定位。 */
        private var lastSeekTarget = -1L

        private fun startSeek() {
            val p = player ?: return
            val duration = p.duration
            if (duration <= 0L) return
            seeking = true
            seekFrom = p.currentPosition.coerceIn(0L, duration)
            lastSeekTarget = -1L
            // 这根手指归本卡片管，翻页控件不许中途抢走。
            itemView.parent?.requestDisallowInterceptTouchEvent(true)
            // 拖动期间跳到最近的关键帧：画面跟得上手指，松手再精确定位。
            p.setSeekParameters(androidx.media3.exoplayer.SeekParameters.CLOSEST_SYNC)
            pendingSingleTap?.let { tapHandler.removeCallbacks(it) }
            pendingSingleTap = null
            lastTap = 0L
        }

        private fun updateSeek(dx: Float) {
            val p = player ?: return
            val duration = p.duration
            if (duration <= 0L) return
            val width = itemView.width.takeIf { it > 0 } ?: return
            val target = seekTargetFor(seekFrom, dx, width, duration)
            if (lastSeekTarget < 0L || abs(target - lastSeekTarget) >= SEEK_STEP_MS) {
                lastSeekTarget = target
                p.seekTo(target)
            }
            val delta = target - seekFrom
            if (delta < 0L) watch.noteRewound()
            val sign = if (delta >= 0) "+" else "-"
            seekPreview.text = "${formatTime(target)} / ${formatTime(duration)}   $sign${formatTime(abs(delta))}"
            if (seekPreview.visibility != View.VISIBLE) seekPreview.visibility = View.VISIBLE
        }

        private fun finishSeek() {
            seeking = false
            seekPreview.visibility = View.GONE
            val p = player ?: return
            p.setSeekParameters(androidx.media3.exoplayer.SeekParameters.DEFAULT)
            // 松手时按最后停的位置精确定位一次，拖动期间用的是最近的关键帧。
            if (lastSeekTarget >= 0L) p.seekTo(lastSeekTarget)
            lastSeekTarget = -1L
        }

        private fun formatTime(ms: Long): String {
            val totalSeconds = (ms.coerceAtLeast(0L) + 500L) / 1000L
            val hours = totalSeconds / 3600
            val minutes = (totalSeconds % 3600) / 60
            val seconds = totalSeconds % 60
            return if (hours > 0) "%d:%02d:%02d".format(hours, minutes, seconds) else "%d:%02d".format(minutes, seconds)
        }

        init {
            // 卡片尺寸一变（进出小窗、分屏）就按新高度重算留白，别拿整屏的数字硬套。
            view.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
                if (bottom - top != oldBottom - oldTop) applyVideoInsets()
            }
        }

        /**
         * 普通模式及竖屏全屏为上中下三区；横屏全屏为左中右三区，中央按住 1.5 秒三连。
         * 一次按压只采用 DOWN 时的分区，小窗不触发这些操作。
         */
        private val holdToSpeed = Runnable {
            if (!active || touchMoved || pipMode) return@Runnable
            if (downAction == FullscreenGesture.Action.DOUBLE_REACTION) {
                screenReactionHold.start(downX, downY, android.os.SystemClock.uptimeMillis() - surfaceDownAt)
                touchMoved = true // 已经长按，松手不再当作单击。
                pendingSingleTap?.let { tapHandler.removeCallbacks(it) }; pendingSingleTap = null; lastTap = 0L
                return@Runnable
            }
            if (downAction == FullscreenGesture.Action.DISLIKE) {
                // 当作已经“移动”了：松手时不能再触发单击（暂停）。
                touchMoved = true
                pendingSingleTap?.let { tapHandler.removeCallbacks(it) }
                pendingSingleTap = null
                lastTap = 0L
                bound?.let { item -> DislikeSheet.show(itemView.context, item, history) { target, kind -> onDisliked?.invoke(target, kind) } }
                return@Runnable
            }
            player?.let { p ->
                if (p.playbackState != Player.STATE_IDLE) {
                    p.setPlaybackSpeed(2f)
                    speedBoosting = true
                    speedIndicator.visibility = View.VISIBLE
                    // 加速已经开始：这根手指归本卡片管，翻页控件不许再抢走
                    // （抢走就是一个 CANCEL，加速立刻停）。
                    itemView.parent?.requestDisallowInterceptTouchEvent(true)
                }
            }
        }

        // ---------------------------------------------------------------- 观看行为

        /**
         * 这条视频看得怎么样，全部记在 [WatchInteractionTracker] 里——播了多久、
         * 有没有播完、有没有往回拖、报没报错，以及离开时怎么折算成画像信号和曝光结果。
         * 拆出去之后这一块不碰任何 View，可以脱离播放器单独测。
         */
        private val watch = WatchInteractionTracker(
            history,
            onSkipStreak = { item -> noteSkipStreak(item) },
            onWatched = { lastSkipped = null }
        )

        private fun resetWatchSignals() = watch.reset()

        private fun notePlaying(isPlaying: Boolean) = watch.notePlaying(isPlaying)

        /** 离开这条视频：把观看行为交给 [watch] 记账，见 [WatchInteractionTracker.report]。 */
        private fun recordWatchSignals(swipedAway: Boolean) {
            val item = bound ?: return
            val p = player
            watch.report(
                item = item,
                durationMs = p?.duration ?: 0L,
                playing = p?.isPlaying == true,
                swipedAway = swipedAway,
                impressionSession = impressionSession
            )
        }

        /** 点赞 / 收藏也记进这条曝光：来源好不好用，强正反馈是最直接的证据。 */
        private fun noteReaction(item: VideoItem, liked: Boolean = false, favorited: Boolean = false) {
            val session = impressionSession
            if (session.isBlank()) return
            history.post { history.noteImpressionReaction(session, item.id, liked, favorited) }
        }

        /** 用户把这张卡片划走了（翻页），在停播之前先记下行为。 */
        fun noteSwipedAway() = recordWatchSignals(swipedAway = true)

        fun bind(item: VideoItem) {
            release()
            requestedFullscreenDescription = false
            // 卡片被回收复用：上一条点出来的控件不要跟着带到下一条。
            setPausedControlsHidden(false)
            setControlsPinned(false)
            bound = item
            likeBusy = false
            reactionFollowBusy = false
            itemView.findViewById<AuthorFollowButton>(R.id.authorFollow).bind(item, this@VideoAdapter)
            favoriteBusy = false
            recoveryAttempts = 0
            landscape = false
            aspect = 0f
            applyVideoInsets()
            comments.contentDescription = UiText.text(R.string.ui_34bc8395e43f, "评论，长按 0.5 秒发送弹幕评论")
            comments.visibility = if (onComments == null) View.GONE else View.VISIBLE
            comments.setOnClickListener {
                // 打开评论区也是一点兴趣，比点赞轻得多。
                history.recordInteractionAsync(item, "comments", 0.3)
                onSignal?.invoke(item, "comments")
                onComments?.invoke(item)
            }
            fullscreenComments.visibility = if (onComments == null) View.GONE else View.VISIBLE
            fullscreenComments.setOnClickListener { comments.performClick() }
            // 标题和标签行都能打开简介。
            val openInfo = onInfo?.let { open -> View.OnClickListener { open(item) } }
            fullscreenDescription.setOnClickListener(openInfo)
            fullscreenAuthor.setOnClickListener { author.performClick() }
            title.setOnClickListener(openInfo)
            title.isClickable = onInfo != null
            tags.setOnClickListener(openInfo)
            tags.isClickable = onInfo != null
            resetWatchSignals()
            item.localFavorite = favoriteController?.isFavorite(item.id) == true
            favorite.contentDescription = UiText.text(R.string.ui_d133179bf3d4, "收藏，长按选择收藏夹")
            applyDisplayPrefs()
            skipBack.setOnClickListener { skipBy(-prefs.skipSeconds * 1000L) }
            skipForward.setOnClickListener { skipBy(prefs.skipSeconds * 1000L) }
            author.text = "@${item.author}"
            fullscreenAuthor.text = author.text
            fullscreenDescription.text = item.description.ifBlank { item.title }
            title.text = item.title
            tags.text = item.tags.take(8).joinToString("  ") { "#$it" }
            updateLikeUi(item)
            quality.text = displayQuality(item)

            like.setOnClickListener {
                // Buttons toggle the acknowledged state; only a double tap on the picture
                // may earn the small once-only extra preference signal.
                likeStates.apply(item)
                val desired = !item.liked
                // 动画播在按钮自己身上，而不是屏幕正中央。
                toggleRemoteLike(item, desired, onAccepted = {
                    reactionBurst.playOn(like, ReactionBurstView.Kind.LIKE)
                })
            }
            favorite.setOnClickListener {
                if (favoriteBusy) return@setOnClickListener
                if (item.localFavorite) removeFavorite(item) else addFavorite(item)
            }
            accessibilityActions.forEach { androidx.core.view.ViewCompat.removeAccessibilityAction(itemView, it) }
            accessibilityActions.clear()
            accessibilityActions += androidx.core.view.ViewCompat.addAccessibilityAction(itemView, UiText.text(R.string.ui_e92b2e8f25f2, "点赞、收藏并关注作者")) { _, _ -> tripleReaction(); true }
            accessibilityActions += androidx.core.view.ViewCompat.addAccessibilityAction(itemView, UiText.text(R.string.ui_0afa51ddb915, "减少推荐或屏蔽")) { _, _ ->
                DislikeSheet.show(itemView.context, item, history) { target, kind -> onDisliked?.invoke(target, kind) }; true
            }
            quality.setOnClickListener { showQualityChooser(item, false) }
            download.setOnClickListener { showQualityChooser(item, true) }
            pauseDownload.setOnClickListener { showQualityChooser(item, true) }
            // 操作栏是全屏；小窗和退出全屏挪到了暂停时才出现的那一行里。
            fullscreen.visibility = if (onFullscreen == null) View.GONE else View.VISIBLE
            fullscreen.setOnClickListener { onFullscreen?.invoke(item, !fullscreenMode) }
            pausePip.setOnClickListener { onEnterPip() }
            pauseFullscreenExit.setOnClickListener { onFullscreen?.invoke(item, false) }
            share.setOnClickListener {
                // 愿意分享给别人，是比点赞还强的兴趣信号。
                history.recordInteractionAsync(item, "share", 1.0)
                onSignal?.invoke(item, "share")
                onShare?.invoke(item) ?: VideoShare.share(itemView.context, item)
            }

            itemView.setOnClickListener {
                val now = android.os.SystemClock.uptimeMillis()
                if (lastTap != 0L && now - lastTap <= 320L) {
                    pendingSingleTap?.let { tapHandler.removeCallbacks(it) }
                    pendingSingleTap = null
                    lastTap = 0L
                    // 双击点赞：动画播在手指按下的位置。
                    reactionBurst.playAt(downX, downY, ReactionBurstView.Kind.LIKE)
                    likeStates.apply(item)
                    if (!item.liked) toggleRemoteLike(item, true)
                    else if (!likeBusy && api.isLoggedIn()) history.recordExtraLikeAsync(item) { added ->
                        if (added) onSignal?.invoke(item, "extra_like")
                    }
                } else {
                    lastTap = now
                    val action = Runnable {
                        if (android.os.SystemClock.uptimeMillis() - lastTap >= 280L) {
                            // 设置里可以把「点一下画面暂停播放」关掉：那时点一下只是在
                            // 信息栏和播放控件之间切换，视频照常播。
                            if (prefs.tapToPause) {
                                setPausedControlsHidden(false)
                                setControlsPinned(false)
                                player?.let { p ->
                                    if (p.isPlaying) p.pause() else if (active) {
                                        if (p.playbackState == Player.STATE_ENDED) p.seekTo(0L)
                                        p.play()
                                    }
                                }
                            } else {
                                val paused = player?.let { it.playbackState == Player.STATE_ENDED || !it.playWhenReady } == true
                                val showing = if (paused) !pausedControlsHidden else controlsPinned
                                setPausedControlsHidden(paused && showing)
                                setControlsPinned(!showing)
                            }
                            lastTap = 0L
                        }
                    }
                    pendingSingleTap = action
                    tapHandler.postDelayed(action, 300L)
                }
            }

            itemView.setOnTouchListener { v, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = event.x
                        downY = event.y
                        surfaceDownAt = android.os.SystemClock.uptimeMillis()
                        touchMoved = false
                        screenReactionHold.cancel()
                        downAction = FullscreenGesture.action(downX, downY, itemView.width, itemView.height,
                            fullscreenMode && (if (aspect > 0f) landscape else itemView.width > itemView.height))
                        tapHandler.removeCallbacks(holdToSpeed)
                        if (!pipMode && active) {
                            val delay = if (downAction == FullscreenGesture.Action.DOUBLE_REACTION)
                                ViewConfiguration.getLongPressTimeout().toLong().coerceAtLeast(450L) else 450L
                            tapHandler.postDelayed(holdToSpeed, delay)
                        }
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val rawDx = event.x - downX
                        val dx = abs(rawDx)
                        val dy = abs(event.y - downY)
                        if (dx > touchSlop || dy > touchSlop) screenReactionHold.cancel()
                        when {
                            seeking -> updateSeek(rawDx)
                            speedBoosting -> {
                                // 长按加速时手指难免慢慢挪动，按普通的点按阈值判“移动”会把加速掐掉。
                                // 放宽到大得多的距离，真的想滑走再停。
                                if (dx > boostSlop || dy > boostSlop) {
                                    touchMoved = true
                                    stopSpeedBoost()
                                    itemView.parent?.requestDisallowInterceptTouchEvent(false)
                                }
                            }
                            // 明显是横着划：进入拖动进度，竖向的翻页交给 ViewPager2。
                            dx > touchSlop * 2 && dx > dy * 1.5f && !pipMode -> {
                                tapHandler.removeCallbacks(holdToSpeed)
                                touchMoved = true
                                startSeek()
                                updateSeek(rawDx)
                            }
                            !touchMoved && (dx > touchSlop || dy > touchSlop) -> {
                                touchMoved = true
                                tapHandler.removeCallbacks(holdToSpeed)
                            }
                        }
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        screenReactionHold.releaseTouch()
                        tapHandler.removeCallbacks(holdToSpeed)
                        itemView.parent?.requestDisallowInterceptTouchEvent(false)
                        when {
                            seeking -> finishSeek()
                            speedBoosting -> stopSpeedBoost()
                            !touchMoved -> v.performClick()
                        }
                        true
                    }
                    MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> {
                        screenReactionHold.cancel()
                        tapHandler.removeCallbacks(holdToSpeed)
                        itemView.parent?.requestDisallowInterceptTouchEvent(false)
                        if (seeking) finishSeek()
                        if (speedBoosting) stopSpeedBoost()
                        touchMoved = true
                        true
                    }
                    else -> true
                }
            }

        }

        private var danmakuAttemptAt = 0L
        private fun loadDanmaku() {
            val item = bound ?: return
            val now = android.os.SystemClock.elapsedRealtime()
            if (!active || danmakuLoaded || !prefs.danmakuEnabled || now - danmakuAttemptAt < 15000) return
            danmakuLoaded = true; danmakuAttemptAt = now
            val token = generation
            api.getComments(item.id, 0) { result -> itemView.post {
                if (generation == token && bound?.id == item.id) {
                    result.onSuccess { danmaku.setComments(it.comments) }.onFailure { danmakuLoaded = false }
                }
            } }
        }

        private var favoriteBusy = false

        private fun acceptFavorite(item: VideoItem, result: Result<PlaylistFavorites.Change>, showBurst: Boolean = true, done: (() -> Unit)? = null) {
            if (released) return
            if (bound === item) favoriteBusy = false
            result.onSuccess { change ->
                item.localFavorite = change.saved
                if (change.changed) {
                    val action = if (change.saved) "favorite" else "unfavorite"
                    history.recordInteractionAsync(item, action, if (change.saved) 1.4 else -0.9)
                    if (change.saved) noteReaction(item, favorited = true)
                    onSignal?.invoke(item, action)
                }
                if (bound === item) {
                    updateLikeUi(item)
                    if (showBurst && change.saved && change.changed) reactionBurst.playOn(favorite, ReactionBurstView.Kind.FAVORITE)
                }
                done?.invoke()
            }.onFailure {
                if (bound === item) Toast.makeText(itemView.context, UiText.text(R.string.ui_ae50f7dd1b16, "收藏同步失败：%1\$s", IwaraApi.explainError(it)), Toast.LENGTH_LONG).show()
            }
        }

        private fun addFavorite(item: VideoItem, showBurst: Boolean = true, done: (() -> Unit)? = null) {
            if (released || (bound === item && favoriteBusy)) return
            if (!api.isLoggedIn()) { onNeedLogin(); return }
            // A successful like may arrive after this holder was rebound during a swipe.
            // Finish the original triple action without locking the new video's controls.
            if (bound === item) favoriteBusy = true
            favoriteController?.add(item) { acceptFavorite(item, it, showBurst, done) }
        }

        private fun openFavoritePicker() {
            val item = bound ?: return
            if (favoriteBusy || released) return
            if (!api.isLoggedIn()) { onNeedLogin(); return }
            var context = itemView.context
            while (context is android.content.ContextWrapper && context !is android.app.Activity) context = context.baseContext
            val activity = context as? android.app.Activity ?: return
            favoriteController?.showPicker(activity, item) { acceptFavorite(item, it) }
        }

        private fun removeFavorite(item: VideoItem) {
            if (released || favoriteBusy) return
            if (!api.isLoggedIn()) { onNeedLogin(); return }
            favoriteBusy = true
            favoriteController?.remove(item) { acceptFavorite(item, it) }
        }

        private fun tripleReaction(x: Float = itemView.width / 2f, y: Float = itemView.height / 2f) {
            val item = bound ?: return
            if (!active || likeBusy || favoriteBusy || reactionFollowBusy) return
            if (!api.isLoggedIn()) { onNeedLogin(); return }
            val session = likeStates.snapshot()
            fun finishFavorite() {
                if (released || !likeStates.isCurrent(session)) return
                addFavorite(item, showBurst = false) {
                    if (!likeStates.isCurrent(session)) return@addFavorite
                    finishReactionFollow(item, session) {
                        if (active && bound === item) screenReactionHold.showCompletion(x, y)
                    }
                }
            }
            if (item.liked) finishFavorite() else toggleRemoteLike(item, true, onSuccess = { finishFavorite() })
        }

        /** The triple action only adds a follow; it can never toggle an existing follow off. */
        private fun finishReactionFollow(item: VideoItem, session: VideoLikeStore.Snapshot, onComplete: () -> Unit) {
            if (released || !likeStates.isCurrent(session)) return
            val button = itemView.findViewById<AuthorFollowButton>(R.id.authorFollow)
            if (bound === item && !button.isEnabled) {
                Toast.makeText(itemView.context, UiText.text(R.string.ui_0fd668274060, "已点赞并收藏，作者关注操作正在处理中"), Toast.LENGTH_SHORT).show()
                return
            }
            if (bound === item) { reactionFollowBusy = true; button.isEnabled = false }
            fun finish(error: Throwable? = null, self: Boolean = false) {
                if (bound === item) { reactionFollowBusy = false; button.isEnabled = true }
                if (released || !likeStates.isCurrent(session)) return
                if (error == null && !self) {
                    item.authorFollowing = true
                    applyFollowState(AuthorActivity.FollowResult(item.authorId, item.authorUsername, true))
                    RecommendationEngine.notifyFollowChanged(item.authorId, true)
                }
                if (error == null) onComplete()
                else if (bound === item) Toast.makeText(itemView.context,
                    UiText.text(R.string.ui_dfafeb579d88, "已点赞并收藏，关注失败：%1\$s", IwaraApi.explainError(error)),
                    Toast.LENGTH_SHORT).show()
            }
            fun follow(id: String, following: Boolean) {
                if (released || !likeStates.isCurrent(session)) { finish(java.io.IOException(UiText.text(R.string.ui_78deb9551a5a, "账号已切换"))); return }
                when {
                    id.isBlank() -> finish(java.io.IOException(UiText.text(R.string.ui_1fab1e18dc80, "缺少作者资料")))
                    id == session.account -> finish(self = true)
                    following -> finish()
                    else -> api.ensureUserFollowed(id, item.authorUsername) { result -> itemView.post { finish(result.exceptionOrNull()) } }
                }
            }
            if (item.authorId.isNotBlank() || item.authorUsername.isBlank()) {
                follow(item.authorId, api.knownFollowing(item.authorId) ?: item.authorFollowing)
                return
            }
            api.getAuthorProfile(item.authorUsername) { result -> itemView.post {
                if (!likeStates.isCurrent(session) || released) { finish(java.io.IOException(UiText.text(R.string.ui_78deb9551a5a, "账号已切换"))); return@post }
                result.onSuccess { author ->
                    item.authorId = author.id.ifBlank { item.authorId }
                    follow(item.authorId, author.following)
                }.onFailure { error ->
                    if (item.authorId.isNotBlank()) follow(item.authorId, false) else finish(error)
                }
            } }
        }

        private fun lowerQuality() {
            val item = bound ?: return
            val sources = item.sources ?: return
            val current = sources.firstOrNull { it.url == item.streamUrl } ?: return
            val next = sources.filter { it.score < current.score }.maxByOrNull { it.score } ?: return
            item.selectedQuality = next.name; item.streamUrl = next.url
            prepareChosenSource(item, sources, preservePosition = true)
            networkHint.reset()
            applyVideoInsets()
            bufferingSince = 0L
        }

        private fun offerLowerQuality() {
            val item = bound ?: return
            val current = item.sources?.firstOrNull { it.url == item.streamUrl } ?: return
            val lower = item.sources?.filter { it.score < current.score }?.maxByOrNull { it.score } ?: return
            networkHint.offer(lower.name) { lowerQuality() }
        }

        private fun start(item: VideoItem) {
            val bindGeneration = generation
            if (!active || !playbackEnabled || released || player != null) return
            val renderersFactory = DefaultRenderersFactory(itemView.context).setEnableDecoderFallback(true)
            val p = ExoPlayer.Builder(itemView.context, renderersFactory)
                .setLoadControl(feedLoadControl())
                .build().apply {
                repeatMode = Player.REPEAT_MODE_OFF
                playWhenReady = false
                volume = 0f
                setAudioAttributes(androidx.media3.common.AudioAttributes.DEFAULT, true)
                setHandleAudioBecomingNoisy(true)
                addListener(object : Player.Listener {
                    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                        // Lifecycle/guide pauses must not replace the user's playback intent.
                        if (active && playbackEnabled && !guideVisible && bound?.id == item.id) {
                            item.resumePlayWhenReady = playWhenReady
                        }
                        // A new pause starts with transport controls; subsequent taps may hide them.
                        setPausedControlsHidden(false)
                    }

                    override fun onIsPlayingChanged(isPlaying: Boolean) {
                        if (bound?.id == item.id) { notePlaying(isPlaying); danmaku.invalidate() }
                    }

                    override fun onRenderedFirstFrame() {
                        if (!active || released || generation != bindGeneration || bound !== item) return
                        if (watch.noteFrame()) {
                            persistHistory(completed = false)
                            onFirstFrame?.invoke(item, bindingAdapterPosition)
                        }
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        watch.noteError()
                        if (IwaraApi.httpStatus(error) == 451) {
                            NavigationDiagnostics.note(itemView.context, "播放错误 HTTP 451")
                            if (active && generation == bindGeneration && bound === item) {
                                cancelIdlePreload()
                                networkRetry.close()
                                showPlaybackRetry(restricted = true)
                            }
                            return
                        }
                        if (error.errorCode in 2000..2999) offerLowerQuality()
                        // 记进诊断：黑屏、播不出来这类反馈要靠它看出是解码、地址还是文件的问题。
                        val cause = error.cause
                        NavigationDiagnostics.note(
                            itemView.context,
                            UiText.text(R.string.ui_d21818aedf82, "播放错误：%1\$s", error.errorCodeName) +
                                (cause?.let { "（${it.javaClass.simpleName}: ${it.message?.take(120)}）" } ?: "") +
                                " 源=${item.streamUrl?.substringBefore(':')?.take(12) ?: "无"}"
                        )
                        if (active && generation == bindGeneration && bound === item) {
                            cancelIdlePreload()
                            refreshSourceAfterError(item, error.errorCodeName)
                        }
                    }

                    override fun onVideoSizeChanged(videoSize: androidx.media3.common.VideoSize) {
                        if (videoSize.width <= 0 || videoSize.height <= 0) return
                        val ratio = videoSize.pixelWidthHeightRatio.takeIf { it > 0f } ?: 1f
                        aspect = videoSize.width * ratio / videoSize.height
                        val wide = aspect > 1f
                        if (wide != landscape) {
                            landscape = wide
                            applyVideoInsets()
                        }
                    }

                    override fun onPlaybackStateChanged(playbackState: Int) {
                        if (released || generation != bindGeneration || bound !== item) return
                        if (playbackState == Player.STATE_READY) {
                            sourceRetry.visibility = View.GONE
                            networkRetry.close()
                        }
                        if (playbackState == Player.STATE_ENDED) networkHint.reset()
                        else networkHint.networkStable(playbackState == Player.STATE_READY)
                        if (playbackState == Player.STATE_BUFFERING) {
                            if (bufferingSince == 0L) bufferingSince = android.os.SystemClock.elapsedRealtime()
                            stableSince = 0L
                            if (active) {
                                cancelIdlePreload()
                                mediaCache.keepPreloads(setOfNotNull(item.streamUrl))
                            }
                        } else if (playbackState == Player.STATE_READY) {
                            bufferingSince = 0L
                            if (stableSince == 0L) stableSince = android.os.SystemClock.elapsedRealtime()
                        }
                        if (playbackState == Player.STATE_READY) watch.noteReady()
                        if (playbackState == Player.STATE_ENDED) watch.noteEnded()
                        if (playbackState == Player.STATE_READY && active) {
                            val pos = bindingAdapterPosition
                            if (pos != RecyclerView.NO_POSITION) scheduleIdlePreload(pos)
                        }
                        if (playbackState == Player.STATE_ENDED && active && bound?.id == item.id) {
                            persistHistory(completed = true)
                            // 播完不再单记一笔固定分：离开这条时按连续兴趣值统一记（播完有加成），
                            // 免得出现“播完 +0.7 反而比看满 45 秒 +0.8 低”。
                            if (prefs.autoNext && !guideVisible) {
                                val position = bindingAdapterPosition
                                if (position != RecyclerView.NO_POSITION) onEnded(position)
                            }
                        }
                    }
                })
            }
            player = p
            playbackMetrics = PlaybackMetrics.track(p)
            playerView.player = p
            danmaku.player = p
            danmaku.invalidate()
            loadDanmaku()

            val cachedSources = item.sources
            if (!cachedSources.isNullOrEmpty()) {
                prepareChosenSource(item, cachedSources, preservePosition = false)
                return
            }
            sourceRequest?.close()
            sourceRequest = api.resolveSources(item) { result ->
                itemView.post {
                    if (released || !playbackEnabled || !active || generation != bindGeneration || bound?.id != item.id || player !== p) return@post
                    sourceRequest = null
                    result.onSuccess { sources ->
                        item.sources = sources
                        prepareChosenSource(item, sources, preservePosition = false)
                    }.onFailure {
                        NavigationDiagnostics.note(itemView.context, UiText.text(R.string.ui_b2050c2b1837, "当前视频播放源解析失败：%1\$s", it.javaClass.simpleName))
                        retryWhenConnected(item, it)
                    }
                }
            }
        }

        private fun prepareChosenSource(item: VideoItem, sources: List<VideoSource>, preservePosition: Boolean) {
            val p = player ?: return
            val preferred = item.selectedQuality ?: prefs.defaultQuality
            val source = if (!item.streamUrl.isNullOrBlank()) {
                sources.firstOrNull { it.url == item.streamUrl } ?: api.chooseSource(sources, preferred)
            } else api.chooseSource(sources, preferred)
            source ?: run { showPlaybackRetry(); return }
            val oldPosition = if (preservePosition) p.currentPosition else item.resumePositionMs.coerceAtLeast(0L)
            val shouldPlay = active && item.resumePlayWhenReady
            if (fullscreenMode) {
                fullscreenDescription.text = item.description.ifBlank { item.title }
                loadFullscreenDescription()
            }
            item.streamUrl = source.url
            if (item.selectedQuality == null && preferred != "highest") item.selectedQuality = source.name
            quality.text = UiText.text(R.string.ui_647fef831b82, "画质\n") + (item.selectedQuality ?: if (preferred == "highest") UiText.text(R.string.ui_8672864e9041, "最高") else source.name)
            mediaCache.registerSources(item.id, sources)
            playbackMetrics?.intentionalChange()
            p.setMediaSource(mediaCache.createMediaSource(source.url))
            if (oldPosition > 0L) p.seekTo(oldPosition)
            p.prepare()
            p.volume = if (active) 1f else 0f
            if (guideVisible) resumeAfterGuide = shouldPlay
            p.playWhenReady = active && shouldPlay && !guideVisible
            if (active && shouldPlay && !guideVisible) p.play()
        }

        fun setActive(enabled: Boolean) {
            if (enabled) {
                if (released || !playbackEnabled) return
                if (active && player != null) return
                if (!active && player == null) resetWatchSignals()
                active = true
                loadFullscreenDescription()
                bound?.let { favoriteController?.refresh(it) }
                if (player == null) bound?.let { start(it) }
                else player?.apply {
                    volume = 1f
                    val shouldPlay = bound?.resumePlayWhenReady == true
                    if (guideVisible) { resumeAfterGuide = shouldPlay; pause() }
                    else { playWhenReady = shouldPlay; if (shouldPlay) play() else pause() }
                }
                startWatchdog()
            } else {
                if (!active && player == null) return
                if (active || watch.hasFrame) { recordWatchSignals(swipedAway = false); persistHistory(completed = false) }
                active = false
                setPausedControlsHidden(false)
                setControlsPinned(false)
                generation++
                pendingSingleTap?.let { tapHandler.removeCallbacks(it) }
                pendingSingleTap = null
                tapHandler.removeCallbacks(holdToSpeed)
                stopSpeedBoost()
                stopWatchdog()
                releasePlayerOnly()
            }
        }

        /**
         * 暂停但留住播放器和画面。这里把 [active] 置回 false，所以恢复时
         * [setActive] 会复用播放器并恢复用户的播放意图，不用重新起播。
         */
        fun suspend() {
            val p = player ?: return
            if (!active) return
            persistHistory(completed = false)
            active = false
            likeHold.cancel(); favoriteHold.cancel(); screenReactionHold.cancel()
            pendingSingleTap?.let { tapHandler.removeCallbacks(it) }
            pendingSingleTap = null
            tapHandler.removeCallbacks(holdToSpeed)
            stopSpeedBoost()
            stopWatchdog()
            networkRetry.close()
            sourceRequest?.close(); sourceRequest = null
            cancelQualityRequest()
            // An idle player with a cancelled source request cannot resume by play() alone.
            // Recreate it on return; prepared players retain their last rendered frame.
            if (p.playbackState == Player.STATE_IDLE) { releasePlayerOnly(); return }
            p.playWhenReady = false
            p.pause()
        }

        /** 没暂停也把播放控件放出来（关掉点击暂停后，点一下画面就是切这个）。 */
        private fun setControlsPinned(pinned: Boolean) {
            if (controlsPinned == pinned) return
            controlsPinned = pinned
            pauseSeekBar.controlsPinned = pinned
            pauseIndicator.controlsPinned = pinned
        }

        private fun setPausedControlsHidden(hidden: Boolean) {
            pausedControlsHidden = hidden
            pauseSeekBar.hidePausedControls = hidden
            pauseIndicator.hidePausedControls = hidden
        }

        fun applyDisplayPrefs() {
            // 设置里又把「点一下画面暂停播放」打开了：点出来的控件跟着收起。
            if (prefs.tapToPause) { setPausedControlsHidden(false); setControlsPinned(false) }
            pauseIndicator.indicatorEnabled = prefs.showPauseIndicator
            val seconds = prefs.skipSeconds.toString()
            skipBackLabel.text = seconds
            skipForwardLabel.text = seconds
        }

        /** 暂停控制行的前进 / 后退：夹在 0 和片长之间，片长未知时只保证不为负。 */
        private fun skipBy(deltaMs: Long) {
            val p = player ?: return
            if (deltaMs < 0L) watch.noteRewound()
            val duration = p.duration
            val target = (p.currentPosition + deltaMs).coerceAtLeast(0L)
            p.seekTo(if (duration > 0L) target.coerceAtMost(duration) else target)
        }

        /**
         * 画面在卡片里的摆法。PlayerView 是 fit 模式、内容居中，所以给它内边距
         * 就等于把画面限制在剩下的那块区域里。
         *
         * - 评论面板开着：上面留顶栏、下面留面板，画面缩进中间那块，面板不遮画面；
         * - 横屏视频：抬起卡片高度的 24%，画面中心落在约 38% 处——像哔哩哔哩那样偏上，
         *   而不是死在正中央，顺带也离底下的信息栏远一点；
         * - 竖屏视频：不动，铺满。
         */
        fun applyVideoInsets() {
            val height = itemView.height.takeIf { it > 0 } ?: itemView.resources.displayMetrics.heightPixels
            val panelOpen = bottomInset > 0 || topInset > 0 || rightInset > 0
            val right = if (pipMode) 0 else rightInset.coerceAtMost(itemView.width / 2)
            val top = if (panelOpen && !pipMode) topInset else 0
            val bottom = when {
                // 小窗：卡片只有两三百像素高，按整屏算出来的留白比窗口还大，画面会被挤没。
                pipMode -> 0
                // 全屏：画面铺满，横屏视频也不再上移——上移是为了给底下的信息栏让位，
                // 而全屏时那一栏根本不在。
                panelOpen -> bottomInset
                fullscreenMode -> 0
                landscape -> (height * LANDSCAPE_LIFT).toInt()
                else -> 0
            }
            // 留白不能把画面挤没：上下加起来至少给画面留卡片的 1/6。面板高度本来就能到
            // 七成屏，所以不能按“一半”硬砍——砍了画面会被居中回面板底下，反而被遮住。
            val cappedTop = top.coerceAtMost(height / 4)
            val cappedBottom = bottom.coerceAtMost((height - cappedTop - height / 6).coerceAtLeast(0))
            // Page controls live above the card, independently of PlayerView padding.
            val chromeBottom = if (pipMode) 0 else if (fullscreenMode) (72 * itemView.resources.displayMetrics.density).toInt() else
                overlayTopInset.takeIf { it > 0 } ?: (72 * itemView.resources.displayMetrics.density).toInt()
            val density = itemView.resources.displayMetrics.density
            val hintParams = networkHint.layoutParams as android.widget.FrameLayout.LayoutParams
            val margin = maxOf(cappedBottom + (16*density).toInt(),
                if (fullscreenMode) (72*density).toInt() else maxOf((height*.25f).toInt(), (120*density).toInt()))
            // Equal margins keep the hint centered on the entire playback surface.
            val horizontalMargin = (12*density).toInt()
            if (hintParams.bottomMargin != margin || hintParams.leftMargin != horizontalMargin || hintParams.rightMargin != horizontalMargin) {
                hintParams.bottomMargin = margin
                hintParams.leftMargin = horizontalMargin
                hintParams.rightMargin = horizontalMargin
                networkHint.layoutParams = hintParams
            }
            networkHint.maxWidth = ((itemView.width.takeIf { it > 0 } ?: itemView.resources.displayMetrics.widthPixels) - 2*horizontalMargin).coerceAtLeast(1)
            val hintInset = if (networkHint.visibility == View.VISIBLE) margin + networkHint.height + (8*density).toInt() else 0
            danmaku.setPadding(0, maxOf(cappedTop, chromeBottom).coerceAtMost(height), right, maxOf(cappedBottom, hintInset))
            if (playerView.paddingBottom != cappedBottom || playerView.paddingTop != cappedTop || playerView.paddingRight != right) {
                playerView.setPadding(0, cappedTop, right, cappedBottom)
            }
        }

        /** 继续播这张卡片（退出全屏时用）；卡片没在播放状态就不动。 */
        fun resumePlayback() {
            val p = player ?: return
            if (!active || p.playbackState == Player.STATE_IDLE || p.playbackState == Player.STATE_ENDED) return
            p.playWhenReady = true
            p.play()
        }

        fun videoAspect(): Float? = aspect.takeIf { it > 0f }

        fun needsPlaybackBandwidth(): Boolean {
            val p = player ?: return true
            return p.playbackState != Player.STATE_READY ||
                (p.bufferedPercentage < 95 && p.bufferedPosition - p.currentPosition < 4_000L)
        }

        fun readyForIdlePreload(): Boolean {
            val p = player ?: return false
            return active && p.isPlaying && p.playbackState == Player.STATE_READY && stableSince > 0 &&
                android.os.SystemClock.elapsedRealtime() - stableSince >= 6000 &&
                (p.bufferedPosition - p.currentPosition > 15_000 || p.bufferedPercentage >= 95)
        }

        fun hasPreloadHeadroom(progress: MediaPreloadCache.Progress, measuredRate: Long): Boolean {
            val p = player ?: return false
            if (progress.fraction >= 1.0) return measuredRate > 256 * 1024L
            val rate = if (progress.bytesPerSecond > 0) minOf(progress.bytesPerSecond, measuredRate) else measuredRate
            return PreloadPolicy.enoughBandwidth(rate, progress.total, p.duration, p.bufferedPosition - p.currentPosition)
        }

        fun context(): android.content.Context = itemView.context

        fun rebindFollowButton() {
            bound?.let { itemView.findViewById<AuthorFollowButton>(R.id.authorFollow).bind(it, this@VideoAdapter) }
        }

        fun refreshFollowButton(result: AuthorActivity.FollowResult? = null) {
            val item = bound ?: return
            if (result != null && !matchesAuthor(item, result)) return
            itemView.findViewById<AuthorFollowButton>(R.id.authorFollow)?.render(item.authorFollowing)
        }

        fun refreshIfBound(videoId: String) {
            val item = bound ?: return
            if (item.id != videoId) return
            item.authorFollowing = api.knownFollowing(item.authorId) ?: item.authorFollowing
            fullscreenDescription.text = item.description.ifBlank { item.title }
            updateLikeUi(item)
            refreshFollowButton()
        }

        fun cancelSurfaceGesture() {
            screenReactionHold.cancel(); likeHold.cancel(); favoriteHold.cancel()
            touchMoved = true
            pendingSingleTap?.let { tapHandler.removeCallbacks(it) }; pendingSingleTap = null; lastTap = 0L
            if (seeking) finishSeek()
            stopSpeedBoost()
            itemView.parent?.requestDisallowInterceptTouchEvent(false)
        }

        private fun stopSpeedBoost() {
            screenReactionHold.cancel()
            tapHandler.removeCallbacks(holdToSpeed)
            speedBoosting = false
            speedIndicator.visibility = View.GONE
            player?.setPlaybackSpeed(1f)
        }

        private val watchdog = object : Runnable {
            override fun run() {
                val p = player
                if (!active || p == null) return
                loadDanmaku()
                val position = p.currentPosition
                if (p.isPlaying && stableSince > 0 && android.os.SystemClock.elapsedRealtime() - stableSince >= 15_000L) {
                    recoveryAttempts = 0
                }
                pauseSeekBar.cachedFraction = mediaCache.progress(bound?.streamUrl).fraction
                if (p.playWhenReady && bufferingSince > 0 && android.os.SystemClock.elapsedRealtime() - bufferingSince > 5000) {
                    offerLowerQuality()
                }
                val shouldAdvance = p.isPlaying && !seeking
                if (shouldAdvance && lastWatchdogPosition >= 0 && position <= lastWatchdogPosition + 120L) stalledChecks++
                else stalledChecks = 0
                if (stalledChecks >= 2) {
                    recoverStalledPlayback(position)
                    stalledChecks = 0
                }
                lastWatchdogPosition = position
                watchdogHandler.postDelayed(this, 3000L)
            }
        }

        private fun startWatchdog() {
            watchdogHandler.removeCallbacks(watchdog)
            lastWatchdogPosition = -1L
            stalledChecks = 0
            watchdogHandler.postDelayed(watchdog, 3000L)
        }

        private fun stopWatchdog() {
            watchdogHandler.removeCallbacks(watchdog)
            lastWatchdogPosition = -1L
            stalledChecks = 0
        }

        private fun recoverStalledPlayback(position: Long) {
            val item = bound ?: return
            val sources = item.sources ?: return
            val p = player ?: return
            val source = sources.firstOrNull { it.url == item.streamUrl }
                ?: api.chooseSource(sources, item.selectedQuality ?: prefs.defaultQuality)
                ?: return
            p.stop()
            p.clearMediaItems()
            mediaCache.registerSources(item.id, sources)
            playbackMetrics?.intentionalChange()
            p.setMediaSource(mediaCache.createMediaSource(source.url))
            p.prepare()
            if (position > 0L) p.seekTo(position)
            p.volume = 1f
            p.playWhenReady = true
            p.play()
            Toast.makeText(itemView.context, UiText.text(R.string.ui_3113d7edb2c2, "播放器已自动恢复"), Toast.LENGTH_SHORT).show()
        }

        /**
         * 播放出错就重新解析播放地址再来一次。
         *
         * Iwara 的 fileUrl 带 expires，开着 App 放久了地址会过期，播放器报错后停在 IDLE，
         * 卡片就一直黑屏——滑到下一条却能放，因为那条的地址是刚解析的。之前没有错误监听，
         * 这种黑屏永远不会自己恢复。
         */
        private fun refreshSourceAfterError(item: VideoItem, reason: String) {
            val p = player ?: return
            networkRetry.close()
            val position = (if (p.mediaItemCount == 0) item.resumePositionMs else p.currentPosition).coerceAtLeast(0L)
            item.resumePositionMs = position
            if (recoveryAttempts >= MAX_ERROR_RECOVERIES) {
                showPlaybackRetry()
                return
            }
            recoveryAttempts += 1
            showPlaybackRetry(loading = true)
            val bindGeneration = generation
            val scheme = item.streamUrl?.substringBefore(':').orEmpty().lowercase()
            if (scheme == "content" || scheme == "file") {
                // 本地文件放不出来不该悄悄转成在线播放——用户会以为“下载没用、还得等很久”。
                Toast.makeText(itemView.context, UiText.text(R.string.ui_84ac591b1fd2, "本地文件播放失败（%1\$s），改为在线播放", reason), Toast.LENGTH_LONG).show()
            }
            item.sources = null
            item.streamUrl = null
            sourceRequest?.close()
            sourceRequest = api.resolveSources(item) { result ->
                itemView.post {
                    if (released || !active || generation != bindGeneration || bound?.id != item.id || player !== p) return@post
                    sourceRequest = null
                    result.onSuccess { sources ->
                        item.sources = sources
                        item.resumePositionMs = position
                        prepareChosenSource(item, sources, preservePosition = false)
                    }.onFailure {
                        NavigationDiagnostics.note(itemView.context, UiText.text(R.string.ui_951aa19692a1, "当前视频播放源刷新失败：%1\$s", it.javaClass.simpleName))
                        retryWhenConnected(item, it)
                    }
                }
            }
        }

        private fun retryWhenConnected(item: VideoItem, error: Throwable) {
            val issue = PlaybackProblem.classify(error, item.isPrivate)
            if (issue == PlaybackProblem.RESTRICTED) {
                networkRetry.close()
                showPlaybackRetry(restricted = true)
                return
            }
            showPlaybackRetry()
            sourceRetry.text = issue.card()
            sourceRetry.contentDescription = sourceRetry.text
            if (!issue.retryable) {
                sourceRetry.isEnabled = false
                return
            }
            if (!item.resumePlayWhenReady) return
            val token = generation
            networkRetry.await(itemView.context, error) {
                if (!active || released || !playbackEnabled || token != generation || bound !== item ||
                    !item.resumePlayWhenReady || sourceRequest != null) return@await
                recoveryAttempts = 0
                refreshSourceAfterError(item, "network restored")
            }
        }

        private fun showPlaybackRetry(loading: Boolean = false, restricted: Boolean = false) {
            sourceRetry.text = when {
                restricted -> IwaraApi.restrictedMessage()
                loading -> UiText.text(R.string.ui_90e28b54e030, "正在重新连接…")
                else -> UiText.text(R.string.ui_96eee7baae2d, "播放失败 · 点击重试")
            }
            sourceRetry.contentDescription = sourceRetry.text
            sourceRetry.isEnabled = !loading
            sourceRetry.visibility = View.VISIBLE
        }

        private fun persistHistory(completed: Boolean) {
            val item = bound ?: return
            val p = player ?: return
            // A source may still be resolving: an empty player reports zero, not the
            // saved resume point. Backgrounding must not overwrite that saved point.
            val position = (if (p.mediaItemCount == 0) item.resumePositionMs else p.currentPosition).coerceAtLeast(0L)
            val duration = p.duration.coerceAtLeast(0L)
            // 已经放完的视频记 0，不记片尾：否则划回来时从片尾起播，立刻又 ENDED、
            // 又自动跳下一条，看上去就是“划不回去”。
            val ended = completed || p.playbackState == Player.STATE_ENDED
            item.resumePositionMs = if (ended) 0L else position
            val completedByProgress = duration > 0 && position >= (duration * 0.9).toLong()
            if (watch.hasFrame) history.recordWatchAsync(item, position, duration, completed || completedByProgress)
        }

        fun savePlaybackPosition() = persistHistory(completed = false)
        fun restorePosition(position: Long) { player?.seekTo(position) }

        /**
         * [onAccepted] 在请求真正发出去时调用一次——登录检查和防抖都通过了才算数，
         * 所以不会出现“动画播完却弹出登录框”。
         */
        private fun toggleRemoteLike(item: VideoItem, desired: Boolean, onSuccess: (() -> Unit)? = null, onAccepted: (() -> Unit)? = null) {
            if (likeBusy) return
            if (!api.isLoggedIn()) { onNeedLogin(); return }
            likeBusy = true
            val likeSnapshot = likeStates.snapshot()
            val resultingCount = (item.likes + if (item.liked == desired) 0 else if (desired) 1 else -1).coerceAtLeast(0)
            val requestGeneration = generation
            if (desired) onAccepted?.invoke()
            api.likeVideo(item.id, desired) { result ->
                itemView.post {
                    if (generation == requestGeneration) likeBusy = false
                    result.onSuccess {
                        if (!likeStates.isCurrent(likeSnapshot)) return@onSuccess
                        likeStates.confirm(likeSnapshot, item.id, desired, resultingCount)
                        item.likes = resultingCount
                        item.liked = desired
                        likeStates.apply(item)
                        if (item.liked != desired) return@onSuccess
                        // 点赞等同于已看：下次生成推荐时要能被“排除已看视频”过滤掉。
                        if (desired) {
                            history.recordInteractionAsync(item, "like", 2.0)
                            history.markSeenAsync(item.id)
                            noteReaction(item, liked = true)
                            onSignal?.invoke(item, "like")
                        } else {
                            // 取消点赞：比“没点过”还差一点。
                            history.recordInteractionAsync(item, "unlike", -1.2)
                            onSignal?.invoke(item, "unlike")
                        }
                        if (bound?.id == item.id) updateLikeUi(item)
                        onSuccess?.invoke()
                    }.onFailure {
                        Toast.makeText(itemView.context, it.message ?: UiText.text(R.string.ui_553c9535d247, "点赞同步失败"), Toast.LENGTH_SHORT).show()
                        if (it.message?.contains("登录") == true || it.message?.contains("401") == true) onNeedLogin() // ui-literal: API error detection
                    }
                }
            }
        }

        fun refreshLikeState(videoId: String? = null) { bound?.takeIf { videoId == null || it.id == videoId }?.let { updateLikeUi(it) } }

        private fun updateLikeUi(item: VideoItem) {
            likeStates.apply(item)
            like.contentDescription = if (item.liked) UiText.text(R.string.ui_3ab399c75fa6, "取消点赞") else UiText.text(R.string.ui_aced5d7f9fc9, "点赞")
            favorite.contentDescription = if (item.localFavorite) UiText.text(R.string.ui_b5ebf982e47c, "取消收藏，长按管理收藏夹") else UiText.text(R.string.ui_d133179bf3d4, "收藏，长按选择收藏夹")
            like.setIcon(
                if (item.liked) R.drawable.ic_heart_rounded else R.drawable.ic_heart_rounded_outline,
                if (item.liked) 0xFFFF365D.toInt() else 0xFFFFFFFF.toInt()
            )
            favorite.setIcon(
                if (item.localFavorite) R.drawable.ic_star_rounded else R.drawable.ic_star_rounded_outline,
                if (item.localFavorite) 0xFFFFD54F.toInt() else 0xFFFFFFFF.toInt()
            )
            likeCount.text = formatCount(item.likes)
            fullscreenLikeCount.text = "${if (item.liked) "♥" else "♡"} ${formatCount(item.likes)}"
            fullscreenLikeCount.contentDescription = UiText.text(R.string.ui_4b3520b0447d, "%1\$s 个赞", item.likes)
        }

        /** ImageView 不回传当前是哪个图标，记在 tag 上，点没点赞一读就知道。 */
        private fun ImageView.setIcon(iconRes: Int, tint: Int) {
            if (getTag(R.id.reaction_icon) != iconRes) {
                setImageResource(iconRes)
                setTag(R.id.reaction_icon, iconRes)
            }
            if (imageTintList?.defaultColor != tint) imageTintList = ColorStateList.valueOf(tint)
        }

        private fun showQualityChooser(item: VideoItem, forDownload: Boolean) {
            if (released || !active || !playbackEnabled || bound?.id != item.id) return
            val cached = item.sources
            if (!cached.isNullOrEmpty() && !item.refreshSourcesForSelection) { openSourceDialog(item, cached, forDownload); return }
            val bindGeneration = generation
            val requestPlayer = player
            Toast.makeText(itemView.context, UiText.text(R.string.ui_e013be1bb433, "正在读取清晰度…"), Toast.LENGTH_SHORT).show()
            cancelQualityRequest()
            val requestGeneration = choiceGeneration
            choiceRequest = api.resolveSources(item) { result ->
                itemView.post {
                    if (released || !active || !playbackEnabled || generation != bindGeneration ||
                        choiceGeneration != requestGeneration || player !== requestPlayer || bound?.id != item.id) return@post
                    choiceRequest = null
                    result.onSuccess { sources ->
                        item.sources = sources; item.refreshSourcesForSelection = false
                        openSourceDialog(item, sources, forDownload)
                    }
                        .onFailure { Toast.makeText(itemView.context, UiText.text(R.string.ui_ac784d381e7d, "清晰度获取失败：%1\$s", it.message), Toast.LENGTH_SHORT).show() }
                }
            }
        }

        private fun cancelQualityRequest() {
            // Network cancellation cannot retract a reply already queued on the UI thread.
            // Invalidate it even if this exact player is resumed before that reply runs.
            choiceGeneration++
            choiceRequest?.close(); choiceRequest = null
        }

        private fun openSourceDialog(item: VideoItem, sources: List<VideoSource>, forDownload: Boolean) {
            val labels = sources.map { if (it.score >= 10000) UiText.text(R.string.ui_1ef1b48ad4b5, "%1\$s（原画）", it.name) else it.name }.toTypedArray()
            val title = if (forDownload) UiText.text(R.string.ui_6f401794a1d7, "选择下载清晰度") else UiText.text(R.string.ui_dda659a8833d, "播放清晰度")
            val selected = if (forDownload) -1 else sources.indexOfFirst { it.url == item.streamUrl }
            showOptions(itemView.context, title, labels.toList(), selected) { which ->
                val source = sources[which]
                if (forDownload) onDownload(item, source)
                else {
                    item.selectedQuality = source.name
                    item.streamUrl = source.url
                    quality.text = UiText.text(R.string.ui_0e1922d93995, "画质\n%1\$s", source.name)
                    prepareChosenSource(item, sources, preservePosition = true)
                }
            }
        }

        private fun loadFullscreenDescription() {
            val item = bound ?: return
            if (!active || !fullscreenMode || pipMode || requestedFullscreenDescription || item.description.isNotBlank() || item.sources.isNullOrEmpty()) return
            requestedFullscreenDescription = true
            api.getVideo(item.id) { result -> itemView.post {
                if (bound !== item || released) return@post
                result.onSuccess { detail ->
                    item.description = detail.description
                    fullscreenDescription.text = item.description.ifBlank { item.title }
                }.onFailure { requestedFullscreenDescription = false }
            } }
        }

        private var compactTransport = false

        private fun setCompactTransport(compact: Boolean) {
            if (compactTransport == compact) return
            compactTransport = compact
            val density = itemView.resources.displayMetrics.density
            fun dp(value: Int) = (value * density + 0.5f).toInt()
            val buttonSize = pausePip.layoutParams.width
            fun square(view: View, size: Int) {
                view.layoutParams = view.layoutParams.apply { width = size; height = size }
            }
            for (skip in listOf(skipBack, skipForward)) {
                square(skip, if (compact) buttonSize else dp(44))
                square((skip as ViewGroup).getChildAt(0), dp(if (compact) 28 else 34))
            }
            square(pauseIndicator, if (compact) buttonSize else dp(40))
            val params = pauseIndicator.layoutParams as ViewGroup.MarginLayoutParams
            params.marginStart = if (compact) 0 else dp(6)
            params.marginEnd = params.marginStart
            pauseIndicator.layoutParams = params
            val row = itemView.findViewById<View>(R.id.pauseControls)
            val pad = dp(if (compact) 3 else 4)
            row.setPaddingRelative(dp(6), pad, dp(6), pad)
        }

        fun setChromeVisible(visible: Boolean) {
            setCompactTransport(fullscreenMode && !pipMode)
            loadFullscreenDescription()
            infoPanel.visibility = if (visible) View.VISIBLE else View.GONE
            actionPanel.visibility = if (visible) View.VISIBLE else View.GONE
            // 时间牌在普通模式下要让开底下的信息栏；全屏没有那一栏，就往下挪到贴近底边。
            (seekPreview.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
                val dp = itemView.resources.displayMetrics.density
                val wanted = ((if (fullscreenMode) SEEK_PREVIEW_BOTTOM_FULLSCREEN_DP else SEEK_PREVIEW_BOTTOM_DP) * dp).toInt()
                if (lp.bottomMargin != wanted) {
                    lp.bottomMargin = wanted
                    seekPreview.layoutParams = lp
                }
            }
            // 进度条那一套要知道现在是普通、全屏还是小窗：小窗里它整个不出现，
            // 全屏里它反而是唯一的控制入口。
            itemView.setTag(R.id.chrome_mode, when {
                pipMode -> PauseSeekBar.MODE_PIP
                fullscreenMode -> PauseSeekBar.MODE_FULLSCREEN
                else -> PauseSeekBar.MODE_NORMAL
            })
            pauseSeekBar.refreshControls()
        }

        fun isPlaying(): Boolean = active && player?.isPlaying == true

        fun release() {
            itemView.findViewById<AuthorFollowButton>(R.id.authorFollow).unbind()
            if (active || watch.hasFrame) recordWatchSignals(swipedAway = false)
            persistHistory(completed = false)
            active = false
            tapHandler.removeCallbacks(holdToSpeed)
            stopSpeedBoost()
            stopWatchdog()
            generation++
            bound = null
            pendingSingleTap?.let { tapHandler.removeCallbacks(it) }
            pendingSingleTap = null
            // 卡片被回收去放别的视频了，上一条的点赞动画不能跟着漂过去。
            reactionBurst.cancelBurst()
            likeHold.cancel(); favoriteHold.cancel(); screenReactionHold.cancel()
            commentHold.cancel()
            fullscreenCommentHold.cancel()
            danmaku.clear(); danmakuLoaded = false; danmakuAttemptAt = -15000L
            networkHint.reset()
            applyVideoInsets()
            releasePlayerOnly()
        }

        private fun releasePlayerOnly() {
            networkRetry.close()
            sourceRequest?.close(); sourceRequest = null
            cancelQualityRequest()
            sourceRetry.visibility = View.GONE
            playbackMetrics?.close(); playbackMetrics = null
            speedBoosting = false
            seeking = false
            speedIndicator.visibility = View.GONE
            seekPreview.visibility = View.GONE
            playerView.player = null
            danmaku.player = null
            likeHold.cancel(); favoriteHold.cancel(); screenReactionHold.cancel()
            bufferingSince = 0L; stableSince = 0L
            player?.let { p ->
                p.setPlaybackSpeed(1f)
                p.playWhenReady = false
                p.volume = 0f
                p.stop()
                p.release()
            }
            player = null
            pauseSeekBar.refreshControls()
        }

        private fun displayQuality(item: VideoItem): String {
            val value = item.selectedQuality ?: when (prefs.defaultQuality) { "highest" -> UiText.text(R.string.ui_8672864e9041, "最高"); else -> prefs.defaultQuality }
            return UiText.text(R.string.ui_0e1922d93995, "画质\n%1\$s", value)
        }

        private fun formatCount(value: Int): String = when {
            value >= 10_000 -> "%.1fw".format(value / 10_000.0)
            value >= 1_000 -> "%.1fk".format(value / 1_000.0)
            else -> value.toString()
        }
    }

    /**
     * 作者页关注/取关后同步到视频流：更新同一作者的所有条目，并刷新正在显示的关注按钮。
     */
    fun applyFollowState(result: AuthorActivity.FollowResult) {
        items.forEach { item -> if (matchesAuthor(item, result)) item.authorFollowing = result.following }
        holders.forEach { it.refreshFollowButton(result) }
    }

    private fun matchesAuthor(item: VideoItem, result: AuthorActivity.FollowResult): Boolean =
        if (result.authorId.isNotBlank() && item.authorId.isNotBlank()) item.authorId == result.authorId
        else result.username.isNotBlank() && item.authorUsername.equals(result.username, ignoreCase = true)

    /** 预缓存要判断网络状况，取任意一张已绑定卡片的 Context 就够。 */
    private val itemContext: android.content.Context?
        get() = holders.firstOrNull()?.context()

    /**
     * 竖滑流的缓冲策略：默认 50 秒的预读在划走时几乎全部作废，也会和当前播放抢带宽。
     * 25 秒的余量足够扛住网络抖动，浪费和峰值带宽都少一半；画质不受影响，
     * 码率由视频源本身决定。起播缓冲调小，弱网首帧更快。
     */
    private fun feedLoadControl(): DefaultLoadControl = DefaultLoadControl.Builder()
        .setBufferDurationsMs(MIN_BUFFER_MS, MAX_BUFFER_MS, BUFFER_FOR_PLAYBACK_MS, BUFFER_AFTER_REBUFFER_MS)
        .build()

    companion object {
        /** 横屏视频往上抬的比例（占卡片高度）。 */
        const val LANDSCAPE_LIFT = 0.24f
        /** 同一条视频最多自动刷新几次播放地址，避免真的放不了时无限重试。 */
        const val MAX_ERROR_RECOVERIES = 2
        /** 观看兴趣值、快速划走判定、连续划走惩罚都搬到了 [WatchInteractionTracker]。 */
        /** 横向滑动调进度：位移比例的指数，越大越偏向“小幅=微调”。 */
        const val SEEK_CURVE = 1.8
        /** 一次滑动最多能调这么多（毫秒）；片长比它短时以片长为准。 */
        const val MAX_SEEK_RANGE_MS = 5 * 60 * 1000L
        /** 拖动中位置变化不到这么多就不重新定位，免得每个触摸事件都让播放器忙一次。 */
        const val SEEK_STEP_MS = 250L
        /** 时间牌离底边多远（dp）：普通模式要让开信息栏，全屏没有那一栏就贴得低一些。 */
        const val SEEK_PREVIEW_BOTTOM_DP = 150f
        const val SEEK_PREVIEW_BOTTOM_FULLSCREEN_DP = 56f

        /**
         * 按住画面左右滑动时该跳到哪一毫秒。
         *
         * 位移占屏宽的比例先取 [SEEK_CURVE] 次方再乘可调范围：手指挪一点是几秒的微调，
         * 划得越远跨度越大，划满一屏就是整个可调范围。可调范围取片长和
         * [MAX_SEEK_RANGE_MS] 里小的那个，结果夹在 0 和片长之间。
         */
        fun seekTargetFor(fromMs: Long, dx: Float, width: Int, durationMs: Long): Long {
            if (width <= 0 || durationMs <= 0L) return fromMs.coerceAtLeast(0L)
            val fraction = (dx / width).coerceIn(-1f, 1f)
            val curved = Math.signum(fraction) * Math.pow(abs(fraction).toDouble(), SEEK_CURVE).toFloat()
            val range = durationMs.coerceAtMost(MAX_SEEK_RANGE_MS)
            return (fromMs + (curved * range).toLong()).coerceIn(0L, durationMs)
        }
        const val MIN_BUFFER_MS = 12_000
        const val MAX_BUFFER_MS = 25_000
        const val BUFFER_FOR_PLAYBACK_MS = 1_200
        const val BUFFER_AFTER_REBUFFER_MS = 2_500

        private val registryLock = Any()
        private var owner: WeakReference<VideoAdapter>? = null

        private fun claimPlaybackOwnership(adapter: VideoAdapter) = synchronized(registryLock) {
            val previous = owner?.get()
            if (previous !== null && previous !== adapter) previous.pauseAll()
            owner = WeakReference(adapter)
        }

        private fun unregister(adapter: VideoAdapter) = synchronized(registryLock) {
            if (owner?.get() === adapter) owner = null
        }
    }
}
