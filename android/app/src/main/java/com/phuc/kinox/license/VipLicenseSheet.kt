package com.phuc.kinox.license

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.FrameLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.phuc.kinox.Theme
import com.phuc.kinox.addSheetFeedback
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Native BottomSheet UI for activating/syncing KinoX VIP shared-key license.
 * Never logs raw license key or RS256 token.
 */
object VipLicenseSheet {

    fun show(
        context: Context,
        scope: CoroutineScope,
        highlightFeature: KinoXFeature? = null,
        onDismiss: (() -> Unit)? = null,
        onStateUpdated: (() -> Unit)? = null
    ) {
        val manager = LicenseManager.getInstance(context)
        val dialog = BottomSheetDialog(context)
        val density = context.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        fun pillBg(color: Int, radiusDp: Int = 14) = GradientDrawable().apply {
            cornerRadius = dp(radiusDp).toFloat()
            setColor(color)
        }

        val scroll = ScrollView(context)
        val col = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(28))
            setBackgroundColor(Theme.bg(context))
        }

        val titleView = TextView(context).apply {
            text = "KinoX VIP — Shared Key"
            textSize = 20f
            setTextColor(Theme.text(context))
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
        }
        col.addView(titleView)

        val badgeView = TextView(context).apply {
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(6), dp(12), dp(6))
        }
        col.addView(badgeView, LinearLayout.LayoutParams(-2, -2).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            topMargin = dp(8)
        })

        val statusView = TextView(context).apply {
            textSize = 13f
            setTextColor(Theme.sub(context))
            gravity = Gravity.CENTER
        }
        col.addView(statusView, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = dp(8)
        })

        val expiryView = TextView(context).apply {
            textSize = 12f
            setTextColor(Theme.sub(context))
            gravity = Gravity.CENTER
        }
        col.addView(expiryView, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = dp(4)
        })

        if (highlightFeature != null) {
            val hintCard = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                background = pillBg(Color.argb(40, 245, 158, 11), 12)
                setPadding(dp(12), dp(10), dp(12), dp(10))
            }
            hintCard.addView(TextView(context).apply {
                text = "Tính năng VIP: ${highlightFeature.title}"
                textSize = 13f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#F59E0B"))
            })
            hintCard.addView(TextView(context).apply {
                text = "${highlightFeature.freeSummary}\n${highlightFeature.vipSummary}"
                textSize = 12f
                setTextColor(Theme.text(context))
            })
            col.addView(hintCard, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
        }

        // Device ID row with copy
        val didCard = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = pillBg(Theme.card(context), 12)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        val didText = TextView(context).apply {
            textSize = 12f
            setTextColor(Theme.text(context))
            typeface = Typeface.MONOSPACE
        }
        val copyDidBtn = Button(context).apply {
            text = "Chép ID"
            textSize = 12f
            background = pillBg(Theme.pill(context), 8)
            setTextColor(Theme.accent(context))
            setOnClickListener {
                val did = manager.state.value.deviceId
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("Device ID", did))
                Toast.makeText(context, "Đã sao chép Device ID", Toast.LENGTH_SHORT).show()
            }
        }
        didCard.addView(didText, LinearLayout.LayoutParams(0, -2, 1f))
        didCard.addView(copyDidBtn, LinearLayout.LayoutParams(-2, dp(34)))
        col.addView(didCard, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })

        // Key input + Activate
        val keyInput = EditText(context).apply {
            hint = "Nhập mã VIP (KinoX hoặc Combo 3 app)"
            setTextColor(Theme.text(context))
            setHintTextColor(Theme.sub(context))
            textSize = 14f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            background = pillBg(Theme.card(context), 12)
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        col.addView(keyInput, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })

        val activateBtn = Button(context).apply {
            text = "Kích hoạt VIP"
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            background = pillBg(Theme.accent(context), 12)
            setTextColor(Color.WHITE)
        }
        fun progress() = ProgressBar(context, null, android.R.attr.progressBarStyleSmall).apply {
            visibility = View.GONE
            isIndeterminate = true
        }
        val activateProgress = progress()
        val syncProgress = progress()
        fun withProgress(button: Button, indicator: ProgressBar) = FrameLayout(context).apply {
            addView(button, FrameLayout.LayoutParams(-1, -1))
            addView(indicator, FrameLayout.LayoutParams(dp(18), dp(18), Gravity.END or Gravity.CENTER_VERTICAL).apply {
                marginEnd = dp(10)
            })
        }
        col.addView(withProgress(activateBtn, activateProgress), LinearLayout.LayoutParams(-1, dp(44)).apply { topMargin = dp(10) })

        val actionRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val syncBtn = Button(context).apply {
            text = "Đồng bộ online"
            textSize = 12f
            background = pillBg(Theme.pill(context), 10)
            setTextColor(Theme.text(context))
        }
        val clearBtn = Button(context).apply {
            text = "Xóa key"
            textSize = 12f
            background = pillBg(Theme.pill(context), 10)
            setTextColor(Color.parseColor("#FF453A"))
        }
        actionRow.addView(withProgress(syncBtn, syncProgress), LinearLayout.LayoutParams(0, dp(38), 1f).apply { rightMargin = dp(6) })
        actionRow.addView(clearBtn, LinearLayout.LayoutParams(0, dp(38), 1f).apply { leftMargin = dp(6) })
        col.addView(actionRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })

        // Feature matrix card
        val featHeader = TextView(context).apply {
            text = "QUYỀN LỢI KINOX VIP"
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Theme.sub(context))
        }
        col.addView(featHeader, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(16); bottomMargin = dp(6) })

        val featContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = pillBg(Theme.card(context), 14)
        }
        col.addView(featContainer, LinearLayout.LayoutParams(-1, -2))

        var pendingAction: String? = null
        var lastFlags: List<Boolean>? = null
        var lastVip: Boolean? = null
        fun updateBusy(st: LicenseUiState) {
            val busy = pendingAction != null || st.isBusy
            activateBtn.isEnabled = !busy
            syncBtn.isEnabled = !busy
            clearBtn.isEnabled = !busy
            activateProgress.visibility = if (pendingAction == "activate") View.VISIBLE else View.GONE
            syncProgress.visibility = if (pendingAction == "sync") View.VISIBLE else View.GONE
            activateBtn.text = if (pendingAction == "activate") "Đang kích hoạt…" else "Kích hoạt VIP"
            syncBtn.text = if (pendingAction == "sync") "Đang đồng bộ…" else "Đồng bộ online"
        }

        fun renderState(st: LicenseUiState) {
            val isVip = st.isVip && manager.isVipActiveNow()
            badgeView.text = when {
                isVip -> "VIP KINOX • CÒN ${LicenseManager.formatVipRemaining(st.vipRemainingSec)}"
                // Real key still valid, only the 3-day offline ceiling hit:
                // do not label this as expired/Free-with-no-key.
                st.status == LicenseStatus.OFFLINE_GRACE_EXCEEDED && st.vipRemainingSec > 0L ->
                    "VIP • CẦN ĐỒNG BỘ ONLINE"
                else -> "BẢN FREE"
            }
            if (lastVip != isVip) {
            lastVip = isVip
            badgeView.setTextColor(if (isVip) Color.parseColor("#10B981") else Color.parseColor("#F59E0B"))
            badgeView.background = pillBg(
                if (isVip) Color.argb(40, 16, 185, 129) else Color.argb(40, 245, 158, 11),
                20
            )
            }
            statusView.text = st.statusMessage
            didText.text = "Device ID: ${st.deviceId}"

            if (st.expiresAtEpochSec > 0L) {
                val fmt = SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.getDefault())
                val expText = fmt.format(Date(st.expiresAtEpochSec * 1000L))
                // Real remaining (from server expiry) is shown separately
                // from offline remaining, even while offline-grace exceeded.
                val remText = if (st.vipRemainingSec > 0L) {
                    "VIP còn: ${LicenseManager.formatVipRemaining(st.vipRemainingSec)} • Offline còn: ${LicenseManager.formatOfflineRemaining(st.offlineRemainingSec)}\n"
                } else {
                    ""
                }
                expiryView.text = "${remText}Hạn dùng: $expText"
                expiryView.visibility = View.VISIBLE
            } else {
                expiryView.visibility = View.GONE
            }

            updateBusy(st)
            val flags = KinoXFeature.values().map { manager.hasFeature(it.bitMask) }
            if (flags == lastFlags) return
            lastFlags = flags
            featContainer.removeAllViews()
            KinoXFeature.values().forEachIndexed { idx, feat ->
                // Native mask gate decides unlock state (UI/Kotlin never self-unlocks)
                val unlocked = flags[idx]
                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                }
                val head = TextView(context).apply {
                    text = "${if (unlocked) "✓" else "🔒"}  ${feat.title}"
                    textSize = 13f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(if (unlocked) Color.parseColor("#10B981") else Theme.text(context))
                }
                val sub = TextView(context).apply {
                    text = if (unlocked) feat.vipSummary else "${feat.freeSummary}\n${feat.vipSummary}"
                    textSize = 11.5f
                    setTextColor(Theme.sub(context))
                }
                row.addView(head)
                row.addView(sub)
                featContainer.addView(row)
                if (idx < KinoXFeature.values().size - 1) {
                    featContainer.addView(View(context).apply {
                        setBackgroundColor(Theme.border(context))
                    }, LinearLayout.LayoutParams(-1, 1).apply { leftMargin = dp(12) })
                }
            }
        }

        activateBtn.setOnClickListener {
            if (pendingAction != null || manager.state.value.isBusy) return@setOnClickListener
            val raw = keyInput.text.toString().trim()
            if (raw.isBlank()) {
                Toast.makeText(context, "Vui lòng nhập mã VIP", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            pendingAction = "activate"
            updateBusy(manager.state.value)
            scope.launch {
                try {
                    val updated = withContext(Dispatchers.IO) { manager.activateKey(raw) }
                    if (dialog.isShowing) {
                        renderState(updated)
                        if (updated.isVip) {
                            keyInput.setText("")
                            Toast.makeText(context, "Kích hoạt VIP KinoX thành công!", Toast.LENGTH_SHORT).show()
                        }
                    }
                    onStateUpdated?.invoke()
                } finally {
                    pendingAction = null
                    if (dialog.isShowing) renderState(manager.state.value)
                }
            }
        }

        syncBtn.setOnClickListener {
            if (pendingAction != null || manager.state.value.isBusy) return@setOnClickListener
            pendingAction = "sync"
            updateBusy(manager.state.value)
            scope.launch {
                try {
                    val updated = withContext(Dispatchers.IO) { manager.reverifyOnline() }
                    if (dialog.isShowing) renderState(updated)
                    onStateUpdated?.invoke()
                } finally {
                    pendingAction = null
                    if (dialog.isShowing) renderState(manager.state.value)
                }
            }
        }

        clearBtn.setOnClickListener {
            if (pendingAction != null || manager.state.value.isBusy) return@setOnClickListener
            manager.clearLicense()
            renderState(manager.state.value)
            onStateUpdated?.invoke()
        }

        val liveCollector = scope.launch {
            manager.state.collect { st ->
                renderState(st)
            }
        }
        dialog.setOnDismissListener {
            liveCollector.cancel()
            onDismiss?.invoke()
        }

        renderState(manager.tickRemaining())
        addSheetFeedback(col)
        scroll.addView(col)
        dialog.setContentView(scroll)
        dialog.show()
    }
}
