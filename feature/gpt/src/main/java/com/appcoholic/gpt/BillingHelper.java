package com.appcoholic.gpt;

import android.app.Activity;
import android.content.Context;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.VisibleForTesting;

import com.android.billingclient.api.AcknowledgePurchaseParams;
import com.android.billingclient.api.BillingClient;
import com.android.billingclient.api.BillingClientStateListener;
import com.android.billingclient.api.BillingFlowParams;
import com.android.billingclient.api.BillingResult;
import com.android.billingclient.api.PendingPurchasesParams;
import com.android.billingclient.api.ProductDetails;
import com.android.billingclient.api.Purchase;
import com.android.billingclient.api.QueryProductDetailsParams;
import com.android.billingclient.api.QueryPurchasesParams;
import com.google.firebase.analytics.FirebaseAnalytics;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

public class BillingHelper {
  private static final String TAG = "BillingHelper";
  private static BillingHelper instance;

  private final Context appContext;
  private BillingClient billingClient;
  /** The activity that registered last (getInstance); only it may end the shared connection. */
  private Activity activity;
  private BillingUpdatesListener billingUpdatesListener;
  private FirebaseAnalytics firebaseAnalytics;
  private final Handler mainHandler = new Handler(Looper.getMainLooper());
  /** Where the running purchase flow was started from (paywall source), for the funnel events. */
  private String purchaseSource = "unknown";
  private String purchaseProductId = "";
  /** The running purchase flow's offer ("trial" or "base") and prices, for purchase_completed. */
  private String purchaseOfferType = "";
  private long purchaseChargedMicros;
  private long purchasePriceMicros;
  private String purchaseCurrency = "";

  private static final long[] ACK_RETRY_DELAYS_MS = {5_000L, 30_000L, 120_000L};
  /**
   * Counts completed purchases. A purchase query started before one completed may answer with the
   * old state (no subscription) after the purchase already unlocked pro; such an answer is
   * dropped and the query repeated, so it can't lock pro again.
   */
  private final AtomicInteger completedPurchases = new AtomicInteger();
  /**
   * Purchase tokens with an acknowledgement (or its retries) under way: the paywall and the reader
   * both acknowledge after a purchase, which ran two calls and two retry chains for one token.
   */
  private final Set<String> acknowledging = Collections.synchronizedSet(new HashSet<>());


  public interface BillingUpdatesListener {
    void onBillingClientSetupFinished();
    /** New or changed purchases from a purchase flow; not the user's full list. */
    void onPurchasesUpdated(List<Purchase> purchases);
    void onPurchaseAcknowledged(Purchase purchase);
    void onPurchaseError(String error);

    /**
     * The user's complete list of active subscriptions (queryPurchases). Unlike
     * onPurchasesUpdated, an empty list here means the user has no subscription (any more).
     */
    default void onPurchasesQueried(List<Purchase> purchases) {
      onPurchasesUpdated(purchases);
    }
  }

  public interface ProductDetailsResponseListener {
    void onProductDetailsResponse(List<ProductDetails> productDetailsList);
  }

  public BillingHelper(Activity activity, BillingUpdatesListener listener) {
    this.appContext = activity.getApplicationContext();
    this.activity = activity;
    this.billingUpdatesListener = listener;
    setupBillingClient();
    firebaseAnalytics = FirebaseAnalytics.getInstance(activity);
  }


  public static synchronized BillingHelper getInstance(Activity activity, BillingUpdatesListener listener) {
    if (instance == null) {
      instance = new BillingHelper(activity, listener);
    } else {
      instance.updateActivity(activity);
      instance.billingUpdatesListener = listener;
    }
    instance.startConnection();
    return instance;
  }

  private void updateActivity(Activity activity) {
    this.activity = activity;
  }

  @VisibleForTesting
  static synchronized void resetInstanceForTest() {
    if (instance != null && instance.billingClient != null) {
      instance.billingClient.endConnection();
    }
    instance = null;
  }

  @VisibleForTesting
  boolean hasBillingClient() {
    return billingClient != null;
  }

  private void setupBillingClient() {
    // the application context, so the singleton's client doesn't hold on to an old activity
    billingClient = BillingClient.newBuilder(appContext)
        .setListener(this::handlePurchaseUpdate)
        .enablePendingPurchases(
            PendingPurchasesParams.newBuilder().enableOneTimeProducts().build())
        .enableAutoServiceReconnection()
        .build();
  }

  /** Billing callbacks can arrive on a background thread, and the listeners update the UI. */
  private void notifyListener(Consumer<BillingUpdatesListener> call) {
    mainHandler.post(() -> {
      if (billingUpdatesListener != null) {
        call.accept(billingUpdatesListener);
      }
    });
  }

