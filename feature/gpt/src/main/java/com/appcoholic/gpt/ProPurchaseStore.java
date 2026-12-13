package com.appcoholic.gpt;

import android.content.Context;
import android.content.SharedPreferences;

import androidx.annotation.Nullable;

import com.android.billingclient.api.Purchase;

import java.util.List;

/**
 * Keeps the purchase token of the active Pro subscription. The QuranGPT backend checks it with
 * Google Play and then lifts the daily cap that applies to free users (the paywall promises Pro
 * users unlimited chats).
 */
final class ProPurchaseStore {
  /**
   * Its own file, left out of cloud backup and device transfer (res/xml/backup.xml,
   * data_extraction.xml in the app): a restored installation gets its token from Play again.
   */
  private static final String PREFS = "pro_purchase";
  private static final String KEY_TOKEN = "proPurchaseToken";

  private ProPurchaseStore() {
  }

  static boolean isProPurchase(Purchase purchase) {
    // pending purchases (e.g. cash payments) don't count until they complete
    return purchase.getPurchaseState() == Purchase.PurchaseState.PURCHASED
        && (purchase.getProducts().contains(SubscriptionDialog.MONTHLY_PRODUCT_ID)
            || purchase.getProducts().contains(SubscriptionDialog.YEARLY_PRODUCT_ID));
  }

  @Nullable
  static Purchase activePro(List<Purchase> purchases) {
    for (Purchase purchase : purchases) {
      if (isProPurchase(purchase)) {
        return purchase;
      }
    }
    return null;
  }

  /** From a complete purchase query: remembers the active Pro purchase, or forgets an old one. */
  static void saveFromQuery(Context context, List<Purchase> purchases) {
    Purchase pro = activePro(purchases);
    SharedPreferences.Editor editor = prefs(context).edit();
    if (pro != null) {
      editor.putString(KEY_TOKEN, pro.getPurchaseToken());
    } else {
      editor.remove(KEY_TOKEN);
    }
    editor.apply();
  }

  /** From a purchase flow: only remembers, because the list is not the user's complete state. */
  static void saveFromUpdate(Context context, List<Purchase> purchases) {
    Purchase pro = activePro(purchases);
    if (pro != null) {
      prefs(context).edit().putString(KEY_TOKEN, pro.getPurchaseToken()).apply();
    }
  }

  @Nullable
  static String token(Context context) {
    return prefs(context).getString(KEY_TOKEN, null);
  }

  private static SharedPreferences prefs(Context context) {
    return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
  }
}
