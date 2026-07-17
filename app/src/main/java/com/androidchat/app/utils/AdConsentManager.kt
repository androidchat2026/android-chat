package com.androidchat.app.utils

import android.app.Activity
import com.google.android.ump.ConsentInformation
import com.google.android.ump.ConsentRequestParameters
import com.google.android.ump.UserMessagingPlatform

/**
 * Google's User Messaging Platform (UMP) consent flow.
 *
 * AdMob requires a GDPR consent message to be shown to users in the EU/UK before
 * serving personalised ads. Without it, AdMob restricts ad serving in those regions
 * and the account can be flagged. Outside those regions the SDK reports that no
 * consent form is required and nothing is shown, so this is a no-op for most users.
 */
object AdConsentManager {

    /**
     * Requests the current consent state and shows the consent form if one is required.
     * Safe to call on every launch — the SDK caches the user's choice and only shows
     * the form when it actually needs to.
     */
    fun ensureConsent(activity: Activity) {
        val consentInfo = UserMessagingPlatform.getConsentInformation(activity)
        val params = ConsentRequestParameters.Builder()
            .setTagForUnderAgeOfConsent(false)
            .build()

        consentInfo.requestConsentInfoUpdate(
            activity,
            params,
            {
                // Info updated — show the form if one is available and required.
                if (consentInfo.isConsentFormAvailable &&
                    consentInfo.consentStatus == ConsentInformation.ConsentStatus.REQUIRED
                ) {
                    UserMessagingPlatform.loadAndShowConsentFormIfRequired(activity) {
                        // Dismissed (or errored) — ads continue in non-personalised mode.
                    }
                }
            },
            {
                // Update failed (offline, etc.) — don't block the user; try again next launch.
            }
        )
    }
}
