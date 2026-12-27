package com.ling.iwaraflow

import okhttp3.Call
import okhttp3.Connection
import okhttp3.EventListener
import okhttp3.HttpUrl
import okhttp3.Response
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Bounded, process-local evidence. Never retain a URL, response body, proxy address or exception. */
internal object RankingDiagnostics : EventListener.Factory {
    private const val LIMIT = 64
    private val clock = DateTimeFormatter.ofPattern("HH:mm:ss.SSS", Locale.ROOT)
    private val recent = ArrayDeque<String>()

    override fun create(call: Call): EventListener {
        val url = call.request().url
        if (url.encodedPath != "/videos") return EventListener.NONE
        val sort = when (url.queryParameter("sort")) {
            "date" -> "date"
            "likes" -> "likes"
            "trending" -> "trending"
            "popularity" -> "popularity"
            else -> "其他"
        }
        val source = when {
            "subscribed" in url.queryParameterNames -> "关注"
            "user" in url.queryParameterNames -> "作者"
            "tags" in url.queryParameterNames -> "标签/$sort"
            "date" in url.queryParameterNames -> "月榜/$sort"
            else -> sort
        }
        return Trace(source)
    }

    private class Trace(private val source: String) : EventListener() {
        private var route: Proxy.Type? = null
        private var received = false

        override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
            route = proxy.type()
        }

        // Reused HTTP/2 connections have no connectStart. Only the acquired route is authoritative.
        override fun connectionAcquired(call: Call, connection: Connection) {
            route = connection.route().proxy.type()
        }

        override fun responseHeadersEnd(call: Call, response: Response) {
            received = true
            record(source, response.request.url, route, "HTTP ${response.code}")
        }

        override fun callFailed(call: Call, ioe: IOException) {
            if (received) return
            val label = when {
                ioe is java.net.SocketTimeoutException || ioe is java.io.InterruptedIOException && ioe.message == "timeout" -> "超时"
                call.isCanceled() -> "已取消"
                ioe is java.net.UnknownHostException -> "DNS 失败"
                ioe is javax.net.ssl.SSLException -> "TLS 失败"
                else -> "无响应"
            }
            record(source, call.request().url, route, label)
        }
    }

    private fun record(source: String, url: HttpUrl, route: Proxy.Type?, result: String) {
        // Redirects and test/custom servers may contain identifiers or local IP addresses.
        val host = when (url.host) {
            "apiq.iwara.tv", "api.iwara.tv" -> url.host
            else -> "[域名已隐藏]"
        }
        synchronized(recent) {
            if (recent.size == LIMIT) recent.removeFirst()
            recent.addLast("${LocalTime.now().format(clock)} $source · $host · 代理=${route?.name ?: "未知"} · $result")
        }
    }

    fun summary(): String = synchronized(recent) {
        recent.joinToString("\n").ifEmpty { "暂无榜单请求" }
    }
}
