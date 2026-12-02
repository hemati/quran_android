package com.appcoholic.ads

import android.content.Context
import android.os.Bundle
import com.google.android.ump.ConsentInformation
import com.google.firebase.analytics.FirebaseAnalytics

/**
 * Analytics events for the fork's own ad surfaces, to see where ad revenue is lost (loads that
 * fail, chances without a loaded ad, the consent outcome). AdMob's linked `ad_impression` events
 * already carry the revenue, so nothing here logs money.
 */
object AdEvents {
  private var loggedCanRequestAds: Boolean? = null

  fun log(context: Context, event: String, format: String, vararg extra: Pair<String, Any>) {
    val params = Bundle().apply {
      putString("format", format)
      extra.forEach { (key, value) ->
        when (value) {
          is Int -> putLong(key, value.toLong())
          is Long -> putLong(key, value)
          else -> putString(key, value.toString())
        }
      }
    }
    FirebaseAnalytics.getInstance(context).logEvent(event, params)
  }

  /**
   * The UMP outcome, once per process unless it changes (e.g. a first attempt failed offline):
   * how many users can't get ads at all is the biggest unknown in the ad revenue. Also a user
   * property, to split every other metric by it.
   */
  fun logConsentResult(context: Context, consentInformation: ConsentInformation, error: String?) {
    val canRequestAds = consentInformation.canRequestAds()
    if (loggedCanRequestAds == canRequestAds) return
    loggedCanRequestAds = canRequestAds
    val status = when (consentInformation.consentStatus) {
      ConsentInformation.ConsentStatus.NOT_REQUIRED -> "not_required"
      ConsentInformation.ConsentStatus.REQUIRED -> "required"
      ConsentInformation.ConsentStatus.OBTAINED -> "obtained"
      else -> "unknown"
    }
    val analytics = FirebaseAnalytics.getInstance(context)
    analytics.setUserProperty("can_request_ads", canRequestAds.toString())
    analytics.logEvent("consent_result", Bundle().apply {
      putString("can_request_ads", canRequestAds.toString())
      putString("status", status)
      putString("error", error ?: "none")
    })
  }
}
