package com.appcoholic.gpt;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.Intent;
import android.content.ActivityNotFoundException;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Bundle;
import android.util.Log;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.content.SharedPreferences;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.Toolbar;
import androidx.core.content.ContextCompat;

import com.appcoholic.gpt.data.model.Message;
import com.appcoholic.gpt.data.model.User;
import com.appcoholic.gpt.markdown.MarkdownIncomingTextMessageViewHolder;
import com.appcoholic.gpt.markdown.MarkdownOutcomingTextMessageViewHolder;
import com.google.android.gms.tasks.Task;
import com.google.android.play.core.review.ReviewInfo;
import com.google.android.play.core.review.ReviewManager;
import com.google.android.play.core.review.ReviewManagerFactory;
import com.google.firebase.analytics.FirebaseAnalytics;
import com.google.firebase.crashlytics.FirebaseCrashlytics;
import com.google.firebase.firestore.FirebaseFirestore;
import com.google.firebase.remoteconfig.FirebaseRemoteConfig;
import com.google.firebase.remoteconfig.FirebaseRemoteConfigFetchThrottledException;
import com.google.firebase.remoteconfig.FirebaseRemoteConfigSettings;
import com.stfalcon.chatkit.messages.MessageHolders;
import com.stfalcon.chatkit.messages.MessageInput;
import com.stfalcon.chatkit.messages.MessagesList;
import com.stfalcon.chatkit.messages.MessagesListAdapter;
import com.google.android.gms.ads.AdListener;
import com.google.android.gms.ads.AdRequest;
import com.google.android.gms.ads.AdSize;
import com.google.android.gms.ads.AdView;
import com.google.android.gms.ads.LoadAdError;
import com.google.android.ump.ConsentInformation;
import com.google.android.ump.ConsentRequestParameters;
import com.google.android.ump.UserMessagingPlatform;

import android.util.DisplayMetrics;
import android.widget.FrameLayout;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

class ChatMessage {
  enum MessageType {
    USER, ASSISTANT, SYSTEM
  }

  MessageType type;
  String message;

  ChatMessage(MessageType type, String message) {
    this.type = type;
    this.message = message;
  }
}

