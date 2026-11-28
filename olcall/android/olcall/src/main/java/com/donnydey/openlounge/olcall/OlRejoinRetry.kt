package com.donnydey.openlounge.olcall

/** Close-before-media classification; the web call engine owns the actual fresh call:get retry timers. */
object OlRejoinRetry {
    val DELAYS_MS = longArrayOf(300L, 1000L, 2000L)

    fun shouldRetry(link: Boolean, mediaConnected: Boolean, reason: String): Boolean =
        link && !mediaConnected && (reason == "ws-closed-before-media" || reason == "ws-failure-before-media")

    fun delayMs(attempt: Int): Long? = DELAYS_MS.getOrNull(attempt)
}