  /** The connection may have been ended (endConnection); a closed client can't be reused. */
  private BillingClient client() {
    if (billingClient == null) {
      setupBillingClient();
    }
    return billingClient;
  }

  private void startConnection() {
    BillingClient client = client();
    if (client.getConnectionState() == BillingClient.ConnectionState.CONNECTING) {
      // a second startConnection() while connecting fails with DEVELOPER_ERROR ("already in the
      // process of connecting"), which logged billing_setup_failed and showed a purchase error;
      // the pending connection posts onBillingClientSetupFinished to the current listener
      return;
    }
    if (client.isReady()) {
      // a listener registered after the connection was set up never gets onBillingSetupFinished;
      // post so callers that are still being constructed (getInstance) are fully initialized
      notifyListener(BillingUpdatesListener::onBillingClientSetupFinished);
    } else {
      client.startConnection(billingClientStateListener);
    }
  }

  private final BillingClientStateListener billingClientStateListener = new BillingClientStateListener() {
    @Override
    public void onBillingServiceDisconnected() {
      // the client reconnects on the next request (enableAutoServiceReconnection)
      Log.e(TAG, "Billing service disconnected");
    }

    @Override
    public void onBillingSetupFinished(@NonNull BillingResult billingResult) {
      if (billingResult.getResponseCode() == BillingClient.BillingResponseCode.OK) {
        Log.d(TAG, "Billing client setup finished");
        firebaseAnalytics.logEvent("billing_setup_finished", null);
        notifyListener(BillingUpdatesListener::onBillingClientSetupFinished);
      } else {
        String errorMsg = "Billing setup failed: " + billingResult.getDebugMessage();
        Log.e(TAG, errorMsg);
        firebaseAnalytics.logEvent("billing_setup_failed", null);
        notifyListener(l -> l.onPurchaseError(errorMsg));
      }
    }
  };

  private void handlePurchaseUpdate(BillingResult billingResult, List<Purchase> purchases) {
    int code = billingResult.getResponseCode();
    if (code == BillingClient.BillingResponseCode.OK && purchases != null) {
      Log.d(TAG, "Purchases updated");
      if (containsPurchased(purchases)) {
        completedPurchases.incrementAndGet();
      }
      ProPurchaseStore.saveFromUpdate(appContext, purchases);
      boolean completed = false;
      for (Purchase purchase : purchases) {
        if (purchase.getPurchaseState() == Purchase.PurchaseState.PURCHASED) {
          firebaseAnalytics.logEvent("purchase_completed", purchaseCompletedParams(productIdOf(purchase)));
          // e.g. an older pending purchase of the other plan completing during this flow
          completed |= productIdOf(purchase).equals(purchaseProductId);
        } else {
          logPurchaseEvent("purchase_pending", productIdOf(purchase), null);
        }
      }
      // a pending purchase keeps the flow's offer and price for when it completes
      if (completed) clearFlowAttribution();
      notifyListener(l -> l.onPurchasesUpdated(purchases));
    } else if (code == BillingClient.BillingResponseCode.USER_CANCELED) {
      Log.d(TAG, "Purchase canceled by user");
      logPurchaseEvent("purchase_cancelled", purchaseProductId, null);
      clearFlowAttribution();
      // not an error: the user closed the Play sheet, the paywall stays open
    } else if (code == BillingClient.BillingResponseCode.ITEM_ALREADY_OWNED) {
      // the subscription exists already (e.g. bought on another device): restore it
      logPurchaseEvent("purchase_failed", purchaseProductId, "already_owned");
      clearFlowAttribution();
      queryPurchases();
    } else {
      String errorMsg = "Purchase failed: " + billingResult.getDebugMessage();
      Log.e(TAG, errorMsg);
      logPurchaseEvent("purchase_failed", purchaseProductId, "code_" + code);
      clearFlowAttribution();
      notifyListener(l -> l.onPurchaseError(errorMsg));
    }
  }

  private static boolean containsPurchased(List<Purchase> purchases) {
    for (Purchase purchase : purchases) {
      if (purchase.getPurchaseState() == Purchase.PurchaseState.PURCHASED) {
        return true;
      }
    }
    return false;
  }

  private static String productIdOf(Purchase purchase) {
    List<String> products = purchase.getProducts();
    return products.isEmpty() ? "" : products.get(0);
  }

