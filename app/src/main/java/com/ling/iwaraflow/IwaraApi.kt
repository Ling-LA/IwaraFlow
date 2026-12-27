package com.ling.iwaraflow

import android.content.Context
import android.util.Base64
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.security.MessageDigest
import java.time.Instant
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class IwaraApi(context: Context, private val apiRoot: String = DEFAULT_API_ROOT) {
    private val siteRoot = "https://www.iwara.tv"
    private val imageRoot = "https://i.iwara.tv"
    private val session = SecureSessionStore(context.applicationContext)
    private val likeStates = VideoLikeStore(context.applicationContext)
    private data class LikeRead(val snapshot: VideoLikeStore.Snapshot, val authenticated: Boolean, val detail: Boolean)
    private val likeRead = ThreadLocal<LikeRead>()
    private val io = Executors.newFixedThreadPool(6)
    private val playbackIo = Executors.newFixedThreadPool(2)
    private val requestPriority = ThreadLocal<RequestScheduler.Priority>()
    private val lifecycleLock = Any()
    private val requestEpoch = java.util.concurrent.atomic.AtomicInteger()
    fun cancelPendingRequests() { requestEpoch.incrementAndGet(); client.dispatcher.cancelAll() }
    @Volatile private var closed = false
    private val jsonType = "application/json; charset=utf-8".toMediaType()

    private val client = OkHttpClient.Builder().addInterceptor(RequestScheduler)
        .eventListenerFactory(RankingDiagnostics)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(35, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .followRedirects(true)
        // 各模块（推荐召回、可播放验证、预缓存、翻译）各有各的线程池，弱网上容易自己跟
        // 自己抢带宽。这里给同一台主机的并发定个上限，正在播的那条视频才有带宽可用。
        .dispatcher(okhttp3.Dispatcher().apply {
            maxRequests = MAX_CONCURRENT_REQUESTS
            maxRequestsPerHost = MAX_CONCURRENT_PER_HOST
        })
        .build()

    // Share the connection pool and dispatcher. Only a user-visible, read-only request
    // gets this shorter timeout and a single retry of the failed step.
    private val foregroundReads = client.newBuilder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .callTimeout(10, TimeUnit.SECONDS)
        .build()

    private inline fun <T> readResponse(request: Request, consume: (Response, String) -> T): T {
        val scope = RequestCancellation.current.get()
        val foreground = scope != null && requestPriority.get() != null && request.method == "GET"
        val transport = if (foreground) foregroundReads else client
        val revision = SecureSessionStore.accountRevision
        val epoch = requestEpoch.get()
        for (attempt in 0..1) {
            if (closed || scope?.cancelled == true || epoch != requestEpoch.get() ||
                revision != SecureSessionStore.accountRevision) throw java.io.InterruptedIOException("请求已取消")
            val call = transport.newRoutedCall(request)
            try {
                call.execute().use { response ->
                    if (response.code == 451) throw ApiHttpException(451, restrictedMessage())
                    val raw = response.body?.string().orEmpty()
                    val temporary = response.code in RETRYABLE_HTTP && response.header("Retry-After") == null
                    if (!foreground || attempt > 0 || !temporary) return consume(response, raw)
                }
            } catch (error: IOException) {
                if (!foreground || attempt > 0 || !isTransportFailure(error)) throw error
            }
            if (scope?.waitForRetry(300L) != true) throw java.io.InterruptedIOException("请求已取消")
        }
        error("Unreachable retry state")
    }

    init {
        // Keystore 解锁和加密 SharedPreferences 的第一次打开都比较慢，
        // 放到后台线程和界面初始化并行，冷启动主线程不再等它。
        runCatching { io.execute { runCatching { session.warmUp() } } }
    }

    fun isLoggedIn(): Boolean = !session.refreshToken.isNullOrBlank()
    fun logout() = session.clearAuthentication()

    internal fun uploadAccessToken(): String {
        if (closed || !isLoggedIn()) throw IOException("请先登录 Iwara")
        return ensureAccessTokenBlocking() ?: throw IOException("登录已过期，请重新登录 Iwara")
    }
    internal fun uploadAuthExpired() { session.accessToken = null }

    /** The encrypted identity is invalidated whenever the refresh token changes. */
    internal fun playlistAccountBlocking(): String {
        if (!isLoggedIn()) throw IOException("请先登录 Iwara")
        val revision = SecureSessionStore.accountRevision
        val id = session.secret("verified_user_id").takeUnless { it.isNullOrBlank() || it == "null" }
            ?: getCurrentUserBlocking().id
        if (revision != SecureSessionStore.accountRevision || !isLoggedIn() || id.isBlank()) throw IOException("账号已切换，请重试")
        return id
    }

    private fun baseRequest(url: String, authenticated: Boolean = false): Request.Builder {
        val builder = Request.Builder()
            .url(url)
            .header("Referer", "$siteRoot/")
            .header("Origin", siteRoot)
            .header("X-Site", "www.iwara.tv")
            .header("Accept", "application/json")
            .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/152 Mobile Safari/537.36")
        requestPriority.get()?.let { builder.tag(RequestScheduler.Priority::class.java, it) }
        if (authenticated) {
            ensureAccessTokenBlocking()?.let { builder.header("Authorization", "Bearer $it") }
        } else {
            session.accessToken?.takeIf { token -> tokenIsUsable(token, 60) }
                ?.let { builder.header("Authorization", "Bearer $it") }
        }
        return builder
    }

    private val loginPrefs = AppPrefs(context.applicationContext)
    internal val savedAccounts = SavedAccounts(session)
    internal fun automaticLogin() = session.automaticLogin()
    internal fun currentLoginId(): String? = session.secret("verified_user_id")?.takeIf { isLoggedIn() && it.isNotBlank() }

    internal fun loginAccount(savedId: String?, email: String, password: String, remember: Boolean,
                              automatic: Boolean, callback: (Result<IwaraAuthor>) -> Unit) {
        val revision = SecureSessionStore.accountRevision
        enqueue(callback) { runCatching { authenticate(revision, savedId, email.trim(), password, remember, automatic) } }
    }

    private fun <T> enqueue(callback: (T) -> Unit, request: () -> T) {
        synchronized(lifecycleLock) {
            // Page callbacks can schedule follow-up requests while the Activity is closing.
            // Serialize submission with shutdown so that this cannot reject a late request.
            if (closed) return
            val epoch = requestEpoch.get()
            io.execute {
                if (closed || epoch != requestEpoch.get()) return@execute
                val result = request()
                if (!closed && epoch == requestEpoch.get()) callback(result)
            }
        }
    }

    private fun <T> enqueuePlayback(callback: (T) -> Unit, request: () -> T) {
        synchronized(lifecycleLock) {
            if (closed) return
            val epoch = requestEpoch.get()
            playbackIo.execute {
                if (closed || epoch != requestEpoch.get()) return@execute
                requestPriority.set(RequestScheduler.Priority.PLAYBACK)
                try {
                    val result = request()
                    if (!closed && epoch == requestEpoch.get()) callback(result)
                } finally { requestPriority.remove() }
            }
        }
    }

    /** Stage the candidate session separately. A failed switch must leave the original account intact. */
    private fun authenticate(revision: Long, savedId: String?, email: String, password: String,
                             remember: Boolean, automatic: Boolean): IwaraAuthor {
        val requests = AccountRequests(apiRoot, client)
        fun tokenFor(id: String) = if (id == currentLoginId()) session.refreshToken else savedAccounts.token(id)
        val refresh = if (savedId != null) {
            tokenFor(savedId) ?: throw AccountFailure(R.string.account_expired)
        } else {
            if (email.isBlank() || password.isBlank()) throw AccountFailure(R.string.ui_6e457c5f7922)
            val login = requests.request("user/login", body = JSONObject().put("email", email).put("password", password))
            (login.opt("token") as? String)?.takeIf { it.isNotBlank() } ?: throw AccountFailure(R.string.account_invalid_login)
        }
        val access = (requests.request("user/token", refresh).opt("accessToken") as? String)
            ?.takeIf { it.isNotBlank() } ?: throw AccountFailure(R.string.account_expired)
        val user = requests.request("user", access).optJSONObject("user") ?: throw AccountFailure(R.string.account_network_error)
        val author = parseAuthor(user)
        if (author.id.isBlank() || author.id == "null" || (savedId != null && author.id != savedId))
            throw AccountFailure(R.string.account_expired)
        synchronized(SecureSessionStore.accountLock) {
            if (closed || revision != SecureSessionStore.accountRevision ||
                (savedId != null && tokenFor(savedId) != refresh)) throw AccountFailure(R.string.ui_78deb9551a5a)
            if (remember) savedAccounts.remember(author, refresh) else savedAccounts.forget(author.id)
            session.activate(author.id, refresh, access, automatic && remember)
            loginPrefs.accountId = author.id
            loginPrefs.likedSyncAt = 0L
        }
        return author
    }

    private fun ensureAccessTokenBlocking(): String? = synchronized(SecureSessionStore.refreshLock) {
        val current = session.accessToken
        if (!current.isNullOrBlank() && tokenIsUsable(current, 120)) return@synchronized current
        val refresh = session.refreshToken ?: return@synchronized null
        if (!tokenIsUsable(refresh, 0)) {
            synchronized(SecureSessionStore.accountLock) { if (session.refreshToken == refresh) session.clearAuthentication() }
            return@synchronized null
        }
        refreshAccessTokenBlocking(refresh)
    }

    private fun refreshAccessTokenBlocking(refreshToken: String): String? = synchronized(SecureSessionStore.refreshLock) {
        val revision = SecureSessionStore.accountRevision
        if (session.refreshToken != refreshToken) return@synchronized null
        session.accessToken?.takeIf { tokenIsUsable(it, 120) }?.let { return@synchronized it }
        try {
            val req = baseRequest("$apiRoot/user/token")
                .header("Authorization", "Bearer $refreshToken")
                .post(ByteArray(0).toRequestBody(null)).build()
            client.newRoutedCall(req).execute().use { response ->
                val raw = response.body?.string().orEmpty()
                synchronized(SecureSessionStore.accountLock) {
                    if (closed || revision != SecureSessionStore.accountRevision || session.refreshToken != refreshToken) return@use null
                    if (!response.isSuccessful) {
                        if (response.code == 401 || response.code == 403) session.clearAuthentication()
                        return@use null
                    }
                    val token = JSONObject(raw).optString("accessToken")
                    if (token.isBlank() || token == "null") return@use null
                    session.accessToken = token
                    token
                }
            }
        } catch (_: Exception) { null }
    }

    private fun tokenIsUsable(token: String, leewaySeconds: Long): Boolean {
        return try {
            val parts = token.split('.')
            if (parts.size != 3) return false
            val decoded = Base64.decode(parts[1], Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
            val exp = JSONObject(String(decoded, Charsets.UTF_8)).optLong("exp", 0L)
            exp > (System.currentTimeMillis() / 1000L) + leewaySeconds
        } catch (_: Exception) { false }
    }

    fun getVideos(sort: String, page: Int = 0, limit: Int = 24, callback: (Result<List<VideoItem>>) -> Unit) {
        enqueue(callback) { runCatching { getVideosBlocking(sort, page, limit) } }
    }

    internal fun getBrowsePage(mode: String, page: Int, limit: Int, callback: (Result<VideoListPage>) -> Unit): java.io.Closeable {
        val scope = RequestCancellation()
        enqueue<Result<VideoListPage>>({ if (!scope.cancelled) callback(it) }) {
            requestPriority.set(RequestScheduler.Priority.INTERACTIVE)
            try {
                scope.run { runCatching {
                    require(mode in BrowseCatalogState.MODES)
                    if (scope.cancelled) throw java.io.InterruptedIOException()
                    if (mode == "following") getSubscribedVideoPageBlocking(page, limit)
                    else getVideoListPageBlocking(mode, page, limit)
                } }
            } finally { requestPriority.remove() }
        }
        return java.io.Closeable { scope.cancel() }
    }

    fun getVideosBlocking(sort: String, page: Int = 0, limit: Int = 24): List<VideoItem> =
        getVideoListPageBlocking(sort, page, limit).videos

    /** 和 [getVideosBlocking] 同一个请求，另外带上服务端回报的列表总条数。 */
    fun getVideoListPageBlocking(sort: String, page: Int = 0, limit: Int = 24): VideoListPage {
        val url = "$apiRoot/videos".toHttpUrl().newBuilder()
            .addQueryParameter("sort", sort).addQueryParameter("rating", "all")
            .addQueryParameter("page", page.toString()).addQueryParameter("limit", limit.toString()).build()
        return parseVideoListPage(getJsonObject(url.toString(), optionalAuth = true), page, limit)
    }

    /**
     * 某个月（`yyyy-MM`）里点赞最多的视频：视频列表接口的 `date` 过滤 + `sort=likes`。
     * 调用方要看回报的总数来确认过滤真的生效（生效时是一个月的量，几千条）。
     */
    fun getMonthTopBlocking(month: String, page: Int = 0, limit: Int = 24): VideoListPage {
        val url = "$apiRoot/videos".toHttpUrl().newBuilder()
            .addQueryParameter("sort", "likes").addQueryParameter("rating", "all")
            .addQueryParameter("date", month)
            .addQueryParameter("page", page.toString()).addQueryParameter("limit", limit.toString()).build()
        return parseVideoListPage(getJsonObject(url.toString(), optionalAuth = true))
    }

    /**
     * 关注作者的最新作品。Iwara 的订阅流就是视频列表接口加 `subscribed=true`；
     * 万一服务端忽略这个参数，拿回来的也是按时间排序的新视频，不会更差。
     */
    fun getSubscribedVideosBlocking(page: Int = 0, limit: Int = 36): List<VideoItem> =
        getSubscribedVideoPageBlocking(page, limit).videos

    /** 和 [getSubscribedVideosBlocking] 同一个请求，另外带上订阅流的总条数。 */
    fun getSubscribedVideoPageBlocking(page: Int = 0, limit: Int = 36): VideoListPage {
        if (!isLoggedIn()) return VideoListPage(emptyList(), -1)
        val url = "$apiRoot/videos".toHttpUrl().newBuilder()
            .addQueryParameter("subscribed", "true").addQueryParameter("sort", "date")
            .addQueryParameter("rating", "all")
            .addQueryParameter("page", page.toString())
            .addQueryParameter("limit", limit.coerceAtMost(MAX_PAGE_LIMIT).toString()).build()
        return parseVideoListPage(getJsonObject(url.toString(), requireAuth = true), page, limit.coerceAtMost(MAX_PAGE_LIMIT))
    }

    fun getAuthorVideos(userId: String, page: Int = 0, limit: Int = 36, callback: (Result<List<VideoItem>>) -> Unit) {
        enqueue(callback) { runCatching { getAuthorVideosBlocking(userId, page, limit) } }
    }

    fun getAuthorVideosBlocking(userId: String, page: Int = 0, limit: Int = 36): List<VideoItem> {
        return getAuthorVideoPageBlocking(userId, page, limit).videos
    }

    fun getAuthorVideoPage(userId: String, page: Int, limit: Int, callback: (Result<VideoListPage>) -> Unit) {
        enqueue(callback) { runCatching { getAuthorVideoPageBlocking(userId, page, limit) } }
    }

    private fun getAuthorVideoPageBlocking(userId: String, page: Int, limit: Int): VideoListPage {
        val url = "$apiRoot/videos".toHttpUrl().newBuilder()
            .addQueryParameter("user", userId).addQueryParameter("rating", "all")
            .addQueryParameter("page", page.toString()).addQueryParameter("limit", limit.toString()).build()
        return parseVideoListPage(getJsonObject(url.toString(), optionalAuth = true))
    }

    fun getVideo(videoId: String, callback: (Result<VideoItem>) -> Unit) {
        enqueue(callback) { runCatching {
            parseVideo(getJsonObject("$apiRoot/video/$videoId", optionalAuth = true)) ?: throw IOException("视频不存在或已删除")
        } }
    }

    fun searchVideos(
        query: String,
        page: Int = 0,
        limit: Int = 32,
        sort: String = "date",
        callback: (Result<List<VideoItem>>) -> Unit
    ) {
        enqueue(callback) { runCatching { searchVideosBlocking(query, page, limit, sort) } }
    }

    /**
     * [sort] 是搜索结果页的排序键（date / views / likes）；服务端忽略它时本地还会再排一次。
     * 搜索接口对 sort 的支持没有文档保证，万一它因此报错就退回不带排序参数再试一次。
     */
    fun searchVideosBlocking(query: String, page: Int = 0, limit: Int = 32, sort: String = "date"): List<VideoItem> {
        fun request(withSort: Boolean): List<VideoItem> {
            val url = "$apiRoot/search".toHttpUrl().newBuilder()
                .addQueryParameter("query", query).addQueryParameter("type", "videos")
                .apply { if (withSort) addQueryParameter("sort", sort) }
                .addQueryParameter("page", page.toString()).addQueryParameter("limit", limit.toString()).build()
            return parseVideoPage(getJsonObject(url.toString(), optionalAuth = true))
        }
        return try { request(true) } catch (_: IOException) { request(false) }
    }

    fun searchUsers(query: String, page: Int = 0, limit: Int = 24, callback: (Result<List<IwaraAuthor>>) -> Unit) {
        enqueue(callback) { runCatching { searchUsersBlocking(query, page, limit) } }
    }

    fun searchUsersBlocking(query: String, page: Int = 0, limit: Int = 24): List<IwaraAuthor> {
        val url = "$apiRoot/search".toHttpUrl().newBuilder()
            .addQueryParameter("query", query).addQueryParameter("type", "users")
            .addQueryParameter("page", page.toString())
            .addQueryParameter("limit", limit.coerceAtMost(MAX_PAGE_LIMIT).toString()).build()
        val results = getJsonObject(url.toString(), optionalAuth = true).optJSONArray("results") ?: JSONArray()
        return buildList {
            for (i in 0 until results.length()) {
                val wrapper = results.optJSONObject(i) ?: continue
                val user = wrapper.optJSONObject("user") ?: wrapper
                // 关注数可能挂在外层的结果对象上，也可能在 user 里。
                val author = parseAuthor(user, followers = followerCount(user, wrapper))
                if (author.id.isNotBlank() || author.username.isNotBlank()) add(author)
            }
        }
    }

    /** 标签检索：Iwara 的标签是视频列表接口的 tags 过滤，多个标签用逗号连接表示同时命中。 */
    fun getVideosByTag(
        tag: String,
        page: Int = 0,
        limit: Int = 24,
        sort: String = "date",
        callback: (Result<List<VideoItem>>) -> Unit
    ) {
        enqueue(callback) { runCatching { getVideosByTagBlocking(tag, page, limit, sort) } }
    }

    fun getVideosByTagBlocking(tag: String, page: Int = 0, limit: Int = 24, sort: String = "date"): List<VideoItem> {
        val url = "$apiRoot/videos".toHttpUrl().newBuilder()
            .addQueryParameter("tags", tag).addQueryParameter("rating", "all")
            .addQueryParameter("sort", sort)
            .addQueryParameter("page", page.toString())
            .addQueryParameter("limit", limit.coerceAtMost(MAX_PAGE_LIMIT).toString()).build()
        return try {
            parseVideoPage(getJsonObject(url.toString(), optionalAuth = true))
        } catch (error: ApiHttpException) {
            // Some unknown tags produce a server error on /videos. Only an explicit
            // missing-tag response from the official exact-tag endpoint proves zero results.
            if (error.status in setOf(400, 404, 500) &&
                tag.split(',').map(String::trim).filter(String::isNotEmpty).take(6).any(::isMissingTag)) emptyList()
            else throw error
        }
    }

    private fun isMissingTag(tag: String): Boolean {
        val url = "$apiRoot/tags".toHttpUrl().newBuilder().addPathSegment(tag).build()
        return try {
            getJsonObject(url.toString(), optionalAuth = true)
            false
        } catch (error: ApiHttpException) {
            error.status == 404 && error.message in setOf("errors.notFound", "errors.tagNotFound")
        } catch (_: Exception) {
            false // Offline, rate-limited or malformed lookup responses are not evidence of absence.
        }
    }

    fun getFavoriteVideos(callback: (Result<List<VideoItem>>) -> Unit) {
        enqueue(callback) { runCatching { getFavoriteVideosBlocking() } }
    }

    // Official playlists are separate from /favorites/videos (which contains likes).
    // Protocol verified against the official 3.3.7 client and public API, 2026-11-01.
    fun getPlaylistFoldersBlocking(userId: String, page: Int = 0): PlaylistFolderPage {
        require(userId.isNotBlank())
        val root = playlistRead("playlists", mapOf("user" to userId, "page" to page.toString(), "limit" to "50")) as? JSONObject
            ?: throw IOException("收藏夹列表格式不正确")
        val rows = root.optJSONArray("results") ?: throw IOException("收藏夹列表缺少数据")
        val folders = (0 until rows.length()).mapNotNull { parsePlaylist(rows.optJSONObject(it)) }
        return PlaylistFolderPage(folders, root.optInt("count", -1), hasMorePages(root, page, rows.length()))
    }

    fun getPlaylistMembershipsBlocking(videoId: String): List<PlaylistFolder> {
        val result = playlistRead("light/playlists", mapOf("id" to videoId))
        val rows = result as? JSONArray ?: (result as? JSONObject)?.optJSONArray("results")
            ?: throw IOException("收藏夹归属格式不正确")
        return (0 until rows.length()).mapNotNull { parsePlaylist(rows.optJSONObject(it)) }
    }

    fun getPlaylistPageBlocking(playlistId: String, page: Int = 0): PlaylistVideoPage {
        val root = playlistRead("playlist/${UriEncoder.encodePath(playlistId)}", mapOf("page" to page.toString(), "limit" to "50")) as? JSONObject
            ?: throw IOException("收藏夹内容格式不正确")
        val folder = parsePlaylist(root.optJSONObject("playlist")) ?: throw IOException("收藏夹不存在")
        val rows = root.optJSONArray("results") ?: throw IOException("收藏夹内容缺少数据")
        val items = (0 until rows.length()).mapNotNull { parseVideo(rows.optJSONObject(it)) }
        return PlaylistVideoPage(folder, items, root.optInt("count", folder.count), hasMorePages(root, page, rows.length()))
    }

    fun createPlaylistBlocking(title: String, excludedIds: Set<String> = emptySet()): PlaylistFolder {
        val clean = title.trim()
        require(clean.isNotEmpty() && clean.length <= 100) { "收藏夹名称需为 1 至 100 个字符" }
        val snapshot = likeStates.snapshot()
        val raw = playlistWrite("playlists", true, JSONObject().put("title", clean))
        val root = runCatching { JSONObject(raw) }.getOrNull()
        parsePlaylist(root?.optJSONObject("playlist") ?: root)?.let { return it }
        // Some successful create responses contain no entity. Resolve one unambiguous title,
        // without issuing a second POST. A same-name collision remains explicitly uncertain.
        if (snapshot.account.isNotBlank() && likeStates.isCurrent(snapshot)) {
            val matches = ArrayList<PlaylistFolder>()
            for (page in 0 until 1000) {
                if (!likeStates.isCurrent(snapshot)) throw IOException("账号已切换，请重试")
                val batch = getPlaylistFoldersBlocking(snapshot.account, page)
                matches += batch.folders.filter { it.title == clean && it.id !in excludedIds }
                if (!batch.hasMore) {
                    if (matches.size == 1) return matches.single()
                    break
                }
                if (batch.folders.isEmpty()) break
            }
        }
        throw IOException("官网可能已创建收藏夹，请刷新列表确认，避免重复创建")
    }

    fun setPlaylistVideoBlocking(playlistId: String, videoId: String, enabled: Boolean) {
        require(playlistId.isNotBlank() && videoId.isNotBlank())
        playlistWrite("playlist/${UriEncoder.encodePath(playlistId)}/${UriEncoder.encodePath(videoId)}", enabled)
    }

    /** Official updatePlaylist/destroyPlaylist, verified against the public 3.3.7 client. */
    fun renamePlaylistBlocking(playlistId: String, title: String) {
        require(playlistId.isNotBlank())
        val clean = title.trim()
        require(clean.isNotEmpty() && clean.length <= 100) { "收藏夹名称需为 1 至 100 个字符" }
        playlistWrite("playlist/${UriEncoder.encodePath(playlistId)}", true, JSONObject().put("title", clean), update = true)
    }

    fun deletePlaylistBlocking(playlistId: String) {
        require(playlistId.isNotBlank())
        playlistWrite("playlist/${UriEncoder.encodePath(playlistId)}", false)
    }

    private fun parsePlaylist(row: JSONObject?): PlaylistFolder? {
        row ?: return null
        val id = row.optString("id").takeUnless { it.isBlank() || it == "null" } ?: return null
        val cover = row.optJSONObject("thumbnail")
        val file = cover?.optJSONObject("file")
        val fileId = file?.optString("id").orEmpty()
        val thumb = if (fileId.isNotBlank()) "$imageRoot/image/thumbnail/$fileId/thumbnail-${cover!!.optInt("thumbnail", 0).toString().padStart(2, '0')}.jpg" else ""
        return PlaylistFolder(id, row.optString("title").takeUnless { it.isBlank() || it == "null" } ?: "未命名收藏夹",
            row.optInt("numVideos", 0).coerceAtLeast(0), thumb, row.optBoolean("added"))
    }

    private fun playlistRead(path: String, query: Map<String, String>): Any {
        val snapshot = likeStates.snapshot()
        if (!isLoggedIn()) throw IOException("请先登录 Iwara")
        ensureAccessTokenBlocking() ?: throw IOException("登录已失效，请重新登录")
        val url = "$apiRoot/$path".toHttpUrl().newBuilder().apply { query.forEach { (k, v) -> addQueryParameter(k, v) } }.build()
        val request = baseRequest(url.toString(), authenticated = true).get().build()
        if (!likeStates.isCurrent(snapshot)) throw IOException("账号已切换，请重试")
        return client.newRoutedCall(request).execute().use { response ->
            val raw = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                if (response.code == 401) synchronized(SecureSessionStore.accountLock) {
                    if (likeStates.isCurrent(snapshot)) session.accessToken = null
                }
                throw PlaylistHttpException(response.code, response.errorMessage(raw, "读取收藏夹失败（HTTP ${response.code}）"))
            }
            if (!likeStates.isCurrent(snapshot)) throw IOException("账号已切换，请重试")
            likeRead.set(LikeRead(snapshot, true, false))
            org.json.JSONTokener(raw).nextValue()
        }
    }

    private fun playlistWrite(path: String, enabled: Boolean, body: JSONObject? = null, update: Boolean = false): String {
        val snapshot = likeStates.snapshot()
        if (!isLoggedIn()) throw IOException("请先登录 Iwara")
        ensureAccessTokenBlocking() ?: throw IOException("登录已失效，请重新登录")
        val builder = baseRequest("$apiRoot/$path", authenticated = true)
        val payload = body?.toString()?.toRequestBody(jsonType) ?: ByteArray(0).toRequestBody(null)
        val request = when {
            update -> builder.put(payload).build()
            enabled -> builder.post(payload).build()
            else -> builder.delete().build()
        }
        if (!likeStates.isCurrent(snapshot)) throw IOException("账号已切换，请重试")
        // A timed-out create must never be automatically retried or redirected with credentials.
        val writes = client.newBuilder().followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false).build()
        return writes.newRoutedCall(request).execute().use { response ->
            val raw = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                if (response.code == 401) synchronized(SecureSessionStore.accountLock) {
                    if (likeStates.isCurrent(snapshot)) session.accessToken = null
                }
                throw PlaylistHttpException(response.code, response.errorMessage(raw, "更新收藏夹失败（HTTP ${response.code}）"))
            }
            if (!likeStates.isCurrent(snapshot)) throw IOException("账号已切换，请重试")
            raw
        }
    }

    fun getFavoriteVideosBlocking(page: Int = 0, limit: Int = MAX_PAGE_LIMIT): List<VideoItem> =
        getFavoritesPageBlocking(page, limit).videos

    /** 官方点赞列表的一页。服务端同样把 limit 截断到 50，翻页要看它回报的总数。 */
    fun getFavoritesPageBlocking(page: Int = 0, limit: Int = MAX_PAGE_LIMIT): FavoritesPage {
        if (!isLoggedIn()) throw IOException("请先登录 Iwara")
        val url = "$apiRoot/favorites/videos".toHttpUrl().newBuilder()
            .addQueryParameter("page", page.toString())
            .addQueryParameter("limit", limit.coerceAtMost(MAX_PAGE_LIMIT).toString()).build()
        val root = getJsonObject(url.toString(), requireAuth = true)
        val arr = root.optJSONArray("results") ?: JSONArray()
        val out = ArrayList<VideoItem>()
        for (i in 0 until arr.length()) {
            val wrapper = arr.optJSONObject(i) ?: continue
            val video = wrapper.optJSONObject("video") ?: wrapper
            parseVideo(video)?.let { parsed ->
                val liked = parsed.copy(liked = true)
                likeRead.get()?.takeIf { it.authenticated }?.let { read ->
                    likeStates.observe(read.snapshot, liked, detail = false, countKnown = video.has("numLikes"))
                }
                out += likeStates.apply(liked)
            }
        }
        return FavoritesPage(out, root.optInt("count", -1), hasMorePages(root, page, out.size))
    }

    // ---------------------------------------------------------------- 评论

    fun getComments(videoId: String, page: Int = 0, parentId: String? = null, callback: (Result<CommentPage>) -> Unit) {
        enqueue(callback) { runCatching { getCommentPageBlocking(videoId, page, parentId) } }
    }

    /**
     * 官方评论：`/video/{id}/comments`。带 `parent=<评论 id>` 时返回那条评论下的回复。
     * 登录了就带上 token——服务端据此回传本人身份，也能看到仅登录可见的内容。
     */
    fun getCommentPageBlocking(videoId: String, page: Int = 0, parentId: String? = null, limit: Int = 32): CommentPage {
        val builder = "$apiRoot/video/$videoId/comments".toHttpUrl().newBuilder()
            .addQueryParameter("page", page.toString())
            .addQueryParameter("limit", limit.coerceAtMost(MAX_PAGE_LIMIT).toString())
        if (!parentId.isNullOrBlank()) builder.addQueryParameter("parent", parentId)
        val root = getJsonObject(builder.build().toString(), optionalAuth = true)
        val results = root.optJSONArray("results") ?: JSONArray()
        val list = ArrayList<IwaraComment>()
        for (i in 0 until results.length()) parseComment(results.optJSONObject(i))?.let { list += it }
        return CommentPage(list, root.optInt("count", -1), hasMorePages(root, page, list.size))
    }

    fun postComment(videoId: String, body: String, parentId: String? = null, callback: (Result<IwaraComment>) -> Unit) {
        enqueue(callback) { runCatching { postCommentBlocking(videoId, body, parentId) } }
    }

    /**
     * 发评论 / 回复：`POST /video/{id}/comments`，正文字段是 `body`，回复带 `parentId`。
     * 回复直接落到 Iwara 官网上，和在网页里回复完全一样。
     */
    fun postCommentBlocking(videoId: String, body: String, parentId: String? = null): IwaraComment {
        val text = body.trim()
        if (text.isBlank()) throw IOException("评论内容不能为空")
        if (!isLoggedIn()) throw IOException("请先登录 Iwara")
        ensureAccessTokenBlocking() ?: throw IOException("登录已失效，请重新登录")
        val json = JSONObject().put("body", text)
        if (!parentId.isNullOrBlank()) json.put("parentId", parentId)
        val request = baseRequest("$apiRoot/video/$videoId/comments", authenticated = true)
            .post(json.toString().toRequestBody(jsonType)).build()
        client.newRoutedCall(request).execute().use { response ->
            val raw = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw ApiHttpException(response.code, response.errorMessage(raw, when (response.code) {
                    401 -> "登录已失效，请重新登录"
                    403 -> "没有评论权限"
                    429 -> "评论太频繁，稍后再试"
                    else -> "评论发送失败（HTTP ${response.code}）"
                }))
            }
            val posted = runCatching { parseComment(JSONObject(raw)) }.getOrNull()
            // 服务端不一定原样回传评论体；回传不了就自己拼一条，界面上先显示出来。
            return posted ?: IwaraComment(
                id = "", body = text, author = IwaraAuthor("", "我", ""),
                createdAt = System.currentTimeMillis(), parentId = parentId.orEmpty()
            )
        }
    }

    private fun parseComment(o: JSONObject?): IwaraComment? {
        o ?: return null
        val id = o.optString("id")
        val body = o.optString("body")
        if (id.isBlank() && body.isBlank()) return null
        val user = o.optJSONObject("user") ?: JSONObject()
        val created = runCatching {
            o.optString("createdAt").takeIf { it.isNotBlank() }?.let { Instant.parse(it).toEpochMilli() }
        }.getOrNull() ?: 0L
        return IwaraComment(
            id = id,
            body = body,
            author = parseAuthor(user),
            createdAt = created,
            replyCount = o.optInt("numReplies", 0),
            parentId = o.optJSONObject("parent")?.optString("id").orEmpty().ifBlank { o.optString("parentId") }
        )
    }

    fun likeVideo(videoId: String, liked: Boolean, callback: (Result<Unit>) -> Unit) {
        val snapshot = likeStates.snapshot()
        relationWrite("$apiRoot/video/$videoId/like", liked, callback,
            accepted = { likeStates.confirm(snapshot, videoId, liked) }, validSession = { likeStates.isCurrent(snapshot) })
    }
    internal fun recentFollowing(userId: String): Boolean? {
        if (userId.isBlank()) return null
        val scope = likeStates.snapshot()
        return FollowWriteState.recent(FollowWriteState.Key(apiRoot, scope.account, scope.session, userId))
    }

    internal fun knownFollowing(userId: String): Boolean? {
        if (userId.isBlank()) return null
        val scope = likeStates.snapshot()
        return FollowWriteState.known(FollowWriteState.Key(apiRoot, scope.account, scope.session, userId))
    }

    internal fun recentFollowChanges() = FollowWriteState.changes(apiRoot, likeStates.snapshot())

    internal fun listenFollowing(listener: (FollowWriteState.Change) -> Unit) = FollowWriteState.listen { change ->
        val key = change.key
        val scope = likeStates.snapshot()
        if (key.apiRoot == apiRoot && key.account == scope.account && key.session == scope.session) listener(change)
    }

    fun followUser(userId: String, following: Boolean, username: String = "", callback: (Result<Unit>) -> Unit) {
        val snapshot = likeStates.snapshot()
        val key = FollowWriteState.Key(apiRoot, snapshot.account, snapshot.session, userId)
        enqueue(callback) { runCatching {
            synchronized(FollowWriteState.lock(key)) {
                relationWriteBlocking("$apiRoot/user/$userId/followers", following, validSession = { likeStates.isCurrent(snapshot) })
                FollowWriteState.confirm(key, following, username)
            }
        } }
    }

    /** Three-link action: only add a follow. Repeated videos/pages share the confirmed result. */
    fun ensureUserFollowed(userId: String, username: String, callback: (Result<Unit>) -> Unit) {
        val snapshot = likeStates.snapshot()
        val key = FollowWriteState.Key(apiRoot, snapshot.account, snapshot.session, userId)
        fun requireSession() {
            if (!likeStates.isCurrent(snapshot)) throw IOException("账号已切换，请重试")
            if (!isLoggedIn()) throw IOException("请先登录 Iwara")
        }
        fun serverFollowing(): Boolean {
            if (username.isBlank()) return false
            requireSession()
            val author = getAuthorProfileBlocking(username)
            requireSession()
            return author.id == userId && author.following
        }
        enqueue(callback) { runCatching {
            synchronized(FollowWriteState.lock(key)) {
                requireSession()
                if (userId.isBlank()) throw IOException("缺少作者资料")
                if (userId == snapshot.account) return@synchronized
                val recent = FollowWriteState.recent(key)
                if (recent == true) return@synchronized
                // A fresh explicit unfollow takes precedence over a lagging profile read.
                if (recent == false || !runCatching { serverFollowing() }.getOrDefault(false)) {
                    try {
                        relationWriteBlocking("$apiRoot/user/$userId/followers", true, validSession = { likeStates.isCurrent(snapshot) })
                    } catch (failure: Exception) {
                        // A website/other-page follow may win between GET and POST, or the
                        // acknowledgement may be lost. Only verified membership means success.
                        if (!runCatching { serverFollowing() }.getOrDefault(false)) throw failure
                    }
                }
                requireSession()
                FollowWriteState.confirm(key, true, username)
            }
        } }
    }
    fun setFriend(userId: String, enabled: Boolean, callback: (Result<Unit>) -> Unit) = relationWrite("$apiRoot/user/$userId/friends", enabled, callback)

    private fun relationWrite(url: String, enabled: Boolean, callback: (Result<Unit>) -> Unit, accepted: () -> Unit = {}, validSession: () -> Boolean = { true }) {
        enqueue(callback) { runCatching { relationWriteBlocking(url, enabled, accepted, validSession) } }
    }

    private fun relationWriteBlocking(url: String, enabled: Boolean, accepted: () -> Unit = {}, validSession: () -> Boolean = { true }) {
        if (!validSession()) throw IOException("账号已切换，请重试")
        if (!isLoggedIn()) throw IOException("请先登录 Iwara")
        ensureAccessTokenBlocking() ?: throw IOException("登录已失效，请重新登录")
        val builder = baseRequest(url, authenticated = true)
        val request = if (enabled) builder.post(ByteArray(0).toRequestBody(null)).build() else builder.delete().build()
        if (!validSession()) throw IOException("账号已切换，请重试")
        client.newRoutedCall(request).execute().use { response ->
            val raw = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                if (response.code == 401) session.accessToken = null
                throw ApiHttpException(response.code, response.errorMessage(raw, "操作失败（HTTP ${response.code}）"))
            }
        }
        if (!validSession()) throw IOException("账号已切换，请重试")
        accepted()
    }

    fun getFriendStatus(userId: String, callback: (Result<String>) -> Unit) {
        enqueue(callback) { runCatching {
            if (!isLoggedIn()) return@runCatching "none"
            getJsonObject("$apiRoot/user/$userId/friends/status", requireAuth = true).optString("status", "none")
        } }
    }

    fun getAuthorProfile(username: String, callback: (Result<IwaraAuthor>) -> Unit) {
        val scope = likeStates.snapshot()
        enqueue(callback) { runCatching { getAuthorProfileBlocking(username).also { author ->
            if (!likeStates.isCurrent(scope)) throw IOException("账号已切换，请重试")
            knownFollowing(author.id)?.let { author.following = it }
        } } }
    }

    internal fun getAuthorProfileBlocking(username: String): IwaraAuthor {
        val root = getJsonObject("$apiRoot/profile/${UriEncoder.encodePath(username)}", optionalAuth = true)
        val user = root.optJSONObject("user") ?: throw IOException("作者资料不存在")
        val author = parseAuthor(user, root.optString("body"), followerCount(root, user))
        likeRead.get()?.takeIf { it.authenticated && !user.isNull("following") && author.id.isNotBlank() }?.let { read ->
            val scope = read.snapshot
            FollowWriteState.observe(FollowWriteState.Key(apiRoot, scope.account, scope.session, author.id),
                author.following, author.username)
        }
        return author
    }

    fun getUploadRules(callback: (Result<JSONObject>) -> Unit) {
        enqueue(callback) { runCatching { getJsonObject("$apiRoot/rules") } }
    }

    fun getCurrentUser(callback: (Result<IwaraAuthor>) -> Unit) {
        enqueue(callback) { runCatching { getCurrentUserBlocking() } }
    }

    private val donations by lazy {
        DonationClient(apiRoot, client, likeStates) {
            if (closed || !isLoggedIn()) null else ensureAccessTokenBlocking()
        }
    }

    internal fun prepareDonation(author: IwaraAuthor, callback: (Result<DonationOffer>) -> Unit) =
        enqueue(callback) { runCatching { donations.prepare(author) } }

    internal fun sendDonation(offer: DonationOffer, amount: Long, message: String, callback: (Result<Unit>) -> Unit) =
        enqueue(callback) { runCatching { donations.send(offer, amount, message) } }

    fun getCurrentUserBlocking(): IwaraAuthor = readMyProfile().author

    internal fun myProfile(callback: (Result<MyProfile>) -> Unit) =
        enqueue(callback) { runCatching { readMyProfile() } }

    private fun readMyProfile(): MyProfile {
        if (!isLoggedIn()) throw IOException("请先登录 Iwara")
        val revision = SecureSessionStore.accountRevision
        val root = getJsonObject("$apiRoot/user", requireAuth = true)
        val user = root.optJSONObject("user") ?: throw IOException("无法读取当前账号")
        val author = parseAuthor(user, root.optJSONObject("profile")?.optString("body").orEmpty())
        synchronized(SecureSessionStore.accountLock) {
            check(revision == SecureSessionStore.accountRevision && isLoggedIn()) { "登录状态已改变" }
            if (author.id.isNotBlank()) session.putSecret("verified_user_id", author.id)
        }
        return MyProfile(author, root.wuraBalance(), revision)
    }

    internal fun redeemVoucher(profile: MyProfile, code: String, callback: (Result<Unit>) -> Unit) {
        enqueue(callback) { runCatching {
            fun verifyOwner() {
                if (closed || !profile.isCurrent(currentLoginId()) || !isLoggedIn())
                    throw AccountFailure(R.string.wallet_owner_changed)
            }
            verifyOwner()
            val auth = ensureAccessTokenBlocking() ?: throw AccountFailure(R.string.account_expired)
            val requests = AccountRequests(apiRoot, client)
            val wallet = VoucherRedemption(requests)
            wallet.redeem(profile.author.id, auth, code, ::verifyOwner)
        } }
    }

    fun getFollowingUsers(userId: String, page: Int = 0, callback: (Result<FollowingPage>) -> Unit) {
        enqueue(callback) { runCatching { getFollowingPageBlocking(userId, page) } }
    }

    fun getFollowers(userId: String, page: Int = 0, callback: (Result<FollowingPage>) -> Unit) {
        enqueue(callback) { runCatching { getFollowingPageBlocking(userId, page, followers = true) } }
    }

    fun getFollowingPageBlocking(userId: String, page: Int = 0, followers: Boolean = false): FollowingPage {
        // Iwara 会把列表 limit 截断到自己的上限，请求 100 也只会返回 50 条。
        // 之前用“返回条数 < 请求条数”判断结尾，于是关注超过 50 位时永远停在第一页。
        val relation = if (followers) "followers" else "following"
        val url = "$apiRoot/user/$userId/$relation".toHttpUrl().newBuilder()
            .addQueryParameter("page", page.toString())
            .addQueryParameter("limit", MAX_PAGE_LIMIT.toString()).build()
        val root = getJsonObject(url.toString(), requireAuth = true)
        val arr = root.optJSONArray("results") ?: JSONArray()
        val users = buildList {
            for (i in 0 until arr.length()) {
                val wrapper = arr.optJSONObject(i) ?: continue
                // 官网粉丝页读取 relation.follower，关注页读取 relation.user。
                // 关系自身也有 id，不能把它当作账号 ID。
                val field = if (followers) "follower" else "user"
                val user = wrapper.optJSONObject(field) ?: wrapper.takeIf { !it.has(field) && !it.has("user") && !it.has("follower") }
                    ?: continue
                val author = parseAuthor(user)
                if (author.id.isBlank() || author.id == "null" || author.username.isBlank() || author.username == "null") continue
                add(if (followers) author else author.copy(following = true))
            }
        }
        // 已注销/缺失账号仍占据服务端分页位置，不能让过滤后的数量截断后续页。
        return FollowingPage(users, root.optInt("count", -1), hasMorePages(root, page, arr.length()))
    }

    fun resolveSources(videoId: String, callback: (Result<List<VideoSource>>) -> Unit): java.io.Closeable =
        requestSources(videoId, null, callback)

    fun resolveSources(item: VideoItem, callback: (Result<List<VideoSource>>) -> Unit): java.io.Closeable =
        requestSources(item.id, item, callback)

    private fun requestSources(videoId: String, item: VideoItem?, callback: (Result<List<VideoSource>>) -> Unit): java.io.Closeable {
        val cancellation = RequestCancellation()
        val queuedAt = android.os.SystemClock.elapsedRealtime()
        synchronized(lifecycleLock) {
            if (!closed) {
                val epoch = requestEpoch.get()
                playbackIo.execute {
                    if (closed || epoch != requestEpoch.get() || cancellation.cancelled) return@execute
                    val started = android.os.SystemClock.elapsedRealtime()
                    requestPriority.set(RequestScheduler.Priority.PLAYBACK)
                    val result = try { cancellation.run { runCatching { resolveSourcesBlocking(videoId, item) } } }
                        finally { requestPriority.remove() }
                    PlaybackMetrics.sourceResolved(started - queuedAt, android.os.SystemClock.elapsedRealtime() - started,
                        result.isSuccess, cancellation.cancelled)
                    if (!closed && epoch == requestEpoch.get() && !cancellation.cancelled) callback(result)
                }
            }
        }
        // Cancels this video's live HTTP calls and makes queued work a no-op. Other pages and
        // metadata requests keep running, while the two playback workers are freed immediately.
        return java.io.Closeable { cancellation.cancel() }
    }
    fun resolvePreloadSources(videoId: String, item: VideoItem? = null, callback: (Result<List<VideoSource>>) -> Unit) {
        enqueue(callback) { runCatching { resolveSourcesBlocking(videoId, item) } }
    }

    fun resolveSourcesBlocking(videoId: String, item: VideoItem? = null): List<VideoSource> {
        val detail = getJsonObject("$apiRoot/video/$videoId", optionalAuth = true)
        // This detail request already carries personal status; reuse it instead of making a second request.
        parseVideo(detail)?.let { if (item?.id == it.id) item.mergeTextFrom(it) }
        val fileUrl = detail.optString("fileUrl")
        if (fileUrl.isBlank()) {
            val reason = when {
                detail.optBoolean("private", false) -> "仅限好友/授权用户观看"
                detail.optString("status").contains("processing", true) -> "视频仍在处理中"
                else -> extractMessage(detail.toString(), "没有可播放的视频源")
            }
            throw IOException(reason)
        }
        return resolveFileUrlBlocking(fileUrl).also { MediaCacheIdentity.registerFresh(videoId, it) }
    }

    fun resolveStream(videoId: String, quality: String = "highest", callback: (Result<String>) -> Unit) {
        enqueuePlayback(callback) { runCatching {
            val sources = resolveSourcesBlocking(videoId)
            chooseSource(sources, quality)?.url ?: throw IOException("没有可播放清晰度")
        } }
    }

    fun chooseSource(sources: List<VideoSource>, quality: String): VideoSource? {
        if (sources.isEmpty()) return null
        if (quality == "highest") return sources.maxByOrNull { it.score }
        val exact = sources.firstOrNull { it.name.equals(quality, ignoreCase = true) }
        if (exact != null) return exact
        val target = Regex("(\\d+)").find(quality)?.groupValues?.getOrNull(1)?.toIntOrNull()
        if (target != null) return sources.minByOrNull { kotlin.math.abs(it.score.coerceAtMost(9999) - target) }
        return sources.maxByOrNull { it.score }
    }

    private fun resolveFileUrlBlocking(fileUrl: String): List<VideoSource> {
        val parsed = fileUrl.toHttpUrlOrNull() ?: throw IOException("错误的 fileUrl")
        val expires = parsed.queryParameter("expires") ?: throw IOException("fileUrl 缺少 expires")
        val fileId = parsed.pathSegments.lastOrNull()?.takeIf { it.isNotBlank() } ?: throw IOException("fileUrl 缺少文件 ID")
        val key = "${fileId}_${expires}_mSvL05GfEmeEmsEYfGCnVpEjYgTJraJN"
        val sha = MessageDigest.getInstance("SHA-1").digest(key.toByteArray()).joinToString("") { "%02x".format(it) }
        val request = baseRequest(fileUrl).header("X-Version", sha).get().build()
        return readResponse(request) { response, raw ->
            if (!response.isSuccessful) throw IOException("视频源 HTTP ${response.code}")
            val arr = JSONArray(raw)
            val out = ArrayList<VideoSource>()
            for (i in 0 until arr.length()) {
                val source = arr.optJSONObject(i) ?: continue
                val src = source.optJSONObject("src") ?: continue
                val rawUrl = src.optString("download").takeIf { it.isNotBlank() } ?: src.optString("view").takeIf { it.isNotBlank() } ?: continue
                val name = source.optString("name", "Unknown")
                val resolution = Regex("(\\d+)").find(name)?.groupValues?.getOrNull(1)?.toIntOrNull()
                val score = when { name.equals("source", true) -> 10000; resolution != null -> resolution; else -> 0 }
                val normalized = if (rawUrl.startsWith("//")) "https:$rawUrl" else rawUrl
                out += VideoSource(name, normalized, score)
            }
            if (out.isEmpty()) throw IOException("服务器未返回可播放视频源")
            out.distinctBy { it.url }.sortedByDescending { it.score }
        }
    }

    private class ApiHttpException(val status: Int, message: String) : IOException(message)

    private fun getJsonObject(url: String, optionalAuth: Boolean = false, requireAuth: Boolean = false): JSONObject {
        if (requireAuth && ensureAccessTokenBlocking().isNullOrBlank()) throw IOException("登录已失效，请重新登录")
        val shouldAuthenticate = requireAuth || (optionalAuth && isLoggedIn())
        val snapshot = likeStates.snapshot()
        val request = baseRequest(url, authenticated = shouldAuthenticate).get().build()
        likeRead.remove()
        return readResponse(request) { response, raw ->
            if (!response.isSuccessful) {
                if (response.code == 401 && (optionalAuth || requireAuth)) session.accessToken = null
                throw ApiHttpException(response.code, extractMessage(raw, "HTTP ${response.code}"))
            }
            likeRead.set(LikeRead(snapshot, request.header("Authorization") != null,
                request.url.encodedPath.matches(Regex(".*/video/[^/]+"))))
            JSONObject(raw)
        }
    }

    private fun parseVideoPage(root: JSONObject): List<VideoItem> = parseVideoListPage(root).videos

    private fun parseVideoListPage(root: JSONObject, page: Int = 0, requestedLimit: Int? = null): VideoListPage {
        val results = root.optJSONArray("results") ?: JSONArray()
        val list = ArrayList<VideoItem>()
        for (i in 0 until results.length()) parseVideo(results.optJSONObject(i))?.let { list += it }
        val more = requestedLimit?.let { hasMorePages(root, page, results.length(), it) }
        return VideoListPage(list, root.optInt("count", -1), more)
    }

    private fun parseVideo(o: JSONObject?): VideoItem? {
        o ?: return null
        val id = o.optString("id")
        if (id.isBlank()) return null
        val user = o.optJSONObject("user")
        val tagsJson = o.optJSONArray("tags")
        val tags = mutableListOf<String>()
        if (tagsJson != null) for (j in 0 until tagsJson.length()) {
            val tagObj = tagsJson.optJSONObject(j)
            val tag = tagObj?.optString("id")?.takeIf { it.isNotBlank() }
                ?: tagObj?.optString("name")?.takeIf { it.isNotBlank() }
            if (tag != null) tags += tag
        }
        val created = try {
            o.optString("createdAt").takeIf { it.isNotBlank() }?.let { Instant.parse(it).toEpochMilli() } ?: 0L
        } catch (_: Exception) { 0L }
        val thumbnailUrl = buildThumbnailUrl(o)
        return VideoItem(
            id = id,
            title = o.optString("title", "Untitled"),
            author = user?.optString("name")?.takeIf { it.isNotBlank() }
                ?: user?.optString("username")?.takeIf { it.isNotBlank() }
                ?: "Iwara",
            tags = tags,
            likes = o.optInt("numLikes", 0),
            views = o.optInt("numViews", 0),
            createdAt = created,
            liked = o.optBoolean("liked", false),
            authorId = user?.optString("id").orEmpty(),
            authorUsername = user?.optString("username").orEmpty(),
            authorAvatarUrl = user?.let(::buildAvatarUrl).orEmpty(),
            authorFollowing = knownFollowing(user?.optString("id").orEmpty()) ?: (user?.optBoolean("following") == true),
            isPrivate = o.optBoolean("private", false),
            status = o.optString("status"),
            thumbnailUrl = thumbnailUrl,
            description = o.optString("body").takeIf { it != "null" }.orEmpty(),
            likeStateAccount = likeRead.get()?.snapshot?.account
        ).also { item ->
            likeRead.get()?.let { read ->
                val statusKnown = o.has("liked") && !o.isNull("liked")
                if (read.authenticated)
                    likeStates.observe(read.snapshot, item, read.detail && statusKnown, o.has("numLikes"), statusKnown)
            }
            likeStates.apply(item)
        }
    }

    private fun buildThumbnailUrl(video: JSONObject): String {
        val custom = video.optJSONObject("customThumbnail")
        if (custom != null) {
            val customId = custom.optString("id")
            val customName = custom.optString("name")
            if (customId.isNotBlank() && customName.isNotBlank()) {
                return "$imageRoot/image/thumbnail/$customId/${UriEncoder.encodePathSegment(customName)}"
            }
        }
        val file = video.optJSONObject("file")
        val fileId = file?.optString("id").orEmpty()
        if (fileId.isBlank()) return ""
        val frame = video.optInt("thumbnail", 0).coerceAtLeast(0).toString().padStart(2, '0')
        return "$imageRoot/image/thumbnail/$fileId/thumbnail-$frame.jpg"
    }

    private fun parseAuthor(user: JSONObject, body: String = "", followers: Int = -1): IwaraAuthor = IwaraAuthor(
        id = user.optString("id"),
        name = user.optString("name").ifBlank { user.optString("username") },
        username = user.optString("username"),
        description = body.takeUnless { it.trim().equals("null", ignoreCase = true) }.orEmpty(),
        avatarUrl = buildAvatarUrl(user),
        following = user.optBoolean("following", false),
        friend = user.optBoolean("friend", false),
        friendStatus = if (user.optBoolean("friend", false)) "friends" else "none",
        followers = if (followers >= 0) followers else followerCount(user),
        creatorProgram = user.opt("creatorProgram") == true
    )

    /**
     * 关注（粉丝）数。不同接口把它放在不同层级、用过不同字段名，按顺序试一遍；
     * 都没有就返回 -1，排序时当作未知。布尔值的同名字段（比如“他是否关注了我”）
     * 取不出整数，会自动跳过。
     */
    private fun followerCount(vararg sources: JSONObject?): Int {
        for (source in sources) {
            if (source == null) continue
            for (key in FOLLOWER_KEYS) {
                if (!source.has(key)) continue
                val value = source.optInt(key, -1)
                if (value >= 0) return value
            }
        }
        return -1
    }

    /**
     * 还有没有下一整页。用服务端真实生效的 limit 和总数判断，而不是我们请求的 limit：
     * 请求 100 也只会返回 50，按“返回条数 < 请求条数”判断会永远停在第一页。
     */
    private fun hasMorePages(root: JSONObject, page: Int, received: Int, requestedLimit: Int = MAX_PAGE_LIMIT): Boolean {
        if (received <= 0) return false
        val served = root.optInt("limit", requestedLimit).coerceAtLeast(1)
        val total = root.optInt("count", -1)
        return if (total >= 0) (page + 1) * served < total else received >= served
    }

    private fun buildAvatarUrl(user: JSONObject): String {
        val avatar = user.optJSONObject("avatar") ?: return ""
        val avatarId = avatar.optString("id")
        val name = avatar.optString("name")
        if (avatarId.isBlank() || name.isBlank()) return ""
        val file = if (name.contains('.')) name else "$name.jpg"
        return "$imageRoot/image/avatar/$avatarId/${UriEncoder.encodePathSegment(file)}"
    }

    private fun Response.errorMessage(raw: String, fallback: String): String =
        if (code == 451) restrictedMessage() else extractMessage(raw, fallback)

    private fun extractMessage(raw: String, fallback: String): String {
        return try { JSONObject(raw).optString("message").takeIf { it.isNotBlank() } ?: fallback } catch (_: Exception) { fallback }
    }

    fun close() {
        synchronized(lifecycleLock) {
            if (closed) return
            closed = true
            io.shutdownNow(); playbackIo.shutdownNow()
        }
        HttpClientCleanup.close(client)
    }

    companion object {
        const val DEFAULT_API_ROOT = "https://apiq.iwara.tv"

        /** Preserve HTTP-vs-transport classification even when an error body omits its status. */
        internal fun isHttpFailure(error: Throwable): Boolean = error is ApiHttpException

        internal fun httpStatus(error: Throwable?): Int? =
            generateSequence(error) { it.cause }.take(8).firstNotNullOfOrNull {
                when (it) {
                    is ApiHttpException -> it.status
                    is PlaylistHttpException -> it.status
                    is androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException -> it.responseCode
                    else -> null
                }
            }

        internal fun restrictedMessage() = UiText.text(R.string.access_restricted,
            "访问受限（HTTP 451）\n当前网络或所在地区可能因法律规定无法访问此内容。")

        private val RETRYABLE_HTTP = setOf(408, 502, 503, 504)
        internal fun isTransportFailure(error: Throwable): Boolean =
            error is java.util.concurrent.TimeoutException || error is java.net.SocketTimeoutException || error is java.net.SocketException ||
                error is java.net.UnknownHostException || error is java.io.EOFException ||
                error is java.io.InterruptedIOException && error.message == "timeout"

        /** Iwara 列表接口的服务端上限，请求更大的 limit 也只会返回这么多。 */
        const val MAX_PAGE_LIMIT = 50

        /** 同时在飞的接口请求上限，以及同一台主机的上限（OkHttp 默认是 64 / 5）。 */
        internal const val MAX_CONCURRENT_REQUESTS = 16
        internal const val MAX_CONCURRENT_PER_HOST = 8

        /** 关注（粉丝）数在各个接口里用过的字段名。 */
        private val FOLLOWER_KEYS = listOf("numFollowers", "followers", "followerCount")

        /** 服务端错误码（形如 `errors.privateVideo`）对应的说法。 */
        private val CODE_REASONS = mapOf(
            "errors.privateVideo" to "视频已被作者设为私密",
            "errors.notFound" to "内容已被删除或不存在",
            "errors.videoNotFound" to "视频已被删除或不存在",
            "errors.userNotFound" to "找不到这个作者",
            "errors.unauthorized" to "需要登录后才能查看",
            "errors.tokenExpired" to "登录已过期，请重新登录",
            "errors.forbidden" to "没有权限查看",
            "errors.tooManyRequests" to "请求太频繁，稍后再试",
            "errors.rateLimit" to "请求太频繁，稍后再试",
            "errors.serverError" to "Iwara 服务器处理这次请求时出错，稍后再试或换个关键词",
            "errors.internalServerError" to "Iwara 服务器处理这次请求时出错，稍后再试或换个关键词",
            "errors.maintenance" to "Iwara 正在维护，稍后再试",
            "errors.badRequest" to "Iwara 不接受这次请求，换个关键词或写法再试",
            "errors.invalidRequest" to "Iwara 不接受这次请求，换个关键词或写法再试",
            "errors.invalidParams" to "Iwara 不接受这次请求的参数，换个关键词或写法再试"
        )

        /**
         * 把失败原因翻成能看懂的话：服务端错误码、纯 HTTP 状态码、连不上网的异常各有说法，
         * 本来就是中文的提示原样用，实在认不出的错误码也带一句解释而不是光甩一个码。
         */
        fun explainError(error: Throwable): String {
            if (httpStatus(error) == 451) return restrictedMessage()
            val raw = error.message?.trim().orEmpty()
            CODE_REASONS[raw]?.let { return it }
            networkReason(error, raw)?.let { return it }
            if (raw.isBlank()) return "未知错误（${error.javaClass.simpleName}）"
            // 已经是中文提示（比如“请先登录 Iwara”）就原样用。
            if (raw.any { it.code in 0x4E00..0x9FFF }) return raw
            httpReason(raw)?.let { return it }
            if (raw.startsWith("errors.")) return "Iwara 拒绝了这次请求（${raw.removePrefix("errors.")}）"
            return raw
        }

        /** 只剩一个状态码的失败（服务端没给错误码时的兜底消息）。 */
        private fun httpReason(raw: String): String? {
            val code = Regex("^HTTP (\\d{3})$").find(raw)?.groupValues?.get(1)?.toIntOrNull() ?: return null
            return when (code) {
                400 -> "Iwara 不接受这次请求（HTTP 400），换个关键词或写法再试"
                401 -> "需要登录后才能查看（HTTP 401）"
                403 -> "没有权限查看，或该内容在当前地区不可用（HTTP 403）"
                404 -> "内容不存在或已被删除（HTTP 404）"
                429 -> "请求太频繁，稍后再试（HTTP 429）"
                451 -> restrictedMessage()
                in 500..599 -> "Iwara 服务器出错（HTTP $code），稍后再试"
                else -> "Iwara 返回了 HTTP $code"
            }
        }

        /** 压根没连上服务端的失败：异常类名往往比消息更能说明问题，一起看。 */
        private fun networkReason(error: Throwable, message: String): String? {
            val causes = generateSequence(error) { it.cause }.take(5)
            val text = message + " " + causes.joinToString(" ") { it.javaClass.simpleName }
            fun has(vararg keys: String) = keys.any { text.contains(it, ignoreCase = true) }
            return when {
                has("UnknownHost", "Unable to resolve host", "No address associated") ->
                    "连不上 iwara.tv（域名解析失败），请检查网络或代理 / VPN"
                has("timeout", "timed out") -> "连接 Iwara 超时，请稍后再试或检查代理 / VPN"
                has("SSL", "Handshake") -> "与 Iwara 的加密连接建立失败，请检查代理 / VPN"
                has("Connection reset", "ECONNRESET", "Connection refused", "Network is unreachable",
                    "connection abort", "Failed to connect") ->
                    "连不上 Iwara，请检查代理 / VPN 是否已开启并对本应用生效"
                else -> null
            }
        }
    }
}

internal object UriEncoder {
    fun encodePath(value: String): String = java.net.URLEncoder.encode(value, "UTF-8").replace("+", "%20")
    fun encodePathSegment(value: String): String = java.net.URLEncoder.encode(value, "UTF-8")
        .replace("+", "%20")
        .replace("%2F", "/")
}
