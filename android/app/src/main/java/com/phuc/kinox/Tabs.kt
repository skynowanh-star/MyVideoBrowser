package com.phuc.kinox

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.webkit.WebView
import android.widget.*
import com.google.android.material.bottomsheet.BottomSheetDialog
import java.util.UUID

class BrowserTab(
    val id: String = UUID.randomUUID().toString(),
    var webView: WebView,
    val isIncognito: Boolean = false
) {
    var title: String = if (isIncognito) "Tab ẩn danh" else "Trang chủ"
    var url: String = ""
    var thumbnail: Bitmap? = null
    var homeVisible: Boolean = true
    /** Vị trí cuộn để khôi phục phiên; restoredScrollY áp 1 lần sau khi trang tải xong. */
    var scrollY: Int = 0
    var restoredScrollY: Int = 0
    fun capture() {
        try {
            val w = webView.width; val h = webView.height
            if (w <= 0 || h <= 0 || homeVisible) return
            val scale = 360f / w
            val bmp = Bitmap.createBitmap(360, (h * scale).toInt().coerceIn(120, 640), Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            canvas.scale(scale, scale)
            webView.draw(canvas)
            thumbnail = bmp
        } catch (_: Throwable) { }
    }
}

object TabManager {
    val tabs = mutableListOf<BrowserTab>()
    var activeId: String? = null
    val active: BrowserTab? get() = tabs.firstOrNull { it.id == activeId } ?: tabs.firstOrNull()
    fun add(tab: BrowserTab): BrowserTab { tabs.add(tab); activeId = tab.id; return tab }
    fun remove(tab: BrowserTab) {
        val idx = tabs.indexOf(tab)
        tabs.remove(tab)
        if (activeId == tab.id) activeId = tabs.getOrNull(idx.coerceAtMost(tabs.size - 1))?.id ?: tabs.lastOrNull()?.id
    }
    fun count(incognito: Boolean) = tabs.count { it.isIncognito == incognito }
}

class TabGridDialog(
    private val activity: MainActivity,
    private val onSelect: (BrowserTab) -> Unit,
    private val onClose: (BrowserTab) -> Unit,
    private val onNewTab: (Boolean) -> Unit,
    private val canUndo: () -> Boolean = { false },
    private val onUndo: () -> Unit = {}
) {
    private var incognito = TabManager.active?.isIncognito ?: false
    private lateinit var dialog: BottomSheetDialog
    private lateinit var gridBox: LinearLayout
    private lateinit var segNormal: Button
    private lateinit var segIncognito: Button
    private lateinit var undoButton: Button

    private fun dp(v: Int) = (v * activity.resources.displayMetrics.density).toInt()
    private fun glass(r: Int, fill: Int) = GradientDrawable().apply {
        cornerRadius = dp(r).toFloat(); setColor(fill)
        setStroke(1, Theme.border(activity))
    }
    private fun label(t: String, size: Float, color: Int, bold: Boolean = false) = TextView(activity).apply {
        text = t; textSize = size; setTextColor(color); maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
        if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
    }

    fun show() {
        TabManager.active?.capture()
        dialog = BottomSheetDialog(activity)
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
            setBackgroundColor(Theme.bg(activity))
        }
        val seg = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            background = glass(12, Theme.pill(activity)); setPadding(dp(3), dp(3), dp(3), dp(3))
        }
        segNormal = Button(activity).apply {
            text = "Tab thường"; background = null; setTextColor(Theme.text(activity))
            setOnClickListener { incognito = false; refresh() }
        }
        segIncognito = Button(activity).apply {
            text = "Ẩn danh"; background = null; setTextColor(Theme.text(activity))
            setOnClickListener { incognito = true; refresh() }
        }
        seg.addView(segNormal, LinearLayout.LayoutParams(0, dp(40), 1f))
        seg.addView(segIncognito, LinearLayout.LayoutParams(0, dp(40), 1f))
        root.addView(seg, LinearLayout.LayoutParams(-1, -2))

        val scroll = ScrollView(activity)
        gridBox = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(14), 0, dp(6)) }
        scroll.addView(gridBox)
        val gridHeight = (activity.resources.displayMetrics.heightPixels - dp(190))
            .coerceIn(dp(96), dp(430))
        root.addView(scroll, LinearLayout.LayoutParams(-1, gridHeight))

        val bottom = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        }
        bottom.addView(Button(activity).apply {
            text = "+"; textSize = 24f; background = null; setTextColor(Theme.accent(activity))
            contentDescription = "Tab mới"
            setOnClickListener { dialog.dismiss(); onNewTab(incognito) }
        }, LinearLayout.LayoutParams(dp(56), dp(48)))
        undoButton = Button(activity).apply {
            text = "↶ Mở lại tab"
            textSize = 13f; background = null; setTextColor(Theme.accent(activity))
            contentDescription = "Mở lại tab thường vừa đóng"
            setOnClickListener { dialog.dismiss(); onUndo() }
        }
        bottom.addView(undoButton, LinearLayout.LayoutParams(0, dp(48), 1f))

        bottom.addView(Button(activity).apply {
            text = "Xong"; background = null; setTextColor(Theme.accent(activity)); textSize = 16f
            setOnClickListener { dialog.dismiss() }
        }, LinearLayout.LayoutParams(-2, dp(48)))
        root.addView(bottom, LinearLayout.LayoutParams(-1, -2))
        dialog.setContentView(root)
        refresh()
        dialog.show()
    }

    private fun refresh() {
        undoButton.visibility = if (!incognito && canUndo()) View.VISIBLE else View.INVISIBLE
        segNormal.background = if (!incognito) glass(9, Theme.card(activity)) else null
        segIncognito.background = if (incognito) glass(9, Theme.card(activity)) else null
        gridBox.removeAllViews()
        val list = TabManager.tabs.filter { it.isIncognito == incognito }
        if (list.isEmpty()) {
            gridBox.addView(label(
                if (incognito) "Chưa có tab ẩn danh" else "Chưa có tab thường",
                15f, Theme.sub(activity)).apply { gravity = Gravity.CENTER; setPadding(0, dp(40), 0, dp(40)) })
            return
        }
        var i = 0
        while (i < list.size) {
            val row = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
            for (j in 0..1) {
                val tab = list.getOrNull(i + j)
                if (tab == null) {
                    row.addView(View(activity), LinearLayout.LayoutParams(0, 1, 1f))
                } else row.addView(card(tab), LinearLayout.LayoutParams(0, -2, 1f).apply {
                    if (j == 0) rightMargin = dp(6) else leftMargin = dp(6)
                })
            }
            gridBox.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
            i += 2
        }
    }

    private fun card(tab: BrowserTab): LinearLayout {
        val isActive = tab.id == TabManager.activeId
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat(); setColor(Theme.card(activity))
                setStroke(dp(if (isActive) 2 else 1),
                    if (tab.isIncognito) Color.parseColor("#A855F7")
                    else if (isActive) Theme.accent(activity) else Theme.border(activity))
            }
            setPadding(dp(10), dp(8), dp(6), dp(10))
            isClickable = true
            setOnClickListener { dialog.dismiss(); onSelect(tab) }
        }
        val head = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        }
        if (tab.isIncognito) head.addView(ImageView(activity).apply {
            setImageResource(R.drawable.ic_incognito)
            setColorFilter(Color.parseColor("#A855F7"))
        }, LinearLayout.LayoutParams(dp(18), dp(18)).apply { rightMargin = dp(6) })
        head.addView(label(tab.title.ifBlank { tab.url.ifBlank { "Trang chủ" } }, 13f, Theme.text(activity), true),
            LinearLayout.LayoutParams(0, -2, 1f))
        head.addView(Button(activity).apply {
            text = "×"; textSize = 18f; background = null; setTextColor(Theme.sub(activity))
            contentDescription = "Đóng tab"
            setOnClickListener {
                onClose(tab)
                if (TabManager.tabs.isEmpty()) dialog.dismiss() else refresh()
            }
        }, LinearLayout.LayoutParams(dp(36), dp(36)))
        box.addView(head, LinearLayout.LayoutParams(-1, -2))
        val thumb = ImageView(activity).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = glass(10, Theme.pill(activity))
            if (tab.thumbnail != null) setImageBitmap(tab.thumbnail)
            else setImageResource(R.drawable.ic_kinox_logo)
        }
        box.addView(thumb, LinearLayout.LayoutParams(-1, dp(150)).apply { topMargin = dp(6) })
        box.addView(label(tab.url.ifBlank { "Trang chủ KinoX" }, 11f, Theme.sub(activity)).apply {
            setPadding(dp(2), dp(6), dp(2), 0)
        })
        return box
    }
}
