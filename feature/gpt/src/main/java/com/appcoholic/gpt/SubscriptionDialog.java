package com.appcoholic.gpt;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.LayoutInflater;
import android.view.View;
import android.view.Window;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.widget.AppCompatButton;
import android.content.Context;

import com.android.billingclient.api.ProductDetails;
import com.android.billingclient.api.Purchase;
import com.google.android.gms.ads.AdError;
import com.google.android.gms.ads.AdRequest;
import com.google.android.gms.ads.FullScreenContentCallback;
import com.google.android.gms.ads.LoadAdError;
import com.google.android.gms.ads.rewarded.RewardedAd;
import com.google.android.gms.ads.rewarded.RewardedAdLoadCallback;
import com.google.firebase.analytics.FirebaseAnalytics;

// UMP imports
import com.google.android.ump.ConsentInformation;
import com.google.android.ump.ConsentRequestParameters;
import com.google.android.ump.UserMessagingPlatform;

import com.google.firebase.remoteconfig.FirebaseRemoteConfig;

import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;


public class SubscriptionDialog extends Dialog implements BillingHelper.BillingUpdatesListener{

  /** Paywall sources for the funnel events (parameter `source`). */
  public static final String SOURCE_CHAT_QUOTA = "chat_quota";
  public static final String SOURCE_ONBOARDING = "onboarding";
  public static final String SOURCE_MENU_HOME = "menu_home";
  public static final String SOURCE_MENU_READER = "menu_reader";

  static final String MONTHLY_PRODUCT_ID = "qurangpt_subscription";
  static final String YEARLY_PRODUCT_ID = "qurangpt_subscription_yearly";

  private SubscriptionPlan selectedPlan = SubscriptionPlan.YEARLY;
  private boolean isGPTPro;
  /** The pro state last reported to the listener; null until the first purchase query. */
  @Nullable private Boolean reportedPro;

  private enum SubscriptionPlan {
    MONTHLY, YEARLY
  }

  private final Activity hostActivity;
  private final String source;
  private final Map<String, ProductDetails> productDetailsById = new HashMap<>();

  private BillingHelper billingHelper;

  private FirebaseAnalytics firebaseAnalytics;

  private OnSubscriptionStatusChangedListener subscriptionStatusChangedListener;

  /**
   * The rewarded video is loaded when the paywall opens, so a tap shows it at once (it used to be
   * requested only on the tap, with a spinner). Without a video after REWARDED_WAIT_MS, or when
   * none can be loaded or shown, the user gets the questions anyway instead of an error.
   */
  private static final long REWARDED_WAIT_MS = 5_000L;
  /** Rewarded ads expire after an hour; an older one is loaded again. */
  private static final long REWARDED_MAX_AGE_MS = 50 * 60 * 1000L;

  private final Handler handler = new Handler(Looper.getMainLooper());
  private final Runnable rewardedWaitOver = () -> grantReward("timeout");

  private RewardedAd rewardedAd;
  private long rewardedLoadedAt;
  private boolean rewardedLoading;
  /** The user tapped the button and waits for the video. */
  private boolean waitingForRewarded;
  private String rewardedAdUnitId;

  private AppCompatButton upgradeButton;
  private AppCompatButton watchAdButton;
  private ProgressBar watchAdProgress;

  public interface OnSubscriptionStatusChangedListener {
    void onSubscriptionStatusChanged(boolean subscribed);
  }

  public void setOnSubscriptionStatusChangedListener(OnSubscriptionStatusChangedListener listener) {
    this.subscriptionStatusChangedListener = listener;
  }

  public SubscriptionDialog(@NonNull Activity activity) {
    this(activity, "unknown");
  }

