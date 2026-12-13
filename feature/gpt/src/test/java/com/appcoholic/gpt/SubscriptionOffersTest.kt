package com.appcoholic.gpt

import com.appcoholic.gpt.TestBilling.basePlan
import com.appcoholic.gpt.TestBilling.product
import com.appcoholic.gpt.TestBilling.trialOffer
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

  @Test
  fun `a free trial charges nothing now and the base plan its price`() {
    val trial = SubscriptionOffers.chooseOffer(product(basePlan(990_000), trialOffer()))!!
    val base = SubscriptionOffers.chooseOffer(product(basePlan(990_000)))!!

    assertEquals(0L, SubscriptionOffers.firstChargeMicros(trial))
    assertEquals(990_000L, SubscriptionOffers.renewalPhase(trial)!!.priceAmountMicros)
    assertEquals(990_000L, SubscriptionOffers.firstChargeMicros(base))
  }
}
