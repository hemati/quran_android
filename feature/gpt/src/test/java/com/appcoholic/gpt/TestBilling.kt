package com.appcoholic.gpt

import com.android.billingclient.api.ProductDetails
import com.android.billingclient.api.Purchase
import org.json.JSONArray
import org.json.JSONObject

/** Play Billing objects built from the JSON Play sends, for the tests. */
object TestBilling {
  private const val RECURRING = ProductDetails.RecurrenceMode.INFINITE_RECURRING
  private const val FINITE = ProductDetails.RecurrenceMode.FINITE_RECURRING

  fun product(vararg offers: JSONObject, productId: String = "qurangpt_subscription"): ProductDetails {
    val json = JSONObject()
      .put("productId", productId)
      .put("type", "subs")
      .put("title", "Pro")
      .put("name", "Pro")
      .put("description", "")
      .put("subscriptionOfferDetails", JSONArray(offers.toList()))
    val constructor = ProductDetails::class.java.getDeclaredConstructor(String::class.java)
    constructor.isAccessible = true
    return constructor.newInstance(json.toString())
  }

  fun basePlan(micros: Long): JSONObject = JSONObject()
    .put("basePlanId", "monthly")
    .put("offerIdToken", "base-token")
    .put("offerTags", JSONArray())
    .put("pricingPhases", JSONArray().put(phase(micros, "P1M", RECURRING)))

  fun trialOffer(): JSONObject = JSONObject()
    .put("basePlanId", "monthly")
    .put("offerId", "freeweek")
    .put("offerIdToken", "trial-token")
    .put("offerTags", JSONArray())
    .put(
      "pricingPhases",
      JSONArray().put(phase(0, "P1W", FINITE)).put(phase(990_000, "P1M", RECURRING))
    )

  private fun phase(micros: Long, period: String, recurrence: Int): JSONObject = JSONObject()
    .put("priceAmountMicros", micros)
    .put("priceCurrencyCode", "EUR")
    .put("formattedPrice", if (micros == 0L) "Free" else "€0.99")
    .put("billingPeriod", period)
    .put("recurrenceMode", recurrence)
    .put("billingCycleCount", if (recurrence == FINITE) 1 else 0)

  /** purchaseState 4 is a pending purchase in Play's JSON, anything else a completed one. */
  fun purchase(productId: String, token: String, pending: Boolean = false): Purchase =
    Purchase(
      JSONObject()
        .put("orderId", "GPA.1")
        .put("packageName", "com.appcoholic.quran")
        .put("productIds", JSONArray().put(productId))
        .put("purchaseState", if (pending) 4 else 0)
        .put("purchaseToken", token)
        .toString(),
      "signature"
    )
}
