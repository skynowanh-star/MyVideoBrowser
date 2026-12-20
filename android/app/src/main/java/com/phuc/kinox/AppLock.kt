package com.phuc.kinox

import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat

object AppLockManager {
    @Volatile var unlockedThisSession = false
    @Volatile var prompting = false

    fun canUse(activity: AppCompatActivity): Boolean {
        return try {
            val result = BiometricManager.from(activity).canAuthenticate(
                BiometricManager.Authenticators.BIOMETRIC_WEAK or
                    BiometricManager.Authenticators.DEVICE_CREDENTIAL)
            result == BiometricManager.BIOMETRIC_SUCCESS
        } catch (_: Throwable) { false }
    }

    /** Phủ lớp kính mờ + FLAG_SECURE, xác thực vân tay/khuôn mặt, dự phòng PIN máy. */
    fun lockAndPrompt(activity: AppCompatActivity, root: FrameLayout, onUnlocked: () -> Unit = {}) {
        if (prompting) return
        activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val cover = FrameLayout(activity).apply {
            tag = "kinox-lock-cover"
            setBackgroundColor(Color.argb(242, 9, 12, 18))
            isClickable = true
            elevation = 500f
            addView(TextView(activity).apply {
                text = "KinoX\nChạm để mở khóa"
                textSize = 22f; setTextColor(Color.WHITE); gravity = Gravity.CENTER
            }, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        }
        root.addView(cover, FrameLayout.LayoutParams(-1, -1))
        fun prompt() {
            if (prompting) return
            prompting = true
            val prompt = BiometricPrompt(activity, ContextCompat.getMainExecutor(activity),
                object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                        prompting = false; unlockedThisSession = true
                        root.removeView(cover)
                        activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
                        onUnlocked()
                    }
                    override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                        prompting = false
                        // Giữ lớp phủ; chạm lại để thử tiếp.
                    }
                    override fun onAuthenticationFailed() { }
                })
            val info = BiometricPrompt.PromptInfo.Builder()
                .setTitle("Mở khóa KinoX")
                .setSubtitle("Vân tay / khuôn mặt hoặc mã PIN máy")
                .setAllowedAuthenticators(
                    BiometricManager.Authenticators.BIOMETRIC_WEAK or
                        BiometricManager.Authenticators.DEVICE_CREDENTIAL)
                .build()
            try { prompt.authenticate(info) } catch (_: Throwable) {
                prompting = false
                // Máy không có sinh trắc/PIN: không khóa chết người dùng.
                root.removeView(cover)
                activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
                unlockedThisSession = true; onUnlocked()
            }
        }
        cover.setOnClickListener { prompt() }
        prompt()
    }
}