public class DefaultMessagesActivity extends AppCompatActivity
    implements MessagesListAdapter.OnLoadMoreListener,
    MessageInput.InputListener
    , MessagesListAdapter.SelectionListener {

  private static final String TAG = "DefaultMessagesActivity";
  private static final String SENDER_ID = "User";
  private static final int MAX_CHAT_HISTORY = 6;
  private static final String NOT_FROM_PLAY_ID = "-5";
  // Size guard in characters (no tokenizer on device); can be overridden via Remote Config
  private static final int DEFAULT_MAX_MESSAGE_CHARS = 4000;
  private static final int DEFAULT_MAX_CONTEXT_CHARS = 12000;
  private static int MAX_MESSAGES_PER_DAY = 6;

  private MessagesListAdapter<Message> messagesAdapter;
  private DatabaseHelper db;
  private MessagesList messagesList;
  private FirebaseFirestore firestore = FirebaseFirestore.getInstance();
  private FirebaseAnalytics firebaseAnalytics;
  private int maxMessageChars = DEFAULT_MAX_MESSAGE_CHARS;
  private int maxContextChars = DEFAULT_MAX_CONTEXT_CHARS;
  private FirebaseRemoteConfig mFirebaseRemoteConfig;
  private MessageQuotaManager quotaManager;

  // Rattil: answers come from the QuranGPT backend (QuranGptBackend), which holds the OpenAI key,
  // model, prompt and vector store; the app no longer reads the key from Remote Config.

  // The system prompt lives in the backend (firebase/functions/prompt.js).

  private Message welcomeMessage;
  private Message isTypingMessage;
  private Message noInternetMessage;
  // shown in the chat when QuranGPT fails, so the question isn't left without a reply
  private Message errorMessage;
  private Message notFromPlayMessage;


  private String reference;
  private boolean isSubscribed = false;
  /** Whether setUserSubscribed() has set up the ads for the current state yet. */
  private boolean subscriptionApplied = false;

  private Menu menu;
  private Toolbar toolbar;

  private MessageInput messageInput;  // Add this line
  private AdView adView;
  private FrameLayout adViewContainer;
  private SharedPreferences sharedPreferences;

  private SubscriptionDialog subscriptionDialog;  // Add this line

  @SuppressLint("MissingInflatedId")
  @Override
  protected void onCreate(Bundle savedInstanceState) {

    super.onCreate(savedInstanceState);

    setContentView(R.layout.activity_default_messages);

    messagesList = findViewById(R.id.messagesList);

    sharedPreferences = getSharedPreferences("AppUsagePref", Context.MODE_PRIVATE);
    adViewContainer = findViewById(R.id.adViewContainer);
    boolean proUser = sharedPreferences.getBoolean("isProUser", false);
    if (proUser) {
      adViewContainer.setVisibility(View.GONE);
    }
    // Non-pro banner is loaded consent-first via setUserSubscribed() below.

    // Get the intent that started this activity
    Intent intent = getIntent();
    if (intent != null) {
      // Get the extra data from the intent
      reference = intent.getStringExtra("reference");
      // Now you can use the 'reference' variable in your activity
      // For example, you can set it as a message in your chat
      // Or use it as a context for your AI model
    }

    firebaseAnalytics = FirebaseAnalytics.getInstance(this);

    // Initialize Firebase Remote Config
    mFirebaseRemoteConfig = FirebaseRemoteConfig.getInstance();
    FirebaseRemoteConfigSettings configSettings = new FirebaseRemoteConfigSettings.Builder()
        .setMinimumFetchIntervalInSeconds(86400)  // Adjust based on your needs
        .build();
    mFirebaseRemoteConfig.setConfigSettingsAsync(configSettings);

    toolbar = findViewById(R.id.toolbar);
    if (toolbar != null) {
      setSupportActionBar(toolbar);
      toolbar.setLogo(R.mipmap.ic_launcher_removebg);
      toolbar.setTitle(R.string.qurangpt);
      getWindow().setStatusBarColor(ContextCompat.getColor(this, R.color.accent_color_darker));
    }

    setUserSubscribed(proUser);
    quotaManager = new MessageQuotaManager(this, MAX_MESSAGES_PER_DAY);
    fetchAndActivateConfig();

    initializeMessages();
    setupMessageInput();
    setupMessagesAdapter();
    subscriptionDialog = new SubscriptionDialog(this, SubscriptionDialog.SOURCE_CHAT_QUOTA);
    subscriptionDialog.setOnSubscriptionStatusChangedListener(this::setUserSubscribed);
  }

  private void fetchAndActivateConfig() {
    if (isNetworkAvailable()) {
      mFirebaseRemoteConfig.fetchAndActivate()
          .addOnCompleteListener(this, task -> {
            if (!task.isSuccessful()) {
              Exception exception = task.getException();
              Log.e(TAG, "Fetch failed", exception);
              // throttling and network failures are expected, the last activated config still works
              if (exception != null
                  && !(exception instanceof FirebaseRemoteConfigFetchThrottledException)
                  && !QuranGptBackend.isNetworkError(exception)) {
                FirebaseCrashlytics.getInstance().recordException(exception);
              }
            }
            applyConfig();
          });
    } else {
      Log.d(TAG, "No internet connection");
      applyConfig();
      Toast.makeText(this, "No internet connection", Toast.LENGTH_LONG).show();
    }
  }

  private void applyConfig() {
    long _maxMessageChars = mFirebaseRemoteConfig.getLong("openai_max_message_chars");
    if (_maxMessageChars > 0)
      maxMessageChars = (int) _maxMessageChars;
    long _maxContextChars = mFirebaseRemoteConfig.getLong("openai_max_context_chars");
    if (_maxContextChars > 0)
      maxContextChars = (int) _maxContextChars;

    long _max_messages_per_day = mFirebaseRemoteConfig.getLong("max_messages_per_day");
    if (_max_messages_per_day > 0) {
      MAX_MESSAGES_PER_DAY = (int) _max_messages_per_day;
      quotaManager.setMaxMessagesPerDay(MAX_MESSAGES_PER_DAY);
    }
  }

  private void initializeMessages() {
    welcomeMessage = createMessage("-1", "Assistant", getString(R.string.chatview_empty_message));
    isTypingMessage = createMessage("-2", "Assistant", "...");
    noInternetMessage = createMessage("-3", "Assistant", getString(R.string.chatview_no_internet));
    errorMessage = createMessage("-4", "Assistant", getString(R.string.chatview_error));
    notFromPlayMessage = createMessage(NOT_FROM_PLAY_ID, "Assistant", getString(R.string.chatview_not_from_play));
  }

  /** Puts a notice (not part of the stored chat) at the bottom of the chat, once. */
  private void showNotice(Message notice) {
    messagesAdapter.delete(notice);
    notice.setCreatedAt(new Date());
    messagesAdapter.addToStart(notice, true);
  }

  private void openPlayStore() {
    String pkg = getPackageName();
    try {
      startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=" + pkg)));
    } catch (ActivityNotFoundException e) {
      startActivity(new Intent(Intent.ACTION_VIEW,
          Uri.parse("https://play.google.com/store/apps/details?id=" + pkg)));
    }
  }

  private void setupMessageInput() {
    messageInput = findViewById(R.id.input);
    messageInput.setInputListener(this);
    if (reference != null) {
      // Set the reference followed by a new line
      messageInput.getInputEditText().setText(reference + System.lineSeparator());
      messageInput.getInputEditText().requestFocus();
    }
  }

  private void setupMessagesAdapter() {
    MessageHolders holders = new MessageHolders()
        .setOutcomingTextConfig(
            MarkdownOutcomingTextMessageViewHolder.class,
            com.stfalcon.chatkit.R.layout.item_outcoming_text_message)
        .setIncomingTextConfig(
            MarkdownIncomingTextMessageViewHolder.class,
            com.stfalcon.chatkit.R.layout.item_incoming_text_message);

    messagesAdapter = new MessagesListAdapter<>(SENDER_ID, holders, null);
    messagesAdapter.enableSelectionMode(this);
    messagesAdapter.setLoadMoreListener(this);
    // the "only in the app from Google Play" notice links to the store
    messagesAdapter.setOnMessageClickListener(message -> {
      if (NOT_FROM_PLAY_ID.equals(message.getId())) {
        openPlayStore();
      }
    });
    messagesList.setAdapter(messagesAdapter);

    db = new DatabaseHelper(this);
    onLoadMore(0, 0);
  }

  private static Message createMessage(String id, String userName, String text) {
    Message m = new Message(id, new User(userName, userName, null, true), text);
    m.setCreatedAt(new Date());
    return m;
  }


  static String getRandomId() {
    return Long.toString(UUID.randomUUID().getLeastSignificantBits());
  }

  @Override
  public boolean onSubmit(CharSequence input) {
    String messageText = input.toString();
    // Size checks before the quota, so a rejected message doesn't count against the daily limit.
    // Returning false keeps the text in the input field.
    if (messageText.length() > maxMessageChars) {
      showMessageTooLongDialog();
      return false;
    }
    if (getContextLength(messageText) > maxContextChars) {
      showChatTooLongDialog();
      return false;
    }

    // Before sending a message. Only messages that reach QuranGPT count (offline and failed
    // ones used to use up the daily limit too).
    if (!isUserSubscribed() && !quotaManager.hasQuotaLeft()) {
      Bundle quotaParams = new Bundle();
      quotaParams.putLong("limit", quotaManager.getMaxMessagesPerDay());
      firebaseAnalytics.logEvent("chat_quota_reached", quotaParams);
      // the old text promised a 3-day trial (and a placeholder price) that Play doesn't offer
      Toast.makeText(this, getString(R.string.upgrade_to_premium), Toast.LENGTH_LONG).show();
      subscriptionDialog.show();
      return false;
    } else {
      Message message = new Message(getRandomId(), new User(SENDER_ID, SENDER_ID, null, false), messageText);
      message.setCreatedAt(new Date()); // WICHTIG: createdAt setzen für korrekte Sortierung

      db.addMessage(message);
      addMessageToFirestore(message);
      messagesAdapter.addToStart(message, true);

      // Get context from DB - guarantees correct chronological order (oldest -> newest)
      List<ChatMessage> chatMessagesContext = getChatContextFromDb();

      if (!isNetworkAvailable()) {
        runOnUiThread(() -> showNotice(noInternetMessage));
        return true;
      }

      isTypingMessage.setCreatedAt(new Date());
      runOnUiThread(() -> messagesAdapter.addToStart(isTypingMessage, true));

      final boolean counted = !isUserSubscribed();
      if (counted) {
        quotaManager.consume();
      }

      // Pro: the backend checks the subscription with Play and lifts the free daily cap
      String purchaseToken = isUserSubscribed() ? ProPurchaseStore.token(this) : null;
      QuranGptBackend.ask(chatMessagesContext, UniqueIDGenerator.getUniqueID(this), appVersion(),
          purchaseToken)
          .whenComplete((text, error) -> runOnUiThread(() -> {
            messagesAdapter.delete(isTypingMessage);
            if (error == null && text != null && !text.trim().isEmpty()) {
              showAnswer(text);
              return;
            }
            if (counted) {
              quotaManager.refund();
            }
            if (error != null) {
              Log.e(TAG, "Failed to get response", error);
              if (!QuranGptBackend.isNetworkError(error) && !QuranGptBackend.isDailyCapReached(error)
                  && !QuranGptBackend.isRejected(error)) {
                FirebaseCrashlytics.getInstance().recordException(error);
              }
            }
            // a reply in the chat instead of a toast, so the question isn't left unanswered
            String reason;
            if (!isNetworkAvailable() || (error != null && QuranGptBackend.isConnectionProblem(error))) {
              reason = "network";
              showNotice(noInternetMessage);
            } else if (error != null && QuranGptBackend.isRejected(error)
                && !QuranGptBackend.isInstalledFromPlay(this)) {
              reason = "not_from_play";
              showNotice(notFromPlayMessage);
            } else {
              reason = error == null ? "empty"
                  : QuranGptBackend.isRejected(error) ? "rejected"
                  : QuranGptBackend.isDailyCapReached(error) ? "daily_cap" : "error";
              showNotice(errorMessage);
            }
            Bundle errorParams = new Bundle();
            errorParams.putString("reason", reason);
            firebaseAnalytics.logEvent("chat_answer_failed", errorParams);
          }));
      logFirebaseEvent("message_sent", message);
      return true;
    }
  }

  private String appVersion() {
    try {
      return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
    } catch (android.content.pm.PackageManager.NameNotFoundException e) {
      return null;
    }
  }

  /** Shows QuranGPT's answer and keeps it in the chat history. */
  private void showAnswer(String text) {
    Message responseMessage = createMessage(getRandomId(), "Assistant", text);
    db.addMessage(responseMessage);
    addMessageToFirestore(responseMessage);
    messagesAdapter.addToStart(responseMessage, true);
  }

  /**
   * Get the last MAX_CHAT_HISTORY messages from the database in chronological order.
   * This guarantees the correct order (oldest -> newest) for the Responses API.
   */
  private List<ChatMessage> getChatContextFromDb() {
    List<Message> lastMessages = db.getLastMessages(MAX_CHAT_HISTORY);
    List<ChatMessage> context = new ArrayList<>();

    for (Message m : lastMessages) {
      String senderId = m.getUser() != null ? m.getUser().getId() : "";
      if ("Assistant".equals(senderId)) {
        context.add(new ChatMessage(ChatMessage.MessageType.ASSISTANT, m.getText()));
      } else {
        context.add(new ChatMessage(ChatMessage.MessageType.USER, m.getText()));
      }
    }
    return context; // guaranteed: oldest -> newest
  }

  /** Characters that would be sent: the history getChatContextFromDb() keeps and the new message. */
  private int getContextLength(String newMessageText) {
    int length = newMessageText.length();
    for (Message m : db.getLastMessages(MAX_CHAT_HISTORY - 1)) {
      if (m.getText() != null) {
        length += m.getText().length();
      }
    }
    return length;
  }

  private void showMessageTooLongDialog() {
    firebaseAnalytics.logEvent("chat_message_too_long", null);
    new AlertDialog.Builder(this)
        .setMessage(R.string.chatview_message_too_long)
        .setPositiveButton(android.R.string.ok, null)
        .show();
  }

  private void showChatTooLongDialog() {
    firebaseAnalytics.logEvent("chat_context_too_long", null);
    new AlertDialog.Builder(this)
        .setTitle(R.string.chatview_context_too_long_title)
        .setMessage(R.string.chatview_context_too_long_desc)
        .setPositiveButton(R.string.chatview_reset_chat, (dialog, which) -> resetChat())
        .setNegativeButton(android.R.string.cancel, null)
        .setIcon(android.R.drawable.ic_dialog_alert)
        .show();
  }

  private void resetChat() {
    messagesAdapter.clear();
    db.deleteAllMessages();
  }

  private void addMessageToFirestore(Message message) {
    String userId = UniqueIDGenerator.getUniqueID(this);
    Map<String, Object> msg = new HashMap<>();
    msg.put("id", message.getId());
    msg.put("text", message.getText());
    msg.put("createdAt", message.getCreatedAt());
    msg.put("sender", message.getUser().getName());

    firestore.collection("users").document(userId).collection("messages")
        .add(msg)
        .addOnSuccessListener(documentReference -> Log.d("Firebase", "DocumentSnapshot added. "))
        .addOnFailureListener(e -> {
          Log.w("Firebase", "Error adding document", e);
          FirebaseCrashlytics.getInstance().recordException(e);
        });
  }

  private void logFirebaseEvent(String eventName, Message message) {
    Bundle params = new Bundle();
    params.putString("user_id", message.getUser().getId());
    firebaseAnalytics.logEvent(eventName, params);
  }

  @Override
  public void onLoadMore(int page, int totalItemsCount) {
    List<Message> messages = db.getMessages(page);
    messagesAdapter.addToEnd(messages, false);

    if (messagesAdapter.isEmpty()) {
      messagesAdapter.addToStart(welcomeMessage, true);
    }
  }

  private boolean isNetworkAvailable() {
    ConnectivityManager connectivityManager =
        (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
    if (connectivityManager == null) {
      return false;
    }

    Network network = connectivityManager.getActiveNetwork();
    if (network == null) {
      return false;
    }

    NetworkCapabilities networkCapabilities =
        connectivityManager.getNetworkCapabilities(network);
    if (networkCapabilities == null) {
      return false;
    }

    // Check for common transports that typically provide internet access
    return networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        || networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
        || networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        || networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH);
  }


  private boolean isUserSubscribed() {
    return isSubscribed;
  }

  private void setUserSubscribed(boolean subscribed) {
    // the purchase query reports the state on every start; reloading the banner for an
    // unchanged state only wasted ad requests
    boolean unchanged = subscriptionApplied && subscribed == isSubscribed;
    isSubscribed = subscribed;
    if (sharedPreferences != null) {
      sharedPreferences.edit().putBoolean("isProUser", subscribed).apply();
    }
    if (firebaseAnalytics != null) {
      firebaseAnalytics.setUserProperty("is_pro", subscribed ? "true" : "false");
    }
    if (unchanged || isFinishing() || isDestroyed()) {
      // a closed chat's paywall can still get the purchase query's answer: no ads for a dead window
      return;
    }
    subscriptionApplied = true;
    if (adViewContainer != null) {
      if (subscribed) {
        if (adView != null) { adView.destroy(); adView = null; }
        adViewContainer.removeAllViews();
        adViewContainer.setVisibility(View.GONE);
      } else {
        if (adViewContainer.getVisibility() != View.VISIBLE) {
          adViewContainer.setVisibility(View.VISIBLE);
        }
        // Consent-first: never request an ad before UMP consent is resolved.
        requestConsentThenLoadBanner();
      }
    }
  }

  public void resetDailyChatLimit() {
    if (quotaManager != null) {
      quotaManager.resetQuota();
    }
  }


  @Override
  public boolean onCreateOptionsMenu(Menu menu) {
    getMenuInflater().inflate(R.menu.chat_actions_menu, menu);
    this.menu = menu;
    menu.findItem(R.id.action_delete).setVisible(true);
    menu.findItem(R.id.action_copy).setVisible(false);
    return true;
  }

  @Override
  public boolean onOptionsItemSelected(@NonNull MenuItem item) {
    if (item.getItemId() == R.id.action_delete) {

      new AlertDialog.Builder(this)
          .setTitle(getString(R.string.chatview_delete_confirmation_title))
          .setMessage(getString(messagesAdapter.getSelectedMessages().isEmpty() ?
              R.string.chatview_delete_confirmation_desc :
              R.string.chatview_delete_selected_confirmation_desc))
          .setPositiveButton(android.R.string.yes, (dialog, which) -> {
            if (messagesAdapter.getSelectedMessages().isEmpty()) {
              resetChat();
            } else {
              for (Message message : messagesAdapter.getSelectedMessages()) {
                messagesAdapter.delete(message);
                db.deleteMessage(message);
              }
            }
            messagesAdapter.unselectAllItems();
          })
          .setNegativeButton(android.R.string.no, null)
          .setIcon(android.R.drawable.ic_dialog_alert)
          .show();
      return true;
    }
    if (item.getItemId() == R.id.action_copy) {
      messagesAdapter.copySelectedMessagesText(this, message -> {
        if (messagesAdapter.getSelectedMessages().size() > 1) {
          boolean is24HourFormat = android.text.format.DateFormat.is24HourFormat(this);
          String dateFormatPattern = is24HourFormat ? "dd.MM, HH:mm" : "dd.MM, h:mm a";

          String createdAt = new SimpleDateFormat(dateFormatPattern, Locale.getDefault())
              .format(message.getCreatedAt());

          return String.format(Locale.getDefault(), "[%s] %s: %s",
              createdAt, message.getUser().getName().equals("User") ? "User" : "QuranGPT", message.getText());
        } else {
          return message.getText();
        }
      }, true);
      return true;
    }
    return super.onOptionsItemSelected(item);
  }


  private boolean canRequestAds() {
    return UserMessagingPlatform.getConsentInformation(this).canRequestAds();
  }

  private void requestConsentThenLoadBanner() {
    ConsentRequestParameters params = new ConsentRequestParameters.Builder()
        .setTagForUnderAgeOfConsent(false)
        .build();

    ConsentInformation consentInformation = UserMessagingPlatform.getConsentInformation(this);
    consentInformation.requestConsentInfoUpdate(this, params,
        () -> UserMessagingPlatform.loadAndShowConsentFormIfRequired(this, formError -> loadBannerAd()),
        requestError -> loadBannerAd()
    );
  }

  private void loadBannerAd() {
    adViewContainer.removeAllViews();
    adView = new AdView(this);
    adView.setAdUnitId(getString(R.string.admob_banner_id));
    int adWidth = (int) (getResources().getDisplayMetrics().widthPixels / getResources().getDisplayMetrics().density);
    int screenHeightDp = (int) (getResources().getDisplayMetrics().heightPixels / getResources().getDisplayMetrics().density);
    String adSizeType;
    if (screenHeightDp < 600) {
      adSizeType = "standard";
    } else {
      adSizeType = FirebaseRemoteConfig.getInstance().getString("ad_size_type");
      if (adSizeType.isEmpty()) adSizeType = "standard";
    }
    AdSize adSize = "large".equals(adSizeType)
        ? AdSize.getLargeAnchoredAdaptiveBannerAdSize(this, adWidth)
        : AdSize.getCurrentOrientationAnchoredAdaptiveBannerAdSize(this, adWidth);
    adView.setAdSize(adSize);
    adView.setAdListener(new AdListener() {
      @Override
      public void onAdFailedToLoad(@NonNull LoadAdError loadAdError) {
        Log.w(TAG, "Banner ad failed to load: " + loadAdError.getMessage());
      }

      @Override
      public void onAdLoaded() {
        Log.d(TAG, "Banner ad loaded successfully");
      }
    });
    adViewContainer.addView(adView);
    if (canRequestAds()) {
      adView.loadAd(new AdRequest.Builder().build());
    } else {
      Log.d(TAG, "Skipping banner ad request: UMP consent not available yet.");
    }
  }

  @Override
  protected void onResume() {
    super.onResume();
    if (adView != null) adView.resume();
  }

  @Override
  protected void onPause() {
    if (adView != null) adView.pause();
    super.onPause();
  }

  @Override
  protected void onDestroy() {
    if (adView != null) adView.destroy();
    db.close();
    super.onDestroy();
  }

  @Override
  public void onSelectionChanged(int count) {
    Log.d(TAG, "onSelectionChanged: " + count);
    if (menu != null) {
      MenuItem copyItem = menu.findItem(R.id.action_copy);
      copyItem.setVisible(count > 0);
    }
  }

  private void showRatingDialog() {
    // Code to show Google Play rating dialog
    ReviewManager manager = ReviewManagerFactory.create(this);
    Task<ReviewInfo> request = manager.requestReviewFlow();

    request.addOnCompleteListener(task -> {
      if (task.isSuccessful()) {
        // We got the ReviewInfo object
        ReviewInfo reviewInfo = task.getResult();
        Task<Void> flow = manager.launchReviewFlow(this, reviewInfo);

        flow.addOnCompleteListener(task1 -> {
          // Handle completion of review flow if needed
        });
      } else {
        // Handle error if needed
        Log.d(TAG, "Failed to get review flow");
      }
    });
  }

}
