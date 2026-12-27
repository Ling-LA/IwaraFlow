package com.ling.iwaraflow

import android.app.Activity
import android.content.Intent
import java.lang.ref.WeakReference

/**
 * 记住哪个页面正处于（或正要进入）画中画。
 *
 * 作者页 / 搜索页进小窗后，系统会把它挪到一个独立的任务里，原来的任务（主页）反而会被
 * 顶到前台；从桌面点图标拉起的也是主页所在的任务。结果就是小窗浮在主页上面，两个播放器
 * 同时存在。主页恢复时要分两种情况处理：
 * - 因为小窗把子页面带走而被动露出来的：把自己退到后台，让桌面露出来，就像用户按了 Home；
 * - 用户点图标主动打开的：把小窗展开到前台，而不是在它底下再放一个视频。
 */
object PipRegistry {
    @Volatile private var pipActivity: WeakReference<Activity>? = null

    /** Enter explicitly so sharing and switching to an internal page do not trigger auto-PiP. */
    internal fun params(aspect: Float?, viewport: android.graphics.Rect?): android.app.PictureInPictureParams {
        val ratio = aspect?.takeIf { it.isFinite() && it > 0f }?.coerceIn(1f / 2.35f, 2.35f)
        val size = if (ratio == null) android.util.Rational(16, 9)
            else android.util.Rational(kotlin.math.round(ratio * 10000).toInt(), 10000)
        val builder = android.app.PictureInPictureParams.Builder().setAspectRatio(size)
        // The activity checks playback, sharing, in-app navigation and the overlay
        // preference in onUserLeaveHint before explicitly entering system PiP.
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
            builder.setAutoEnterEnabled(false)
        }
        if (viewport != null && !viewport.isEmpty) {
            val source = android.graphics.Rect(viewport)
            val width = minOf(source.width(), (source.height() * size.toFloat()).toInt().coerceAtLeast(1))
            val height = minOf(source.height(), (source.width() / size.toFloat()).toInt().coerceAtLeast(1))
            source.inset((source.width() - width) / 2, (source.height() - height) / 2)
            builder.setSourceRectHint(source)
        }
        return builder.build()
    }

    /** 进小窗之前就登记，主页被顶上来的那一刻就能查到。 */
    fun enter(activity: Activity) {
        pipActivity = WeakReference(activity)
    }

    fun leave(activity: Activity) {
        if (pipActivity?.get() === activity) pipActivity = null
    }

    /** 除了 [activity] 自己以外，还有没有本应用的页面在小窗里（或正要进）。 */
    fun otherPipActivity(activity: Activity): Activity? {
        val pip = pipActivity?.get() ?: return null
        if (pip === activity || pip.isFinishing || pip.isDestroyed) return null
        if (!pip.isInPictureInPictureMode && pip.taskId == activity.taskId) return null
        return pip
    }

    /**
     * 把小窗展开到前台。做法和桌面点图标展开主页小窗是一样的：再启动一次那个页面，
     * 系统找到它所在的置顶任务后会把小窗还原成全屏。`moveTaskToFront` 对画中画任务
     * 只是“置顶”，不会展开。返回 true 表示已经发出了启动请求。
     */
    fun expandInto(activity: Activity): Boolean {
        val pip = otherPipActivity(activity) ?: return false
        val intent = Intent(pip.intent ?: Intent()).setClass(activity, pip.javaClass)
            .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        return runCatching { activity.startActivity(intent); true }.getOrDefault(false)
    }

    /** 展开没成功时的兜底：把小窗关掉，让主页正常用。 */
    fun dismiss(activity: Activity): Boolean {
        val pip = otherPipActivity(activity) ?: return false
        pip.finish()
        return true
    }
}
