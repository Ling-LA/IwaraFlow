package com.ling.iwaraflow

import androidx.core.graphics.drawable.toDrawable
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * “不感兴趣”底部面板：长按画面上半区弹出，像哔哩哔哩那样按类型选——
 * 只是这条视频、这个作者，还是某个标签。选完直接写进口味画像。
 */
object DislikeSheet {
    enum class Kind { VIDEO, AUTHOR, TAG }

    /**
     * 作者 / 标签的负反馈强度；标签在画像里按 0.45 折算，所以给得更重。
     * 视频那一档只压这一条视频本身（不落到作者和标签上），所以可以给得很重：
     * 用户已经明说不想看它了，就别再出现。
     */
    const val VIDEO_WEIGHT = -6.0
    const val AUTHOR_WEIGHT = -2.5
    const val TAG_WEIGHT = -4.0
    const val MAX_TAGS = 8

    fun show(context: Context, item: VideoItem, history: HistoryStore, onApplied: ((VideoItem, Kind) -> Unit)?) {
        val activity = hostActivity(context) ?: return
        if (activity.isFinishing || activity.isDestroyed) return
        val density = context.resources.displayMetrics.density
        val dp = { v: Int -> (v * density).toInt() }
        val dialog = Dialog(activity, R.style.Theme_IwaraFlow_Sheet)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

        val list = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), 0, dp(12))
        }
        val sheet = ScrollView(activity).apply { addView(list); isFillViewport = false }
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            tag = "dislike_panel"
            background = androidx.core.content.ContextCompat.getDrawable(activity, R.drawable.bg_comments_panel)
        }
        // 与评论面板相同：把手、固定标题行、分隔线、可滚动内容。
        // 拖动时移动整个面板，标题不会与选项列表分离。
        val drag = SheetDragToDismiss(container) { dialog.dismiss() }
        val handle = android.widget.FrameLayout(activity).apply {
            addView(View(activity).apply {
                setBackgroundColor(0xFFD5DEE6.toInt())
            }, android.widget.FrameLayout.LayoutParams(dp(40), dp(4), Gravity.CENTER))
            setOnTouchListener(drag)
        }
        container.addView(handle, LinearLayout.LayoutParams(-1, dp(24)))
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), 0, dp(6), 0)
            setOnTouchListener(drag)
        }
        header.addView(TextView(activity).apply {
            text = UiText.text(R.string.ui_2abc3ad8d471, "不感兴趣"); textSize = 17f; setTextColor(0xFF17324A.toInt())
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER_VERTICAL
            androidx.core.view.ViewCompat.setAccessibilityHeading(this, true)
        }, LinearLayout.LayoutParams(0, -1, 1f))
        header.addView(TextView(activity).apply {
            text = "✕"; textSize = 18f; gravity = Gravity.CENTER; setTextColor(0xFF607D93.toInt())
            contentDescription = UiText.text(R.string.ui_fd23d71de286, "关闭不感兴趣选项")
            setOnClickListener { dialog.dismiss() }
        }, LinearLayout.LayoutParams(dp(44), dp(44)))
        container.addView(header, LinearLayout.LayoutParams(-1, dp(48)))
        container.addView(View(activity).apply {
            setBackgroundColor(0xFFEEF2F6.toInt())
        }, LinearLayout.LayoutParams(-1, dp(1)))
        container.addView(sheet, LinearLayout.LayoutParams(-1, 0, 1f))
        fun row(label: String, strong: Boolean = false, onClick: () -> Unit) {
            list.addView(TextView(activity).apply {
                text = label
                textSize = 15f
                setTextColor(if (strong) 0xFF17324A.toInt() else 0xFF285C7B.toInt())
                gravity = Gravity.CENTER_VERTICAL
                minHeight = dp(48)
                maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(dp(20), 0, dp(20), 0)
                background = with(android.util.TypedValue()) {
                    activity.theme.resolveAttribute(android.R.attr.selectableItemBackground, this, true)
                    androidx.core.content.ContextCompat.getDrawable(activity, resourceId)
                }
                setOnClickListener { dialog.dismiss(); onClick() }
            })
        }
        fun divider() {
            list.addView(View(activity).apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
                setBackgroundColor(0xFFEEF2F6.toInt())
            })
        }

        fun choose(kind: Kind, tag: String = "") {
            history.post {
                runCatching { apply(activity, item, history, kind, tag, onApplied) }.onFailure {
                    activity.runOnUiThread {
                        Toast.makeText(activity, UiText.text(R.string.ui_7eb35aecd020, "未能保存不感兴趣设置，请检查存储空间后重试"), Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
        row(UiText.text(R.string.ui_5391f415c191, "减少推荐：当前视频"), strong = true) { choose(Kind.VIDEO) }
        if (item.author.isNotBlank()) {
            divider()
            row(UiText.text(R.string.ui_4654c216b0db, "屏蔽作者 @%1\$s", item.author)) { choose(Kind.AUTHOR) }
        }
        item.tags.take(MAX_TAGS).forEach { tag ->
            divider()
            row(UiText.text(R.string.ui_65b314fc440b, "屏蔽标签 #%1\$s", tag)) { choose(Kind.TAG, tag) }
        }
        divider()
        row(UiText.text(R.string.ui_2cd0f3be8738, "取消")) { }

        // Floating windows are kept above the navigation bar on newer Android versions.
        // Use a transparent full-window host, with only the actual panel drawn and clickable.
        val root = android.widget.FrameLayout(activity)
        container.isClickable = true
        root.addView(container, android.widget.FrameLayout.LayoutParams(-1, -1))
        root.setOnClickListener { dialog.dismiss() }
        var navigationInsets = androidx.core.graphics.Insets.NONE
        fun layoutPanel() {
            if (root.width <= 0 || root.height <= 0) return
            val landscape = root.width > root.height
            val size = panelSize(root.width, root.height, density)
            list.measure(View.MeasureSpec.makeMeasureSpec(size.first, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
            val contentHeight = dp(73) + list.measuredHeight + navigationInsets.bottom
            val params = container.layoutParams as android.widget.FrameLayout.LayoutParams
            params.width = size.first; params.height = minOf(size.second, contentHeight)
            // Both orientations meet the bottom edge; only the panel paints its safe area.
            params.gravity = Gravity.BOTTOM or if (landscape) Gravity.START else Gravity.CENTER_HORIZONTAL
            params.leftMargin = if (landscape) dp(16) + navigationInsets.left else 0
            container.layoutParams = params
            container.setPadding(0, 0, 0, navigationInsets.bottom)
            dialog.window?.let { window ->
                @Suppress("DEPRECATION")
                window.navigationBarColor = Color.TRANSPARENT
                androidx.core.view.WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightNavigationBars = !landscape
            }
        }
        root.addOnLayoutChangeListener { _, l, t, r, b, oldL, oldT, oldR, oldB ->
            if (r-l != oldR-oldL || b-t != oldB-oldT) layoutPanel()
        }
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            navigationInsets = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.navigationBars())
            layoutPanel()
            insets
        }
        dialog.setContentView(root)
        dialog.setCanceledOnTouchOutside(true)
        dialog.window?.apply {
            setBackgroundDrawable(Color.TRANSPARENT.toDrawable())

            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND or WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
            setDimAmount(0.3f)
            androidx.core.view.WindowCompat.setDecorFitsSystemWindows(this, false)
            @Suppress("DEPRECATION")
            navigationBarColor = Color.TRANSPARENT
            if (android.os.Build.VERSION.SDK_INT >= 29) isNavigationBarContrastEnforced = false
            androidx.core.view.WindowCompat.getInsetsController(this, decorView).isAppearanceLightNavigationBars = activity.resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_PORTRAIT
        }
        dialog.show()
        dialog.window?.apply {
            setGravity(Gravity.FILL)
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        androidx.core.view.ViewCompat.requestApplyInsets(root)

    }

    internal fun panelSize(width: Int, height: Int, density: Float): Pair<Int, Int> =
        if (width > height) minOf((width*0.44f).toInt(), (360*density).toInt()) to (height*0.86f).toInt()
        else minOf((width-24*density).toInt(), (560*density).toInt()).coerceAtLeast(1) to (height*0.6f).toInt()

    /** 只把选中的那一维写进画像：作者不带标签，标签不带作者。 */
    internal fun apply(context: Context, item: VideoItem, history: HistoryStore, kind: Kind, tag: String, onApplied: ((VideoItem, Kind) -> Unit)?) {
        val before = history.mutedEntities()
        val at = System.currentTimeMillis()
        when (kind) {
            Kind.VIDEO -> {
                // 只记视频 id：这一行不带作者也不带标签，画像也只按视频维度算它。
                history.recordInteraction(
                    VideoItem(item.id, item.title, "", emptyList(), 0),
                    HistoryStore.ACTION_DISLIKE_VIDEO, VIDEO_WEIGHT
                )
            }
            Kind.AUTHOR -> {
                // 两笔都要记：行为表那条负责压分（会衰减），muted_entities 那条是永久硬屏蔽。
                history.muteAuthor(item.author, item.authorId)
            }
            Kind.TAG -> {
                history.mute(HistoryStore.MUTE_TAG, tag)
            }
        }
        history.markSeen(item.id)
        val showResult = Runnable {
            val activity = hostActivity(context)
            if (activity != null && (activity.isFinishing || activity.isDestroyed)) return@Runnable
            Toast.makeText(context, when (kind) {
                Kind.VIDEO -> UiText.text(R.string.ui_6684967993e6, "已跳过这条视频")
                Kind.AUTHOR -> UiText.text(R.string.ui_ef3685448f7d, "不再推荐 @") + item.author
                Kind.TAG -> UiText.text(R.string.ui_57942c0b33f8, "不再推荐 #") + tag
            }, Toast.LENGTH_SHORT).show()
            onApplied?.invoke(item, kind)
            activity?.let { UndoNotice.show(it, if (kind == Kind.VIDEO) UiText.text(R.string.ui_50d1930fc32c, "已减少此视频的推荐") else UiText.text(R.string.ui_56c9f1d6ed64, "已屏蔽，搜索不受影响")) {
                history.post {
                    when (kind) {
                        Kind.VIDEO -> history.interestDatabase.delete("interactions", "video_id=? AND action=? AND created_at>=?", arrayOf(item.id, HistoryStore.ACTION_DISLIKE_VIDEO, at.toString()))
                        Kind.AUTHOR -> if (item.authorId !in before.authorIds && item.author.lowercase() !in before.authors) history.unmuteAuthor(item.author)
                        Kind.TAG -> if (SearchQuery.canonicalTag(tag) !in before.tags.map(SearchQuery::canonicalTag)) history.unmute(HistoryStore.MUTE_TAG, tag)
                    }
                    history.invalidateInterests()
                }
            } }
        }
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) showResult.run()
        else android.os.Handler(android.os.Looper.getMainLooper()).post(showResult)
    }

    private fun hostActivity(context: Context): Activity? {
        var c: Context? = context
        while (c is ContextWrapper) {
            if (c is Activity) return c
            c = c.baseContext
        }
        return null
    }
}
