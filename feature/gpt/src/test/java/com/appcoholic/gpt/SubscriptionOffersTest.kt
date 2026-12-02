package com.appcoholic.gpt

import com.android.billingclient.api.ProductDetails
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SubscriptionOffersTest {

  @Test
  fun `the free trial is bought when Play offers it`() {
    val product = product(basePlan(990_000), trialOffer())

    val offer = SubscriptionOffers.chooseOffer(product)!!

    assertEquals("freeweek", offer.offerId)
    assertEquals("P1W", SubscriptionOffers.freeTrialPeriod(offer))
    assertTrue(SubscriptionOffers.isFreeWeek(SubscriptionOffers.freeTrialPeriod(offer)))
  }

  @Test
  fun `without an eligible trial the base plan is bought and no trial is promised`() {
    // Play leaves out offers the user may not get, e.g. after a used trial
    val product = product(basePlan(990_000))

    val offer = SubscriptionOffers.chooseOffer(product)!!

    assertNull(offer.offerId)
    assertNull(SubscriptionOffers.freeTrialPeriod(offer))
    assertFalse(SubscriptionOffers.isFreeWeek(null))
  }

  @Test
  fun `a product without offers can't be bought`() {
    assertNull(SubscriptionOffers.chooseOffer(product()))
  }

  @Test
  fun `the shown price is the renewing price of the offer that gets bought`() {
    // with the trial, the price after the free week
    assertEquals(990_000L, SubscriptionOffers.renewalPricingPhase(product(trialOffer(), basePlan(990_000)))!!.priceAmountMicros)
    assertEquals(1_490_000L, SubscriptionOffers.renewalPricingPhase(product(basePlan(1_490_000)))!!.priceAmountMicros)
    assertNull(SubscriptionOffers.renewalPricingPhase(product()))
    assertNull(SubscriptionOffers.renewalPricingPhase(null))
  }

  @Test
  fun `the savings badge shows what the yearly plan really saves`() {
    // 0.99 a month vs 8.49 a year: 12 * 0.99 = 11.88, so 29 % cheaper
    assertEquals(29, SubscriptionOffers.yearlySavingsPercent(990_000, "EUR", 8_490_000, "EUR"))
    assertEquals(0, SubscriptionOffers.yearlySavingsPercent(990_000, "EUR", 8_490_000, "USD"))
    assertEquals(0, SubscriptionOffers.yearlySavingsPercent(990_000, "EUR", 13_000_000, "EUR"))
    assertEquals(0, SubscriptionOffers.yearlySavingsPercent(0, "EUR", 8_490_000, "EUR"))
  }

  private fun product(vararg offers: JSONObject): ProductDetails {
    val json = JSONObject()
      .put("productId", "qurangpt_subscription")
      .put("type", "subs")
      .put("title", "Pro")
      .put("name", "Pro")
      .put("description", "")
      .put("subscriptionOfferDetails", JSONArray(offers.toList()))
    val constructor = ProductDetails::class.java.getDeclaredConstructor(String::class.java)
    constructor.isAccessible = true
    return constructor.newInstance(json.toString())
  }

  private fun basePlan(micros: Long): JSONObject = JSONObject()
    .put("basePlanId", "monthly")
    .put("offerIdToken", "base-token")
    .put("offerTags", JSONArray())
    .put("pricingPhases", JSONArray().put(phase(micros, "P1M", RECURRING)))

  private fun trialOffer(): JSONObject = JSONObject()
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

  private companion object {
    const val RECURRING = ProductDetails.RecurrenceMode.INFINITE_RECURRING
    const val FINITE = ProductDetails.RecurrenceMode.FINITE_RECURRING
  }
}
