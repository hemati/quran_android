package com.appcoholic.gpt

import org.robolectric.RuntimeEnvironment
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class MessageQuotaManagerTest {

  private val quota = MessageQuotaManager(RuntimeEnvironment.getApplication(), 2)

  @Test
  fun `checking the quota doesn't use it up`() {
    repeat(5) { assertTrue(quota.hasQuotaLeft()) }
  }

  @Test
  fun `sent messages use up the quota`() {
    quota.consume()
    assertTrue(quota.hasQuotaLeft())
    quota.consume()
    assertFalse(quota.hasQuotaLeft())
  }

  @Test
  fun `a message without an answer is given back`() {
    quota.consume()
    quota.consume()

    quota.refund()

    assertTrue(quota.hasQuotaLeft())
  }

  @Test
  fun `a refund never goes below zero`() {
    quota.refund()
    quota.consume()
    quota.consume()

    assertFalse(quota.hasQuotaLeft())
  }

  @Test
  fun `the reward resets the quota from any screen`() {
    quota.consume()
    quota.consume()

    MessageQuotaManager(RuntimeEnvironment.getApplication(), 0).resetQuota()

    assertTrue(quota.hasQuotaLeft())
  }
}
