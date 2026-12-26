package com.phuc.kinox

import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.animation.StateListAnimator
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.EditText
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

internal fun immersiveVideo(window: Window) {
    WindowCompat.setDecorFitsSystemWindows(window, false)
    if (Build.VERSION.SDK_INT >= 28) {
        val attrs = window.attributes
        attrs.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        window.attributes = attrs
    }
    WindowInsetsControllerCompat(window, window.decorView).apply {
        systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        hide(WindowInsetsCompat.Type.systemBars())
    }
}

internal fun addTapFeedback(view: View) {
    view.foreground = RippleDrawable(ColorStateList.valueOf(0x4490A9CC), null, ColorDrawable(Color.WHITE))
    fun scale(to: Float) = AnimatorSet().apply {
        playTogether(ObjectAnimator.ofFloat(view, View.SCALE_X, to),
            ObjectAnimator.ofFloat(view, View.SCALE_Y, to))
        duration = 100L
    }
    view.stateListAnimator = StateListAnimator().apply {
        addState(intArrayOf(android.R.attr.state_enabled, android.R.attr.state_pressed), scale(0.97f))
        addState(intArrayOf(), scale(1f))
    }
}

internal fun addSheetFeedback(view: View) {
    if (view.isClickable && view !is EditText) addTapFeedback(view)
    if (view is ViewGroup) for (i in 0 until view.childCount) addSheetFeedback(view.getChildAt(i))
}
