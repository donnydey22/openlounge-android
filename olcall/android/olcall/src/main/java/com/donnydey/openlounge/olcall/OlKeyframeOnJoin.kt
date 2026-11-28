package com.donnydey.openlounge.olcall

/** Client-side join keyframes. The relay already rate-limits these; keep a wider 1.05 s gap between sends. */
class OlKeyframeOnJoin(
    private val send: () -> Unit,
    private val clock: Clock,
) {
    interface Clock {
        fun now(): Long
        fun setTimeout(fn: () -> Unit, ms: Long): Timer
    }

    interface Timer { fun cancel() }

    private var transportUp = false
    private var peerPresent = false
    private var rendered = false
    private var stopped = false
    private var targets = mutableListOf<Long>()
    private var timer: Timer? = null
    private var lastSent = Long.MIN_VALUE / 2

    /** Transport and peer presence are independent inputs; only both together arm the schedule. */
    fun update(transportUp: Boolean, peerPresent: Boolean) {
        this.transportUp = transportUp
        this.peerPresent = peerPresent
        if (!transportUp || !peerPresent) cancelSchedule()
        arm()
    }

    /** A peer video-on transition requests an extra keyframe, still respecting relay spacing. */
    fun peerVideoOn() {
        if (stopped || rendered || !transportUp || !peerPresent) return
        targets += clock.now()
        schedule()
    }

    fun remoteFrame() {
        rendered = true
        cancelSchedule()
    }

    fun stop() {
        stopped = true
        cancelSchedule()
    }

    private fun arm() {
        if (stopped || rendered || !transportUp || !peerPresent || targets.isNotEmpty()) return
        val start = clock.now()
        targets = DELAYS_MS.map { start + it }.toMutableList()
        schedule()
    }

    private fun cancelSchedule() {
        timer?.cancel()
        timer = null
        targets.clear()
    }

    private fun schedule() {
        timer?.cancel()
        timer = null
        if (stopped || rendered || !transportUp || !peerPresent || targets.isEmpty()) return
        targets.sort()
        val target = targets.first()
        val now = clock.now()
        val wait = maxOf(0L, target - now, lastSent + MIN_GAP_MS - now)
        timer = clock.setTimeout({
            timer = null
            if (stopped || rendered || !transportUp || !peerPresent) return@setTimeout
            targets.removeAt(0)
            lastSent = clock.now()
            send()
            schedule()
        }, wait)
    }

    companion object {
        val DELAYS_MS = longArrayOf(250L, 1300L, 2400L)
        const val MIN_GAP_MS = 1_050L
    }
}
