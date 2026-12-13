package com.appcoholic.gpt

import android.app.Activity
import com.android.billingclient.api.Purchase
import org.junit.After
import com.appcoholic.gpt.TestBilling.basePlan
import com.appcoholic.gpt.TestBilling.product
import com.appcoholic.gpt.TestBilling.trialOffer
import com.google.firebase.analytics.FirebaseAnalytics
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class BillingHelperTest {

  @After
  fun tearDown() {
    BillingHelper.resetInstanceForTest()
  }

  @Test
  fun `an older activity ending the connection leaves the current one connected`() {
    // a recreated activity (rotation, theme change) registers before the old one is destroyed
    val oldActivity = newActivity()
    val currentActivity = newActivity()
    BillingHelper.getInstance(oldActivity, NoOpListener)
    val helper = BillingHelper.getInstance(currentActivity, NoOpListener)

    helper.endConnection(oldActivity)

    assertTrue(helper.hasBillingClient())
    helper.queryPurchases() // threw a NullPointerException in 2.11.0
  }

  @Test
  fun `the current activity ending the connection closes the client`() {
    val activity = newActivity()
    val helper = BillingHelper.getInstance(activity, NoOpListener)

    helper.endConnection(activity)

    assertFalse(helper.hasBillingClient())
  }

  @Test
  fun `queries after the connection ended start a new client`() {
    val activity = newActivity()
    val helper = BillingHelper.getInstance(activity, NoOpListener)
    helper.endConnection(activity)

    helper.queryPurchases()

    assertTrue(helper.hasBillingClient())
  }

  @Test
  fun `a completed trial purchase reports source, SKU, trial and the renewing price`() {
    val helper = BillingHelper.getInstance(newActivity(), NoOpListener)
    val product = product(basePlan(990_000), trialOffer())

    helper.rememberFlow(product, SubscriptionOffers.chooseOffer(product)!!, "chat_quota")
    val params = helper.purchaseCompletedParams("qurangpt_subscription")

    assertEquals("chat_quota", params.getString("source"))
    assertEquals("qurangpt_subscription", params.getString("product_id"))
    assertEquals("trial", params.getString("offer"))
    assertEquals("yes", params.getString("trial"))
    assertEquals(0.0, params.getDouble(FirebaseAnalytics.Param.VALUE), 0.0)
    assertEquals(0.99, params.getDouble(FirebaseAnalytics.Param.PRICE), 1e-9)
    assertEquals("EUR", params.getString(FirebaseAnalytics.Param.CURRENCY))
  }

  @Test
  fun `a completed base-plan purchase reports what it charged`() {
    val helper = BillingHelper.getInstance(newActivity(), NoOpListener)
    val product = product(basePlan(990_000))

    helper.rememberFlow(product, SubscriptionOffers.chooseOffer(product)!!, "menu_home")
    val params = helper.purchaseCompletedParams("qurangpt_subscription")

    assertEquals("no", params.getString("trial"))
    assertEquals(0.99, params.getDouble(FirebaseAnalytics.Param.VALUE), 1e-9)
  }

  @Test
  fun `a purchase from outside this app's flow has no offer or price`() {
    val helper = BillingHelper.getInstance(newActivity(), NoOpListener)

    val params = helper.purchaseCompletedParams("qurangpt_subscription_yearly")

    assertEquals("", params.getString("trial"))
    assertFalse(params.containsKey(FirebaseAnalytics.Param.VALUE))
  }

  @Test
  fun `a failed launch forgets the flow's offer and price`() {
    // Robolectric has no Play Store: the launch fails like it does without a connection
    val helper = BillingHelper.getInstance(newActivity(), NoOpListener)
    val product = product(basePlan(990_000), trialOffer())

    helper.launchBillingFlow(product, SubscriptionOffers.chooseOffer(product)!!, "chat_quota")
    val params = helper.purchaseCompletedParams("qurangpt_subscription")

    assertEquals("", params.getString("trial"))
    assertFalse(params.containsKey(FirebaseAnalytics.Param.VALUE))
  }

  private fun newActivity(): Activity =
    Robolectric.buildActivity(Activity::class.java).setup().get()

  private object NoOpListener : BillingHelper.BillingUpdatesListener {
    override fun onBillingClientSetupFinished() = Unit
    override fun onPurchasesUpdated(purchases: List<Purchase>) = Unit
    override fun onPurchaseAcknowledged(purchase: Purchase) = Unit
    override fun onPurchaseError(error: String) = Unit
  }
}
