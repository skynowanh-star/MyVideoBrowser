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
    /** Stay within the visible video, clear the URL/toolbar, reserve the bottom for seekbar/subtitles. */
    fun inside(left: Float, top: Float, right: Float, bottom: Float,
               screenWidth: Int, screenTop: Int, screenBottom: Int,
               width: Int, height: Int, gap: Int, reservedBottom: Int): Pair<Int, Int>? {
        if (!listOf(left, top, right, bottom).all { it.isFinite() }) return null
        val minX = kotlin.math.ceil(maxOf(0f,left).toDouble()).toInt()+gap
        val maxX = minOf(screenWidth.toFloat(),right).toInt()-gap-width
        val minY = kotlin.math.ceil(maxOf(screenTop.toFloat(),top).toDouble()).toInt()+gap
        val maxY = minOf(screenBottom-gap, (bottom-reservedBottom).toInt())-height
        if (maxX < minX || maxY < minY) return null
        return maxX to maxY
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

/** The browser is measured below the complete fixed address chrome, even when progress is GONE. */
internal object BrowserChromeGeometry {
    fun contentTop(status: Int, gapBefore: Int, pillHeight: Int, progressHeight: Int, gapAfter: Int): Int =
        status.coerceAtLeast(0) + gapBefore + pillHeight + progressHeight + gapAfter

    /** Fixed/sticky page actions stay above the navigation pill. */
    fun contentBottom(nav: Int, pillHeight: Int, gapBefore: Int, gapAfter: Int, visible: Boolean): Int =
        nav.coerceAtLeast(0) + if (visible) pillHeight + gapBefore + gapAfter else 0
}