  public SubscriptionDialog(@NonNull Activity activity, @NonNull String source) {
    super(activity);
    this.hostActivity = activity;
    this.source = source;

    requestWindowFeature(Window.FEATURE_NO_TITLE);
    rewardedAdUnitId = activity.getString(R.string.admob_rewarded_id);
    firebaseAnalytics = FirebaseAnalytics.getInstance(activity);

    if (getWindow() != null) {
      getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
      getWindow().setLayout(
          android.view.ViewGroup.LayoutParams.MATCH_PARENT,
          android.view.ViewGroup.LayoutParams.MATCH_PARENT
      );
      getWindow().getAttributes().windowAnimations = R.style.DialogAnimation;
    }

    setCancelable(false);
    billingHelper = BillingHelper.getInstance(activity, this);
    billingHelper.queryPurchases();
  }


  @Override
  protected void onCreate(Bundle savedInstanceState) {
    super.onCreate(savedInstanceState);
    View view = LayoutInflater.from(getContext()).inflate(R.layout.subscription_overlay, null);
    setContentView(view);

    setupViews();
  }

  @Override
  protected void onStart() {
    super.onStart();
  }

  private void setupViews() {
    final LinearLayout monthlyPlanLayout = findViewById(R.id.monthly_plan_card);
    final LinearLayout yearlyPlanLayout = findViewById(R.id.yearly_plan_card);

    upgradeButton = findViewById(R.id.upgrade_button);
    watchAdButton = findViewById(R.id.watch_ad_button);
    watchAdProgress = findViewById(R.id.watch_ad_progress);
    TextView closeOverlay = findViewById(R.id.close_overlay);
    // Set dynamic text with max_messages_per_day from RC
    long maxMessages = FirebaseRemoteConfig.getInstance().getLong("max_messages_per_day");
    if (maxMessages <= 0) maxMessages = 7;
    String rewardedText = getContext().getString(R.string.watch_ad_get_questions, (int) maxMessages);
    watchAdButton.setText(rewardedText);

    // "Daily limit reached" is only true when the chat limit opened the paywall
    if (!SOURCE_CHAT_QUOTA.equals(source)) {
      TextView title = findViewById(R.id.overlay_title);
      title.setText(R.string.qurangpt_pro);
    }
    // pro also removes all ads; the benefit list didn't say so
    TextView description = findViewById(R.id.overlay_description);
    description.setText(getContext().getString(R.string.premium_features_description).trim()
        + "\n • " + getContext().getString(R.string.pro_benefit_no_ads) + ".");

    highlightSelectedPlan(yearlyPlanLayout, monthlyPlanLayout);

    monthlyPlanLayout.setOnClickListener(view -> {
      selectedPlan = SubscriptionPlan.MONTHLY;
      highlightSelectedPlan(monthlyPlanLayout, yearlyPlanLayout);
      updateOfferUI();
    });

    yearlyPlanLayout.setOnClickListener(view -> {
      selectedPlan = SubscriptionPlan.YEARLY;
      highlightSelectedPlan(yearlyPlanLayout, monthlyPlanLayout);
      updateOfferUI();
    });

    upgradeButton.setOnClickListener(view -> initiateSubscriptionPurchase(selectedProductId()));

    closeOverlay.setOnClickListener(view -> {
      logEvent("paywall_dismissed", null);
      dismiss();
    });

    updateRewardedVisibility();

    watchAdButton.setOnClickListener(v -> onWatchAdTapped());

    updateOfferUI();
  }

  /**
   * Hides the rewarded section and or-divider once the rewards are used up for today, and on
   * paywalls opened from a menu: there the user came for Pro, not for more chat questions.
   */
  private void updateRewardedVisibility() {
    if (offersReward()) return;
    View rewardedSection = findViewById(R.id.rewarded_section);
    if (rewardedSection != null) rewardedSection.setVisibility(View.GONE);
    View orDivider = findViewById(R.id.or_divider);
    if (orDivider != null) orDivider.setVisibility(View.GONE);
  }

  private boolean offersReward() {
    return (SOURCE_CHAT_QUOTA.equals(source) || SOURCE_ONBOARDING.equals(source))
        && !hasReachedDailyRewardedLimit();
  }

  private String selectedProductId() {
    return selectedPlan == SubscriptionPlan.MONTHLY ? MONTHLY_PRODUCT_ID : YEARLY_PRODUCT_ID;
  }

