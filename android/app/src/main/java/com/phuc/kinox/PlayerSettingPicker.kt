package com.phuc.kinox

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView

/**
 * In-overlay chooser: no extra window or player pause. The title/value and
 * Apply/Cancel remain visible even on short landscape screens; the body scrolls.
 * Changes are provisional until Apply is tapped.
 */
internal class PlayerSettingPicker(
    context: Context,
    private val setting: PlayerSetting,
    initial: Int,
    onCancel: () -> Unit,
    onApply: (Int) -> Unit
) : LinearLayout(context) {
    private var value = setting.normalized(initial)
    private val valueLabel = label(20f, Color.WHITE, true)
    private val slider = SeekBar(context)
    private val chips = mutableListOf<Pair<Int, TextView>>()
    private var minus: TextView? = null
    private var plus: TextView? = null

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + .5f).toInt()

    private fun label(size: Float, color: Int, bold: Boolean = false) = TextView(context).apply {
        textSize = size
        setTextColor(color)
        if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
    }

    private fun button(textValue: String, desc: String = textValue, click: () -> Unit): TextView =
        label(14f, Color.WHITE, true).apply {
            text = textValue
            gravity = Gravity.CENTER
            minimumHeight = dp(48)
            setPadding(dp(4), 0, dp(4), 0)
            isClickable = true; isFocusable = true
            contentDescription = desc
            background = liquidGlass(context, 18, clickable = true)
            setOnClickListener { click() }
        }

    init {
        orientation = VERTICAL
        isClickable = true
        setPadding(dp(12), dp(8), dp(12), dp(8))
        background = liquidGlass(context, 24, GlassStyle.REGULAR)
        clipToOutline = true

        val header = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(46)
        }
        header.addView(label(16f, Color.WHITE, true).apply {
            text = setting.title
            setPadding(0, 0, dp(6), 0)
        }, LayoutParams(0, -2, 1f))
        valueLabel.gravity = Gravity.END
        valueLabel.maxLines = 1
        header.addView(valueLabel, LayoutParams(-2, -2))
        addView(header, LayoutParams(-1, -2))

        val body = LinearLayout(context).apply { orientation = VERTICAL }
        val controlRow = LinearLayout(context).apply {
            orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        }
        val decrement = button("−", "Giảm ${setting.title.lowercase()}") { change(value - setting.step) }
        minus = decrement
        controlRow.addView(decrement, LayoutParams(dp(48), dp(48)))
        slider.apply {
            max = setting.maxProgress
            progress = setting.progressOf(value)
            minimumHeight = dp(48)
            progressTintList = ColorStateList.valueOf(Color.WHITE)
            thumbTintList = ColorStateList.valueOf(Color.WHITE)
            progressBackgroundTintList = ColorStateList.valueOf(0x54FFFFFF)
            setPadding(dp(10), 0, dp(10), 0)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) { value = setting.valueAt(progress); render() }
                }
            })
        }
        controlRow.addView(slider, LayoutParams(0, dp(48), 1f))
        val increment = button("+", "Tăng ${setting.title.lowercase()}") { change(value + setting.step) }
        plus = increment
        controlRow.addView(increment, LayoutParams(dp(48), dp(48)))
        body.addView(controlRow, LayoutParams(-1, -2))
        body.addView(label(12f, 0xB8FFFFFF.toInt()).apply {
            text = "${setting.format(setting.min)} – ${setting.format(setting.max)}"
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(4))
        }, LayoutParams(-1, -2))

        setting.presets.chunked(3).forEach { rowValues ->
            val row = LinearLayout(context).apply { orientation = HORIZONTAL }
            rowValues.forEach { preset ->
                val chip = button(setting.format(preset)) { change(preset) }
                chip.textSize = 12f
                chip.maxLines = 2
                chip.ellipsize = android.text.TextUtils.TruncateAt.END
                chips += preset to chip
                row.addView(chip, LayoutParams(0, dp(48), 1f).apply {
                    leftMargin = dp(2); rightMargin = dp(2); bottomMargin = dp(4)
                })
            }
            repeat(3 - rowValues.size) {
                row.addView(View(context), LayoutParams(0, 1, 1f).apply {
                    leftMargin = dp(2); rightMargin = dp(2)
                })
            }
            body.addView(row, LayoutParams(-1, -2))
        }
        body.addView(label(12f, 0xC8FFFFFF.toInt()).apply {
            text = setting.hint
            setPadding(dp(2), dp(4), dp(2), dp(4))
        }, LayoutParams(-1, -2))

        val scroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = true
            addView(body, android.widget.FrameLayout.LayoutParams(-1, -2))
        }
        addView(scroll, LayoutParams(-1, 0, 1f))

        val footer = LinearLayout(context).apply { orientation = HORIZONTAL }
        footer.addView(button("Hủy", "Hủy thay đổi", onCancel),
            LayoutParams(0, dp(48), 1f).apply { rightMargin = dp(6) })
        footer.addView(button("Áp dụng", "Áp dụng ${setting.title.lowercase()}") {
            onApply(value)
        }.apply {
            background = liquidGlass(context, 18, clickable = true, selected = true)
        }, LayoutParams(0, dp(48), 1f))
        addView(footer, LayoutParams(-1, -2).apply { topMargin = dp(6) })
        render()
    }

    private fun change(next: Int) {
        value = setting.normalized(next)
        slider.progress = setting.progressOf(value)
        render()
    }

    private fun render() {
        val formatted = setting.format(value)
        valueLabel.text = formatted
        slider.contentDescription = "${setting.title}: $formatted"
        if (Build.VERSION.SDK_INT >= 30) slider.stateDescription = formatted
        chips.forEach { (preset, chip) ->
            val checked = preset == value
            if (chip.isSelected != checked) {
                chip.isSelected = checked
                chip.background = liquidGlass(context, 18, clickable = true, selected = checked)
            }
            chip.contentDescription = if (checked) "${setting.format(preset)}, đã chọn" else setting.format(preset)
        }
        minus?.apply { isEnabled = value > setting.min; alpha = if (isEnabled) 1f else .4f }
        plus?.apply { isEnabled = value < setting.max; alpha = if (isEnabled) 1f else .4f }
    }
}
