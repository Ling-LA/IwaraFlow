package com.ling.iwaraflow

import android.app.Activity
import android.content.Context
import android.graphics.Typeface
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.view.ViewCompat

/** Available above the paused gesture guide without leaving the player or changing settings. */
internal object ActivityGuide {
    fun tapHint(context: Context): String = context.getString(
        if (AppPrefs(context).tapToPause) R.string.guide_tap_pause else R.string.guide_tap_controls)

    fun show(activity: Activity): AlertDialog {
        fun dp(value: Int) = (value * activity.resources.displayMetrics.density).toInt()
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(4), dp(22), dp(12))
        }
        val sections = listOf(
            R.string.guide_browse to R.string.guide_browse_body,
            R.string.ui_44ce7ae909bb to R.string.guide_search_body,
            R.string.guide_playback to R.string.guide_playback_body,
            R.string.guide_retry to R.string.guide_retry_body,
            R.string.guide_login to R.string.guide_login_body,
            R.string.guide_support to R.string.guide_support_body,
            R.string.wallet_title to R.string.guide_wallet_body,
            R.string.guide_network to R.string.guide_network_body
        )
        sections.forEach { (title, body) ->
            content.addView(TextView(activity).apply {
                setText(title)
                setTextColor(activity.getColor(R.color.page_accent))
                setTypeface(null, Typeface.BOLD)
                textSize = 16f
                setPadding(0, dp(14), 0, dp(5))
                ViewCompat.setAccessibilityHeading(this, true)
            })
            content.addView(TextView(activity).apply {
                text = if (title == R.string.guide_playback) tapHint(activity) + "\n" + activity.getString(body)
                    else activity.getString(body)
                setTextColor(activity.getColor(R.color.page_text))
                textSize = 14f
                setLineSpacing(dp(4).toFloat(), 1f)
            })
        }
        return AlertDialog.Builder(activity).setTitle(R.string.guide_title)
            .setView(ScrollView(activity).apply {
                tag = "feature_guide"
                addView(content)
                overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            })
            .setPositiveButton(R.string.ui_de32e20193ad, null).show()
    }
}
