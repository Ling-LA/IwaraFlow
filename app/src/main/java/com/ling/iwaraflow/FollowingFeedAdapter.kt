package com.ling.iwaraflow

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import coil.dispose
import coil.load

/** Position zero is the creator strip. Only videos belong to the playback sequence. */
internal class FollowingFeedAdapter(
    private val onAuthor: (IwaraAuthor) -> Unit,
    private val onAll: () -> Unit,
    private val onVideo: (VideoItem) -> Unit,
    private val onComments: (VideoItem) -> Unit,
    private val onShare: (VideoItem) -> Unit,
    private val onLike: (VideoItem) -> Unit
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
    private var videos = emptyList<VideoItem>()
    private var creators = emptyList<IwaraAuthor>()
    private var frequent = false
    private var signedIn = false

    fun submit(items: List<VideoItem>, follows: List<IwaraAuthor>, views: Map<String, Int>, loggedIn: Boolean,
               refreshMetadata: Boolean = false) {
        val previous = videos
        val oldCount = itemCount
        val oldCreators = creators
        val oldFrequent = frequent
        signedIn = loggedIn
        videos = if (signedIn) items.toList() else emptyList()
        val authors = LinkedHashMap<String, IwaraAuthor>()
        for (video in videos) {
            if (video.authorId.isNotBlank()) authors.putIfAbsent(video.authorId, video.creator())
        }
        for (author in follows) {
            if (author.id.isNotBlank() && (author.id !in authors || author.avatarUrl.isNotBlank())) authors[author.id] = author
        }
        val ranked = authors.values.sortedByDescending { views[it.id] ?: 0 }
        val watched = ranked.filter { (views[it.id] ?: 0) > 0 }
        frequent = watched.size >= 3
        creators = (if (frequent) watched else ranked).take(20)
        if (oldCount == 0 || !signedIn) {
            replaceRange(oldCount, itemCount)
            return
        }
        val headerChanged = oldCreators != creators || oldFrequent != frequent
        if (headerChanged) notifyItemChanged(0)
        updateCards(previous, videos, 1, refreshMetadata || headerChanged)
    }

    fun likeChanged(id: String) {
        val index = videos.indexOfFirst { it.id == id }
        if (index >= 0) notifyItemChanged(index + 1, CardMetadata)
    }

    override fun getItemCount() = if (signedIn) videos.size + 1 else 0
    override fun getItemViewType(position: Int) = if (position == 0) 0 else 1
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder =
        if (viewType == 0) Header(parent.context) else Post(parent.context)

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (holder) {
            is Header -> holder.bind()
            is Post -> holder.bind(videos[position - 1])
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int, payloads: MutableList<Any>) {
        if (holder is Post && payloads.isNotEmpty() && payloads.all { it === CardMetadata }) {
            holder.bindMetadata(videos[position - 1])
        } else onBindViewHolder(holder, position)
    }

    override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
        if (holder is Post) holder.cover.dispose()
        super.onViewRecycled(holder)
    }

    private fun VideoItem.creator() = IwaraAuthor(authorId, author, authorUsername, avatarUrl = authorAvatarUrl, following = true)

    private abstract class Row(val context: Context) : RecyclerView.ViewHolder(LinearLayout(context)) {
        val column = (itemView as LinearLayout).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = RecyclerView.LayoutParams(-1, -2).apply { bottomMargin = dp(8) }
            setBackgroundColor(context.getColor(R.color.page_surface))
        }
        fun dp(size: Int) = (context.resources.displayMetrics.density * size + .5f).toInt()
        fun label(size: Float, color: Int = R.color.page_text, bold: Boolean = false) = TextView(context).apply {
            textSize = size
            setTextColor(context.getColor(color))
            if (bold) setTypeface(null, Typeface.BOLD)
            ellipsize = TextUtils.TruncateAt.END
            maxLines = 1
        }
        fun avatar(url: String) = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            AvatarImages.bind(this, url)
        }
    }

    private inner class Header(context: Context) : Row(context) {
        private val heading = label(16f, bold = true)
        private val strip = LinearLayout(context)
        private val scroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            addView(strip)
        }

        init {
            column.addView(LinearLayout(context).apply {
                setPadding(dp(16), 0, dp(16), 0)
                gravity = Gravity.CENTER_VERTICAL
                addView(heading, LinearLayout.LayoutParams(0, -2, 1f))
                addView(label(14f, R.color.page_accent).apply {
                    text = context.getString(R.string.next_page, context.getString(R.string.ui_0adf394cadeb))
                    gravity = Gravity.CENTER
                    minHeight = dp(48)
                    setOnClickListener { onAll() }
                })
            })
            column.addView(scroll)
        }

        fun bind() {
            heading.setText(if (frequent) R.string.ui_22e71b6d1169 else R.string.ui_89974225764d)
            scroll.visibility = if (creators.isEmpty()) View.GONE else View.VISIBLE
            if (strip.tag == creators) return
            scroll.scrollTo(0, 0)
            strip.tag = creators
            strip.removeAllViews()
            strip.setPadding(dp(6), 0, dp(6), dp(14))
            for (author in creators) {
                strip.addView(LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                    contentDescription = author.name.ifBlank { author.username }
                    addView(avatar(author.avatarUrl), LinearLayout.LayoutParams(dp(54), dp(54)))
                    addView(label(12f).apply {
                        text = author.name.ifBlank { author.username }
                        gravity = Gravity.CENTER
                        setPadding(dp(3), dp(7), dp(3), 0)
                    }, LinearLayout.LayoutParams(-1, -2))
                    setOnClickListener { onAuthor(author) }
                }, LinearLayout.LayoutParams(dp(78), -2))
            }
        }
    }

    private inner class Post(context: Context) : Row(context) {
        val cover = ImageView(context)
        private val face = avatar("")
        private val name = label(15f, R.color.page_accent, true)
        private val time = label(12f, R.color.page_secondary)
        private val title = label(16f, bold = true)
        private val authorRow = LinearLayout(context)
        private val share = action(R.drawable.ic_share, R.string.ui_7e564575eb7d)
        private val comment = action(R.drawable.ic_comment, R.string.ui_6849b8254d20)
        private val like = action(R.drawable.ic_heart_rounded_outline, R.string.ui_aced5d7f9fc9)

        private fun action(icon: Int, textId: Int) = label(14f, R.color.page_secondary).apply {
            setText(textId)
            gravity = Gravity.CENTER
            compoundDrawablePadding = dp(6)
            setCompoundDrawablesRelativeWithIntrinsicBounds(icon, 0, 0, 0)
            androidx.core.widget.TextViewCompat.setCompoundDrawableTintList(this, textColors)
            setPadding(dp(4), 0, dp(4), 0)
        }

        init {
            column.setPadding(dp(14), 0, dp(14), 0)
            authorRow.apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(12), 0, dp(12))
                addView(face, LinearLayout.LayoutParams(dp(40), dp(40)))
                addView(LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(10), 0, 0, 0)
                    addView(name)
                    addView(time)
                }, LinearLayout.LayoutParams(0, -2, 1f))
            }
            column.addView(authorRow)
            column.addView(object : FrameLayout(context) {
                override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                    val height = (MeasureSpec.getSize(widthMeasureSpec) * 9 / 16).coerceAtMost(dp(360))
                    super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY))
                }
            }.apply {
                background = GradientDrawable().apply {
                    setColor(context.getColor(R.color.page_header))
                    cornerRadius = dp(10).toFloat()
                }
                clipToOutline = true
                cover.tag = "following_cover"
                cover.scaleType = ImageView.ScaleType.CENTER_CROP
                addView(cover, FrameLayout.LayoutParams(-1, -1))
                addView(ImageView(context).apply {
                    setImageResource(R.drawable.ic_play)
                    background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0x72000000) }
                    setPadding(dp(6), dp(6), dp(6), dp(6))
                }, FrameLayout.LayoutParams(dp(44), dp(44), Gravity.CENTER))
            }, LinearLayout.LayoutParams(-1, -2))
            column.addView(title.apply { maxLines = 2; setPadding(0, dp(10), 0, dp(2)) })
            column.addView(LinearLayout(context).apply {
                for (action in listOf(share, comment, like)) {
                    addView(FrameLayout(context).apply {
                        addView(action, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
                        setOnClickListener { action.performClick() }
                    }, LinearLayout.LayoutParams(0, dp(48), 1f))
                }
            })
        }

        fun bindMetadata(item: VideoItem) {
            name.text = item.author
            time.text = CommentListAdapter.relativeTime(item.createdAt)
            time.visibility = if (time.text.isEmpty()) View.GONE else View.VISIBLE
            AvatarImages.bind(face, item.authorAvatarUrl.ifBlank { creators.find { it.id == item.authorId }?.avatarUrl.orEmpty() })
            authorRow.setOnClickListener { onAuthor(item.creator()) }
            title.text = item.title
            cover.contentDescription = item.title
            cover.setOnClickListener { onVideo(item) }
            title.setOnClickListener { onVideo(item) }
            share.setOnClickListener { onShare(item) }
            comment.setOnClickListener { onComments(item) }
            like.text = context.getString(R.string.like_count, item.likes)
            like.contentDescription = context.getString(if (item.liked) R.string.ui_3ab399c75fa6 else R.string.ui_aced5d7f9fc9) + " " + item.likes
            like.setTextColor(if (item.liked) 0xFFE24C73.toInt() else context.getColor(R.color.page_secondary))
            like.setCompoundDrawablesRelativeWithIntrinsicBounds(
                if (item.liked) R.drawable.ic_heart_rounded else R.drawable.ic_heart_rounded_outline, 0, 0, 0)
            androidx.core.widget.TextViewCompat.setCompoundDrawableTintList(like, like.textColors)
            like.setOnClickListener { onLike(item) }
        }

        fun bind(item: VideoItem) {
            bindMetadata(item)
            cover.load(item.thumbnailUrl.takeIf { it.isNotBlank() }) { crossfade(false) }
        }
    }
}
