package com.ling.iwaraflow

import android.app.Application
import android.widget.FrameLayout
import android.widget.TextView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException
import javax.net.ssl.SSLHandshakeException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class, qualifiers = "zh-rCN")
class PlaybackProblemTest {
    @Test fun networkErrorsHaveShortReasonsAndNeverEchoUntrustedText() {
        assertEquals(PlaybackProblem.TLS, PlaybackProblem.classify(IOException(SSLHandshakeException("connection closed"))))
        assertEquals(PlaybackProblem.CLOSED, PlaybackProblem.classify(IOException("connection closed")))
        assertEquals(PlaybackProblem.DNS, PlaybackProblem.classify(java.net.UnknownHostException("private-host")))
        assertEquals(PlaybackProblem.TIMEOUT, PlaybackProblem.classify(java.net.SocketTimeoutException()))
        assertEquals(PlaybackProblem.RESTRICTED, PlaybackProblem.classify(IOException("HTTP 451")))
        assertEquals(PlaybackProblem.DELETED, PlaybackProblem.classify(IOException("errors.videoNotFound")))
        assertEquals(PlaybackProblem.SOURCE, PlaybackProblem.classify(IOException("HTTP 404"), mediaUrl = true))
        assertEquals(PlaybackProblem.PRIVATE, PlaybackProblem.classify(IOException("errors.privateVideo")))
        assertEquals(PlaybackProblem.UNKNOWN, PlaybackProblem.from("server message https://example.invalid/?token=private"))
    }

    @Test fun transientFailuresRemainClickableAndDoNotCountAsUnavailable() {
        val app = RuntimeEnvironment.getApplication()
        val gate = PlayableVideoGate(mock(IwaraApi::class.java))
        val transient = VideoItem("a", "item", "", emptyList(), 0, playbackIssue = "connection closed")
        val blocked = transient.copy(id = "b", playbackIssue = "仅限好友观看")
        val items = listOf(transient, blocked)
        var clicked = false
        val adapter = AuthorVideoListAdapter(items) { clicked = gate.prepareOpen(it, "highest") }
        val holder = adapter.onCreateViewHolder(FrameLayout(app), 0)
        try {
            val counts = PlaybackProblem.summary(app, items)
            assertTrue(counts, counts.contains("1 条当前不可播放") && counts.contains("1 条可点击重试"))
            adapter.onBindViewHolder(holder, 0)
            val overlay = holder.itemView.findViewById<TextView>(R.id.playbackIssue)
            assertEquals("连接已中断\n点击重试", overlay.text.toString())
            holder.itemView.performClick()
            assertTrue(clicked)
            assertNull(transient.playbackIssue)
            adapter.onBindViewHolder(holder, 1)
            holder.itemView.performClick()
            assertFalse(clicked)
            assertEquals("仅限好友观看", overlay.text.toString())
            assertNotNull(blocked.playbackIssue)
        } finally { gate.close() }
    }
}
