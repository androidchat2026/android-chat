package com.androidchat.app.utils

import android.content.Context
import androidx.appcompat.app.AppCompatActivity
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat

/**
 * Optional fingerprint / device-credential lock for the app.
 *
 * Entirely on-device: nothing is uploaded, no Firestore involvement, and the app never
 * sees the biometric itself — Android verifies it and only reports success or failure.
 * The preference is a simple local flag.
 */
object AppLock {

    private const val PREFS = "app_prefs"
    private const val KEY_ENABLED = "app_lock_enabled"

    /** True while the current session has already been unlocked, so we don't re-prompt. */
    @Volatile
    var unlockedThisSession: Boolean = false

    fun isEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, false)

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_ENABLED, enabled).apply()
        if (!enabled) unlockedThisSession = false
    }

    /**
     * True when this device can actually authenticate — there's no point offering the
     * toggle on a device with no fingerprint reader and no PIN set.
     */
    fun canAuthenticate(context: Context): Boolean =
        BiometricManager.from(context).canAuthenticate(
            BiometricManager.Authenticators.BIOMETRIC_WEAK or
                BiometricManager.Authenticators.DEVICE_CREDENTIAL
        ) == BiometricManager.BIOMETRIC_SUCCESS

    /**
     * Prompts for fingerprint (falling back to the device PIN/pattern).
     * [onSuccess] runs on unlock; [onFailed] runs if the user backs out.
     */
    fun prompt(
        activity: AppCompatActivity,
        onSuccess: () -> Unit,
        onFailed: () -> Unit
    ) {
        val prompt = BiometricPrompt(
            activity,
            ContextCompat.getMainExecutor(activity),
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    unlockedThisSession = true
                    onSuccess()
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    onFailed()
                }
            }
        )
        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle("Unlock Android Chat")
            .setSubtitle("Confirm it's you to open your chats")
            .setAllowedAuthenticators(
                BiometricManager.Authenticators.BIOMETRIC_WEAK or
                    BiometricManager.Authenticators.DEVICE_CREDENTIAL
            )
            .build()
        prompt.authenticate(info)
    }
}
