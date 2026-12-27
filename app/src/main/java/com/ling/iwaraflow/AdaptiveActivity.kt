package com.ling.iwaraflow

import android.app.Activity
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity

/**
 * Compact phone browsing stays vertical. Larger displays, desktop windows and split screen
 * use the system's orientation. Do not overwrite explicit fullscreen and guide requests.
 */
abstract class AdaptiveActivity : AppCompatActivity() {
    private var lastBrowsingOrientation: Int? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        updateBrowsingOrientation()
        addOnMultiWindowModeChangedListener { updateBrowsingOrientation() }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        updateBrowsingOrientation()
    }

    private fun updateBrowsingOrientation() {
        if (isInPictureInPictureMode || isFinishing || isDestroyed) return
        val next = browsingOrientation(this)
        val previous = lastBrowsingOrientation
        if (next == previous || PlaybackGuide.isActive(this)) return
        // An explicit landscape request is owned by the player until it exits fullscreen.
        val current = requestedOrientation
        if (previous != null && current != previous && current != next) return
        lastBrowsingOrientation = next
        if (current != next) requestedOrientation = next
    }

    internal companion object {
        fun browsingOrientation(activity: Activity): Int {
            val config = activity.resources.configuration
            return browsingOrientation(config.smallestScreenWidthDp, activity.isInMultiWindowMode,
                config.uiMode and Configuration.UI_MODE_TYPE_MASK)
        }

        fun browsingOrientation(smallestWidth: Int, multiWindow: Boolean, mode: Int): Int {
            val phone = mode == Configuration.UI_MODE_TYPE_NORMAL || mode == Configuration.UI_MODE_TYPE_UNDEFINED
            return if (phone && !multiWindow && smallestWidth in 1 until 600) {
                ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            } else ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }
}
