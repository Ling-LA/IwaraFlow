package com.ling.iwaraflow

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.util.concurrent.Executors

/** 一条下载记录：哪个视频、哪个清晰度、系统下载器给的编号。 */
data class DownloadRecord(val item: VideoItem, val quality: String, val downloadId: Long)

/** 用户明确拉黑的作者 / 标签。不随时间衰减，也不会滚出行为窗口。 */
data class MutedEntities(
    val authors: Set<String> = emptySet(),
    val authorIds: Set<String> = emptySet(),
    val tags: Set<String> = emptySet()
)

// SQLiteOpenHelper only implements AutoCloseable on newer Android versions.
class HistoryStore(context: Context, private val profileFile: String? = null) : SQLiteOpenHelper(context, profileFile ?: "iwaraflow.db", null, 14), java.io.Closeable {
    /**
     * **UI 线程不写库**。划一条视频要写好几笔（观看记录、行为、已看标记），
     * 而这些方法都是 `@Synchronized` 的——和后台算画像抢同一把锁，用久了就是划走那一下的微卡顿。
     * 写操作都排到这一条线程上，顺序照旧（单线程），只是不再挡住手势。
     */
    private val writes = Executors.newSingleThreadExecutor { r ->
        Thread(r, "IwaraFlow-history-write").apply { isDaemon = true }
    }
    @Volatile private var closed = false
    private val appPrefs = AppPrefs(context.applicationContext)
    fun invalidateInterests() = notifyInterestChanged()
    private val appContext = context.applicationContext
    internal val likeStates = appPrefs.likeStates
    private val profiles = java.util.concurrent.ConcurrentHashMap<String, HistoryStore>()
    private val queuedScope = ThreadLocal<String>()
    private fun interestScope(): String = queuedScope.get() ?: if (appPrefs.isolateInterests) {
        java.security.MessageDigest.getInstance("SHA-256").digest(accountId.ifBlank { "anonymous" }.toByteArray())
            .joinToString("") { "%02x".format(it) }
    } else ""
    internal val interestDatabase: SQLiteDatabase get() {
        val scope = interestScope()
        return if (profileFile != null || scope.isBlank()) writableDatabase
        else profiles.computeIfAbsent(scope) { HistoryStore(appContext, "interest_$scope.db") }.writableDatabase
    }
    private val queuedLibrary = ThreadLocal<String?>()
    private fun libraryScope(): String = queuedLibrary.get() ?: if (appPrefs.isolateLibrary) {
        java.security.MessageDigest.getInstance("SHA-256").digest(accountId.ifBlank { "anonymous" }.toByteArray())
            .joinToString("") { "%02x".format(it) }
    } else ""
    internal val libraryDatabase: SQLiteDatabase get() {
        val scope = libraryScope()
        return if (profileFile != null || scope.isBlank()) writableDatabase
        else profiles.computeIfAbsent("library_$scope") { HistoryStore(appContext, "library_$scope.db") }.writableDatabase
    }

    private val systemAdjustments get() = appContext.getSharedPreferences(
        "system_interest_adjustments" + interestScope().let { if (it.isBlank()) "" else "_$it" }, Context.MODE_PRIVATE)
    private val interestMetadata = context.getSharedPreferences("interest_metadata", Context.MODE_PRIVATE)
    val interestRevision: Long get() = interestMetadata.getLong("revision", 0L)
    private fun notifyInterestChanged() { interestMetadata.edit().putLong("revision", interestRevision + 1L).apply() }

    fun systemTagMultipliers(): Map<String, Double> = systemAdjustments.all.mapNotNull { (key, value) ->
        (value as? Float)?.let { key to it.toDouble().coerceIn(0.0, 1.5) }
    }.toMap()

    fun setSystemTagMultiplier(tag: String, multiplier: Double) {
        require(multiplier.isFinite() && multiplier in 0.0..1.5)
        systemAdjustments.edit().putFloat(SearchQuery.canonicalTag(tag), multiplier.toFloat()).apply()
        notifyInterestChanged()
    }

    fun systemTagScores(): Map<String, Double> = preferenceProfileAt(System.currentTimeMillis(), false).tagWeights
    fun tagEvidence(): InterestEvidence {
        val evidence = InterestEvidence()
        interestDatabase.query("interactions", arrayOf("video_id", "author_id", "author", "tags"),
            "weight>0 AND action<>? AND $ACCOUNT_SCOPE", arrayOf(ACTION_SEARCH, accountId), null, null, "created_at DESC", PROFILE_ROWS.toString()).use { c ->
            while (c.moveToNext()) evidence.observe(c.getString(0), c.getString(1).ifBlank { c.getString(2) }, splitTags(c.getString(3)))
        }
        return evidence
    }


    /**
     * 当前登录的 Iwara 账号 id，页面在启动和登录时写进来（见 [AppPrefs.accountId]）。
     *
     * 决定云端点赞和已看标记的范围；开启按账号隔离兴趣后，也选择该账号的兴趣库。
     * 收藏与浏览历史默认设备共享，可独立开启账号隔离。空串使用匿名库。
     * 构造时直接从偏好里读一份，这样每个页面各自 new 出来的库都已经知道现在是谁。
     */
    private val queuedAccount = ThreadLocal<String>()
    @Volatile private var activeAccount: String = runCatching {
        context.getSharedPreferences(AppPrefs.FILE, Context.MODE_PRIVATE)
            .getString(AppPrefs.KEY_ACCOUNT_ID, "").orEmpty()
    }.getOrDefault("")
    var accountId: String
        get() = queuedAccount.get() ?: activeAccount
        set(value) { activeAccount = value }

    /** 把一次写库交给写线程。页面已经销毁（写队列关掉了）就丢掉，不抛异常。 */
    fun post(block: () -> Unit) {
        if (closed) return
        // shutdown 之后排队的写照旧跑完（close 会等它们），只有新来的才丢。
        val scope = interestScope()
        val library = libraryScope()
        val account = accountId
        runCatching { writes.execute {
            queuedScope.set(scope); queuedLibrary.set(library); queuedAccount.set(account)
            try { runCatching { block() }.onFailure { reportWriteFailure(it) } }
            finally { queuedScope.remove(); queuedLibrary.remove(); queuedAccount.remove() }
        } }.onFailure { reportWriteFailure(it) }
    }

    private fun reportWriteFailure(error: Throwable) {
        NavigationDiagnostics.note(appContext, "local write failed: ${error.javaClass.simpleName}")
    }

    /** 划走 / 点赞这些都发生在 UI 线程上，写库交给写线程。 */
    fun recordInteractionAsync(item: VideoItem, action: String, weight: Double) =
        if (!appPrefs.privateBrowsing) post { recordInteraction(item, action, weight) } else Unit

    /** An already-liked double tap is a small local preference signal, never another API like. */
    fun recordExtraLikeAsync(item: VideoItem, complete: (Boolean) -> Unit = {}) {
        val snapshot = likeStates.snapshot()
        val copy = item.copy(tags = item.tags.toList())
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        if (appPrefs.privateBrowsing || closed) { main.post { complete(false) }; return }
        post {
            val added = runCatching {
                likeStates.isCurrent(snapshot) && snapshot.account == accountId && recordExtraLike(copy)
            }.getOrDefault(false)
            main.post { complete(added) }
        }
    }

    /** A durable unique key survives interaction trimming, replays and account switches. */
    @Synchronized
    internal fun recordExtraLike(item: VideoItem): Boolean {
        if (appPrefs.privateBrowsing || accountId.isBlank() || item.id.isBlank() ||
            !likeStates.apply(item).liked || item.likeStateAccount != accountId) return false
        // Always use the main DB: toggling per-account interest isolation cannot earn it twice.
        val added = writableDatabase.insertWithOnConflict("extra_like_signals", null, ContentValues().apply {
            put("account_id", accountId); put("video_id", item.id)
            put("author", item.author.lowercase()); put("author_id", item.authorId)
            put("tags", item.tags.map(SearchQuery::canonicalTag).distinct().joinToString("\u001F"))
            put("created_at", System.currentTimeMillis()); put("active", 1)
        }, SQLiteDatabase.CONFLICT_IGNORE) != -1L
        if (added) notifyInterestChanged()
        return added
    }

    /** Reset the signal without resetting the once-per-video allowance. */
    fun clearExtraLikeSignals() {
        writableDatabase.update("extra_like_signals", ContentValues().apply { put("active", 0) },
            "account_id=?", arrayOf(accountId))
    }

    fun recordWatchAsync(item: VideoItem, positionMs: Long, durationMs: Long, completed: Boolean) =
        if (!appPrefs.privateBrowsing) post { recordWatch(item, positionMs, durationMs, completed) } else Unit

    fun markSeenAsync(videoId: String) { if (!appPrefs.privateBrowsing) post { markSeen(videoId) } }

    /** 收藏状态 UI 立刻就要用，所以先在调用线程上改好，落库再排队。 */
    fun setLocalFavoriteAsync(item: VideoItem, enabled: Boolean, complete: (Result<Unit>) -> Unit = {}) {
        val old = item.localFavorite
        item.localFavorite = enabled
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        fun deliver(result: Result<Unit>) { main.post {
            if (result.isFailure) {
                item.localFavorite = old
                android.widget.Toast.makeText(appContext, "收藏未能保存，请检查存储空间后重试", android.widget.Toast.LENGTH_LONG).show()
            }
            complete(result)
        } }
        if (closed) { deliver(Result.failure(IllegalStateException("storage closed"))); return }
        val scope = interestScope()
        val library = libraryScope()
        val account = accountId
        runCatching { writes.execute {
            queuedScope.set(scope); queuedLibrary.set(library); queuedAccount.set(account)
            val result = try { runCatching { setLocalFavorite(item, enabled) } }
                finally { queuedScope.remove(); queuedLibrary.remove(); queuedAccount.remove() }
            result.onFailure { reportWriteFailure(it) }
            deliver(result)
        } }.onFailure { reportWriteFailure(it); deliver(Result.failure(it)) }
    }

