package com.phuc.kinox

import java.util.Locale
import kotlin.math.roundToInt

/** Integer units avoid rounding drift: rates are hundredths of 1x. */
internal enum class PlayerSetting(
    val title: String,
    val min: Int,
    val max: Int,
    val step: Int,
    val presets: List<Int>,
    val hint: String
) {
    RATE("Tốc độ phát", 25, 300, 5, listOf(50, 75, 100, 105, 110, 125, 150, 200, 300),
        "Kéo thanh hoặc chọn mức sẵn. Mỗi bước 0.05x."),
    HOLD("Tốc độ nhấn giữ", 150, 300, 5, listOf(150, 175, 200, 225, 250, 300),
        "Tăng tốc khi nhấn giữ; thả tay quay về tốc độ phát."),
    SEEK("Thời gian tua", 5, 90, 5, listOf(5, 10, 15, 30, 60, 90),
        "Áp dụng cho nút tua và thao tác chạm hai lần."),
    TIMER("Hẹn giờ tắt", 0, 120, 5, listOf(0, 15, 30, 45, 60, 90, 120),
        "Tự tạm dừng video sau thời gian đã chọn. Áp dụng sẽ đặt lại hẹn giờ.");

    val maxProgress: Int get() = (max - min) / step
    fun valueAt(progress: Int): Int = min + progress.coerceIn(0, maxProgress) * step
    fun progressOf(value: Int): Int = ((value.coerceIn(min, max) - min + step / 2) / step)
        .coerceIn(0, maxProgress)
    fun normalized(value: Int): Int = valueAt(progressOf(value))

    fun format(value: Int): String = when (this) {
        RATE, HOLD -> formatRate(value / 100f)
        SEEK -> "$value giây"
        TIMER -> if (value == 0) "Tắt" else "$value phút"
    }

    companion object {
        fun rateUnits(rate: Float): Int = if (rate.isFinite()) (rate * 100f).roundToInt() else 100
        fun formatRate(rate: Float): String = String.format(Locale.US, "%.2fx", rate)
    }
}