  private void highlightSelectedPlan(LinearLayout selectedLayout, LinearLayout unselectedLayout) {
    selectedLayout.setBackgroundResource(R.drawable.selected_plan_background);
    unselectedLayout.setBackgroundResource(R.drawable.unselected_plan_background);
  }

  private void logEvent(String name, @Nullable Bundle extra) {
    Bundle params = extra != null ? extra : new Bundle();
    params.putString("source", source);
    firebaseAnalytics.logEvent(name, params);
  }

  private void onWatchAdTapped() {
    logEvent("rewarded_requested", null);
    watchAdButton.setEnabled(false);
    watchAdButton.setVisibility(View.GONE);
    if (watchAdProgress != null) {
      watchAdProgress.setVisibility(View.VISIBLE);
    }
    if (hasFreshRewardedAd()) {
      showRewardedAd();
      return;
    }
    waitingForRewarded = true;
    handler.removeCallbacks(rewardedWaitOver);
    handler.postDelayed(rewardedWaitOver, REWARDED_WAIT_MS);
    if (!rewardedLoading) {
      // the tap may also bring up the consent form, if the user never answered it
      requestConsentThenLoadRewarded();
    }
  }

  private boolean hasFreshRewardedAd() {
    return rewardedAd != null
        && SystemClock.elapsedRealtime() - rewardedLoadedAt < REWARDED_MAX_AGE_MS;
  }

  /** Loads the video in the background when the paywall opens; never asks for consent itself. */
  private void preloadRewarded() {
    if (!offersReward() || hasFreshRewardedAd() || rewardedLoading || !canRequestAds()) {
      return;
    }
    loadRewardedAd();
  }

  private void requestConsentThenLoadRewarded() {
    if (hostActivity.isFinishing()) {
      grantReward("no_activity");
      return;
    }
    ConsentRequestParameters params = new ConsentRequestParameters.Builder()
        .setTagForUnderAgeOfConsent(false)
        .build();
    ConsentInformation consentInformation = UserMessagingPlatform.getConsentInformation(hostActivity);
    consentInformation.requestConsentInfoUpdate(
        hostActivity,
        params,
        // the user may have got the questions (timeout) or left meanwhile: then no consent form
        // over the chat and no ad for a closed paywall. A form error doesn't block: canRequestAds()
        // decides in loadRewardedAd().
        () -> {
          if (!waitingForRewarded) return;
          if (consentInformation.getConsentStatus() != ConsentInformation.ConsentStatus.REQUIRED) {
            loadRewardedAd();
            return;
          }
          // the 5 s keep running while the form loads; reading it is not waiting for an ad, so they
          // pause while it is shown and start again after it
          UserMessagingPlatform.loadConsentForm(hostActivity,
              form -> {
                if (!waitingForRewarded) return;
                handler.removeCallbacks(rewardedWaitOver);
                form.show(hostActivity, formError -> {
                  if (!waitingForRewarded) return;
                  handler.postDelayed(rewardedWaitOver, REWARDED_WAIT_MS);
                  loadRewardedAd();
                });
              },
              loadError -> {
                if (waitingForRewarded) loadRewardedAd();
              });
        },
        requestError -> {
          Log.w("UMP", "Consent request failed: " + requestError.getMessage());
          if (waitingForRewarded) loadRewardedAd();
        });
  }

  private boolean canRequestAds() {
    return UserMessagingPlatform.getConsentInformation(hostActivity).canRequestAds();
  }

  private void logRewardedFailure(String stage, int code) {
    Bundle params = new Bundle();
    params.putString("stage", stage);
    params.putLong("code", code);
    logEvent("rewarded_failed", params);
  }

