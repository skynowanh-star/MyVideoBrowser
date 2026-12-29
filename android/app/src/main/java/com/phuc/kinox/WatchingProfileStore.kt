package com.phuc.kinox

import android.graphics.Color
import android.view.View
import android.view.Window
import android.view.WindowManager
import java.security.MessageDigest

/** Per-site settings live in existing app-private preferences; no browsing URL or incognito record. */
internal object WatchingProfileStore {
    private const val PREFIX = "watching_profile_v1_"
    private const val LIMIT = 128

    private fun key(host: String): String {
        val hash = MessageDigest.getInstance("SHA-256").digest(host.toByteArray(Charsets.UTF_8))
        return PREFIX + hash.joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    @Synchronized fun load(host: String?): WatchingProfile =
        if (host == null) WatchingProfile() else WatchingProfile.parse(Prefs.sp.getString(key(host), null))

    @Synchronized fun save(host: String?, profile: WatchingProfile) {
        if (host == null) return
        val normalized = profile.normalized()
        val k = key(host)
        val edit = Prefs.sp.edit()
        if (normalized == WatchingProfile()) edit.remove(k)
        else {
            val old = Prefs.sp.all.keys.filter { it.startsWith(PREFIX) && it != k }
            if (old.size >= LIMIT) old.take(old.size - LIMIT + 1).forEach { edit.remove(it) }
            edit.putString(k, normalized.serialize())
        }
        edit.apply()
    }

    @Synchronized fun clearAll() {
        val edit = Prefs.sp.edit()
        Prefs.sp.all.keys.filter { it.startsWith(PREFIX) }.forEach { edit.remove(it) }
        edit.apply()
    }
}

/** Static, noninteractive warm tint. No frame capture, shader or player pipeline change. */
internal fun watchingTintView(view: View, mode: WatchingMode) {
    val gentle = mode == WatchingMode.GENTLE
    if (gentle) view.setBackgroundColor(Color.argb(30, 154, 89, 35))
    view.visibility = if (gentle) View.VISIBLE else View.GONE
}

/** A window-local brightness adjustment; never writes system display settings. */
internal fun watchingBrightness(window: Window, level: Int, original: Float = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE) {
    val next = if (level < 0) original else level.coerceIn(5, 100) / 100f
    val attrs = window.attributes
    if (attrs.screenBrightness != next) { attrs.screenBrightness = next; window.attributes = attrs }
}
