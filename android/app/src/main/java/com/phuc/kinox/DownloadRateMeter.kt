package com.phuc.kinox

import java.util.concurrent.atomic.AtomicLong
import kotlin.math.ceil

/** Payload bytes actually received from HTTP, excluding cached reads. */
internal class DownloadRateMeter(startMs: Long) {
    private val received = AtomicLong()
    @Volatile private var lastSampleMs = startMs
    private var sampledBytes = 0L
    private var rate = 0.0
    @Volatile var hasSample = false
        private set

    fun record(bytes: Long, nowMs: Long) {
        if (bytes <= 0L) return
        received.addAndGet(bytes)
        if (nowMs - lastSampleMs >= 1000L) sample(nowMs)
    }

    @Synchronized fun sample(nowMs: Long): Double {
        val elapsed = nowMs - lastSampleMs
        if (elapsed < 1000L) return rate
        val count = received.get()
        val delta = (count - sampledBytes).coerceAtLeast(0L)
        val instant = delta * 1000.0 / elapsed
        // Smooth active samples; stop displaying stale speed when the link is idle.
        rate = if (instant <= 0.0) 0.0 else if (rate <= 0.0) instant else .55 * instant + .45 * rate
        sampledBytes = count; lastSampleMs = nowMs; hasSample = true
        return rate
    }
}

internal fun downloadEtaSeconds(saved: Long, total: Long, rateBytesPerSec: Double): Long? {
    if (total <= 0 || saved < 0 || saved >= total || !rateBytesPerSec.isFinite() || rateBytesPerSec <= 0.0)
        return null
    val seconds = ceil((total - saved).toDouble() / rateBytesPerSec)
    return if (seconds.isFinite() && seconds in 1.0..86400.0 * 30) seconds.toLong() else null
}