  private void loadRewardedAd() {
    if (!canRequestAds()) {
      Log.w("SubscriptionDialog", "Skipping rewarded ad request: UMP consent not available yet.");
      logRewardedFailure("no_consent", 0);
      if (waitingForRewarded) grantReward("no_consent");
      return;
    }
    if (rewardedLoading) {
      return;
    }
    rewardedLoading = true;
    RewardedAd.load(hostActivity, rewardedAdUnitId, new AdRequest.Builder().build(),
        new RewardedAdLoadCallback() {
          @Override
          public void onAdFailedToLoad(@NonNull LoadAdError loadAdError) {
            rewardedLoading = false;
            rewardedAd = null;
            logRewardedFailure("load", loadAdError.getCode());
            Log.e("SubscriptionDialog", "Rewarded ad failed to load: " + loadAdError.getMessage());
            if (waitingForRewarded) grantReward("load_failed");
          }

          @Override
          public void onAdLoaded(@NonNull RewardedAd ad) {
            rewardedLoading = false;
            rewardedAd = ad;
            rewardedLoadedAt = SystemClock.elapsedRealtime();
            if (waitingForRewarded && isShowing()) {
              showRewardedAd();
            }
          }
        });
  }

  private void showRewardedAd() {
    waitingForRewarded = false;
    handler.removeCallbacks(rewardedWaitOver);
    RewardedAd ad = rewardedAd;
    // one ad shows once: the next paywall loads a new one
    rewardedAd = null;
    if (ad == null || hostActivity.isFinishing()) {
      grantReward("not_ready");
      return;
    }
    ad.setFullScreenContentCallback(new FullScreenContentCallback() {
      @Override
      public void onAdFailedToShowFullScreenContent(@NonNull AdError adError) {
        logRewardedFailure("show", adError.getCode());
        Log.e("SubscriptionDialog", "Rewarded ad failed to show: " + adError.getMessage());
        grantReward("show_failed");
      }

      @Override
      public void onAdDismissedFullScreenContent() {
        // closed before the reward: the paywall stays as it was
        resetWatchAdUi();
      }
    });
    ad.show(hostActivity, rewardItem -> grantReward(null));
  }

  /**
   * Resets the chat quota. fallbackReason is null when the video was watched; otherwise the user
   * gets the questions without one (no video in time, none available, consent missing), which
   * still counts towards the daily rewarded limit.
   */
  private void grantReward(@Nullable String fallbackReason) {
    waitingForRewarded = false;
    handler.removeCallbacks(rewardedWaitOver);
    if (fallbackReason != null && !isShowing()) {
      return; // the paywall was closed while waiting: nothing was promised any more
    }
    // the quota lives in the default preferences, so the reward works from every paywall
    new MessageQuotaManager(hostActivity, 0).resetQuota();
    markAdWatchedToday();
    if (fallbackReason == null) {
      logEvent("rewarded_earned", null);
    } else {
      Bundle params = new Bundle();
      params.putString("reason", fallbackReason);
      logEvent("rewarded_fallback", params);
    }
    resetWatchAdUi();
    if (isShowing()) dismiss();
    Toast.makeText(hostActivity, "Limit reset! You can now send more messages.", Toast.LENGTH_SHORT).show();
  }

  private void resetWatchAdUi() {
    if (watchAdProgress != null) {
      watchAdProgress.setVisibility(View.GONE);
    }
    if (watchAdButton != null) {
      watchAdButton.setEnabled(true);
      watchAdButton.setVisibility(View.VISIBLE);
    }
  }

  private static final int MAX_REWARDED_PER_DAY = 3;

  private boolean hasReachedDailyRewardedLimit() {
    android.content.SharedPreferences prefs = getContext().getSharedPreferences("rewarded_ad", Context.MODE_PRIVATE);
    String lastDate = prefs.getString("last_rewarded_date", "");
    String today = new SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(new Date());
    if (!today.equals(lastDate)) return false;
    int count = prefs.getInt("rewarded_count_today", 0);
    return count >= MAX_REWARDED_PER_DAY;
  }

  private void markAdWatchedToday() {
    android.content.SharedPreferences prefs = getContext().getSharedPreferences("rewarded_ad", Context.MODE_PRIVATE);
    String today = new SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(new Date());
    String lastDate = prefs.getString("last_rewarded_date", "");
    int count = today.equals(lastDate) ? prefs.getInt("rewarded_count_today", 0) : 0;
    prefs.edit()
        .putString("last_rewarded_date", today)
        .putInt("rewarded_count_today", count + 1)
        .apply();
  }

