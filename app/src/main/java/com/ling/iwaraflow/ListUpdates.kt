package com.ling.iwaraflow

import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView

/** For sorted pages. Reordering is a remove/insert, avoiding the quadratic move detection pass.
 * Mutations on a retained item (availability, likes) are sent separately with their own payloads. */
internal fun <T : Any> sortedPageDiff(
    before: List<T>, after: List<T>, sameContent: (T, T) -> Boolean = { a, b -> a === b }, id: (T) -> String
): DiffUtil.DiffResult =
    DiffUtil.calculateDiff(object : DiffUtil.Callback() {
        override fun getOldListSize() = before.size
        override fun getNewListSize() = after.size
        override fun areItemsTheSame(old: Int, new: Int) = id(before[old]) == id(after[new])
        override fun areContentsTheSame(old: Int, new: Int) = sameContent(before[old], after[new])
    }, false)

/** For a page reset with no retained rows. Call after swapping the backing data. */
internal fun RecyclerView.Adapter<*>.replaceRange(oldSize: Int, newSize: Int, start: Int = 0) {
    if (oldSize > 0) notifyItemRangeRemoved(start, oldSize)
    if (newSize > 0) notifyItemRangeInserted(start, newSize)
}

internal object CardMetadata

/** Paged feeds preserve object identity on append. Only the changed tail needs new covers. */
internal fun RecyclerView.Adapter<*>.updateCards(
    before: List<VideoItem>, after: List<VideoItem>, first: Int, refreshMetadata: Boolean
) {
    var kept = 0
    while (kept < before.size && kept < after.size && before[kept] === after[kept]) kept++
    replaceRange(before.size - kept, after.size - kept, first + kept)
    if (refreshMetadata && kept > 0) notifyItemRangeChanged(first, kept, CardMetadata)
}
