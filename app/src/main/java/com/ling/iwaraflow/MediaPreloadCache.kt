package com.ling.iwaraflow

import android.content.Context
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import java.io.File
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicInteger

/**
 * Process-wide Media3 cache facade.
 *
 * SimpleCache cannot be opened twice for the same directory. MainActivity and AuthorActivity can
 * coexist on the back stack, so all facades share one cache instance and one prefetch executor.
 *
 * Opening the 256 MB LRU index and its database used to run inside Activity.onCreate. It is now
 * built on a background thread while the first feed request is already in flight; callers join
 * only when a video really needs a media source.
 */
@androidx.annotation.OptIn(UnstableApi::class)
class MediaPreloadCache(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = AppPrefs(appContext)
    private val budget = PreloadBudget(appContext)
    private class BudgetReached : java.io.IOException()
    private val pending: Future<SharedState> = warmUp(appContext)
    @Volatile private var closed = false
    @Volatile private var desiredUrls: Set<String>? = null
    private val ownerId = ownerIds.incrementAndGet()
    data class Progress(val total: Long = -1, val cached: Long = 0, val bytesPerSecond: Long = 0) {
        val fraction: Double get() = if (total > 0) (cached.toDouble() / total).coerceIn(0.0, 1.0) else 0.0
    }
    private class Job {
        @Volatile var writer: CacheWriter? = null
        @Volatile var cancelled = false
        @Volatile var progress = Progress()
        @Volatile var primary = true
        @Volatile var retryAt = Long.MAX_VALUE
        var retryDelayMs = 2_000L
    }
    private val jobs = java.util.concurrent.ConcurrentHashMap<String, Job>()

    fun registerSources(videoId: String, sources: List<VideoSource>) = MediaCacheIdentity.register(videoId, sources)

    fun progress(url: String?): Progress = if (url == null) Progress() else jobs[url]?.progress
        ?: if (pending.isDone) storedProgress(url) else Progress()

    /** Read persisted contiguous bytes, including after the downloading facade/process is gone.
     * Call only from a worker; cache initialization is bounded so startup can fall back. */
    internal fun storedProgress(url: String): Progress = runCatching {
        val state = pending.get(1200, java.util.concurrent.TimeUnit.MILLISECONDS)
        val key = MediaCacheIdentity.key(url)
        val length = androidx.media3.datasource.cache.ContentMetadata.getContentLength(state.cache.getContentMetadata(key))
        val cached = state.cache.getCachedLength(key, 0, if (length > 0) length else Long.MAX_VALUE).coerceAtLeast(0)
        Progress(length, cached)
    }.getOrDefault(Progress())

    /** At most current + one lookahead transfer. A new owner cancels obsolete requests. */
    @Synchronized fun keepPreloads(urls: Set<String>) {
        desiredUrls = urls.toSet()
        if (pending.isDone) runCatching {
            if (urls.isEmpty()) shared.evictor.owners.remove(ownerId) else shared.evictor.owners[ownerId] = urls.mapTo(hashSetOf(), MediaCacheIdentity::key)
        }
        jobs.keys.filter { it !in urls }.forEach { url ->
            jobs.remove(url)?.let { it.cancelled = true; it.writer?.cancel() }
        }
    }

    fun prefetchFull(url: String, primary: Boolean = true) {
        if (MediaCacheIdentity.isCacheOnly(url)) return
        if (closed || !url.startsWith("https://")) return
        val previous = jobs[url]
        if (previous != null) {
            previous.primary = primary
            if (android.os.SystemClock.elapsedRealtime() < previous.retryAt) return
        }
        val job = Job().apply {
            this.primary = primary
            if (previous != null) {
                progress = previous.progress
                retryDelayMs = (previous.retryDelayMs * 2).coerceAtMost(30_000L)
            }
        }
        if (previous == null) {
            if (jobs.putIfAbsent(url, job) != null) return
        } else if (!jobs.replace(url, previous, job)) return
        initExecutor.execute prepare@{
        if (closed || job.cancelled || desiredUrls?.contains(url) == false) { jobs.remove(url, job); return@prepare }
        val state = runCatching { shared }.getOrElse { jobs.remove(url, job); return@prepare }
        if (!state.space.canWrite() || (NetworkProfile.isMetered(appContext) && !budget.allowed())) {
            jobs.remove(url, job)
            return@prepare
        }
        state.evictor.owners.compute(ownerId) { _, keys -> keys.orEmpty() + MediaCacheIdentity.key(url) }
        state.executor.execute {
            var sampleAt = android.os.SystemClock.elapsedRealtime()
            var sampleBytes = 0L
            var measuredRate = 0L
            var throttleBytes = 0L
            val throttleStart = sampleAt
            try {
                val writer = CacheWriter(state.preloadCacheFactory.createDataSourceForDownloading(), DataSpec.Builder().setUri(url).build(), null) { length, cached, added ->
                    val metered = NetworkProfile.isMetered(appContext)
                    if (metered && added > 0) budget.record(added)
                    val now = android.os.SystemClock.elapsedRealtime()
                    sampleBytes += added
                    if (now - sampleAt >= 1000) {
                        measuredRate = sampleBytes * 1000 / (now - sampleAt)
                        sampleBytes = 0; sampleAt = now
                    }
                    val contiguous = if (length > 0) state.cache.getCachedLength(MediaCacheIdentity.key(url), 0, length).coerceAtLeast(0) else cached
                    job.progress = Progress(length, contiguous, measuredRate)
                    if (cached >= prefs.cacheBudgetMb.toLong() * 1024 * 1024 ||
                        (metered && !budget.allowed())) throw BudgetReached()
                    if (job.cancelled || closed || !state.space.canWrite(added)) throw java.io.InterruptedIOException()
                    if (!job.primary && added > 0) {
                        // Leave most bandwidth to the currently prioritized video.
                        throttleBytes += added
                        val primaryRate = jobs.values.filter { it !== job }.maxOfOrNull { it.progress.bytesPerSecond } ?: 0
                        val limit = (primaryRate / 4).coerceIn(128 * 1024L, 2 * 1024 * 1024L)
                        var aheadMs = throttleBytes * 1000 / limit - (now - throttleStart)
                        while (aheadMs > 0 && !job.primary) {
                            if (job.cancelled || closed || !state.space.canWrite()) throw java.io.InterruptedIOException()
                            Thread.sleep(aheadMs.coerceAtMost(200))
                            aheadMs = throttleBytes * 1000 / limit - (android.os.SystemClock.elapsedRealtime() - throttleStart)
                        }
                    }
                }
                job.writer = writer
                if (!job.cancelled && !closed) {
                    writer.cache()
                    // The final fragment is committed on close, after the last progress callback.
                    val length = androidx.media3.datasource.cache.ContentMetadata.getContentLength(state.cache.getContentMetadata(MediaCacheIdentity.key(url)))
                        .takeIf { it > 0 } ?: job.progress.total
                    if (length > 0) job.progress = job.progress.copy(total = length,
                        cached = state.cache.getCachedLength(MediaCacheIdentity.key(url), 0, length).coerceAtLeast(0))
                }
            } catch (_: BudgetReached) {
                // Retain the stopped job until the video changes; do not retry every second.
            } catch (_: Exception) {
                // The idle timer runs every second. Keep partial data and back off until
                // this transfer succeeds or the user leaves the video.
                if (!closed && !job.cancelled) job.retryAt = android.os.SystemClock.elapsedRealtime() + job.retryDelayMs
            } finally {
                // Cancellation/budget stops also commit the last partial fragment on close.
                // Report those persisted bytes instead of the previous progress callback.
                val stored = storedProgress(url)
                if (stored.total > 0 || stored.cached > 0) job.progress = stored.copy(bytesPerSecond = measuredRate)
                job.writer = null; budget.flush()
            }
        }
        }
    }

    private val shared: SharedState
        get() = try {
            pending.get()
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        }

    /** 本地文件（content:// / file://）不走缓存和 HTTP 数据源，直接读。 */
    private val localFactory by lazy { DefaultMediaSourceFactory(appContext) }
    private val uncachedFactory by lazy { DefaultMediaSourceFactory(DefaultHttpDataSource.Factory()
        .setUserAgent("IwaraFlow/Android")
        .setDefaultRequestProperties(mapOf("Referer" to "https://www.iwara.tv/"))
        .setTransferListener(PlaybackMetrics.transfer(androidx.media3.exoplayer.upstream.DefaultBandwidthMeter.getSingletonInstance(appContext)))) }
    // The factory is opened by the playback loader, so cold cache initialization never blocks
    // Activity creation and can never turn an expired link into an uncached HTTP request.
    private val cacheOnlyMediaSourceFactory by lazy { DefaultMediaSourceFactory(androidx.media3.datasource.DataSource.Factory {
        shared.cacheOnlyFactory.createDataSource()
    }) }
    fun applyBudget() {
        initExecutor.execute {
            runCatching { shared }.getOrNull()?.let {
                it.evictor.resize(it.cache, prefs.cacheBudgetMb.toLong() * 1024 * 1024)
            }
        }
    }
    fun cacheBytes(): Long = if (pending.isDone) runCatching { shared.cache.cacheSpace }.getOrDefault(0L) else 0L
    fun clearIdleCache() {
        // Initialization and deletion are ordered; a click during startup must not be lost.
        initExecutor.execute {
            val state = runCatching { shared }.getOrNull() ?: return@execute
            synchronized(state.cache) {
                val protected = state.evictor.owners.values.flatMap { it }.toSet()
                state.cache.keys.filterNot { it in protected }.forEach { runCatching { state.cache.removeResource(it) } }
            }
        }
    }
    fun measuredBytesPerSecond(): Long =
        androidx.media3.exoplayer.upstream.DefaultBandwidthMeter.getSingletonInstance(appContext).bitrateEstimate / 8


    fun createMediaSource(url: String): MediaSource {
        val scheme = url.substringBefore(':', "").lowercase()
        if (scheme == "content" || scheme == "file") {
            return localFactory.createMediaSource(MediaItem.fromUri(url))
        }
        if (MediaCacheIdentity.isCacheOnly(url)) return cacheOnlyMediaSourceFactory.createMediaSource(MediaItem.fromUri(url))
        if (!pending.isDone) return uncachedFactory.createMediaSource(MediaItem.fromUri(url))
        return runCatching {
            val factory = if (MediaCacheIdentity.isCacheOnly(url)) cacheOnlyMediaSourceFactory else shared.mediaSourceFactory
            factory.createMediaSource(MediaItem.fromUri(url))
        }
            .getOrElse {
                // An expired restored URL must not escape the cache-only path after a cache error.
                if (MediaCacheIdentity.isCacheOnly(url)) return@getOrElse cacheOnlyMediaSourceFactory.createMediaSource(MediaItem.fromUri(url))
                uncachedFactory.createMediaSource(MediaItem.fromUri(url))
            }
    }

    fun prefetch(url: String) = prefetch(url, 2L * 1024L * 1024L)

    /** Cache only the beginning of a video so the next swipe can start immediately. */
    fun prefetch(url: String, bytes: Long) {
        if (closed || MediaCacheIdentity.isCacheOnly(url)) return
        initExecutor.execute prepare@{
            if (closed) return@prepare
            val state = runCatching { shared }.getOrNull() ?: return@prepare
            state.executor.execute {
                runCatching {
                    if (closed || !state.space.canWrite() || MediaCacheIdentity.isCacheOnly(url)) return@runCatching
                    val dataSpec = DataSpec.Builder().setUri(url).setPosition(0).setLength(bytes).build()
                    CacheWriter(state.preloadCacheFactory.createDataSourceForDownloading(), dataSpec, null) { _, _, added ->
                        if (closed || !state.space.canWrite(added)) throw java.io.InterruptedIOException()
                    }.cache()
                }
            }
        }
    }

    fun close() {
        if (closed) return
        closed = true
        jobs.values.forEach { it.cancelled = true; it.writer?.cancel() }
        jobs.clear()
        budget.flush()
        initExecutor.execute {
            if (runCatching { pending.get() }.isSuccess) {
                state?.evictor?.owners?.remove(ownerId)
                releaseShared()
            }
        }
    }

    /** Shared between both transfers. Count newly downloaded bytes against the last measurement
     * so reaching the safety margin forces another check even during a burst. */
    internal class SpaceGuard(private val now: () -> Long, private val freeBytes: () -> Long) {
        private var checkedAt = -1L
        private var available = 0L
        private var written = 0L

        @Synchronized fun canWrite(added: Long = 0): Boolean {
            val time = now()
            written += added.coerceAtLeast(0)
            if (checkedAt < 0 || time - checkedAt >= 1_000L || written >= 4L * 1024 * 1024 ||
                (available > MIN_FREE_BYTES && written >= available - MIN_FREE_BYTES)) {
                available = runCatching { freeBytes() }.getOrDefault(0L)
                checkedAt = time
                written = 0L
            }
            return available > MIN_FREE_BYTES
        }
    }

    private class SharedState(
        val space: SpaceGuard,
        val cache: SimpleCache,
        val databaseProvider: StandaloneDatabaseProvider,
        val evictor: ActiveVideoCacheEvictor,
        val cacheFactory: CacheDataSource.Factory,
        val preloadCacheFactory: CacheDataSource.Factory,
        val mediaSourceFactory: DefaultMediaSourceFactory,
        val readOnlyCacheFactory: CacheDataSource.Factory,
        val cacheOnlyFactory: CacheDataSource.Factory,
        val executor: ExecutorService
    )

    companion object {
        internal const val MIN_FREE_BYTES = 256L * 1024L * 1024L
        private val lock = Any()
        private val refs = AtomicInteger(0)
        private val ownerIds = AtomicInteger(0)
        @Volatile private var state: SharedState? = null
        private val initExecutor = Executors.newSingleThreadExecutor { task ->
            Thread(task, "IwaraFlow-media-cache-init").apply { isDaemon = true }
        }

        // 单线程串行化，等价于原来的 synchronized(lock) 顺序，引用计数不会错乱。
        private fun warmUp(context: Context): Future<SharedState> =
            initExecutor.submit<SharedState> { acquire(context) }

        private fun acquire(context: Context): SharedState = synchronized(lock) {
            val existing = state
            if (existing != null) {
                refs.incrementAndGet()
                return@synchronized existing
            }

            val databaseProvider = StandaloneDatabaseProvider(context)
            val evictor = ActiveVideoCacheEvictor(AppPrefs(context).cacheBudgetMb.toLong() * 1024L * 1024L)
            val cache = SimpleCache(
                File(context.cacheDir, "video_preload"),
                evictor,
                databaseProvider
            )
            fun upstreamFactory(preload: Boolean = false) = DefaultHttpDataSource.Factory()
                .setTransferListener(PlaybackMetrics.transfer(androidx.media3.exoplayer.upstream.DefaultBandwidthMeter.getSingletonInstance(context), preload))
                .setUserAgent("Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/152 Mobile Safari/537.36")
                .setDefaultRequestProperties(mapOf("Referer" to "https://www.iwara.tv/"))
                .setConnectTimeoutMs(10_000)
                .setReadTimeoutMs(20_000)
            val cacheFactory = CacheDataSource.Factory()
                .setCache(cache)
                .setCacheKeyFactory { spec -> spec.key ?: MediaCacheIdentity.key(spec.uri.toString()) }
                .setEventListener(object : CacheDataSource.EventListener {
                    override fun onCachedBytesRead(cacheSizeBytes: Long, cachedBytesRead: Long) = PlaybackMetrics.cached(cachedBytesRead)
                    override fun onCacheIgnored(reason: Int) {}
                })
                .setUpstreamDataSourceFactory(upstreamFactory())
                .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
            val preloadCacheFactory = CacheDataSource.Factory()
                .setCache(cache)
                .setCacheKeyFactory { spec -> spec.key ?: MediaCacheIdentity.key(spec.uri.toString()) }
                .setEventListener(object : CacheDataSource.EventListener {
                    override fun onCachedBytesRead(cacheSizeBytes: Long, cachedBytesRead: Long) = PlaybackMetrics.cached(cachedBytesRead, preload = true)
                    override fun onCacheIgnored(reason: Int) {}
                })
                .setUpstreamDataSourceFactory(upstreamFactory(preload = true))
                .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
            // The reserve refers to real free space, not space Android could reclaim by
            // deleting other caches. Probe from the downloader or playback loader only.
            val path = context.cacheDir.absolutePath
            val volume by lazy(LazyThreadSafetyMode.NONE) { android.os.StatFs(path) }
            val space = SpaceGuard(android.os.SystemClock::elapsedRealtime) {
                // SpaceGuard serializes samples. Only count bytes writable without reclaiming other files.
                volume.restat(path)
                volume.availableBytes
            }
            val readOnly = CacheDataSource.Factory()
                .setCache(cache)
                .setCacheKeyFactory { spec -> spec.key ?: MediaCacheIdentity.key(spec.uri.toString()) }
                .setUpstreamDataSourceFactory(upstreamFactory())
                .setCacheWriteDataSinkFactory(null)
                .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
            val created = SharedState(
                space = space,
                cache = cache,
                databaseProvider = databaseProvider,
                evictor = evictor,
                cacheFactory = cacheFactory,
                preloadCacheFactory = preloadCacheFactory,
                mediaSourceFactory = DefaultMediaSourceFactory(androidx.media3.datasource.DataSource.Factory {
                    (if (space.canWrite()) cacheFactory else readOnly).createDataSource()
                }),
                readOnlyCacheFactory = readOnly,
                cacheOnlyFactory = CacheDataSource.Factory()
                    .setCache(cache)
                    .setCacheKeyFactory { spec -> spec.key ?: MediaCacheIdentity.key(spec.uri.toString()) }
                    .setCacheWriteDataSinkFactory(null)
                    .setEventListener(object : CacheDataSource.EventListener {
                        override fun onCachedBytesRead(cacheSizeBytes: Long, cachedBytesRead: Long) = PlaybackMetrics.cached(cachedBytesRead)
                        override fun onCacheIgnored(reason: Int) {}
                    }),
                executor = Executors.newFixedThreadPool(3)
            )
            state = created
            refs.set(1)
            created
        }

        private fun releaseShared() = synchronized(lock) {
            if (refs.decrementAndGet() > 0) return@synchronized
            val current = state ?: return@synchronized
            current.executor.shutdownNow()
            runCatching { current.cache.release() }
            runCatching { current.databaseProvider.close() }
            state = null
            refs.set(0)
        }
    }
}
