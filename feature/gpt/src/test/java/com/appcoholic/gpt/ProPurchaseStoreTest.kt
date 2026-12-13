package com.appcoholic.gpt

import com.appcoholic.gpt.TestBilling.purchase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ProPurchaseStoreTest {

  private val context = RuntimeEnvironment.getApplication()

  @Test
  fun `the purchase query keeps the active Pro token and forgets it once the subscription is gone`() {
    ProPurchaseStore.saveFromQuery(context, listOf(purchase("qurangpt_subscription_yearly", "tok-1")))
    assertEquals("tok-1", ProPurchaseStore.token(context))

    ProPurchaseStore.saveFromQuery(context, emptyList())
    assertNull(ProPurchaseStore.token(context))
  }

  @Test
  fun `a purchase flow result only adds a token, it never removes one`() {
    ProPurchaseStore.saveFromQuery(context, listOf(purchase("qurangpt_subscription", "tok-1")))

    ProPurchaseStore.saveFromUpdate(context, emptyList())
    assertEquals("tok-1", ProPurchaseStore.token(context))

    ProPurchaseStore.saveFromUpdate(context, listOf(purchase("qurangpt_subscription", "tok-2")))
    assertEquals("tok-2", ProPurchaseStore.token(context))
  }

  @Test
  fun `pending purchases and other products are no Pro token`() {
    ProPurchaseStore.saveFromQuery(context, listOf(
      purchase("qurangpt_subscription", "pending", pending = true),
      purchase("some_other_product", "other"),
    ))

    assertNull(ProPurchaseStore.token(context))
  }
}