    fun recordDownloadAsync(item: VideoItem, quality: String, id: Long) = post {
        runCatching { recordDownload(item, quality, id) }.onFailure { error ->
            reportWriteFailure(error)
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                android.widget.Toast.makeText(appContext, "下载已开始，但记录未能保存，可在系统下载器查看", android.widget.Toast.LENGTH_LONG).show()
            }
        }
    }

    /** 等写队列清空。关库前和用例里要用：不等的话读到的是写之前的状态。 */
    fun awaitWrites(timeoutMs: Long = AWAIT_WRITES_MS) {
        if (closed) return
        val done = java.util.concurrent.CountDownLatch(1)
        post { done.countDown() }
        runCatching { done.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS) }
    }

    override fun close() {
        synchronized(this) {
            if (closed) return
            closed = true
            writes.execute { profiles.values.forEach { it.close() }; profiles.clear(); super.close() }
            writes.shutdown()
        }
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            runCatching { writes.awaitTermination(AWAIT_WRITES_MS, java.util.concurrent.TimeUnit.MILLISECONDS) }
        }
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE history(
                video_id TEXT PRIMARY KEY,
                title TEXT NOT NULL,
                author TEXT NOT NULL,
                tags TEXT NOT NULL,
                last_position INTEGER NOT NULL DEFAULT 0,
                duration INTEGER NOT NULL DEFAULT 0,
                watched_at INTEGER NOT NULL,
                completed INTEGER NOT NULL DEFAULT 0
            )""".trimIndent()
        )
        db.execSQL(
            """CREATE TABLE favorites(
                video_id TEXT PRIMARY KEY,
                title TEXT NOT NULL,
                author TEXT NOT NULL,
                tags TEXT NOT NULL,
                created_at INTEGER NOT NULL
            )""".trimIndent()
        )
        db.execSQL(
            """CREATE TABLE interactions(
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                video_id TEXT NOT NULL,
                action TEXT NOT NULL,
                author TEXT NOT NULL,
                tags TEXT NOT NULL,
                weight REAL NOT NULL,
                created_at INTEGER NOT NULL,
                author_id TEXT NOT NULL DEFAULT '',
                account_id TEXT NOT NULL DEFAULT '',
                title_features TEXT NOT NULL DEFAULT '',
                body_features TEXT NOT NULL DEFAULT ''
            )""".trimIndent()
        )
        db.execSQL(
            """CREATE TABLE seen_videos(
                video_id TEXT PRIMARY KEY,
                first_seen_at INTEGER NOT NULL,
                last_seen_at INTEGER NOT NULL,
                account_id TEXT NOT NULL DEFAULT ''
            )""".trimIndent()
        )
        db.execSQL(DOWNLOADS_TABLE)
        db.execSQL(MUTED_TABLE)
        db.execSQL(IMPRESSIONS_TABLE)
        db.execSQL(IMPRESSIONS_INDEX)
        db.execSQL(PREFERENCE_TABLE)
        db.execSQL(MANUAL_TAG_TABLE)
        db.execSQL(EXTRA_LIKE_TABLE)
        db.execSQL(EXTRA_LIKE_INDEX)
        db.execSQL("CREATE INDEX idx_history_time ON history(watched_at DESC)")
        db.execSQL("CREATE INDEX idx_interactions_time ON interactions(created_at DESC)")
        db.execSQL("CREATE INDEX idx_seen_last_time ON seen_videos(last_seen_at DESC)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 13) {
            val columns = db.rawQuery("PRAGMA table_info(interactions)", null).use { c ->
                buildSet { while (c.moveToNext()) add(c.getString(c.getColumnIndexOrThrow("name"))) }
            }
            for (column in listOf("title_features", "body_features")) if (column !in columns)
                db.execSQL("ALTER TABLE interactions ADD COLUMN $column TEXT NOT NULL DEFAULT ''")
        }
        if (oldVersion < 12) { db.execSQL(EXTRA_LIKE_TABLE); db.execSQL(EXTRA_LIKE_INDEX) }
        if (oldVersion < 11) db.execSQL(MANUAL_TAG_TABLE)
        if (oldVersion < 2) {
            try {
                db.execSQL("ALTER TABLE history ADD COLUMN completed INTEGER NOT NULL DEFAULT 0")
            } catch (_: Throwable) { }
        }
        if (oldVersion < 3) {
            db.execSQL(
                """CREATE TABLE IF NOT EXISTS seen_videos(
                    video_id TEXT PRIMARY KEY,
                    first_seen_at INTEGER NOT NULL,
                    last_seen_at INTEGER NOT NULL
                )""".trimIndent()
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_seen_last_time ON seen_videos(last_seen_at DESC)")
            db.execSQL(
                """INSERT OR IGNORE INTO seen_videos(video_id, first_seen_at, last_seen_at)
                   SELECT video_id, watched_at, watched_at FROM history""".trimIndent()
            )
        }
        if (oldVersion < 4) db.execSQL(DOWNLOADS_TABLE)
        if (oldVersion < 5) {
            // 4 → 5：下载记录带上作者 id / 用户名 / 简介，已下载的视频离线也能进作者主页、看简介。
            // 从 <4 直接升上来的表建出来就带这几列，ALTER 会报重复，所以逐条兜住。
            for (column in listOf("author_id TEXT NOT NULL DEFAULT ''", "author_username TEXT NOT NULL DEFAULT ''", "description TEXT NOT NULL DEFAULT ''")) {
                try { db.execSQL("ALTER TABLE downloads ADD COLUMN $column") } catch (_: Throwable) { }
            }
        }
        if (oldVersion < 6) {
            // 5 → 6：行为记录带上作者 id，画像才能按作者 id 去召回作品。
            try { db.execSQL("ALTER TABLE interactions ADD COLUMN author_id TEXT NOT NULL DEFAULT ''") } catch (_: Throwable) { }
        }
        if (oldVersion < 7) {
            // 6 → 7：「不感兴趣：作者 / 标签」搬进自己的表。
            // 以前它只是 interactions 里的一行，而那张表是滚动窗口（只留最近 3000 条、
            // 画像只读最近 2000 条）——刷得够多，几个月前拉黑的作者就会悄悄回到推荐里。
            // 拉黑是**显式**的意思表示，只有兴趣管理里的“恢复”能解除，不该被时间冲掉。
            db.execSQL(MUTED_TABLE)
            backfillMutes(db)
        }
        if (oldVersion < 8) {
            // 7 → 8：从云端导进来的数据挂到账号上。
            // 以前官方点赞和同步进来的已看标记都是设备级的，换个账号登录，
            // 上一个账号的点赞还在当口味用，它点过的视频对新账号也算“已看”。
            for (table in listOf("interactions", "seen_videos")) {
                try { db.execSQL("ALTER TABLE $table ADD COLUMN account_id TEXT NOT NULL DEFAULT ''") } catch (_: Throwable) { }
            }
            // 已经存在的官方点赞种子不知道属于谁，留着就等于继续串。直接删掉，
            // 下次同步会在正确的账号下重新种一遍（页面会把 likedSyncAt 清零）。
            try { db.execSQL("DELETE FROM interactions WHERE action='$ACTION_CLOUD_LIKE'") } catch (_: Throwable) { }
        }
        if (oldVersion < 9) {
            // 8 → 9：推荐曝光表。诊断指标以前是从全局行为表算的，而播放器是所有页面共用的——
            // 在作者页看一小时同一个作者，那些观看也会算进“推荐质量”。现在按曝光记，
            // 带上来源、名次、推荐理由和**真实播放时长**，指标只看推荐流那一部分。
            db.execSQL(IMPRESSIONS_TABLE)
            db.execSQL(IMPRESSIONS_INDEX)
        }
        if (oldVersion < 10) {
            // 9 → 10：长期口味单独存一张聚合表。
            // 以前画像只看最近 2000 条行为，一个重度用户做完 2000 次别的操作之后，
            // 多年的老兴趣不是自然衰减到 0，而是**直接滚出查询窗口**，一夜之间消失。
            // 现在每发生一次行为就往聚合表里累加（旧分先按时间衰减），老兴趣只会慢慢淡掉。
            db.execSQL(PREFERENCE_TABLE)
            backfillPreferences(db)
        }
        val hasSavedTitles = db.rawQuery("SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name IN ('history','favorites')", null)
            .use { it.moveToFirst(); it.getInt(0) == 2 }
        if (oldVersion < 14) {
            val columns = db.rawQuery("PRAGMA table_info(recommendation_impressions)", null).use { c ->
                buildSet { while (c.moveToNext()) add(c.getString(1)) }
            }
            if ("text_score" !in columns) db.execSQL("ALTER TABLE recommendation_impressions ADD COLUMN text_score REAL")
            if (profileFile?.startsWith("interest_") == true) {
                db.execSQL("CREATE TABLE IF NOT EXISTS legacy_text_repair(cutoff INTEGER NOT NULL)")
                db.execSQL("INSERT INTO legacy_text_repair SELECT COALESCE(MAX(id),0) FROM interactions")
            }
        }
        if (oldVersion < 13 && hasSavedTitles) {
            // Reuse only titles already kept on this device; never fetch old descriptions.
            // Keep action, time and account unchanged, so migration creates no new signals.
            db.rawQuery("SELECT i.id, COALESCE(h.title, f.title, '') FROM interactions i " +
                "LEFT JOIN history h ON h.video_id=i.video_id LEFT JOIN favorites f ON f.video_id=i.video_id " +
                "ORDER BY i.created_at DESC LIMIT $PROFILE_ROWS", null).use { cursor ->
                while (cursor.moveToNext()) {
                    val title = cursor.getString(1)
                    if (title.isBlank()) continue
                    val features = ContentInterest.features(VideoItem("", title, "", emptyList(), 0))
                    db.update("interactions", ContentValues().apply {
                        put("title_features", features.title.joinToString("\u001f"))
                    }, "id=?", arrayOf(cursor.getLong(0).toString()))
                }
            }
        }
    }

    /** 把现有窗口里的行为折算进聚合画像，升级上来的用户不至于从零开始。 */
    private fun backfillPreferences(db: SQLiteDatabase) {
        val now = System.currentTimeMillis()
        runCatching {
            db.query(
                "interactions", arrayOf("author", "tags", "weight", "created_at", "author_id", "action"),
                null, null, null, null, "created_at DESC", PROFILE_ROWS.toString()
            ).use { c ->
                db.beginTransaction()
                try {
                    while (c.moveToNext()) {
                        val action = c.getString(5)
                        if (!countsTowardLongTerm(action)) continue
                        val at = c.getLong(3)
                        val weight = c.getDouble(2) * decayFactor(now - at)
                        applyPreferenceDeltas(
                            db, c.getString(0).orEmpty(), c.getString(4).orEmpty(),
                            splitTags(c.getString(1)), weight, now
                        )
                    }
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
            }
        }
    }

    /** 一条待写入的静音：类型、键、互为别名的另一个键、时间。 */
    private class MuteRow(val type: String, val key: String, val alias: String, val at: Long)

    /** 把老版本记在 interactions 里的「不感兴趣：作者 / 标签」搬进 [MUTED_TABLE]。 */
    private fun backfillMutes(db: SQLiteDatabase) {
        val rows = ArrayList<MuteRow>()
        runCatching {
            db.query(
                "interactions", arrayOf("author", "author_id", "tags", "action", "created_at"),
                "action IN (?, ?)", arrayOf(ACTION_DISLIKE_AUTHOR, ACTION_DISLIKE_TAG),
                null, null, null
            ).use { c ->
                while (c.moveToNext()) {
                    val at = c.getLong(4)
                    if (c.getString(3) == ACTION_DISLIKE_AUTHOR) {
                        val name = c.getString(0).orEmpty().lowercase()
                        val id = c.getString(1).orEmpty()
                        if (name.isNotBlank()) rows += MuteRow(MUTE_AUTHOR, name, id, at)
                        if (id.isNotBlank()) rows += MuteRow(MUTE_AUTHOR_ID, id, name, at)
                    } else {
                        splitTags(c.getString(2)).forEach { tag ->
                            rows += MuteRow(MUTE_TAG, tag.lowercase(), "", at)
                        }
                    }
                }
            }
        }
        if (rows.isEmpty()) return
        db.beginTransaction()
        try {
            rows.forEach { insertMute(db, it.type, it.key, it.at, it.alias) }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun insertMute(db: SQLiteDatabase, type: String, key: String, at: Long, alias: String = "") {
        val values = ContentValues().apply {
            put("type", type)
            put("entity_key", key)
            put("created_at", at)
            put("alias", alias)
        }
        if (db.insertWithOnConflict("muted_entities", null, values, SQLiteDatabase.CONFLICT_IGNORE) == -1L) {
            check(db.query("muted_entities", arrayOf("entity_key"), "type=? AND entity_key=?",
                arrayOf(type, key), null, null, null, "1").use { it.moveToFirst() }) { "mute write failed" }
        }
    }

    /**
     * 记一条永久静音。和 [recordInteraction] 里那条负反馈是两回事：
     * 那条只是把打分压下去（会随时间衰减、会滚出窗口），这条是硬屏蔽，只有“恢复”能删。
     */
    @Synchronized
    fun mute(type: String, key: String) {
        val value = key.trim().let { if (type == MUTE_AUTHOR_ID) it else if (type == MUTE_TAG) SearchQuery.canonicalTag(it) else it.lowercase() }
        if (value.isBlank()) return
        insertMute(interestDatabase, type, value, System.currentTimeMillis())
    }

    /**
     * 拉黑一个作者：名字和 id 各记一行，**互为别名**。
     * 兴趣管理里列出来的是名字，但拉黑时真正拦住内容的多半是 id（作者可能改名）；
     * 记下别名，按名字“恢复”时才能把 id 那一行也一起删掉。
     */
    @Synchronized
    fun muteAuthor(name: String, authorId: String) {
        val label = name.trim().lowercase()
        val id = authorId.trim()
        val db = interestDatabase
        val now = System.currentTimeMillis()
        if (label.isNotBlank()) insertMute(db, MUTE_AUTHOR, label, now, id)
        if (id.isNotBlank()) insertMute(db, MUTE_AUTHOR_ID, id, now, label)
    }

    /** 一个作者在 [MUTED_TABLE] 里的那一两行（名字 / id），传名字或 id 都查得到。 */
    @Synchronized
    fun authorMuteKeys(value: String): List<Pair<String, String>> {
        val key = value.trim()
        if (key.isBlank()) return emptyList()
        val out = ArrayList<Pair<String, String>>()
        runCatching {
            interestDatabase.query(
                "muted_entities", arrayOf("type", "entity_key"),
                "type IN (?, ?) AND (entity_key=? OR entity_key=? OR alias=? OR alias=?)",
                arrayOf(MUTE_AUTHOR, MUTE_AUTHOR_ID, key, key.lowercase(), key, key.lowercase()),
                null, null, null
            ).use { c -> while (c.moveToNext()) out += c.getString(0) to c.getString(1) }
        }
        return out
    }

    /** 解除一个作者的静音，名字和 id 传哪个都行：互为别名的两行一起删。 */
    @Synchronized
    fun unmuteAuthor(key: String): Int {
        val value = key.trim()
        if (value.isBlank()) return 0
        return interestDatabase.delete(
            "muted_entities",
            "type IN (?, ?) AND (entity_key=? OR entity_key=? OR alias=? OR alias=?)",
            arrayOf(MUTE_AUTHOR, MUTE_AUTHOR_ID, value, value.lowercase(), value, value.lowercase())
        )
    }

    /** 兴趣管理里的“恢复”：解除静音，返回删掉了几条。 */
    @Synchronized
    fun unmute(type: String, key: String): Int {
        val value = key.trim().let { if (type == MUTE_AUTHOR_ID) it else if (type == MUTE_TAG) SearchQuery.canonicalTag(it) else it.lowercase() }
        if (value.isBlank()) return 0
        if (type == MUTE_TAG) {
            val aliases = mutedEntities().tags.filter { SearchQuery.canonicalTag(it) == value }
            return aliases.sumOf { interestDatabase.delete("muted_entities", "type=? AND entity_key=?", arrayOf(type, it)) }
        }
        return interestDatabase.delete("muted_entities", "type=? AND entity_key=?", arrayOf(type, value))
    }

    /** 当前所有的硬屏蔽：作者名、作者 id、标签各一份。 */
    @Synchronized
    fun mutedEntities(): MutedEntities {
        val authors = HashSet<String>()
        val authorIds = HashSet<String>()
        val tags = HashSet<String>()
        runCatching {
            interestDatabase.query("muted_entities", arrayOf("type", "entity_key"), null, null, null, null, null)
                .use { c ->
                    while (c.moveToNext()) {
                        val key = c.getString(1).orEmpty()
                        if (key.isBlank()) continue
                        when (c.getString(0)) {
                            MUTE_AUTHOR -> authors += key
                            MUTE_AUTHOR_ID -> authorIds += key
                            MUTE_TAG -> tags += key
                        }
                    }
                }
        }
        return MutedEntities(authors, authorIds, tags)
    }

    /** 下载的时候记一笔，"已下载"那一页读的就是这张表。 */
    @Synchronized
    fun recordDownload(item: VideoItem, quality: String, downloadId: Long) {
        val values = ContentValues().apply {
            put("video_id", item.id)
            put("quality", quality)
            put("title", item.title)
            put("author", item.author)
            put("tags", item.tags.joinToString("\u001F"))
            put("download_id", downloadId)
            put("created_at", System.currentTimeMillis())
            put("author_id", item.authorId)
            put("author_username", item.authorUsername)
            put("description", item.description)
        }
        check(writableDatabase.insertWithOnConflict("downloads", null, values, SQLiteDatabase.CONFLICT_REPLACE) != -1L) { "download write failed" }
    }

    /**
     * 给已有的下载记录补上作者 id / 用户名 / 简介。旧版本下载的、或从系统下载器补录的记录
     * 没有这些字段，播放时联网拉到一次详情就回写，之后视频变私密或者离线也还能用。
     * 传空串的字段不覆盖已有的值。
     */
    @Synchronized
    fun updateDownloadDetail(videoId: String, authorId: String, authorUsername: String, description: String) {
        val values = ContentValues()
        if (authorId.isNotBlank()) values.put("author_id", authorId)
        if (authorUsername.isNotBlank()) values.put("author_username", authorUsername)
        if (description.isNotBlank()) values.put("description", description)
        if (values.size() == 0) return
        writableDatabase.update("downloads", values, "video_id=?", arrayOf(videoId))
    }

    @Synchronized
    fun downloadRecords(limit: Int = 300, offset: Int = 0, query: String = "", ascending: Boolean = false): List<DownloadRecord> {
        require(limit > 0 && offset >= 0)
        val selection = if (query.isBlank()) null else "instr(lower(title || ' ' || author || ' ' || tags), lower(?)) > 0"
        val args = selection?.let { arrayOf(query.trim()) }
        val direction = if (ascending) "ASC" else "DESC"
        val out = ArrayList<DownloadRecord>()
        readableDatabase.query(
            "downloads",
            arrayOf("video_id", "quality", "title", "author", "tags", "download_id", "author_id", "author_username", "description"),
            selection, args, null, null, "created_at $direction, download_id $direction", "$offset,$limit"
        ).use { c ->
            while (c.moveToNext()) {
                out += DownloadRecord(
                    item = VideoItem(
                        id = c.getString(0),
                        title = c.getString(2),
                        author = c.getString(3),
                        tags = splitTags(c.getString(4)),
                        likes = 0,
                        authorId = c.getString(6).orEmpty(),
                        authorUsername = c.getString(7).orEmpty(),
                        description = c.getString(8).orEmpty()
                    ),
                    quality = c.getString(1),
                    downloadId = c.getLong(5)
                )
            }
        }
        return out
    }

    fun downloadedQualities(videoId: String): List<String> =
        readableDatabase.query("downloads", arrayOf("quality"), "video_id=?", arrayOf(videoId), null, null, null)
            .use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getString(0)) } }

    fun downloadCount(query: String = ""): Int {
        val where = if (query.isBlank()) null else "instr(lower(title || ' ' || author || ' ' || tags), lower(?)) > 0"
        return readableDatabase.query("downloads", arrayOf("COUNT(*)"), where, where?.let { arrayOf(query.trim()) }, null, null, null)
            .use { it.moveToFirst(); it.getInt(0) }
    }

    @Synchronized
    fun forgetDownload(videoId: String, quality: String) {
        writableDatabase.delete("downloads", "video_id=? AND quality=?", arrayOf(videoId, quality))
    }

    @Synchronized
    fun recordWatch(item: VideoItem, positionMs: Long, durationMs: Long, completed: Boolean) {
        if (appPrefs.privateBrowsing) return
        val now = System.currentTimeMillis()
        val values = ContentValues().apply {
            put("video_id", item.id)
            put("title", item.title)
            put("author", item.author)
            put("tags", item.tags.joinToString("\u001F"))
            put("last_position", positionMs.coerceAtLeast(0))
            put("duration", durationMs.coerceAtLeast(0))
            put("watched_at", now)
            put("completed", if (completed) 1 else 0)
        }
        check(libraryDatabase.insertWithOnConflict("history", null, values, SQLiteDatabase.CONFLICT_REPLACE) != -1L) { "history write failed" }
        markSeen(item.id, now)
    }

    @Synchronized
    fun markSeen(videoId: String, timestamp: Long = System.currentTimeMillis()) {
        if (appPrefs.privateBrowsing) return
        if (videoId.isBlank()) return
        insertSeen(libraryDatabase, videoId, timestamp, "")
    }

    /**
     * 写一条已看。[account] 为空表示**这台设备上真的看过**（本机行为，永远算数）；
     * 非空表示这是从某个账号的云端数据同步进来的，只对那个账号算数。
     */
    private fun insertSeen(db: SQLiteDatabase, videoId: String, timestamp: Long, account: String) {
        val initial = ContentValues().apply {
            put("video_id", videoId)
            put("first_seen_at", timestamp)
            put("last_seen_at", timestamp)
            put("account_id", account)
        }
        db.insertWithOnConflict("seen_videos", null, initial, SQLiteDatabase.CONFLICT_IGNORE)
        val update = ContentValues().apply { put("last_seen_at", timestamp) }
        // 只更新时间：本机看过的那一行不该被后来的同步改成账号级，反过来也一样。
        check(db.update("seen_videos", update, "video_id=?", arrayOf(videoId)) > 0) { "seen write failed" }
    }

    /** 一次写入一批已看 ID：同步几百条官方点赞时按单条写会很慢。 */
    @Synchronized
    fun markSeen(
        videoIds: Collection<String>,
        timestamp: Long = System.currentTimeMillis(),
        account: String = ""
    ) {
        val ids = videoIds.filter { it.isNotBlank() }
        if (ids.isEmpty()) return
        val db = libraryDatabase
        db.beginTransaction()
        try {
            ids.forEach { id -> insertSeen(db, id, timestamp, account) }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    @Synchronized
    fun isSeen(videoId: String): Boolean {
        libraryDatabase.query(
            "seen_videos", arrayOf("video_id"), "video_id=? AND $ACCOUNT_SCOPE",
            arrayOf(videoId, accountId), null, null, null, "1"
        ).use { if (it.moveToFirst()) return true }

        libraryDatabase.query(
            "history", arrayOf("video_id"), "video_id=?", arrayOf(videoId),
            null, null, null, "1"
        ).use { return it.moveToFirst() }
    }

    @Synchronized
    fun setLocalFavorite(item: VideoItem, enabled: Boolean) {
        val db = libraryDatabase
        db.beginTransaction()
        try {
        if (enabled) {
            val values = ContentValues().apply {
                put("video_id", item.id)
                put("title", item.title)
                put("author", item.author)
                put("tags", item.tags.joinToString("\u001F"))
                put("created_at", System.currentTimeMillis())
            }
            check(db.insertWithOnConflict("favorites", null, values, SQLiteDatabase.CONFLICT_REPLACE) != -1L) { "favorite write failed" }
            markSeen(item.id)
        } else {
            db.delete("favorites", "video_id=?", arrayOf(item.id))
        }
        db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        item.localFavorite = enabled
    }

    /**
     * 一次问清一批视频的「看过没 / 收藏没」。
     *
     * 推荐候选分桶和首页装点原来是每条视频各查一次 `isSeen` 和 `isLocalFavorite`，
     * 几百条候选就是上千次 SQLite 查询，刷新推荐的延迟里有不少是耗在这上面的。
     * SQLite 的变量个数有上限，按 [STATUS_BATCH] 分批问。
     */
    @Synchronized
    fun loadStatuses(videoIds: Collection<String>): VideoStatuses {
        val ids = videoIds.filter { it.isNotBlank() }.distinct()
        if (ids.isEmpty()) return VideoStatuses(emptySet(), emptySet())
        val seen = HashSet<String>()
        val favorites = HashSet<String>()
        val db = libraryDatabase
        ids.chunked(STATUS_BATCH).forEach { batch ->
            val placeholders = batch.joinToString(",") { "?" }
            val args = batch.toTypedArray()
            fun collect(table: String, into: MutableSet<String>, scoped: Boolean = false) {
                val where = if (scoped) "video_id IN ($placeholders) AND $ACCOUNT_SCOPE" else "video_id IN ($placeholders)"
                val params = if (scoped) args + accountId else args
                db.query(table, arrayOf("video_id"), where, params, null, null, null)
                    .use { c -> while (c.moveToNext()) into += c.getString(0) }
            }
            // 别的账号同步进来的“已看”不算数，本机真的看过的（account_id 为空）永远算数。
            collect("seen_videos", seen, scoped = true)
            // 老版本只写了 history，没有 seen_videos 的那批也算看过。
            collect("history", seen)
            collect("favorites", favorites)
        }
        val playlists = PlaylistStore(appContext)
        val snapshot = playlists.snapshot()
        if (snapshot.account == accountId) favorites += playlists.favoriteIds(ids, snapshot)
        return VideoStatuses(seen, favorites)
    }

    @Synchronized
    fun isLocalFavorite(videoId: String): Boolean {
        libraryDatabase.query(
            "favorites", arrayOf("video_id"), "video_id=?", arrayOf(videoId),
            null, null, null, "1"
        ).use { return it.moveToFirst() }
    }

    @Synchronized
    fun recordInteraction(item: VideoItem, action: String, weight: Double) {
        if (appPrefs.privateBrowsing) return
        val now = System.currentTimeMillis()
        val db = interestDatabase
        if (!weight.isFinite()) return
        db.beginTransaction()
        try {
        // Repeated toggles / replays of one video cannot farm the same signal indefinitely.
        val recent = db.rawQuery("SELECT COUNT(*) FROM interactions WHERE video_id=? AND action=? AND created_at>?",
            arrayOf(item.id, action, (now - 86_400_000L).toString())).use { it.moveToFirst(); it.getInt(0) }
        if (recent >= 3) {
            if (action !in setOf("like", "unlike", "favorite", "unfavorite")) return
            // Keep the latest toggle visible even after the daily learning cap.
            db.execSQL("DELETE FROM interactions WHERE id=(SELECT id FROM interactions WHERE video_id=? AND action=? " +
                "ORDER BY created_at DESC, id DESC LIMIT 1)", arrayOf(item.id, action))
        }
        val boundedWeight = weight.coerceIn(-3.0, 3.0)
        db.insertOrThrow("interactions", null, interactionValues(item, action, boundedWeight, now))
        // 同一笔行为还要累加进长期画像，见 [PREFERENCE_TABLE]。
        if (recent < 3 && countsTowardLongTerm(action)) {
            applyPreferenceDeltas(db, item.author, item.authorId, item.tags, boundedWeight, now)
        }
        trimInteractions()
        db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    // ------------------------------------------------------------------ 长期口味聚合
    //
    // 画像以前只读最近 [PROFILE_ROWS] 条行为。重度用户做完两千次别的操作之后，
    // 常年喜欢的那个作者不是“慢慢淡掉”，而是**整个滚出查询窗口**，一夜之间从画像里消失。
    // 现在每发生一次行为就往聚合表里累加：旧分先按时间衰减，再加上这次的增量。
    // 长期口味来自聚合表，最近 45 分钟的“当前兴趣”仍然从行为窗口里取，两者相加。

    /** 这类行为算不算长期口味。搜索只是短期意图；官方点赞是账号级的种子；视频级反馈只压那一条。 */
    private fun countsTowardLongTerm(action: String?): Boolean =
        action != null && action != ACTION_SEARCH && action != ACTION_CLOUD_LIKE && action != ACTION_DISLIKE_VIDEO

    /** 一个月折半。和窗口那边的衰减同一个尺度，只是写成可以逐次叠加的指数形式。 */
    private fun decayFactor(elapsedMs: Long): Double {
        val days = elapsedMs.coerceAtLeast(0L) / 86_400_000.0
        return Math.pow(0.5, days / PREFERENCE_HALF_LIFE_DAYS)
    }

    private fun applyPreferenceDeltas(
        db: SQLiteDatabase,
        author: String,
        authorId: String,
        tags: List<String>,
        weight: Double,
        now: Long
    ) {
        author.lowercase().takeIf { it.isNotBlank() }?.let { bumpPreference(db, PREF_AUTHOR, it, weight, now) }
        authorId.takeIf { it.isNotBlank() }?.let { bumpPreference(db, PREF_AUTHOR_ID, it, weight, now) }
        val uniqueTags = tags.map(SearchQuery::canonicalTag).filter { it.isNotBlank() }.distinct()
        val share = TAG_SHARE / kotlin.math.sqrt(uniqueTags.size.coerceAtLeast(1).toDouble())
        uniqueTags.forEach { tag -> bumpPreference(db, PREF_TAG, tag, weight * share, now) }
    }

    /** 旧分按时间衰减之后加上增量。绝对值小到没意义就把这一行删掉，别让表无限长。 */
    private fun bumpPreference(db: SQLiteDatabase, type: String, key: String, delta: Double, now: Long) {
        var score = delta
        db.query(
            "preference_entities", arrayOf("score", "updated_at"),
            "type=? AND entity_key=?", arrayOf(type, key), null, null, null, "1"
        ).use { c ->
            if (c.moveToFirst()) score += c.getDouble(0) * decayFactor(now - c.getLong(1))
        }
        score = score.coerceIn(-6.0, 8.0)
        if (kotlin.math.abs(score) < PREFERENCE_FLOOR) {
            db.delete("preference_entities", "type=? AND entity_key=?", arrayOf(type, key))
            return
        }
        val values = ContentValues().apply {
            put("type", type)
            put("entity_key", key)
            put("score", score)
            put("updated_at", now)
        }
        check(db.insertWithOnConflict("preference_entities", null, values, SQLiteDatabase.CONFLICT_REPLACE) != -1L) { "preference write failed" }
    }

    /** 读聚合画像，读的时候再按时间衰减一次（上次写入之后又过去了一段时间）。 */
    private fun longTermPreferences(now: Long): Map<String, MutableMap<String, Double>> {
        val out = mapOf(
            PREF_AUTHOR to HashMap<String, Double>(),
            PREF_AUTHOR_ID to HashMap<String, Double>(),
            PREF_TAG to HashMap<String, Double>()
        )
        runCatching {
            interestDatabase.query(
                "preference_entities", arrayOf("type", "entity_key", "score", "updated_at"),
                null, null, null, null, null
            ).use { c ->
                while (c.moveToNext()) {
                    val bucket = out[c.getString(0)] ?: continue
                    val key = c.getString(1).orEmpty()
                    if (key.isBlank()) continue
                    bucket[key] = c.getDouble(2).coerceIn(-6.0, 8.0) * decayFactor(now - c.getLong(3))
                }
            }
        }
        return out.mapValues { (_, v) -> v as MutableMap<String, Double> }
    }

    /** 兴趣管理里“恢复”一个作者 / 标签时，长期画像里那一条也要清掉。 */
    @Synchronized
    fun forgetPreference(type: String, key: String): Int {
        val value = key.trim().let { if (type == PREF_AUTHOR_ID) it else it.lowercase() }
        if (value.isBlank()) return 0
        return interestDatabase.delete("preference_entities", "type=? AND entity_key=?", arrayOf(type, value))
    }

    /**
     * 把行为表修剪回 [MAX_INTERACTIONS] 条，**摊销着做**。
     *
     * 以前每插一条就跑一次 `DELETE ... NOT IN (SELECT ... LIMIT 3000)`——这条语句要
     * 先排序三千行再做一次反向匹配，而插入本身只是一行。刷视频时每划一条就写好几笔行为，
     * 代价全压在划走那一下。现在攒够 [TRIM_EVERY] 次才看一眼，而且只有真的超出
     * [MAX_INTERACTIONS] + [TRIM_SLACK] 才删；表最多比上限多留几百行，画像只读最近
     * [PROFILE_ROWS] 条，多出来的那点完全看不见。
     */
    private fun trimInteractions(inserted: Int = 1) {
        writesSinceTrim += inserted
        if (writesSinceTrim < TRIM_EVERY) return
        writesSinceTrim = 0
        val db = interestDatabase
        val count = runCatching { android.database.DatabaseUtils.queryNumEntries(db, "interactions") }.getOrDefault(0L)
        if (count <= MAX_INTERACTIONS + TRIM_SLACK) return
        db.execSQL(
            "DELETE FROM interactions WHERE id NOT IN (SELECT id FROM interactions ORDER BY created_at DESC LIMIT $MAX_INTERACTIONS)"
        )
    }

    /** 距离上一次修剪写进去了多少条行为，见 [trimInteractions]。 */
    private var writesSinceTrim = 0

    /**
     * 把 Iwara 官方的历史点赞作为画像的种子：一个用了 Iwara 多年的账号第一次装上就有准确的偏好。
     * 权重比本地实时点赞低，每条视频只记一次（同步是反复跑的）。返回新记入的条数。
     */
    @Synchronized
    fun seedCloudLikes(items: List<VideoItem>): Int {
        if (items.isEmpty()) return 0
        val db = interestDatabase
        val now = System.currentTimeMillis()
        var added = 0
        db.beginTransaction()
        try {
            items.forEach { item ->
                if (item.id.isBlank()) return@forEach
                val exists = db.query(
                    "interactions", arrayOf("id"), "video_id=? AND action=? AND account_id=?",
                    arrayOf(item.id, ACTION_CLOUD_LIKE, accountId),
                    null, null, null, "1"
                ).use { it.moveToFirst() }
                if (exists) return@forEach
                db.insertOrThrow("interactions", null,
                    interactionValues(item, ACTION_CLOUD_LIKE, CLOUD_LIKE_WEIGHT, now, accountId))
                added++
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        if (added > 0) trimInteractions(added)
        return added
    }

    /** [account] 只有云端导进来的行为才填（见 [accountId]），本机行为一律留空。 */
    private fun interactionValues(
        item: VideoItem, action: String, weight: Double, now: Long, account: String = ""
    ): ContentValues {
        val values = ContentValues().apply {
            put("video_id", item.id)
            put("action", action)
            put("author", item.author)
            put("author_id", item.authorId)
            put("tags", item.tags.joinToString("\u001F"))
            put("weight", weight)
            put("created_at", now)
            put("account_id", account)
            val features = ContentInterest.features(item)
            put("title_features", features.title.joinToString("\u001f"))
            put("body_features", features.body.joinToString("\u001f"))
        }
        return values
    }

    /** Rank creators by distinct recent watches in the active interest profile. */
    @Synchronized
    internal fun recentAuthorViews(): Map<String, Int> {
        if (appPrefs.privateBrowsing) return emptyMap()
        val counts = mutableMapOf<String, Int>()
        interestDatabase.rawQuery(
            """SELECT author_id, COUNT(DISTINCT video_id) FROM (
                SELECT author_id, video_id FROM interactions
                WHERE action IN ('watch', 'complete') AND author_id <> '' AND $ACCOUNT_SCOPE
                ORDER BY created_at DESC LIMIT 500
            ) GROUP BY author_id""", arrayOf(accountId)
        ).use { rows ->
            while (rows.moveToNext()) counts[rows.getString(0)] = rows.getInt(1)
        }
        return counts
    }

    @Synchronized
    fun recentHistory(limit: Int = 100): List<VideoItem> {
        val out = ArrayList<VideoItem>()
        libraryDatabase.query(
            "history",
            arrayOf("video_id", "title", "author", "tags"),
            null, null, null, null, "watched_at DESC", limit.toString()
        ).use { c ->
            while (c.moveToNext()) {
                out += VideoItem(
                    id = c.getString(0),
                    title = c.getString(1),
                    author = c.getString(2),
                    tags = splitTags(c.getString(3)),
                    likes = 0
                )
            }
        }
        return out.map(likeStates::apply)
    }

    @Synchronized
    fun localFavorites(limit: Int = 200): List<VideoItem> {
        val out = ArrayList<VideoItem>()
        libraryDatabase.query(
            "favorites",
            arrayOf("video_id", "title", "author", "tags"),
            null, null, null, null, "created_at DESC", limit.toString()
        ).use { c ->
            while (c.moveToNext()) {
                out += VideoItem(
                    id = c.getString(0),
                    title = c.getString(1),
                    author = c.getString(2),
                    tags = splitTags(c.getString(3)),
                    likes = 0,
                    localFavorite = true
                )
            }
        }
        return out.map(likeStates::apply)
    }

    /**
     * 长期口味 + 当前这一会儿的兴趣。所有行为按时间衰减（一个月折半）；最近 [SESSION_WINDOW_MS]
     * 里发生的再乘 [SESSION_BOOST]——连着看了几条同一主题，后面的推荐就该马上跟上。
     * 官方点赞的种子不算“当前兴趣”，否则一次同步进来几百条就把画像冲成旧口味。
     */
    private val checkedTextRepairs = mutableSetOf<String>()

    // Only existing interactions can receive titles, from the currently selected library.
    private fun repairLegacyTextIfNeeded() {
        val scope = interestScope()
        if (profileFile != null || scope.isBlank() || scope in checkedTextRepairs) return
        val db = interestDatabase
        val pending = db.rawQuery("SELECT 1 FROM sqlite_master WHERE name='legacy_text_repair'", null).use { it.moveToFirst() }
        if (pending) {
            val cutoff = db.rawQuery("SELECT cutoff FROM legacy_text_repair LIMIT 1", null).use {
                if (!it.moveToFirst()) { checkedTextRepairs += scope; return }
                it.getLong(0)
            }
            val ids = db.rawQuery("SELECT DISTINCT video_id FROM (SELECT video_id, title_features FROM interactions " +
                "WHERE id <= ? ORDER BY created_at DESC, id DESC LIMIT $PROFILE_ROWS) WHERE title_features=''",
                arrayOf(cutoff.toString())).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
            val titles = mutableMapOf<String, String>()
            val library = libraryDatabase
            for (batch in ids.chunked(400)) {
                val filter = "video_id IN (" + batch.joinToString(",") { "?" } + ") AND title<>''"
                for (table in listOf("favorites", "history")) library.query(table, arrayOf("video_id", "title"),
                    filter, batch.toTypedArray(), null, null, null).use { c ->
                    while (c.moveToNext()) titles[c.getString(0)] = c.getString(1)
                }
            }
            db.beginTransaction()
            try {
                for ((id, title) in titles) {
                    val features = ContentInterest.features(VideoItem(id, title, "", emptyList(), 0)).title
                    db.execSQL("UPDATE interactions SET title_features=? WHERE video_id=? AND title_features='' AND id<=?",
                        arrayOf(features.joinToString("\u001f"), id, cutoff))
                }
                db.execSQL("DELETE FROM legacy_text_repair")
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
        }
        checkedTextRepairs += scope
    }

    fun preferenceProfile(): PreferenceProfile = preferenceProfileAt(System.currentTimeMillis())

    @Synchronized
    internal fun preferenceProfileAt(now: Long, applySystemAdjustments: Boolean = true): PreferenceProfile {
        // 长期口味来自聚合表（不会因为滚出窗口而突然消失），当前兴趣仍然来自行为窗口。
        repairLegacyTextIfNeeded()
        val longTerm = longTermPreferences(now)
        val author = HashMap(longTerm.getValue(PREF_AUTHOR))
        val authorIds = HashMap(longTerm.getValue(PREF_AUTHOR_ID))
        val tags = HashMap(longTerm.getValue(PREF_TAG))
        val videos = HashMap<String, Double>()
        val positiveTags = HashMap<String, Double>()
        // Acknowledged double taps get no session multiplier and are account scoped even
        // when ordinary interests are shared. Only the newest bounded window is scored;
        // the durable unique rows remain so old gestures cannot be farmed again.
        if (accountId.isNotBlank()) writableDatabase.query("extra_like_signals",
            arrayOf("author", "author_id", "tags", "created_at"), "account_id=? AND active=1",
            arrayOf(accountId), null, null, "created_at DESC", PROFILE_ROWS.toString()).use { c ->
            while (c.moveToNext()) {
                val weight = EXTRA_LIKE_WEIGHT * decayFactor(now - c.getLong(3))
                val name = c.getString(0); val id = c.getString(1)
                if (name.isNotBlank()) author[name] = (author[name] ?: 0.0) + weight
                if (id.isNotBlank()) authorIds[id] = (authorIds[id] ?: 0.0) + weight
                val selected = splitTags(c.getString(2)).distinct()
                val share = TAG_SHARE / kotlin.math.sqrt(selected.size.coerceAtLeast(1).toDouble())
                selected.forEach { tag ->
                    tags[tag] = (tags[tag] ?: 0.0) + weight * share
                    positiveTags[tag] = ((positiveTags[tag] ?: 0.0) + weight * share).coerceAtMost(8.0)
                }
            }
        }
        val specificity = TagSpecificity()
        // 长期持续快速划走：同一作者 / 标签攒够 [LONG_TERM_SKIPS] 次划走，再额外压一层。
        val authorSkips = HashMap<String, Double>()
        val authorIdSkips = HashMap<String, Double>()
        val tagSkips = HashMap<String, Double>()
        // 明确点过「不感兴趣：作者 / 标签」的：这类内容在打分之前就被剔掉，连探索位都不给。
        // 读的是独立的 muted_entities 表，不是下面这个滚动窗口——拉黑是永久的。
        val muted = mutedEntities()
        val textLearning = ContentInterest.Learning()
        interestDatabase.query(
            "interactions",
            arrayOf("author", "tags", "weight", "created_at", "author_id", "action", "video_id", "title_features", "body_features"),
            // 别的账号导进来的点赞不算这个账号的口味；本机行为（account_id 为空）永远算数。
            ACCOUNT_SCOPE, arrayOf(accountId), null, null, "created_at DESC, id DESC", PROFILE_ROWS.toString()
        ).use { c ->
            while (c.moveToNext()) {
                val at = c.getLong(3)
                val action = c.getString(5)
                textLearning.observe(c.getString(6), c.getString(4).ifBlank { c.getString(0) }, action,
                    c.getDouble(2), now - at, splitTags(c.getString(7)), splitTags(c.getString(8)))
                val ageDays = ((now - at).coerceAtLeast(0) / 86_400_000.0)
                if (action in setOf("watch", "complete", ACTION_SKIP, "like", "favorite", "follow", "unlike", "unfavorite")) {
                    specificity.observe(c.getString(6).orEmpty(), splitTags(c.getString(1)),
                        kotlin.math.exp(-kotlin.math.ln(2.0) * ageDays / 30.0))
                }
                // 搜索只是“我想看看这是什么”，不代表“以后多给我推这个”：几个小时就淡掉。
                // 真正点开结果、看得久、点赞收藏之后才会变成长期兴趣。
                val decay = if (action == ACTION_SEARCH) {
                    val ageHours = ((now - at).coerceAtLeast(0) / 3_600_000.0)
                    1.0 / (1.0 + ageHours / SEARCH_HALF_LIFE_HOURS)
                } else 1.0 / (1.0 + ageDays / 30.0)
                // 长期那一份已经在聚合表里了，窗口这边只补两样：
                // 一是不进长期画像的行为（搜索的短期意图、官方点赞种子、视频级反馈），
                // 二是最近 [SESSION_WINDOW_MS] 里的“当前兴趣”加成——连着看了几条同一主题，
                // 后面的推荐就该马上跟上。加成按 [SESSION_BOOST] − 1 补，和以前的总量一致。
                val inSession = now - at <= SESSION_WINDOW_MS && action != ACTION_CLOUD_LIKE
                val share = when {
                    // 不进长期画像的那几类（搜索的短期意图、官方点赞种子、视频级反馈）
                    // 完整算在窗口这边，当前兴趣加成照旧。
                    !countsTowardLongTerm(action) -> if (inSession) SESSION_BOOST else 1.0
                    inSession -> SESSION_BOOST - 1.0
                    else -> 0.0
                }
                if (action in setOf("like", "favorite", "follow", "complete", ACTION_CLOUD_LIKE) && c.getDouble(2) > 0) {
                    val positive = splitTags(c.getString(1)).map(SearchQuery::canonicalTag).distinct()
                    val evidenceShare = 1.0 / kotlin.math.sqrt(positive.size.coerceAtLeast(1).toDouble())
                    positive.forEach { key ->
                        positiveTags[key] = ((positiveTags[key] ?: 0.0) + c.getDouble(2).coerceAtMost(3.0) * decay * evidenceShare).coerceAtMost(8.0)
                    }
                }
                if (share == 0.0 && action != ACTION_SKIP) continue
                val w = c.getDouble(2) * decay * share
                // 「不感兴趣：当前视频」是视频级的：只压这一条，不落到作者和标签上。
                if (action == ACTION_DISLIKE_VIDEO) {
                    val videoId = c.getString(6).orEmpty()
                    if (videoId.isNotBlank()) videos[videoId] = (videos[videoId] ?: 0.0) + w
                    continue
                }
                val a = c.getString(0).lowercase()
                val id = c.getString(4).orEmpty()
                val itemTags = splitTags(c.getString(1)).map(SearchQuery::canonicalTag).distinct()
                if (a.isNotBlank()) author[a] = (author[a] ?: 0.0) + w
                if (id.isNotBlank()) authorIds[id] = (authorIds[id] ?: 0.0) + w
                val tagShare = TAG_SHARE / kotlin.math.sqrt(itemTags.size.coerceAtLeast(1).toDouble())
                itemTags.forEach { key -> tags[key] = (tags[key] ?: 0.0) + w * tagShare }
                if (action == ACTION_SKIP) {
                    val evidence = kotlin.math.exp(-kotlin.math.ln(2.0) * ageDays / 30.0)
                    if (a.isNotBlank()) authorSkips[a] = (authorSkips[a] ?: 0.0) + evidence
                    if (id.isNotBlank()) authorIdSkips[id] = (authorIdSkips[id] ?: 0.0) + evidence
                    itemTags.forEach { key -> tagSkips[key] = (tagSkips[key] ?: 0.0) + evidence / kotlin.math.sqrt(itemTags.size.coerceAtLeast(1).toDouble()) }
                }
            }
        }
        authorSkips.forEach { (key, n) -> author[key] = (author[key] ?: 0.0) - LONG_TERM_AUTHOR_PENALTY * (n / LONG_TERM_SKIPS).coerceAtMost(1.0) }
        authorIdSkips.forEach { (key, n) -> authorIds[key] = (authorIds[key] ?: 0.0) - LONG_TERM_AUTHOR_PENALTY * (n / LONG_TERM_SKIPS).coerceAtMost(1.0) }
        tagSkips.forEach { (key, n) -> tags[key] = (tags[key] ?: 0.0) - LONG_TERM_TAG_PENALTY * (n / LONG_TERM_SKIPS).coerceAtMost(1.0) }
        val multipliers = if (applySystemAdjustments) systemTagMultipliers() else emptyMap()
        val evidence = tagEvidence()
        val specificityMultipliers = specificity.multipliers()
        val boundedTags = tags.entries.groupBy { SearchQuery.canonicalTag(it.key) }.mapValues { (key, entries) ->
            val score = entries.sumOf { it.value }.coerceIn(-6.0, 8.0)
            val confidence = if (score > 0) .55 + .45 * evidence.confidence(key) else 1.0
            val selectivity = if (score > 0) specificityMultipliers[key] ?: 1.0 else 1.0
            (score * confidence * selectivity * (multipliers[key] ?: 1.0)).coerceIn(-6.0, 8.0)
        }
        return SeasonalInterest.withoutExpiredLearning(PreferenceProfile(author.mapValues { it.value.coerceIn(-6.0, 8.0) }, boundedTags,
            authorIds.mapValues { it.value.coerceIn(-6.0, 8.0) }, videos.mapValues { it.value.coerceIn(-6.0, 8.0) },
            muted.authors, muted.authorIds, muted.tags, manualTagPreferences(),
            positiveTags.filter { (key, _) -> (multipliers[key] ?: 1.0) > 0 }, textLearning.weights(now)), now)
    }

    /** Device-local, explicit preferences do not decay and are never used by search. */
    @Synchronized
    fun manualTagPreferences(): Map<String, Int> {
        val result = linkedMapOf<String, Int>()
        interestDatabase.query("manual_tag_preferences", arrayOf("tag", "preference"),
            null, null, null, null, "tag ASC").use { cursor ->
            while (cursor.moveToNext()) result[cursor.getString(0)] = cursor.getInt(1)
        }
        return result
    }

    /** 1 = more, -1 = less, 0 = remove explicit preference. */
    @Synchronized
    fun setManualTagPreference(raw: String, preference: Int) {
        require(preference in -1..1)
        val tag = SearchQuery.canonicalTag(raw)
        require(tag.isNotBlank() && tag.length <= 100 && tag.none { it.isISOControl() || it in ",，、;；" })
        val db = interestDatabase
        db.beginTransaction()
        try {
            if (preference == 0) {
                db.delete("manual_tag_preferences", "tag=?", arrayOf(tag))
            } else {
                // An explicit new choice supersedes older hard mutes for the same tag.
                val oldMutes = mutedEntities().tags.filter { SearchQuery.canonicalTag(it) == tag }
                oldMutes.forEach { forgetDislike(DislikeSheet.Kind.TAG, it) }
                check(db.insertWithOnConflict("manual_tag_preferences", null, ContentValues().apply {
                    put("tag", tag); put("preference", preference)
                }, SQLiteDatabase.CONFLICT_REPLACE) != -1L) { "manual preference write failed" }
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        notifyInterestChanged()
    }

    /**
     * 记一次曝光：这条视频被放进了某个流的第几位，以及它是怎么被选出来的。
     * 同一轮（[session]）里同一条视频只记一次，重复调用不覆盖已经记下的结果。
     */
    @Synchronized
    fun recordImpression(
        session: String,
        item: VideoItem,
        surface: String,
        position: Int,
        sources: String = "",
        score: Double = 0.0,
        reason: String = "",
        exploration: Boolean = false,
        classic: Boolean = false,
        textScore: Double? = null
    ) {
        if (appPrefs.privateBrowsing || session.isBlank() || item.id.isBlank() || surface.isBlank()) return
        val values = ContentValues().apply {
            put("session_id", session)
            put("video_id", item.id)
            put("surface", surface)
            put("position", position)
            put("sources", sources)
            put("score", score)
            put("text_score", textScore)
            put("reason", reason)
            put("shown_at", System.currentTimeMillis())
            put("author", item.author.lowercase())
            put("tags", item.tags.joinToString("") { it.lowercase() })
            put("exploration", if (exploration) 1 else 0)
            put("classic", if (classic) 1 else 0)
        }
        interestDatabase.insertWithOnConflict(
            "recommendation_impressions", null, values, SQLiteDatabase.CONFLICT_IGNORE
        )
        trimImpressions()
    }

    /**
     * 这条曝光的结果：**真实播放毫秒数**（不是 `history.last_position`——拖到 8 分钟
     * 看十秒，那个字段会显示看了八分钟）、时长、有没有播完、是不是被划走。
     */
    @Synchronized
    fun noteImpressionOutcome(
        session: String,
        videoId: String,
        playedMs: Long,
        durationMs: Long,
        completed: Boolean,
        skipped: Boolean
    ) {
        if (session.isBlank() || videoId.isBlank()) return
        val values = ContentValues().apply {
            put("played_ms", playedMs.coerceAtLeast(0L))
            put("duration_ms", durationMs.coerceAtLeast(0L))
            put("completed", if (completed) 1 else 0)
            put("skipped", if (skipped) 1 else 0)
        }
        interestDatabase.update(
            "recommendation_impressions", values, "session_id=? AND video_id=?", arrayOf(session, videoId)
        )
    }

    /** 这条曝光被点赞 / 收藏了。 */
    @Synchronized
    fun noteImpressionReaction(session: String, videoId: String, liked: Boolean = false, favorited: Boolean = false) {
        if (session.isBlank() || videoId.isBlank() || (!liked && !favorited)) return
        val values = ContentValues().apply {
            if (liked) put("liked", 1)
            if (favorited) put("favorited", 1)
        }
        interestDatabase.update(
            "recommendation_impressions", values, "session_id=? AND video_id=?", arrayOf(session, videoId)
        )
    }

    private var impressionsSinceTrim = 0

    /** 曝光表和行为表一样是滚动窗口，同样摊销着修剪。 */
    private fun trimImpressions() {
        impressionsSinceTrim += 1
        if (impressionsSinceTrim < TRIM_EVERY) return
        impressionsSinceTrim = 0
        val db = interestDatabase
        val count = runCatching {
            android.database.DatabaseUtils.queryNumEntries(db, "recommendation_impressions")
        }.getOrDefault(0L)
        if (count <= MAX_IMPRESSIONS + TRIM_SLACK) return
        db.execSQL(
            """DELETE FROM recommendation_impressions WHERE rowid NOT IN
               (SELECT rowid FROM recommendation_impressions ORDER BY shown_at DESC LIMIT $MAX_IMPRESSIONS)"""
                .trimIndent()
        )
    }

    /**
     * **本地自学习的来源权重**：这个用户实际上更吃哪一路召回。
     *
     * 来源权重一直是写死的常量（热门 3.0、流行 2.6、最新 2.4……），那是“我们认为
     * 这几路应该有多重要”，不是“这个用户实际更喜欢哪一路”。有了曝光数据之后可以直接量：
     * 某个人标签召回的长看率 72%、热门榜只有 21%，那就该多给标签召回一点比重。
     *
     * 不需要模型也不需要服务器：按“1 − 划走率”相对全局平均取比值，样本少的时候
     * 往 1.0 收缩（三五条不足以把一路抬上天或者打入冷宫），最后限幅。
     * 样本还不够就返回空表，照旧用写死的权重。
     */
    @Synchronized
    fun learnedSourceWeights(limit: Int = METRICS_ROWS, surface: String = SURFACE_RECOMMEND): Map<String, Double> {
        val stats = impressionSourceStats(limit, surface)
        val total = stats.sumOf { it.samples }
        if (total < SOURCE_LEARNING_MIN_SAMPLES) return emptyMap()
        val mean = stats.sumOf { (1.0 - it.skipRate) * it.samples } / total
        if (mean <= 0.0) return emptyMap()
        return stats.associate { stat ->
            val confidence = stat.samples.toDouble() / (stat.samples + SOURCE_LEARNING_PRIOR)
            val ratio = (1.0 - stat.skipRate) / mean
            stat.source to (1.0 + (ratio - 1.0) * confidence)
                .coerceIn(SOURCE_WEIGHT_MIN, SOURCE_WEIGHT_MAX)
        }
    }

    /**
     * 推荐质量的本地诊断指标，**只看指定流的曝光**。
     *
     * 播放器是所有页面共用的：在作者页连看一小时同一个作者，那些观看以前也会算进
     * “推荐质量”。现在按曝光算，surface 对不上的一概不计；平均播放读的是曝光里记下的
     * 真实播放时长。曝光表还是空的（刚升级上来）就退回老口径，至少有个数可看。
     */
    @Synchronized
    fun recommendationMetrics(limit: Int = METRICS_ROWS, surface: String = SURFACE_RECOMMEND): RecommendationMetrics =
        impressionMetrics(limit, surface) ?: if (interestScope().isEmpty()) legacyMetrics(limit) else RecommendationMetrics(0, 0.0, 0L, 0.0, 0.0, 0.0, 0.0)

    /** 曝光口径的指标；这个流还没有可统计的曝光就返回 null。 */
    private fun impressionMetrics(limit: Int, surface: String): RecommendationMetrics? {
        var consumed = 0
        var skips = 0
        var reactions = 0
        var completedCount = 0
        var played = 0L
        val authors = ArrayList<String>()
        val tags = ArrayList<String>()
        runCatching {
            interestDatabase.query(
                "recommendation_impressions",
                arrayOf("played_ms", "completed", "skipped", "liked", "favorited", "author", "tags"),
                "surface=?", arrayOf(surface), null, null, "shown_at DESC", limit.toString()
            ).use { c ->
                while (c.moveToNext()) {
                    val playedMs = c.getLong(0)
                    val completed = c.getInt(1) == 1
                    val skipped = c.getInt(2) == 1
                    val liked = c.getInt(3) == 1
                    val favorited = c.getInt(4) == 1
                    // 还没轮到播的曝光不计入：它既不算好也不算坏。
                    if (playedMs <= 0L && !completed && !skipped && !liked && !favorited) continue
                    consumed += 1
                    played += playedMs
                    if (completed) completedCount += 1
                    if (skipped) skips += 1
                    if (liked || favorited) reactions += 1
                    c.getString(5).orEmpty().takeIf { it.isNotBlank() }?.let { authors += it }
                    tags += splitTags(c.getString(6))
                }
            }
        }
        if (consumed == 0) return null
        val distinctAuthors = authors.toSet().size
        return RecommendationMetrics(
            samples = consumed,
            quickSkipRate = skips.toDouble() / consumed,
            averageWatchMs = played / consumed,
            completionRate = completedCount.toDouble() / consumed,
            reactionRate = reactions.toDouble() / consumed,
            authorRepeatRate = if (authors.isEmpty()) 0.0 else 1.0 - distinctAuthors.toDouble() / authors.size,
            tagRepeatRate = if (tags.isEmpty()) 0.0 else 1.0 - tags.toSet().size.toDouble() / tags.size
        )
    }

    /**
     * 按**来源**拆开看：标签召回的作品用户到底看不看得下去、月榜来的表现如何、
     * 探索位的成功率是多少。每个来源一行，只算有结果的曝光。
     */
    @Synchronized
    fun impressionSourceStats(limit: Int = METRICS_ROWS, surface: String = SURFACE_RECOMMEND): List<SourceStat> {
        val shown = HashMap<String, Int>()
        val skipped = HashMap<String, Int>()
        val played = HashMap<String, Long>()
        runCatching {
            interestDatabase.query(
                "recommendation_impressions",
                arrayOf("sources", "played_ms", "completed", "skipped", "liked", "favorited", "exploration", "classic"),
                "surface=?", arrayOf(surface), null, null, "shown_at DESC", limit.toString()
            ).use { c ->
                while (c.moveToNext()) {
                    val playedMs = c.getLong(1)
                    val done = c.getInt(2) == 1
                    val skip = c.getInt(3) == 1
                    val reacted = c.getInt(4) == 1 || c.getInt(5) == 1
                    if (playedMs <= 0L && !done && !skip && !reacted) continue
                    val keys = splitTags(c.getString(0)).toMutableList()
                    if (c.getInt(6) == 1) keys += "exploration"
                    if (c.getInt(7) == 1) keys += "classic"
                    if (keys.isEmpty()) keys += "other"
                    keys.forEach { key ->
                        shown[key] = (shown[key] ?: 0) + 1
                        if (skip) skipped[key] = (skipped[key] ?: 0) + 1
                        played[key] = (played[key] ?: 0L) + playedMs
                    }
                }
            }
        }
        return shown.entries.sortedByDescending { it.value }.map { (key, count) ->
            SourceStat(
                source = key,
                samples = count,
                skipRate = (skipped[key] ?: 0).toDouble() / count,
                averageWatchMs = (played[key] ?: 0L) / count
            )
        }
    }

    @Synchronized
    private fun legacyMetrics(limit: Int): RecommendationMetrics {
        var watches = 0
        var skips = 0
        var likes = 0
        val authors = ArrayList<String>()
        val tags = ArrayList<String>()
        readableDatabase.query(
            "interactions", arrayOf("action", "author", "tags"),
            null, null, null, null, "created_at DESC", limit.toString()
        ).use { c ->
            while (c.moveToNext()) {
                val action = c.getString(0)
                when (action) {
                    "watch" -> { watches += 1; authors += c.getString(1).lowercase(); tags += splitTags(c.getString(2)).map { it.lowercase() } }
                    ACTION_SKIP -> { skips += 1; authors += c.getString(1).lowercase(); tags += splitTags(c.getString(2)).map { it.lowercase() } }
                    "like", "favorite" -> likes += 1
                }
            }
        }
        var played = 0L
        var playedRows = 0
        var completed = 0
        readableDatabase.query(
            "history", arrayOf("last_position", "duration", "completed"),
            null, null, null, null, "watched_at DESC", limit.toString()
        ).use { c ->
            while (c.moveToNext()) {
                played += c.getLong(0).coerceAtLeast(0L)
                playedRows += 1
                if (c.getInt(2) == 1) completed += 1
            }
        }
        val viewed = watches + skips
        val distinctAuthors = authors.filter { it.isNotBlank() }.toSet().size
        val authorTotal = authors.count { it.isNotBlank() }
        val distinctTags = tags.toSet().size
        return RecommendationMetrics(
            samples = viewed,
            quickSkipRate = if (viewed == 0) 0.0 else skips.toDouble() / viewed,
            averageWatchMs = if (playedRows == 0) 0L else played / playedRows,
            completionRate = if (playedRows == 0) 0.0 else completed.toDouble() / playedRows,
            reactionRate = if (viewed == 0) 0.0 else likes.toDouble() / viewed,
            authorRepeatRate = if (authorTotal == 0) 0.0 else 1.0 - distinctAuthors.toDouble() / authorTotal,
            tagRepeatRate = if (tags.isEmpty()) 0.0 else 1.0 - distinctTags.toDouble() / tags.size
        )
    }

    /** Observational outcomes on actual frames, excluding old or unscored impressions. */
    fun textOutcomeSummary(): String {
        val sql = """SELECT CASE WHEN text_score > 0 THEN 1 WHEN text_score < 0 THEN -1 ELSE 0 END,
            COUNT(*), AVG(skipped), AVG(played_ms), AVG(favorited) FROM (
            SELECT text_score, skipped, played_ms, favorited FROM recommendation_impressions
            WHERE surface=? AND text_score IS NOT NULL AND (played_ms>0 OR skipped=1 OR completed=1 OR liked=1 OR favorited=1)
            ORDER BY shown_at DESC LIMIT $METRICS_ROWS) GROUP BY 1 ORDER BY 1 DESC"""
        return interestDatabase.rawQuery(sql, arrayOf(SURFACE_RECOMMEND)).use { c ->
            buildList {
                while (c.moveToNext()) {
                    val group = when (c.getInt(0)) { 1 -> "加分"; -1 -> "减分"; else -> "无加减分" }
                    add("文字$group · %d 条 · 划走 %.0f%% · 平均 %.1f 秒 · 收藏 %.0f%%"
                        .format(c.getInt(1), c.getDouble(2) * 100, c.getDouble(3) / 1000, c.getDouble(4) * 100))
                }
            }.joinToString("\n")
        }
    }

    fun exposureDiversity(): String {
        val tagCounts = hashMapOf<String, Int>()
        var rows = 0
        interestDatabase.query("recommendation_impressions", arrayOf("tags"), "surface=?", arrayOf(SURFACE_RECOMMEND), null, null, "shown_at DESC", "200").use { c ->
            while (c.moveToNext()) {
                rows++
                splitTags(c.getString(0)).map(SearchQuery::canonicalTag).distinct().forEach { tagCounts[it] = (tagCounts[it] ?: 0) + 1 }
            }
        }
        val topShare = if (rows == 0) 0.0 else (tagCounts.values.maxOrNull() ?: 0).toDouble() / rows
        return "最近 $rows 次曝光 · 不同标签 ${tagCounts.size} 个 · 最集中标签占比 ${"%.0f%%".format(topShare * 100)}"
    }

    /**
     * 兴趣管理里的“恢复”：把某个作者 / 标签的「不感兴趣」记录删掉，
     * 既解除硬屏蔽（muted_entities），也删掉行为表里那条压分的负反馈，
     * 它就能重新参与推荐和探索。返回一共删掉了几条。
     */
    @Synchronized
    fun forgetDislike(kind: DislikeSheet.Kind, key: String): Int {
        val value = key.trim()
        if (value.isBlank()) return 0
        val db = interestDatabase
        return when (kind) {
            // 兴趣管理里列的是作者名，老记录里也可能只有作者 id，两种键都能解除。
            // 长期画像里那一条也要清掉，否则“恢复”之后分数还压着，等于没恢复。
            DislikeSheet.Kind.AUTHOR -> authorMuteKeys(value)
                .sumOf { (type, key) -> forgetPreference(type, key) } +
                unmuteAuthor(value) + db.delete(
                "interactions",
                "action=? AND (LOWER(author)=? OR author_id=?)",
                arrayOf(ACTION_DISLIKE_AUTHOR, value.lowercase(), value)
            )
            DislikeSheet.Kind.TAG -> forgetPreference(PREF_TAG, value) + unmute(MUTE_TAG, value) + db.delete(
                "interactions",
                "action=? AND (LOWER(tags)=? OR LOWER(tags) LIKE ? OR LOWER(tags) LIKE ? OR LOWER(tags) LIKE ?)",
                arrayOf(
                    ACTION_DISLIKE_TAG, value.lowercase(),
                    "${value.lowercase()}%", "%${value.lowercase()}", "%${value.lowercase()}%"
                )
            )
            DislikeSheet.Kind.VIDEO -> db.delete(
                "interactions", "action=? AND video_id=?", arrayOf(ACTION_DISLIKE_VIDEO, value)
            )
        }
    }

    /**
     * 首次查询会顺带打开数据库并跑升级迁移。启动时在后台先做掉，
     * 首屏视频到达后主线程读收藏状态就不用再等这一步。
     */
    fun warmUp() {
        Thread({ runCatching { readableDatabase } }, "IwaraFlow-history-warmup").apply { isDaemon = true }.start()
    }

    private fun splitTags(raw: String?): List<String> =
        raw?.split("\u001F")?.filter { it.isNotBlank() } ?: emptyList()

    companion object {
        const val EXTRA_LIKE_WEIGHT = 0.25
        private const val EXTRA_LIKE_TABLE = "CREATE TABLE IF NOT EXISTS extra_like_signals(" +
            "account_id TEXT NOT NULL, video_id TEXT NOT NULL, author TEXT NOT NULL, author_id TEXT NOT NULL," +
            "tags TEXT NOT NULL, created_at INTEGER NOT NULL, active INTEGER NOT NULL DEFAULT 1," +
            "PRIMARY KEY(account_id, video_id))"
        private const val EXTRA_LIKE_INDEX = "CREATE INDEX IF NOT EXISTS idx_extra_like_time ON extra_like_signals(account_id, active, created_at DESC)"
        private const val MANUAL_TAG_TABLE = "CREATE TABLE IF NOT EXISTS manual_tag_preferences(" +
            "tag TEXT PRIMARY KEY, preference INTEGER NOT NULL CHECK(preference IN (-1, 1)))"
        /** 官方历史点赞种进画像时用的动作名和权重（低于本地点赞的 2.0）。 */
        const val ACTION_CLOUD_LIKE = "cloud_like"
        const val CLOUD_LIKE_WEIGHT = 1.2
        /** 行为表最多留多少条；官方点赞种子可能一次进来几百条，所以比以前放宽。 */
        const val MAX_INTERACTIONS = 3000
        /** 算画像时读多少条最近的行为。 */
        const val PROFILE_ROWS = 2000
        /** 账号作用域：本机行为（空账号）永远算数，云端导进来的只对导它进来的账号算数。 */
        private const val ACCOUNT_SCOPE = "(account_id='' OR account_id=?)"
        /** 修剪行为表的摊销参数：攒够这么多条才检查一次，超出上限这么多才真的删，见 [trimInteractions]。 */
        const val TRIM_EVERY = 100
        const val TRIM_SLACK = 200
        /** 等写队列清空最多等这么久（关库、用例里用）。 */
        const val AWAIT_WRITES_MS = 5000L
        /** 批量查“看过没 / 收藏没”时一次问多少个 id（SQLite 的变量个数有上限）。 */
        const val STATUS_BATCH = 400
        /** 算推荐诊断指标时看最近多少条记录。 */
        const val METRICS_ROWS = 200
        /** 曝光表最多留多少条。 */
        const val MAX_IMPRESSIONS = 2000
        /** 曝光记在哪个流下。推荐流是 "recommend"，榜单页就是榜单名。 */
        const val SURFACE_RECOMMEND = "recommend"
        /** 自学习来源权重：总样本不够这么多就不学，样本少的来源往 1.0 收缩，最后限幅。 */
        const val SOURCE_LEARNING_MIN_SAMPLES = 40
        const val SOURCE_LEARNING_PRIOR = 20
        const val SOURCE_WEIGHT_MIN = 0.6
        const val SOURCE_WEIGHT_MAX = 1.6
        /** 最近这么久里的行为算“当前兴趣”，权重再乘 [SESSION_BOOST]。 */
        const val SESSION_WINDOW_MS = 45L * 60L * 1000L
        const val SESSION_BOOST = 2.5
        /** 快速划走的动作名；同一作者 / 标签在画像窗口里攒到这么多次就额外压一层。 */
        const val ACTION_SKIP = "skip"
        /** 「不感兴趣：当前视频」。只作用于这条视频本身，见 [preferenceProfileAt]。 */
        const val ACTION_DISLIKE_VIDEO = "dislike_video"
        /** 「不感兴趣：作者 / 标签」。明确的负反馈，比“划走得快”重得多，连探索位都不给。 */
        const val ACTION_DISLIKE_AUTHOR = "dislike_author"
        const val ACTION_DISLIKE_TAG = "dislike_tag"

        /** [MUTED_TABLE] 里的三种键：作者名（小写）、作者 id、标签（小写）。 */
        const val MUTE_AUTHOR = "author"
        const val MUTE_AUTHOR_ID = "author_id"
        const val MUTE_TAG = "tag"

        /** 长期画像聚合表里的三种键，和上面同名（同一套实体，两张表各记一面）。 */
        const val PREF_AUTHOR = MUTE_AUTHOR
        const val PREF_AUTHOR_ID = MUTE_AUTHOR_ID
        const val PREF_TAG = MUTE_TAG
        /** 长期画像一个月折半。 */
        const val PREFERENCE_HALF_LIFE_DAYS = 30.0
        /** 标签按作者权重的这个比例累计。 */
        const val TAG_SHARE = 0.45
        /** 绝对值小到这个程度就当没有，把行删掉，别让聚合表无限长。 */
        const val PREFERENCE_FLOOR = 0.02

        /**
         * 搜索关键词只当**短期意图**：权重小、几个小时就淡掉。
         * 一次好奇的搜索不该把长期画像带偏；真正点开搜索结果才是兴趣。
         */
        const val ACTION_SEARCH = "search"
        const val SEARCH_WEIGHT = 0.25
        const val SEARCH_OPEN_WEIGHT = 1.0
        /** 搜索行为的衰减尺度（小时）：3 小时后权重减半。 */
        const val SEARCH_HALF_LIFE_HOURS = 3.0
        const val LONG_TERM_SKIPS = 5
        const val LONG_TERM_AUTHOR_PENALTY = 1.5
        const val LONG_TERM_TAG_PENALTY = 0.8

        /**
         * 推荐曝光。一条 = 一次“这条视频被放进了某个流的第几位”，连同它是怎么被选出来的
         * （来源、分数、推荐理由、是不是探索位 / 老片），以及用户后来对它做了什么
         * （**真实播放毫秒数**、有没有播完、有没有划走、点赞收藏）。
         *
         * 全部只存本机，一个字节都不上传。有了它才能回答“标签召回效果怎么样”
         * “探索位成功率多少”“排第 1 和第 20 差多少”这类问题，
         * 而不是只能看一个混了所有页面的总平均。
         */
        private val IMPRESSIONS_TABLE = """CREATE TABLE IF NOT EXISTS recommendation_impressions(
                session_id TEXT NOT NULL,
                video_id TEXT NOT NULL,
                surface TEXT NOT NULL,
                position INTEGER NOT NULL,
                sources TEXT NOT NULL DEFAULT '',
                score REAL NOT NULL DEFAULT 0,
                text_score REAL,
                reason TEXT NOT NULL DEFAULT '',
                shown_at INTEGER NOT NULL,
                author TEXT NOT NULL DEFAULT '',
                tags TEXT NOT NULL DEFAULT '',
                played_ms INTEGER NOT NULL DEFAULT 0,
                duration_ms INTEGER NOT NULL DEFAULT 0,
                completed INTEGER NOT NULL DEFAULT 0,
                skipped INTEGER NOT NULL DEFAULT 0,
                liked INTEGER NOT NULL DEFAULT 0,
                favorited INTEGER NOT NULL DEFAULT 0,
                exploration INTEGER NOT NULL DEFAULT 0,
                classic INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY(session_id, video_id)
            )""".trimIndent()
        /**
         * 长期口味聚合。每发生一次行为就“旧分按时间衰减 + 新增量”写回来，
         * 于是老兴趣只会慢慢淡掉，而不是因为滚出最近 [PROFILE_ROWS] 条行为而突然消失。
         */
        private val PREFERENCE_TABLE = """CREATE TABLE IF NOT EXISTS preference_entities(
                type TEXT NOT NULL,
                entity_key TEXT NOT NULL,
                score REAL NOT NULL,
                updated_at INTEGER NOT NULL,
                PRIMARY KEY(type, entity_key)
            )""".trimIndent()

        private const val IMPRESSIONS_INDEX =
            "CREATE INDEX IF NOT EXISTS idx_impressions_time ON recommendation_impressions(shown_at DESC)"

        /** 同一个视频的不同清晰度各算一条，所以主键是视频加清晰度。 */
        private val DOWNLOADS_TABLE = """CREATE TABLE IF NOT EXISTS downloads(
                video_id TEXT NOT NULL,
                quality TEXT NOT NULL,
                title TEXT NOT NULL,
                author TEXT NOT NULL,
                tags TEXT NOT NULL,
                download_id INTEGER NOT NULL,
                created_at INTEGER NOT NULL,
                author_id TEXT NOT NULL DEFAULT '',
                author_username TEXT NOT NULL DEFAULT '',
                description TEXT NOT NULL DEFAULT '',
                PRIMARY KEY(video_id, quality)
            )""".trimIndent()

        /**
         * 硬屏蔽表。**故意独立于 interactions**：那张表是滚动窗口，会被新行为挤掉；
         * 「不感兴趣：作者 / 标签」是用户明说的，只有兴趣管理里的“恢复”能解除。
         */
        private val MUTED_TABLE = """CREATE TABLE IF NOT EXISTS muted_entities(
                type TEXT NOT NULL,
                entity_key TEXT NOT NULL,
                created_at INTEGER NOT NULL,
                alias TEXT NOT NULL DEFAULT '',
                PRIMARY KEY(type, entity_key)
            )""".trimIndent()
    }
}
