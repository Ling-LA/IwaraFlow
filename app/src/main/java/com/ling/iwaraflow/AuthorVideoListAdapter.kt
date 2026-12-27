package com.ling.iwaraflow

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import coil.dispose
import coil.load

class AuthorVideoListAdapter(
    private val items: List<VideoItem>,
    private val onClick: (VideoItem) -> Unit
) : RecyclerView.Adapter<AuthorVideoListAdapter.Holder>() {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        return Holder(LayoutInflater.from(parent.context).inflate(R.layout.item_author_video, parent, false))
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: Holder, position: Int) = holder.bind(items[position])

    // Keep a late probe from repainting a new page that happens to contain the same id.
    internal fun availabilityChanged(item: VideoItem) {
        val index = items.indexOfFirst { it === item }
        if (index >= 0) notifyItemChanged(index, AVAILABILITY)
    }

    override fun onBindViewHolder(holder: Holder, position: Int, payloads: MutableList<Any>) {
        if (payloads.isNotEmpty() && payloads.all { it === AVAILABILITY }) holder.bindAvailability(items[position])
        else holder.bind(items[position])
    }

    private companion object { val AVAILABILITY = Any() }

    inner class Holder(view: View) : RecyclerView.ViewHolder(view) {
        private val title = view.findViewById<TextView>(R.id.videoTitle)
        private val meta = view.findViewById<TextView>(R.id.videoMeta)
        private val tags = view.findViewById<TextView>(R.id.videoTags)
        private val issue = view.findViewById<TextView>(R.id.playbackIssue)
        private val icon = view.findViewById<TextView>(R.id.videoIcon)
        private val thumbnail = view.findViewById<ImageView>(R.id.videoThumbnail)

        fun bind(item: VideoItem) {
            meta.text = UiText.text(R.string.ui_950155cb3e60, "%1\$s 播放  ·  %2\$s 赞\n上传于 ", formatCount(item.views), formatCount(item.likes)) +
                if (item.createdAt > 0L) java.time.Instant.ofEpochMilli(item.createdAt)
                    .atZone(java.time.ZoneId.systemDefault()).toLocalDate().toString() else UiText.text(R.string.ui_a3f1cde9f177, "未知日期")
            tags.text = item.tags.take(5).joinToString("  ") { "#$it" }

            icon.visibility = View.VISIBLE
            thumbnail.dispose()
            thumbnail.setImageDrawable(null)
            if (item.thumbnailUrl.isNotBlank()) {
                thumbnail.load(item.thumbnailUrl) {
                    crossfade(true)
                    listener(
                        onSuccess = { _, _ -> icon.visibility = View.GONE },
                        onError = { _, _ -> icon.visibility = View.VISIBLE }
                    )
                }
            }

            itemView.setOnClickListener { onClick(item) }
            bindAvailability(item)
        }

        fun bindAvailability(item: VideoItem) {
            if (title.text != item.title) title.text = item.title
            val reason = PlaybackProblem.from(item.playbackIssue)
            if (reason == null) {
                issue.visibility = View.GONE
                itemView.alpha = 1f
            } else {
                issue.text = reason.card()
                issue.visibility = View.VISIBLE
                itemView.alpha = if (reason.retryable) 1f else 0.9f
            }
        }

        private fun formatCount(value: Int): String = when {
            value >= 10_000 -> "%.1fw".format(value / 10_000.0)
            value >= 1_000 -> "%.1fk".format(value / 1_000.0)
            else -> value.toString()
        }
    }
}