  /**
   * The completed purchase with paywall source, SKU, offer and price. Offer, `trial` and prices
   * are the terms of the offer the paywall launched: `value`/`currency` what it charges now (0 with
   * a free trial), `price` the renewing price. Play reports neither in the purchase, so if it sold
   * different terms (rare: trial eligibility changed in between), these are the offered ones. A
   * purchase completing outside a flow (e.g. bought on another device) has them empty.
   */
  @VisibleForTesting
  Bundle purchaseCompletedParams(String productId) {
    boolean fromThisFlow = productId != null && productId.equals(purchaseProductId);
    Bundle params = new Bundle();
    params.putString("source", purchaseSource);
    params.putString("product_id", productId != null ? productId : "");
    fromThisFlow = fromThisFlow && !purchaseOfferType.isEmpty();
    params.putString("offer", fromThisFlow ? purchaseOfferType : "");
    params.putString("trial", fromThisFlow ? ("trial".equals(purchaseOfferType) ? "yes" : "no") : "");
    if (fromThisFlow && !purchaseCurrency.isEmpty()) {
      params.putDouble(FirebaseAnalytics.Param.VALUE, purchaseChargedMicros / 1_000_000.0);
      params.putString(FirebaseAnalytics.Param.CURRENCY, purchaseCurrency);
      params.putDouble(FirebaseAnalytics.Param.PRICE, purchasePriceMicros / 1_000_000.0);
    }
    return params;
  }

  /**
   * Forgets the ended flow's offer and prices, so a later purchase update from outside a flow
   * (e.g. bought on another device) isn't reported with them. Source and SKU stay for the
   * funnel events, as before.
   */
  private void clearFlowAttribution() {
    purchaseOfferType = "";
    purchaseChargedMicros = 0L;
    purchasePriceMicros = 0L;
    purchaseCurrency = "";
  }

  private void logPurchaseEvent(String event, String productId, String reason) {
    Bundle params = new Bundle();
    params.putString("source", purchaseSource);
    params.putString("product_id", productId != null ? productId : "");
    if (reason != null) {
      params.putString("reason", reason);
    }
    firebaseAnalytics.logEvent(event, params);
  }

  /** Called by the paywall when it starts a purchase or fails before the Play sheet opens. */
  public void logPurchaseFailure(String source, String productId, String reason) {
    purchaseSource = source;
    purchaseProductId = productId;
    logPurchaseEvent("purchase_failed", productId, reason);
  }

  public void queryPurchases() {
    final int purchasesAtStart = completedPurchases.get();
    client().queryPurchasesAsync(
        QueryPurchasesParams.newBuilder()
            .setProductType(BillingClient.ProductType.SUBS)
            .build(),
        (billingResult, purchases) -> {
          if (billingResult.getResponseCode() == BillingClient.BillingResponseCode.OK) {
            if (purchasesAtStart != completedPurchases.get()) {
              // out of date: a purchase completed while this query ran. Even with a subscription
              // in it, it may hold the old plan's token in place of the one just bought.
              queryPurchases();
              return;
            }
            ProPurchaseStore.saveFromQuery(appContext, purchases);
            notifyListener(l -> l.onPurchasesQueried(purchases));
          } else {
            Log.e(TAG, "Error querying purchases: " + billingResult.getDebugMessage());
          }
        }
    );
  }

  public void queryProductDetails(List<String> productIds, ProductDetailsResponseListener listener) {
    List<QueryProductDetailsParams.Product> products = new ArrayList<>();
    for (String productId : productIds) {
      products.add(QueryProductDetailsParams.Product.newBuilder()
          .setProductId(productId)
          .setProductType(BillingClient.ProductType.SUBS)
          .build());
    }

    QueryProductDetailsParams params = QueryProductDetailsParams.newBuilder()
        .setProductList(products)
        .build();

    client().queryProductDetailsAsync(params, (billingResult, result) -> {
      if (billingResult.getResponseCode() == BillingClient.BillingResponseCode.OK) {
        if (!result.getUnfetchedProductList().isEmpty()) {
          Log.e(TAG, "Unfetched products: " + result.getUnfetchedProductList().size());
        }
        if (listener != null) {
          // listeners update the UI
          mainHandler.post(() -> listener.onProductDetailsResponse(result.getProductDetailsList()));
        }
      } else {
        Log.e(TAG, "Error querying product details: " + billingResult.getDebugMessage());
        // an empty answer, so a waiting buy button can tell the user instead of doing nothing
        if (listener != null) {
          mainHandler.post(() -> listener.onProductDetailsResponse(new ArrayList<>()));
        }
      }
    });
  }

