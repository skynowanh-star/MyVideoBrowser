package com.phuc.kinox

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView

/** Shared opaque first-frame cover and nonblocking rebuffer indicator. */
internal class PlaybackLoadingView(context: Context, onClose: () -> Unit) : FrameLayout(context) {
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private val message = TextView(context).apply {
        text = "Đang mở video…"; textSize = 14f
        setTextColor(0xD9FFFFFF.toInt()); gravity = Gravity.CENTER
        includeFontPadding = false
    }
    private val close = ImageButton(context).apply {
        setImageResource(R.drawable.ic_player_close); setColorFilter(Color.WHITE)
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        setPadding(dp(12), dp(12), dp(12), dp(12))
        contentDescription = "Thoát trình phát"
        background = liquidGlass(context, 24, GlassStyle.CLEAR, clickable = true)
        setOnClickListener { onClose() }
    }
    // Short decoder/seek transitions should not flash a loading spinner.
    private val revealRebuffer = Runnable {
        applyLoading(false)
    }

    init {
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            addView(ProgressBar(context).apply {
                isIndeterminate = true
                indeterminateTintList = ColorStateList.valueOf(0xFFE4E8EF.toInt())
            }, LinearLayout.LayoutParams(dp(34), dp(34)))
            addView(message, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(12) })
        }
        addView(column, LayoutParams(-2, -2, Gravity.CENTER))
        addView(close, LayoutParams(dp(48), dp(48), Gravity.TOP or Gravity.START).apply {
            topMargin = dp(12); leftMargin = dp(16)
        })
        showBlocking(true)
    }

    fun showBlocking(blocking: Boolean) {
        removeCallbacks(revealRebuffer)
        if (blocking) applyLoading(true)
        else if (visibility != View.VISIBLE) postDelayed(revealRebuffer, 420L)
        else applyLoading(false)
    }

    fun hideLoading() {
        removeCallbacks(revealRebuffer)
        visibility = View.GONE
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(revealRebuffer)
        super.onDetachedFromWindow()
    }

    private fun applyLoading(blocking: Boolean) {
        setBackgroundColor(if (blocking) Color.BLACK else Color.TRANSPARENT)
        isClickable = blocking
        message.visibility = if (blocking) View.VISIBLE else View.GONE
        close.visibility = if (blocking) View.VISIBLE else View.GONE
        visibility = View.VISIBLE
    }
}
