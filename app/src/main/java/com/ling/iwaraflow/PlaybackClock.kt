package com.ling.iwaraflow

/** Fixed player time notation. Avoid allocating a Formatter for every drag event. */
internal object PlaybackClock {
    fun remaining(ms: Long): String = buildString(10) {
        append('-')
        appendTime(ms)
    }

    fun preview(position: Long, duration: Long, delta: Long? = null): String = buildString(32) {
        appendTime(position)
        append(" / ")
        appendTime(duration)
        if (delta != null) {
            append(if (delta < 0) "   -" else "   +")
            appendTime(kotlin.math.abs(delta))
        }
    }

    private fun StringBuilder.appendTime(ms: Long) {
        val time = ms.coerceAtLeast(0L)
        val seconds = time / 1000L + if (time % 1000L >= 500) 1 else 0
        val hours = seconds / 3600
        val minute = seconds / 60 % 60
        if (hours > 0) {
            append(hours).append(':')
            if (minute < 10) append('0')
        }
        append(minute).append(':')
        if (seconds % 60 < 10) append('0')
        append(seconds % 60)
    }
}