  /** Remembers the flow's source, SKU, offer and prices for the purchase events. */
  @VisibleForTesting
  void rememberFlow(ProductDetails productDetails, ProductDetails.SubscriptionOfferDetails offer,
      String source) {
    purchaseSource = source;
    purchaseProductId = productDetails.getProductId();
    purchaseOfferType = SubscriptionOffers.freeTrialPeriod(offer) != null ? "trial" : "base";
    ProductDetails.PricingPhase renewal = SubscriptionOffers.renewalPhase(offer);
    purchasePriceMicros = renewal != null ? renewal.getPriceAmountMicros() : 0L;
    purchaseCurrency = renewal != null ? renewal.getPriceCurrencyCode() : "";
    purchaseChargedMicros = SubscriptionOffers.firstChargeMicros(offer);
  }

  public void launchBillingFlow(ProductDetails productDetails,
      ProductDetails.SubscriptionOfferDetails offer, String source) {
    rememberFlow(productDetails, offer, source);
    String offerType = purchaseOfferType;
    if (activity == null || activity.isFinishing()) {
      logPurchaseEvent("purchase_failed", purchaseProductId, "no_activity");
      clearFlowAttribution();
      notifyListener(l -> l.onPurchaseError("Purchase could not be started"));
      return;
    }
    Bundle params = new Bundle();
    params.putString("source", source);
    params.putString("product_id", purchaseProductId);
    params.putString("offer", offerType);
    params.putString("trial", "trial".equals(offerType) ? "yes" : "no");
    firebaseAnalytics.logEvent("purchase_started", params);

    List<BillingFlowParams.ProductDetailsParams> productDetailsParamsList = new ArrayList<>();
    productDetailsParamsList.add(
        BillingFlowParams.ProductDetailsParams.newBuilder()
            .setProductDetails(productDetails)
            .setOfferToken(offer.getOfferToken())
            .build()
    );

    BillingFlowParams billingFlowParams = BillingFlowParams.newBuilder()
        .setProductDetailsParamsList(productDetailsParamsList)
        .build();

    BillingResult result = client().launchBillingFlow(this.activity, billingFlowParams);
    if (result.getResponseCode() != BillingClient.BillingResponseCode.OK) {
      Log.e(TAG, "Error launching billing flow: " + result.getDebugMessage());
      logPurchaseEvent("purchase_failed", purchaseProductId, "launch_" + result.getResponseCode());
      clearFlowAttribution();
      notifyListener(l -> l.onPurchaseError(result.getDebugMessage()));
    }
  }

  public void acknowledgePurchase(Purchase purchase) {
    if (purchase.getPurchaseState() != Purchase.PurchaseState.PURCHASED || purchase.isAcknowledged()
        || !acknowledging.add(purchase.getPurchaseToken())) {
      return;
    }
    acknowledgePurchase(purchase, 0);
  }

  /**
   * Play refunds a subscription that isn't acknowledged within 3 days, so a failed
   * acknowledgement is retried a few times instead of waiting for the next app start.
   */
  private void acknowledgePurchase(Purchase purchase, int attempt) {
    AcknowledgePurchaseParams acknowledgePurchaseParams =
        AcknowledgePurchaseParams.newBuilder()
            .setPurchaseToken(purchase.getPurchaseToken())
            .build();

    client().acknowledgePurchase(acknowledgePurchaseParams, billingResult -> {
      if (billingResult.getResponseCode() == BillingClient.BillingResponseCode.OK) {
        acknowledging.remove(purchase.getPurchaseToken());
        notifyListener(l -> l.onPurchaseAcknowledged(purchase));
      } else {
        Log.e(TAG, "Failed to acknowledge purchase: " + billingResult.getDebugMessage());
        Bundle params = new Bundle();
        params.putString("product_id", productIdOf(purchase));
        params.putLong("code", billingResult.getResponseCode());
        params.putLong("attempt", attempt + 1);
        firebaseAnalytics.logEvent("purchase_ack_failed", params);
        if (attempt < ACK_RETRY_DELAYS_MS.length) {
          mainHandler.postDelayed(() -> acknowledgePurchase(purchase, attempt + 1),
              ACK_RETRY_DELAYS_MS[attempt]);
        } else {
          // the next purchase query (next start or resume) tries again
          acknowledging.remove(purchase.getPurchaseToken());
        }
      }
    });
  }


  /**
   * Ends the shared connection when [owner] is still the activity that registered last. A
   * recreated or newer activity registers before the old one is destroyed, and ending the client
   * from the old one left the new one with a null client (NPE in queryPurchases).
   */
  public void endConnection(Activity owner) {
    if (owner != activity) {
      return;
    }
    activity = null;
    billingUpdatesListener = null;
    if (billingClient != null) {
      billingClient.endConnection();
      billingClient = null;
    }
  }
}
