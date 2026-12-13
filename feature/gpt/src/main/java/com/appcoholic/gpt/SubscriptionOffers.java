package com.appcoholic.gpt;

import androidx.annotation.Nullable;

import com.android.billingclient.api.ProductDetails;

import java.util.List;

/**
 * Reads the paywall's terms from the offers Play returns instead of hardcoding them. Play only
 * lists offers the user is eligible for, so a free trial shows up here only for users who may
 * still get one.
 */
final class SubscriptionOffers {

  private SubscriptionOffers() {
  }

  /** The offer to buy: the free trial when Play offers one, otherwise the base plan. */
  @Nullable
  static ProductDetails.SubscriptionOfferDetails chooseOffer(ProductDetails productDetails) {
    List<ProductDetails.SubscriptionOfferDetails> offers = productDetails.getSubscriptionOfferDetails();
    if (offers == null || offers.isEmpty()) {
      return null;
    }
    ProductDetails.SubscriptionOfferDetails basePlan = null;
    for (ProductDetails.SubscriptionOfferDetails offer : offers) {
      if (freeTrialPeriod(offer) != null) {
        return offer;
      }
      if (offer.getOfferId() == null && basePlan == null) {
        basePlan = offer;
      }
    }
    return basePlan != null ? basePlan : offers.get(0);
  }

  /** The ISO-8601 period of the offer's free phase (e.g. "P1W"), or null without one. */
  @Nullable
  static String freeTrialPeriod(ProductDetails.SubscriptionOfferDetails offer) {
    for (ProductDetails.PricingPhase phase : offer.getPricingPhases().getPricingPhaseList()) {
      if (phase.getPriceAmountMicros() == 0L) {
        return phase.getBillingPeriod();
      }
    }
    return null;
  }

  /**
   * The regular (renewing) price of the offer chooseOffer() buys, or null if Play gave none. Taken
   * from the same offer, so the paywall can't quote one plan and sell another.
   */
  @Nullable
  static ProductDetails.PricingPhase renewalPricingPhase(@Nullable ProductDetails productDetails) {
    if (productDetails == null) {
      return null;
    }
    ProductDetails.SubscriptionOfferDetails offer = chooseOffer(productDetails);
    return offer != null ? renewalPhase(offer) : null;
  }

  /** The renewing (infinitely recurring) phase of the given offer, or null if it has none. */
  @Nullable
  static ProductDetails.PricingPhase renewalPhase(ProductDetails.SubscriptionOfferDetails offer) {
    for (ProductDetails.PricingPhase phase : offer.getPricingPhases().getPricingPhaseList()) {
      if (phase.getRecurrenceMode() == ProductDetails.RecurrenceMode.INFINITE_RECURRING) {
        return phase;
      }
    }
    return null;
  }

  /** What buying the offer charges right away: its first phase (0 with a free trial). */
  static long firstChargeMicros(ProductDetails.SubscriptionOfferDetails offer) {
    List<ProductDetails.PricingPhase> phases = offer.getPricingPhases().getPricingPhaseList();
    return phases.isEmpty() ? 0L : phases.get(0).getPriceAmountMicros();
  }

  static boolean isFreeWeek(@Nullable String period) {
    return "P1W".equals(period) || "P7D".equals(period);
  }

  static int yearlySavingsPercent(@Nullable ProductDetails.PricingPhase monthly,
      @Nullable ProductDetails.PricingPhase yearly) {
    if (monthly == null || yearly == null) {
      return 0;
    }
    return yearlySavingsPercent(monthly.getPriceAmountMicros(), monthly.getPriceCurrencyCode(),
        yearly.getPriceAmountMicros(), yearly.getPriceCurrencyCode());
  }

  /** How much cheaper a year of the yearly plan is than twelve months, in whole percent. */
  static int yearlySavingsPercent(long monthlyMicros, String monthlyCurrency, long yearlyMicros,
      String yearlyCurrency) {
    if (monthlyMicros <= 0 || yearlyMicros <= 0 || monthlyCurrency == null
        || !monthlyCurrency.equals(yearlyCurrency)) {
      return 0;
    }
    double twelveMonths = monthlyMicros * 12.0;
    long percent = Math.round((1.0 - yearlyMicros / twelveMonths) * 100.0);
    return (int) Math.max(0, percent);
  }
}
