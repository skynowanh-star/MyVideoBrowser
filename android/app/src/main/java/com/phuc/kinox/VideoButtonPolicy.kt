package com.phuc.kinox

/** A stable video identity owns a single 3s + 3s cycle; polling never restarts it. */
internal class VideoButtonCycle {
    enum class Phase { EXPANDED, ICON, HIDDEN }
    private var identity: String? = null
    private var startedAt = 0L

    fun observe(id: String, now: Long) {
        if (identity != id) {
            identity = id
            startedAt = now
        }
    }
    fun touch(now: Long) { if (identity != null) startedAt = now }
    fun reset() { identity = null }
    fun phase(now: Long): Phase = when {
        identity == null -> Phase.HIDDEN
        now - startedAt < 3000 -> Phase.EXPANDED
        now - startedAt < 6000 -> Phase.ICON
        else -> Phase.HIDDEN
    }
    fun nextDelay(now: Long): Long? = when (phase(now)) {
        Phase.EXPANDED -> (startedAt + 3000 - now).coerceAtLeast(1)
        Phase.ICON -> (startedAt + 6000 - now).coerceAtLeast(1)
        Phase.HIDDEN -> null
    }
}

internal object VideoButtonGeometry {
    fun outside(left: Float, top: Float, right: Float, bottom: Float,
                screenWidth: Int, screenBottom: Int, width: Int, height: Int, gap: Int): Pair<Int, Int>? {
        if (right <= 0 || bottom <= 0 || left >= screenWidth || top >= screenBottom ||
            screenWidth < width + 2 * gap || bottom + gap + height > screenBottom) return null
        return (right.toInt() - width).coerceIn(gap, screenWidth - width - gap) to
            (kotlin.math.ceil(bottom.toDouble()).toInt() + gap)
    }
}

internal object WebCompatibility {
    private val google = Regex("(^|\\.)google\\.(com|[a-z]{2}|com\\.[a-z]{2}|co\\.[a-z]{2})$")
    private fun domain(host: String, base: String) = host == base || host.endsWith(".$base")
    fun googlePage(host: String) = google.containsMatchIn(host)
    fun facebookPage(host: String) = domain(host, "facebook.com")
    fun lightPage(host: String) = googlePage(host) || facebookPage(host)
    fun firstParty(page: String, asset: String): Boolean = when {
        googlePage(page) -> googlePage(asset) || listOf("gstatic.com", "googleusercontent.com", "googleapis.com").any { domain(asset, it) }
        facebookPage(page) -> listOf("facebook.com", "fbcdn.net", "fbsbx.com").any { domain(asset, it) }
        else -> false
    }
}
