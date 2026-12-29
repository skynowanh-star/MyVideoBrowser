package com.phuc.kinox

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView

/** Reuses the existing bounded player picker layout; only Apply changes settings. */
internal class WatchingProfilePicker(
    context: Context,
    initial: WatchingProfile,
    private val vividAvailable: Boolean,
    private val volumeAvailable: Boolean,
    rememberSite: Boolean,
    onCancel: () -> Unit,
    onApply: (WatchingProfile) -> Unit
) : LinearLayout(context) {
    private var value = initial.normalized()
    private val modes = mutableListOf<Pair<WatchingMode, TextView>>()
    private val dim = 0xC8FFFFFF.toInt()
    private fun dp(v: Int) = (v * resources.displayMetrics.density + .5f).toInt()
    private fun label(text: String, size: Float, color: Int = Color.WHITE, bold: Boolean = false) = TextView(context).apply {
        this.text = text; textSize = size; setTextColor(color)
        if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
    }
    private fun button(text: String, click: () -> Unit) = label(text, 14f, Color.WHITE, true).apply {
        gravity = Gravity.CENTER; minimumHeight = dp(48); setPadding(dp(8), dp(4), dp(8), dp(4))
        isClickable = true; isFocusable = true
        background = liquidGlass(context, 18, clickable = true)
        setOnClickListener { click() }
    }

    init {
        orientation = VERTICAL; isClickable = true
        setPadding(dp(12), dp(8), dp(12), dp(8))
        background = liquidGlass(context, 24, GlassStyle.REGULAR); clipToOutline = true
        addView(label("Hồ sơ xem", 17f, bold = true).apply {
            gravity = Gravity.CENTER_VERTICAL; minimumHeight = dp(42)
        }, LayoutParams(-1, -2))
        val body = LinearLayout(context).apply { orientation = VERTICAL }
        body.addView(label(if (rememberSite) "Áp dụng và nhớ cho trang này." else "Chỉ áp dụng trong phiên xem này.", 12f, dim))
        WatchingMode.values().forEach { mode ->
            val text = when (mode) {
                WatchingMode.NATURAL -> "Natural • Màu gốc"
                WatchingMode.GENTLE -> "Gentle • Lớp phủ ấm nhẹ"
                WatchingMode.VIVID -> if (vividAvailable) "Vivid • Tăng bão hòa nhẹ (Web)" else "Vivid • Chưa hỗ trợ trình phát/máy này"
            }
            val b = button(text) { value = value.copy(mode = mode); renderModes() }.apply {
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                if (mode == WatchingMode.VIVID && !vividAvailable) { isEnabled = false; alpha = .55f }
            }
            modes += mode to b
            body.addView(b, LayoutParams(-1, -2).apply { topMargin = dp(5) })
        }
        if (value.mode == WatchingMode.VIVID && !vividAvailable)
            body.addView(label("Vivid đã lưu sẽ dùng Natural khi không tương thích.", 12f, dim))
        body.addView(levelRow("Độ sáng", value.brightness, 5, 50, "Theo máy", true) { value = value.copy(brightness = it) })
        body.addView(levelRow("Âm lượng video", value.volume, 0, 100, "Mặc định", volumeAvailable) { value = value.copy(volume = it) })
        if (!volumeAvailable) body.addView(label("Trình phát này chưa cho chỉnh âm lượng riêng.", 12f, dim))
        body.addView(label("Natural không đổi màu gốc; Gentle chỉ phủ màu ấm, không chỉnh pixel. Âm lượng hồ sơ không đổi âm lượng hệ thống.", 12f, dim).apply {
            setPadding(0, dp(8), 0, dp(6))
        })
        val scroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = true
            addView(body, android.widget.FrameLayout.LayoutParams(-1, -2))
        }
        addView(scroll, LayoutParams(-1, 0, 1f))
        val footer = LinearLayout(context).apply { orientation = HORIZONTAL }
        footer.addView(button("Hủy", onCancel), LayoutParams(0, dp(48), 1f).apply { rightMargin = dp(6) })
        footer.addView(button("Áp dụng") { onApply(value.normalized()) }.apply {
            background = liquidGlass(context, 18, clickable = true, selected = true)
        }, LayoutParams(0, dp(48), 1f))
        addView(footer, LayoutParams(-1, -2).apply { topMargin = dp(6) })
        renderModes()
    }

    private fun renderModes() {
        modes.forEach { (mode, button) ->
            val chosen = mode == value.mode
            button.isSelected = chosen
            button.background = liquidGlass(context, 18, clickable = true, selected = chosen)
            button.contentDescription = button.text.toString() + if (chosen) ", đã chọn" else ""
        }
    }

    private fun levelRow(title: String, initial: Int, min: Int, default: Int, reset: String,
                         enabled: Boolean, update: (Int) -> Unit): LinearLayout {
        var selected = initial
        val row = LinearLayout(context).apply { orientation = VERTICAL; setPadding(0, dp(10), 0, 0) }
        val titleText = label("", 14f, bold = true)
        fun renderLabel() { titleText.text = "$title: " + if (selected < 0) reset else "$selected%" }
        val slider = SeekBar(context).apply {
            max = 100 - min; progress = (if (initial < 0) default else initial).coerceIn(min,100) - min
            minimumHeight = dp(48); isEnabled = enabled
            progressTintList = ColorStateList.valueOf(Color.WHITE)
            thumbTintList = ColorStateList.valueOf(Color.WHITE)
            progressBackgroundTintList = ColorStateList.valueOf(0x54FFFFFF)
            contentDescription = title
        }
        val set = button(reset) {
            selected = -1; update(selected); slider.progress = default - min; renderLabel()
        }.apply { isEnabled = enabled; alpha = if (enabled) 1f else .55f }
        slider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) { selected = progress + min; update(selected); renderLabel() }
            }
        })
        val control = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        control.addView(slider, LayoutParams(0, dp(48), 1f))
        control.addView(set, LayoutParams(dp(96), dp(48)))
        row.addView(titleText); row.addView(control)
        renderLabel()
        return row
    }
}
