package com.ling.iwaraflow

import android.content.Context
import java.io.EOFException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/** Store only known reasons in the gate. Never put exception text, URLs or server messages on a card. */
internal enum class PlaybackProblem(val key: String, val label: Int, val retryable: Boolean = true) {
    PRIVATE("仅限好友观看", R.string.issue_private, false),
    PROCESSING("视频仍在处理中", R.string.issue_processing, false),
    DELETED("视频已删除或不存在", R.string.issue_deleted, false),
    FORBIDDEN("没有观看权限", R.string.issue_forbidden, false),
    RESTRICTED("HTTP 451", R.string.issue_restricted, false),
    LOGIN("请先登录", R.string.issue_login, false),
    TLS("安全连接中断", R.string.issue_tls),
    CLOSED("连接已中断", R.string.issue_closed),
    OFFLINE("网络不可用", R.string.issue_offline),
    DNS("域名解析失败", R.string.issue_dns),
    TIMEOUT("连接超时", R.string.issue_timeout),
    BUSY("请求过于频繁", R.string.issue_busy),
    SERVER("服务器暂不可用", R.string.issue_server),
    SOURCE("播放源暂不可用", R.string.issue_source),
    UNKNOWN("暂未验证成功", R.string.issue_unknown);

    fun card(): String {
        val reason = UiText.text(label, if (this == RESTRICTED) "访问受限（451）" else key)
        return if (retryable) UiText.text(R.string.issue_retry, "%1\$s\n点击重试", reason) else reason
    }

    val stored get() = if (this == RESTRICTED) IwaraApi.restrictedMessage() else key

    companion object {
        fun from(issue: String?): PlaybackProblem? {
            if (issue.isNullOrBlank()) return null
            if (issue == IwaraApi.restrictedMessage()) return RESTRICTED
            return entries.firstOrNull { it.key == issue } ?: classify(java.io.IOException(issue))
        }

        fun classify(error: Throwable, privateVideo: Boolean = false, mediaUrl: Boolean = false): PlaybackProblem {
            val causes = generateSequence(error) { it.cause }.take(8).toList()
            val raw = causes.joinToString(" ") { it.message.orEmpty().take(256) }.lowercase()
            val status = IwaraApi.httpStatus(error)
                ?: Regex("""\bhttp\s+(\d{3})\b""").find(raw)?.groupValues?.get(1)?.toIntOrNull()
            // A signed media URL can expire even while the video itself is still available.
            return when {
                status == 451 -> RESTRICTED
                (mediaUrl || raw.startsWith("视频源 http")) && status in setOf(401, 403, 404, 410) -> SOURCE
                status == 401 || "errors.unauthorized" in raw || "errors.tokenexpired" in raw -> LOGIN
                status == 429 || "errors.toomanyrequests" in raw -> BUSY
                status != null && status in 500..599 -> SERVER
                status == 408 -> TIMEOUT
                "privatevideo" in raw || "仅限好友" in raw || "friends only" in raw -> PRIVATE
                status == 403 || "errors.forbidden" in raw -> if (privateVideo) PRIVATE else FORBIDDEN
                status == 404 || status == 410 || "notfound" in raw || "视频不存在" in raw || "已删除" in raw -> DELETED
                "processing" in raw || "处理中" in raw -> PROCESSING
                causes.any { it is SocketTimeoutException || it is java.util.concurrent.TimeoutException } ||
                    "timed out" in raw || "timeout" in raw -> TIMEOUT
                causes.any { it is SSLException } || "sslhandshake" in raw || "handshake failed" in raw -> TLS
                causes.any { it is UnknownHostException } || "unable to resolve host" in raw -> DNS
                "network is unreachable" in raw || "network unreachable" in raw || "enetunreach" in raw -> OFFLINE
                causes.any { it is EOFException || it is SocketException } || "connection closed" in raw ||
                    "connection reset" in raw || "econnreset" in raw || "unexpected end of stream" in raw -> CLOSED
                "视频源" in raw || "fileurl" in raw || "播放源" in raw -> SOURCE
                else -> UNKNOWN
            }
        }

        fun summary(context: Context, items: List<VideoItem>): String {
            val problems = items.mapNotNull { from(it.playbackIssue) }
            val retry = problems.count { it.retryable }
            val blocked = problems.size - retry
            return buildString {
                if (blocked > 0) append(UiText.text(R.string.ui_ab9ec3fc0de0, "  ·  %1\$s 条当前不可播放", blocked))
                if (retry > 0) append(context.getString(R.string.issue_retry_count, retry))
            }
        }
    }
}