  @Override
  public void onBillingClientSetupFinished() {
    List<String> productIds = Arrays.asList(MONTHLY_PRODUCT_ID, YEARLY_PRODUCT_ID);
    billingHelper.queryProductDetails(productIds, productDetailsList -> {
      for (ProductDetails productDetails : productDetailsList) {
        productDetailsById.put(productDetails.getProductId(), productDetails);
      }
      updateOfferUI();
    });
    billingHelper.queryPurchases();
  }

  private void initiateSubscriptionPurchase(String subscriptionId) {
    ProductDetails cached = productDetailsById.get(subscriptionId);
    if (cached != null) {
      launchPurchase(cached);
      return;
    }
    // the details didn't arrive yet (or failed): ask again, and tell the user if they still fail
    if (upgradeButton != null) upgradeButton.setEnabled(false);
    billingHelper.queryProductDetails(Collections.singletonList(subscriptionId), productDetailsList -> {
      if (upgradeButton != null) upgradeButton.setEnabled(true);
      for (ProductDetails productDetails : productDetailsList) {
        if (productDetails.getProductId().equals(subscriptionId)) {
          productDetailsById.put(subscriptionId, productDetails);
          updateOfferUI();
          // the answer can come late: not after the paywall was closed or another plan chosen
          if (isShowing() && subscriptionId.equals(selectedProductId())) {
            launchPurchase(productDetails);
          }
          return;
        }
      }
      if (!isShowing()) return;
      billingHelper.logPurchaseFailure(source, subscriptionId, "product_unavailable");
      Toast.makeText(getContext(), R.string.subscription_unavailable, Toast.LENGTH_LONG).show();
    });
  }

  private void launchPurchase(ProductDetails productDetails) {
    ProductDetails.SubscriptionOfferDetails offer = SubscriptionOffers.chooseOffer(productDetails);
    if (offer == null) {
      billingHelper.logPurchaseFailure(source, productDetails.getProductId(), "no_offer");
      Toast.makeText(getContext(), R.string.subscription_unavailable, Toast.LENGTH_LONG).show();
      return;
    }
    // something may have registered with billing since show() (e.g. a reader opened under the
    // onboarding paywall): take it back, so the Play sheet opens on this paywall's activity
    billingHelper = BillingHelper.getInstance(hostActivity, this);
    billingHelper.launchBillingFlow(productDetails, offer, source);
  }

  /** Prices, savings badge, buy-button text and trial terms from the offers Play returned. */
  private void updateOfferUI() {
    TextView monthlyPriceTextView = findViewById(R.id.monthly_plan_price);
    TextView yearlyPriceTextView = findViewById(R.id.yearly_plan_price);
    if (monthlyPriceTextView == null || yearlyPriceTextView == null || upgradeButton == null) {
      // prices can arrive before the dialog is shown; setupViews() fills them in
      return;
    }
    ProductDetails monthly = productDetailsById.get(MONTHLY_PRODUCT_ID);
    ProductDetails yearly = productDetailsById.get(YEARLY_PRODUCT_ID);
    // the renewal price of the offer the button buys, so price and purchase can't differ
    ProductDetails.PricingPhase monthlyBase = SubscriptionOffers.renewalPricingPhase(monthly);
    ProductDetails.PricingPhase yearlyBase = SubscriptionOffers.renewalPricingPhase(yearly);
    monthlyPriceTextView.setText(monthlyBase != null ? monthlyBase.getFormattedPrice() : "…");
    yearlyPriceTextView.setText(yearlyBase != null ? yearlyBase.getFormattedPrice() : "…");

    TextView discountBadge = findViewById(R.id.discount_badge);
    int savings = SubscriptionOffers.yearlySavingsPercent(monthlyBase, yearlyBase);
    if (savings >= 5) {
      discountBadge.setText(getContext().getString(R.string.discount_badge_percent, savings));
      discountBadge.setVisibility(View.VISIBLE);
    } else {
      discountBadge.setVisibility(View.GONE);
    }

    // promise the free week only when Play offers it to this user for the selected plan
    ProductDetails selected = productDetailsById.get(selectedProductId());
    ProductDetails.SubscriptionOfferDetails offer =
        selected != null ? SubscriptionOffers.chooseOffer(selected) : null;
    boolean freeWeek = SubscriptionOffers.isFreeWeek(
        offer != null ? SubscriptionOffers.freeTrialPeriod(offer) : null);
    upgradeButton.setText(freeWeek ? R.string.upgrade_now : R.string.subscribe_now);
    View trialConditions = findViewById(R.id.trial_conditions);
    trialConditions.setVisibility(freeWeek ? View.VISIBLE : View.GONE);
  }

