package com.ling.iwaraflow

import android.app.Activity
import android.content.ContextWrapper
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 哔哩哔哩式的半屏面板，两个页签：「简介」和「评论」。
 *
 * 面板贴在屏幕底部，高度由页面按当前视频的画面算出来（见 [panelHeight]），
 * 面板顶边正好对齐画面底边：横屏视频画面本来就在上半屏，面板直接接在下面；
 * 竖屏视频铺满整屏，打开面板时画面按比例缩到上面那块，不被面板挡住。
 * 打开面板不动播放器，视频照常播。
 *
 * 评论直接对接 Iwara 官网：列表是官方评论，回复也发到官网。
 * 写评论走 [CommentInputDialog]：键盘只顶起那个输入层，面板和视频都不动。
 * 外语的简介和评论在面板打开时自动翻成当前应用语言，可切回原文；关掉面板就不再发翻译请求。
 */
class CommentsPanel(
    private val root: View,
    private val api: IwaraApi,
    /** 没登录就发评论时叫页面弹登录框。 */
    private val onNeedLogin: () -> Unit,
    /** 面板开合时通知页面：开着时给出画面要让出的顶部和底部留白（像素）。 */
    private val onLayoutChanged: (open: Boolean, top: Int, bottom: Int) -> Unit,
    /** 点了评论者的头像 / 名字：页面去打开这个用户的主页。 */
    private val onOpenAuthor: ((IwaraAuthor) -> Unit)? = null,
    /** 评论发送成功：页面把它记进口味画像。 */
    private val onCommentPosted: ((VideoItem) -> Unit)? = null,
    /** 点了简介页里的标签：页面去搜这个标签。 */
    private val onOpenTag: ((String) -> Unit)? = null,
    /** 「为什么推荐给我」：页面按视频 id 给出推荐理由，没有就不显示这一行。 */
    private val reasonFor: ((String) -> String?)? = null,
    private val onDanmakuPosted: ((VideoItem, IwaraComment) -> Unit)? = null
) {
    enum class Tab { INFO, COMMENTS, DANMAKU }

    private val tabDanmaku = root.findViewById<View>(R.id.panelTabDanmaku)
    private val tabDanmakuLabel = root.findViewById<TextView>(R.id.panelTabDanmakuLabel)
    private val tabDanmakuLine = root.findViewById<View>(R.id.panelTabDanmakuLine)
    private val tabInfo = root.findViewById<View>(R.id.panelTabInfo)
    private val tabInfoLabel = root.findViewById<TextView>(R.id.panelTabInfoLabel)
    private val tabInfoLine = root.findViewById<View>(R.id.panelTabInfoLine)
    private val tabComments = root.findViewById<View>(R.id.panelTabComments)
    private val title = root.findViewById<TextView>(R.id.commentsTitle)
    private val tabCommentsLine = root.findViewById<View>(R.id.panelTabCommentsLine)
    private val list = root.findViewById<RecyclerView>(R.id.commentsList)
    private val status = root.findViewById<TextView>(R.id.commentsStatus)
    private val infoTitle = root.findViewById<TextView>(R.id.infoTitle)
    private val infoMeta = root.findViewById<TextView>(R.id.infoMeta)
    private val infoTags = root.findViewById<TextView>(R.id.infoTags)
    private val infoTranslate = root.findViewById<TextView>(R.id.infoTranslate)
    private val infoBody = root.findViewById<TextView>(R.id.infoBody)
    private val replyBar = root.findViewById<View>(R.id.commentsReplyBar)
    private val replyTarget = root.findViewById<TextView>(R.id.commentsReplyTarget)
    private val inputRow = root.findViewById<View>(R.id.commentsInputRow)
    private val input = root.findViewById<TextView>(R.id.commentsInput)
    private val pages = root.findViewById<SwipeTabsLayout>(R.id.panelPages)

    private val adapter = CommentListAdapter(
        onReply = ::startReply, onLoadReplies = ::loadReplies, onOpenAuthor = onOpenAuthor
    )
    private var video: VideoItem? = null
    private var tab = Tab.COMMENTS
    private var replyTo: IwaraComment? = null
    /** 还没发出去的文字；关掉输入层再打开还在。 */
    private var draft = ""
    /** 评论列表已经为哪条视频拉过了；简介页签先打开时评论要等切过去才拉。 */
    private var commentsLoadedFor: String? = null
    private var nextPage = 0
    private var hasMore = false
    private var loadingPage = false
    private var sending = false
    /** 每次换视频加一，旧请求回来时对不上就丢掉。 */
    private var generation = 0
    private var total = -1
    /** 简介正文的翻译状态；null 表示还没请求。 */
    private var infoTranslation: Translator.State? = null
    private var infoLanguage = Translator.targetLanguage
    private var detailRequested = false

    val isOpen: Boolean get() = root.visibility == View.VISIBLE

    init {
        list.layoutManager = LinearLayoutManager(root.context)
        list.adapter = adapter
        list.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (dy <= 0 || !hasMore || loadingPage) return
                val lm = recyclerView.layoutManager as LinearLayoutManager
                if (lm.findLastVisibleItemPosition() >= adapter.itemCount - 6) loadPage()
            }
        })
        root.findViewById<View>(R.id.commentsClose).setOnClickListener { close() }
        root.findViewById<View>(R.id.commentsReplyCancel).setOnClickListener { cancelReply() }
        val drag = DragToDismiss()
        root.findViewById<View>(R.id.panelHandle).setOnTouchListener(drag)
        root.findViewById<View>(R.id.panelHeader).setOnTouchListener(drag)
        tabInfo.setOnClickListener { selectTab(Tab.INFO) }
        tabComments.setOnClickListener { selectTab(Tab.COMMENTS) }
        // 手指滑到哪一页，页签跟着走。
        tabDanmaku.setOnClickListener { selectTab(Tab.DANMAKU) }
        pages.addView(DanmakuSettings.create(root.context), android.widget.FrameLayout.LayoutParams(-1, -1))
        pages.onPageSettled = { index -> applyTab(Tab.entries[index]) }
        infoTags.movementMethod = android.text.method.LinkMovementMethod.getInstance()
        infoTags.highlightColor = 0x33285C7B
        input.setOnClickListener { openInput() }
        renderInput()
    }

    /**
     * 打开面板看 [item]。[panelHeight] 是面板高度，[videoTop] 是画面要从哪里开始
     * （通常是顶栏底边），都是像素；[initialTab] 是先显示哪个页签。
     */
    fun open(item: VideoItem, panelHeight: Int, videoTop: Int, initialTab: Tab = Tab.COMMENTS) {
        val sameVideo = video?.id == item.id && isOpen
        video = item
        val params = root.layoutParams
        params.height = panelHeight
        root.layoutParams = params
        root.visibility = View.VISIBLE
        onLayoutChanged(true, videoTop, panelHeight)
        adapter.translationEnabled = true
        if (sameVideo) { selectTab(initialTab); return }
        generation++
        sending = false
        cancelReply()
        draft = ""
        renderInput()
        adapter.replaceAll(emptyList())
        commentsLoadedFor = null
        nextPage = 0; hasMore = false; loadingPage = false; total = -1
        title.text = UiText.text(R.string.ui_6849b8254d20, "评论")
        hideStatus()
        infoTranslation = null
        detailRequested = false
        renderInfo(item)
        // 刚打开，不用滑动动画，直接停在该在的那一页。
        selectTab(initialTab, animate = false)
    }

    /** Direct composer, without opening the full comment list or posting anything automatically. */
    fun quickComment(item: VideoItem) {
        if (video?.id != item.id) {
            generation++; video = item; draft = ""; sending = false
            commentsLoadedFor = null; adapter.replaceAll(emptyList()); total = -1
        }
        cancelReply()
        openInput(quick = true)
    }

    fun close() {
        if (!isOpen) return
        root.animate().cancel()
        root.translationY = 0f
        root.visibility = View.GONE
        adapter.translationEnabled = false
        onLayoutChanged(false, 0, 0)
    }

    /**
     * 按住把手往下拖：面板跟着手指走，松手时拖过面板高度的四分之一（或者甩得够快）
     * 就收起，否则弹回去。往上拖不动。
     */
    private inner class DragToDismiss : View.OnTouchListener {
        private var startY = 0f
        private var startTime = 0L
        private var dragging = false
        private val slop = android.view.ViewConfiguration.get(root.context).scaledTouchSlop

        override fun onTouch(v: View, event: android.view.MotionEvent): Boolean {
            when (event.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    startY = event.rawY
                    startTime = event.eventTime
                    dragging = false
                    root.animate().cancel()
                    return true
                }
                android.view.MotionEvent.ACTION_MOVE -> {
                    val dy = event.rawY - startY
                    if (!dragging && dy > slop) dragging = true
                    if (dragging) root.translationY = dy.coerceAtLeast(0f)
                    return true
                }
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                    val dy = event.rawY - startY
                    val elapsed = (event.eventTime - startTime).coerceAtLeast(1L)
                    val fling = dy > slop * 2 && dy / elapsed > 1.2f   // 像素 / 毫秒
                    val farEnough = dy > root.height * DISMISS_FRACTION
                    if (event.actionMasked == android.view.MotionEvent.ACTION_UP && dragging && (farEnough || fling)) {
                        root.animate().translationY(root.height.toFloat()).setDuration(160L)
                            .withEndAction { close() }.start()
                    } else {
                        root.animate().translationY(0f).setDuration(160L).start()
                    }
                    dragging = false
                    return true
                }
            }
            return false
        }
    }

    /** 页面销毁时调，之后回来的请求全部作废。 */
    fun release() {
        generation++
        video = null
        adapter.translationEnabled = false
    }

    /** 切页签：内容区滑过去（打开面板时 [animate] 传 false，直接就位）。 */
    private fun selectTab(next: Tab, animate: Boolean = true) {
        pages.setPage(next.ordinal, animate)
        applyTab(next)
    }

    /** 页签本身的样式和这一页要做的事；滑动落定和点页签都会走到这里，重复调用无副作用。 */
    private fun applyTab(next: Tab) {
        tab = next
        val info = next == Tab.INFO
        val commenting = next == Tab.COMMENTS
        tabDanmakuLabel.setTextColor(if (next == Tab.DANMAKU) 0xFF17324A.toInt() else 0xFF8A9BAA.toInt())
        tabDanmakuLabel.setTypeface(null, if (next == Tab.DANMAKU) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
        tabDanmakuLine.visibility = if (next == Tab.DANMAKU) View.VISIBLE else View.INVISIBLE
        tabInfoLabel.setTextColor(if (info) 0xFF17324A.toInt() else 0xFF8A9BAA.toInt())
        tabInfoLabel.setTypeface(null, if (info) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
        tabInfoLine.visibility = if (info) View.VISIBLE else View.INVISIBLE
        title.setTextColor(if (commenting) 0xFF17324A.toInt() else 0xFF8A9BAA.toInt())
        title.setTypeface(null, if (commenting) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
        tabCommentsLine.visibility = if (commenting) View.VISIBLE else View.INVISIBLE

        // 两页一直都在，只是被挪到屏幕外；底部的输入栏不属于页面，跟着页签切。
        inputRow.visibility = if (commenting) View.VISIBLE else View.GONE
        replyBar.visibility = if (commenting && replyTo != null) View.VISIBLE else View.GONE
        if (info) {
            ensureDescription()
        } else if (commenting) {
            val item = video
            if (item != null && commentsLoadedFor != item.id) {
                commentsLoadedFor = item.id
                showStatus(UiText.text(R.string.ui_4927a53bcc88, "加载中…"))
                loadPage()
            }
        }
    }

    // ---------------------------------------------------------------- 简介

    private fun renderInfo(item: VideoItem) {
        infoTitle.text = item.title
        val parts = ArrayList<String>()
        parts += "@${item.author}"
        if (item.createdAt > 0L) parts += SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).format(Date(item.createdAt))
        if (item.views > 0) parts += UiText.text(R.string.ui_39257f493b73, "%1\$s 次播放", formatCount(item.views))
        if (item.likes > 0) parts += UiText.text(R.string.ui_4c8d5207c220, "%1\$s 赞", formatCount(item.likes))
        // 「为什么推荐给我」：这条是怎么被选出来的。推荐流之外（作者页、搜索页）没有理由，就不写。
        val reason = reasonFor?.invoke(item.id)?.takeIf { it.isNotBlank() }
        infoMeta.text = parts.joinToString("  ·  ") + (reason?.let { UiText.text(R.string.ui_2e26a491185a, "\n推荐理由：%1\$s", it) }.orEmpty())
        renderTags(item)
        renderDescription(item)
    }

    /** 标签一个一个摆出来，每个都能点：点了去搜这个标签。 */
    private fun renderTags(item: VideoItem) {
        infoTags.visibility = if (item.tags.isEmpty()) View.GONE else View.VISIBLE
        if (item.tags.isEmpty()) return
        val open = onOpenTag
        if (open == null) {
            infoTags.text = item.tags.joinToString("  ") { "#$it" }
            return
        }
        val text = android.text.SpannableStringBuilder()
        item.tags.forEach { tag ->
            val start = text.length
            text.append("#").append(tag)
            text.setSpan(object : android.text.style.ClickableSpan() {
                override fun onClick(widget: View) = open(tag)
                override fun updateDrawState(ds: android.text.TextPaint) {
                    ds.color = 0xFF285C7B.toInt()
                    ds.isUnderlineText = false
                }
            }, start, text.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            text.append("   ")
        }
        infoTags.text = text
    }

    private fun renderDescription(item: VideoItem) {
        val text = item.description.trim()
        if (infoLanguage != Translator.targetLanguage) {
            infoLanguage = Translator.targetLanguage
            infoTranslation = null
        }
        infoTranslate.setOnClickListener(null)
        if (text.isBlank()) {
            infoBody.text = if (detailRequested) UiText.text(R.string.ui_346ff60e6c7c, "读取中…") else UiText.text(R.string.ui_5ad78db20614, "暂无简介")
            infoTranslate.visibility = View.GONE
            return
        }
        infoBody.text = text
        if (!Translator.needsTranslation(text)) {
            infoTranslate.visibility = View.GONE
            return
        }
        var state = infoTranslation
        if (state == null) {
            val hit = Translator.cached(text)
            if (hit != null) {
                state = Translator.State.Done(hit)
                infoTranslation = state
            } else if (isOpen) {
                requestInfoTranslation(item, text)
                state = infoTranslation
            }
        }
        when (val s = state) {
            null -> infoTranslate.visibility = View.GONE
            Translator.State.Loading -> {
                infoTranslate.visibility = View.VISIBLE
                infoTranslate.text = UiText.text(R.string.ui_07f81963cdeb, "翻译中…")
            }
            is Translator.State.Done -> {
                if (Translator.isTargetSource(s.translation)) {
                    infoTranslate.visibility = View.GONE
                    return
                }
                infoTranslate.visibility = View.VISIBLE
                if (s.showOriginal) {
                    infoTranslate.text = UiText.text(R.string.ui_f700b5e9ee78, "原文 · 查看译文")
                } else {
                    infoBody.text = s.translation.text
                    infoTranslate.text = UiText.text(R.string.ui_4b7ebfd54dbe, "%1\$s · 显示原文", Translator.sourceLabel(s.translation))
                }
                infoTranslate.setOnClickListener {
                    infoTranslation = s.copy(showOriginal = !s.showOriginal)
                    renderDescription(item)
                }
            }
            is Translator.State.Failed -> {
                infoTranslate.visibility = View.VISIBLE
                infoTranslate.text = UiText.text(R.string.ui_0370932b3629, "翻译失败：%1\$s · 重试", s.message)
                infoTranslate.setOnClickListener { requestInfoTranslation(item, text); renderDescription(item) }
            }
        }
    }

    private fun requestInfoTranslation(item: VideoItem, text: String) {
        infoTranslation = Translator.State.Loading
        val gen = generation
        val target = infoLanguage
        Translator.translate(text) { result ->
            if (gen != generation || video?.id != item.id || target != Translator.targetLanguage) return@translate
            infoTranslation = result.fold(
                onSuccess = { Translator.State.Done(it) },
                onFailure = { Translator.State.Failed(Translator.explain(it)) }
            )
            renderDescription(item)
        }
    }

    /** 本地表里存的视频没带简介，打开简介页时补拉一次详情。 */
    private fun ensureDescription() {
        val item = video ?: return
        if (item.description.isNotBlank() || detailRequested || item.id.isBlank()) return
        detailRequested = true
        renderDescription(item)
        val gen = generation
        api.getVideo(item.id) { result ->
            root.post {
                if (gen != generation || video?.id != item.id) return@post
                result.onSuccess { detail ->
                    item.description = detail.description
                    detailRequested = false
                    renderDescription(item)
                }.onFailure {
                    detailRequested = false
                    infoBody.text = UiText.text(R.string.ui_3f115391dc24, "简介读取失败：%1\$s", IwaraApi.explainError(it))
                }
            }
        }
    }

    private fun formatCount(value: Int): String = when {
        value >= 10_000 -> UiText.text(R.string.ui_2e9d50202040, "%.1f 万").format(value / 10_000.0)
        else -> value.toString()
    }

    // ---------------------------------------------------------------- 评论

    private fun loadPage() {
        val item = video ?: return
        if (loadingPage) return
        loadingPage = true
        val page = nextPage
        val gen = generation
        api.getComments(item.id, page) { result ->
            root.post {
                if (gen != generation) return@post
                loadingPage = false
                result.onSuccess { data ->
                    hasMore = data.hasMore
                    nextPage = page + 1
                    if (data.total >= 0) total = data.total
                    if (page == 0) adapter.replaceAll(data.comments) else adapter.append(data.comments)
                    refreshTitle()
                    if (adapter.itemCount == 0) showStatus(UiText.text(R.string.ui_923ba1cfef8f, "还没有评论，来说第一句")) else hideStatus()
                }.onFailure {
                    if (adapter.itemCount == 0) {
                        showStatus(NetworkProxy.explain(it.message) ?: UiText.text(R.string.ui_e6b7ea3efd18, "评论加载失败：%1\$s", IwaraApi.explainError(it)))
                    } else {
                        Toast.makeText(root.context, UiText.text(R.string.ui_e6b7ea3efd18, "评论加载失败：%1\$s", IwaraApi.explainError(it)), Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    private fun loadReplies(parent: IwaraComment, done: (Result<List<IwaraComment>>) -> Unit) {
        val item = video ?: return done(Result.failure(IllegalStateException(UiText.text(R.string.ui_c515c9c399a4, "面板已关闭"))))
        val gen = generation
        api.getComments(item.id, 0, parentId = parent.id) { result ->
            root.post {
                if (gen != generation) return@post
                done(result.map { it.comments })
            }
        }
    }

    private fun refreshTitle() {
        val count = if (total >= 0) total else adapter.topLevelCount()
        title.text = if (count > 0) UiText.text(R.string.ui_cea38c59a2c2, "评论 %1\$s", count) else UiText.text(R.string.ui_6849b8254d20, "评论")
    }

    private fun replyName(target: IwaraComment): String =
        target.author.name.ifBlank { target.author.username }.ifBlank { UiText.text(R.string.ui_34a917cd44b0, "匿名") }

    private fun startReply(target: IwaraComment) {
        replyTo = target
        replyBar.visibility = View.VISIBLE
        replyTarget.text = UiText.text(R.string.ui_3f698904a891, "回复 @%1\$s：%2\$s", replyName(target), target.body.take(40))
        renderInput()
        openInput()
    }

    private fun cancelReply() {
        replyTo = null
        replyBar.visibility = View.GONE
        renderInput()
    }

    /** 底部那条输入入口：有草稿显示草稿，没有就显示提示语。 */
    private fun renderInput() {
        val target = replyTo
        if (draft.isNotBlank()) {
            input.text = draft
            input.setTextColor(0xFF17324A.toInt())
        } else {
            input.text = if (target == null) UiText.text(R.string.ui_72a70e767e8c, "说点什么…") else UiText.text(R.string.ui_bfa4a6ad0272, "回复 @%1\$s", replyName(target))
            input.setTextColor(0xFF8A9BAA.toInt())
        }
    }

    /** 面板所在的 Activity；布局可能被主题包装过，沿着 baseContext 往外找。 */
    private fun hostActivity(): Activity? {
        var context = root.context
        while (context is ContextWrapper) {
            if (context is Activity) return context
            context = context.baseContext
        }
        return null
    }

    private fun openInput(quick: Boolean = false) {
        if (sending) { Toast.makeText(root.context, UiText.text(R.string.ui_13b240284c01, "正在发送，请稍候"), Toast.LENGTH_SHORT).show(); return }
        val activity = hostActivity() ?: return
        if (activity.isFinishing || activity.isDestroyed) return
        if (!api.isLoggedIn()) { onNeedLogin(); return }
        CommentInputDialog(
            activity,
            replyTo = replyTo?.let { "@${replyName(it)}" },
            draft = draft,
            onSend = ::submit,
            onDraft = { draft = it; renderInput() },
            hint = if (quick) UiText.text(R.string.ui_cb9e61d8f46c, "发送弹幕评论（同步到 Iwara）") else null
        ).show()
    }

    private fun submit(text: String) {
        val item = video ?: return
        if (sending) return
        if (!api.isLoggedIn()) { draft = text; renderInput(); onNeedLogin(); return }
        val target = replyTo
        // 回复「回复」时挂到同一条顶层评论下，官网也是这样组织的。
        val parentId = target?.let { it.parentId.ifBlank { it.id } }?.takeIf { it.isNotBlank() }
        sending = true
        draft = ""
        renderInput()
        val gen = generation
        api.postComment(item.id, text, parentId) { result ->
            root.post {
                if (gen != generation) return@post
                sending = false
                result.onSuccess { posted ->
                    if (parentId == null) {
                        onDanmakuPosted?.invoke(item, posted)
                        adapter.prepend(posted)
                        list.scrollToPosition(0)
                    } else {
                        adapter.addReply(parentId, posted)
                    }
                    if (total >= 0 && parentId == null) total++
                    refreshTitle()
                    hideStatus()
                    cancelReply()
                    onCommentPosted?.invoke(item)
                    Toast.makeText(root.context, UiText.text(R.string.ui_7fec629f1145, "已发送到 Iwara"), Toast.LENGTH_SHORT).show()
                }.onFailure {
                    // 没发出去的内容留作草稿，再点输入框还能接着改。
                    draft = text
                    renderInput()
                    val message = it.message ?: UiText.text(R.string.ui_d4756a5c8fc6, "评论发送失败")
                    Toast.makeText(root.context, message, Toast.LENGTH_LONG).show()
                    if (message.contains("登录")) onNeedLogin() // ui-literal: API error detection
                }
            }
        }
    }

    private fun showStatus(text: String) {
        status.text = text
        // 状态文字就在评论页里，跟着那一页一起被挪进挪出，不用再按页签判断。
        status.visibility = View.VISIBLE
    }

    private fun hideStatus() { status.text = ""; status.visibility = View.GONE }

    companion object {
        /** 把手往下拖过面板高度的这个比例松手就收起。 */
        const val DISMISS_FRACTION = 0.25f
        /** 面板最矮占屏幕高度的多少：竖屏视频也得给评论留出能看的空间。 */
        const val MIN_FRACTION = 0.45f
        /** 面板最高占屏幕高度的多少：横屏视频上面至少留出画面本身。 */
        const val MAX_FRACTION = 0.70f

        /**
         * 画面按 fit 铺满屏幕宽度时的高度。[aspect] 是宽 / 高；不知道时按竖屏视频、
         * 铺满整屏来算。
         */
        fun renderedHeight(screenWidth: Int, screenHeight: Int, aspect: Float?): Int =
            if (aspect != null && aspect > 0f) (screenWidth / aspect).toInt() else screenHeight

        /**
         * 面板高度：顶栏以下、画面以下剩下的全给面板，但限制在屏幕高度的 45%～70% 之间。
         * 横屏视频（画面矮）面板就高，顶边正好接在画面底边；竖屏视频画面铺满，
         * 剩不下空间，就取最小值，画面再缩进上面那块。
         *
         * [gap] 让面板顶边比“刚好贴住画面”再往下收一点（像素）；画面随之整体下移，
         * 底边仍然贴着面板，只是离顶栏远一些。
         */
        fun panelHeight(screenWidth: Int, screenHeight: Int, topBarHeight: Int, aspect: Float?, gap: Int = 0): Int {
            val rendered = renderedHeight(screenWidth, screenHeight, aspect)
            val free = screenHeight - topBarHeight - rendered - gap.coerceAtLeast(0)
            val min = (screenHeight * MIN_FRACTION).toInt()
            val max = (screenHeight * MAX_FRACTION).toInt()
            return free.coerceIn(min, max)
        }

        /**
         * 画面区域的顶边。面板开着时画面被限制在 [top, screenHeight - panel] 里：
         * 横屏画面比这块矮，就把顶边往下挪到刚好贴住面板，画面底边 = 面板顶边；
         * 竖屏画面比这块高，顶边就是顶栏底边，画面按高度缩小、底边同样贴住面板。
         */
        fun videoTop(screenWidth: Int, screenHeight: Int, topBarHeight: Int, aspect: Float?, panel: Int): Int {
            val rendered = renderedHeight(screenWidth, screenHeight, aspect)
            return (screenHeight - panel - rendered).coerceAtLeast(topBarHeight)
        }
    }
}