  private static boolean isProPurchase(Purchase purchase) {
    return ProPurchaseStore.isProPurchase(purchase);
  }

  private boolean hasActivePro(List<Purchase> purchases) {
    for (Purchase purchase : purchases) {
      if (isProPurchase(purchase)) {
        return true;
      }
    }
    return false;
  }

  private void reportPro(boolean pro) {
    isGPTPro = pro;
    if (reportedPro != null && reportedPro == pro) {
      return;
    }
    reportedPro = pro;
    if (subscriptionStatusChangedListener != null) {
      subscriptionStatusChangedListener.onSubscriptionStatusChanged(pro);
    }
  }

  @Override
  public void onPurchasesUpdated(List<Purchase> purchases) {
    // a purchase flow result: only ever unlocks, the list isn't the user's complete state
    if (!hasActivePro(purchases)) {
      return;
    }
    for (Purchase purchase : purchases) {
      if (isProPurchase(purchase)) {
        billingHelper.acknowledgePurchase(purchase);
      }
    }
    reportPro(true);
    dismiss();
  }

  @Override
  public void onPurchasesQueried(List<Purchase> purchases) {
    // the complete list: an expired subscription locks pro again (the chat kept it forever)
    boolean pro = hasActivePro(purchases);
    for (Purchase purchase : purchases) {
      if (isProPurchase(purchase)) {
        billingHelper.acknowledgePurchase(purchase);
      }
    }
    reportPro(pro);
    if (pro && isShowing()) {
      dismiss();
    }
  }

  @Override
  public void onPurchaseAcknowledged(Purchase purchase) {
    // Handle acknowledgment if necessary
    Log.d("SubscriptionDialog", "Purchase acknowledged: " + purchase.getOrderId());
    isGPTPro = true;
  }

  @Override
  public void onPurchaseError(String error) {
    Toast.makeText(getContext(), "Purchase error: " + error, Toast.LENGTH_SHORT).show();
  }

  @Override
  public void show() {
    if (!isGPTPro) {
      // take the billing callbacks back (another screen may have registered since) and refresh
      // the offers; getInstance() answers with onBillingClientSetupFinished()
      billingHelper = BillingHelper.getInstance(hostActivity, this);
      super.show();
      // the chat reuses this dialog: the rewards may have been used up since it was created
      updateRewardedVisibility();
      preloadRewarded();
      ProductDetails selected = productDetailsById.get(selectedProductId());
      ProductDetails.SubscriptionOfferDetails offer =
          selected != null ? SubscriptionOffers.chooseOffer(selected) : null;
      Bundle params = new Bundle();
      params.putString("prices_loaded", selected == null ? "no" : "yes");
      params.putString("trial",
          offer != null && SubscriptionOffers.freeTrialPeriod(offer) != null ? "yes" : "no");
      // the old event name, so the history stays comparable
      logEvent("subscription_overlay_shown", params);
      updateOfferUI();
    }
  }

  @Override
  public void dismiss() {
    waitingForRewarded = false;
    handler.removeCallbacks(rewardedWaitOver);
    resetWatchAdUi();
    super.dismiss();
  }
}
