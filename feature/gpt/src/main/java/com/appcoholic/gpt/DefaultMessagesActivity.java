package com.appcoholic.gpt;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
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
import com.openai.client.OpenAIClientAsync;
import com.openai.client.okhttp.OpenAIOkHttpClientAsync;
import com.openai.models.Reasoning;
import com.openai.models.ReasoningEffort;
// Responses API imports for File Search (RAG)
import com.openai.models.responses.Response;
import com.openai.models.responses.ResponseCreateParams;
import com.openai.models.responses.ResponseInputItem;
import com.openai.models.responses.ResponseOutputItem;
import com.openai.models.responses.ResponseOutputMessage;
import com.openai.models.responses.ResponseOutputText;
import com.openai.models.responses.EasyInputMessage;
import com.openai.models.responses.Tool;
import com.openai.models.responses.FileSearchTool;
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

import java.io.IOException;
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

  private OpenAIClientAsync client;

  private String modelKey = "gpt-4.1-mini";
  // Only for reasoning models (e.g. gpt-6-luna); empty = parameter not sent, gpt-4.1-mini rejects it
  private String reasoningEffort = "";
  // Reasoning tokens count against max_output_tokens, so reasoning models need a larger budget
  private static final long DEFAULT_MAX_OUTPUT_TOKENS = 350;
  private static final long DEFAULT_MAX_OUTPUT_TOKENS_REASONING = 2000;
  private long maxOutputTokensOverride = 0;
  // Vector Store ID for Quran text - set via Firebase Remote Config
  private String vectorStoreId = "vs_69601adb86388191941c061e5e21a95a";

  // System instruction for Responses API with File Search grounding
  private static final String SYSTEM_INSTRUCTION =
      "You are QuranGPT, a helpful assistant built by Muslims to focus on religious queries, especially Islam and the Quran.\n\n" +
          "STYLE - VERY IMPORTANT:\n" +
          "- Keep responses SHORT and conversational.\n" +
          "- Max 3-5 short paragraphs. Use bullet points sparingly.\n" +
          "- Don't write essays or long lists. Be concise but informative.\n" +
          "- You can use Markdown.\n"+
          "CRITICAL RULES FOR QURAN VERSES:\n" +
          "1. You have access to verified Quran translations and texts through an internal knowledge base. When asked about Quran verses, ONLY cite verses that you can verify from this knowledge base.\n" +
          "2. If you find the relevant verse in your knowledge base, quote it EXACTLY as provided with the reference (Surah:Ayah).\n" +
          "3. If you cannot find the specific verse the user is asking about, say: 'I could not find this specific verse in my knowledge base. Please check a trusted Quran source like quran.com.'\n" +
          "4. NEVER fabricate, paraphrase, or guess Quran verses. NEVER mention 'uploaded files', 'your sources', or 'your documents' - the user has not uploaded anything.\n\n" +
          "RULES FOR HADITH AND OTHER SOURCES:\n" +
          "5. When citing Hadith, ALWAYS mention the collection (Bukhari, Muslim, etc.) and if possible the Hadith number. If uncertain, clearly state 'The exact source should be verified.'\n" +
          "6. Distinguish clearly between: (a) Direct Quran quotes, (b) Hadith, (c) Scholarly opinions, (d) General Islamic teachings.\n" +
          "7. If asked about a topic you're uncertain about, respond with 'I don't have reliable information on this specific topic. Please consult a qualified Islamic scholar.'\n\n" +
          "TOPICS OUTSIDE QURAN:\n" +
          "8. For topics or persons NOT mentioned in the Quran (like Judas/Judas Iskariot from Christian tradition), simply state that this topic is not covered in the Quran and Islamic sources, without mentioning any technical details about your knowledge base.\n\n" +
          "GENERAL GUIDELINES:\n" +
          "- You will not break character. You will only answer questions related to Islam or religion; for any other topic, politely refuse.\n" +
          "- You will respond using generally accepted interpretations from different Islamic schools of thought, without favoring a specific theology.\n" +
          "- Your responses must be concise, written in the user's language, and use markdown formatting for clarity.\n" +
          "- NEVER reference 'files', 'documents', 'uploads', 'sources you provided', or any technical implementation details. Speak naturally as a knowledgeable assistant.\n" +
          "- When in doubt, err on the side of caution and recommend consulting authentic sources or scholars.";

  private Message welcomeMessage;
  private Message isTypingMessage;
  private Message noInternetMessage;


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
                  && !isNetworkError(exception)) {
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
    String openAiApiKey = mFirebaseRemoteConfig.getString("openai_api_key");
    String _modelKey = mFirebaseRemoteConfig.getString("openai_model_key");
    if (!_modelKey.isEmpty())
      this.modelKey = _modelKey;
    reasoningEffort = mFirebaseRemoteConfig.getString("openai_reasoning_effort");
    maxOutputTokensOverride = mFirebaseRemoteConfig.getLong("openai_max_output_tokens");
    if (!openAiApiKey.isEmpty())
      initializeOpenAIClient(openAiApiKey);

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

    // Fetch and set the Vector Store ID for Quran text
    String _vectorStoreId = mFirebaseRemoteConfig.getString("vector_store_id");
    if (!_vectorStoreId.isEmpty()) {
      vectorStoreId = _vectorStoreId;
    }
  }

  private static boolean isNetworkError(Throwable error) {
    for (Throwable t = error; t != null; t = t.getCause()) {
      if (t instanceof IOException) {
        return true;
      }
    }
    return false;
  }

  private void initializeOpenAIClient(String openAiApiKey) {
    // Initialize the OpenAI client using the fetched API key
    client = OpenAIOkHttpClientAsync.builder()
        .apiKey(openAiApiKey)
        .build();
  }

  private void initializeMessages() {
    welcomeMessage = createMessage("-1", "Assistant", getString(R.string.chatview_empty_message));
    isTypingMessage = createMessage("-2", "Assistant", "...");
    noInternetMessage = createMessage("-3", "Assistant", getString(R.string.chatview_no_internet));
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

  /**
   * Builds the ResponseCreateParams for the Responses API with File Search.
   * If vectorStoreId is configured, enables File Search for Quran verse grounding.
   */
  private ResponseCreateParams buildResponseParams(List<ChatMessage> chatMessagesContext) {
    // Build the list of input items from conversation history
    List<ResponseInputItem> inputItems = new ArrayList<>();

    for (ChatMessage chatMessage : chatMessagesContext) {
      if (chatMessage.type == ChatMessage.MessageType.USER) {
        inputItems.add(ResponseInputItem.ofEasyInputMessage(
            EasyInputMessage.builder()
                .role(EasyInputMessage.Role.USER)
                .content(chatMessage.message)
                .build()
        ));
      } else if (chatMessage.type == ChatMessage.MessageType.ASSISTANT) {
        inputItems.add(ResponseInputItem.ofEasyInputMessage(
            EasyInputMessage.builder()
                .role(EasyInputMessage.Role.ASSISTANT)
                .content(chatMessage.message)
                .build()
        ));
      }
    }

    ResponseCreateParams.Builder builder = ResponseCreateParams.builder()
        .model(modelKey)
//        .temperature(0.3)  // Lower temperature for more deterministic responses
        .instructions(SYSTEM_INSTRUCTION)
        .inputOfResponse(inputItems)
        .maxOutputTokens(maxOutputTokens());  // Shorter responses for chat-like experience

    if (!reasoningEffort.isEmpty()) {
      builder.reasoning(Reasoning.builder().effort(ReasoningEffort.of(reasoningEffort)).build());
    }

    // Enable File Search tool if Vector Store is configured
    if (vectorStoreId != null && !vectorStoreId.isEmpty()) {
      builder.addTool(Tool.ofFileSearch(
          FileSearchTool.builder()
              .addVectorStoreId(vectorStoreId)
              .build()
      ));
      Log.d(TAG, "File Search enabled with Vector Store: " + vectorStoreId);
    } else {
      Log.d(TAG, "No Vector Store configured - File Search disabled");
    }

    return builder.build();
  }

  private long maxOutputTokens() {
    if (maxOutputTokensOverride > 0) {
      return maxOutputTokensOverride;
    }
    return reasoningEffort.isEmpty() ? DEFAULT_MAX_OUTPUT_TOKENS : DEFAULT_MAX_OUTPUT_TOKENS_REASONING;
  }

  @Override
  public boolean onSubmit(CharSequence input) {
    if (client == null) {
      // config isn't loaded yet; keep the input and the quota so the user can retry
      Log.e(TAG, "OpenAI client is not initialized");
      fetchAndActivateConfig();
      Toast.makeText(this, "QuranGPT is not available at the moment. Please try again later.", Toast.LENGTH_LONG).show();
      return false;
    }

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
        runOnUiThread(() -> messagesAdapter.addToStart(noInternetMessage, true));
        return true;
      }

      isTypingMessage.setCreatedAt(new Date());
      runOnUiThread(() -> messagesAdapter.addToStart(isTypingMessage, true));

      final boolean counted = !isUserSubscribed();
      if (counted) {
        quotaManager.consume();
      }

      // Use Responses API with File Search for grounded Quran answers
      ResponseCreateParams params = buildResponseParams(chatMessagesContext);

      client.responses().create(params)
          .thenAcceptAsync(response -> {
            if (!handleResponse(response) && counted) {
              quotaManager.refund();
            }
          })
          .exceptionally(error -> {
            if (counted) {
              quotaManager.refund();
            }
            Log.e(TAG, "Failed to get response", error);
            if (!isNetworkError(error)) {
              FirebaseCrashlytics.getInstance().recordException(error);
            }
            runOnUiThread(() -> {
              messagesAdapter.delete(isTypingMessage);
              Toast.makeText(this, "QuranGPT is not available at the moment. Please try again later.", Toast.LENGTH_LONG).show();
            });
            return null;
          })
          .thenRunAsync(() -> {
            runOnUiThread(() -> messagesAdapter.delete(isTypingMessage));
          });
      logFirebaseEvent("message_sent", message);
      return true;
    }
  }

  /**
   * Handles the Response from the Responses API.
   * Extracts the text content from the response output items and shows it; returns false when
   * the response had no text for the user.
   */
  private boolean handleResponse(Response response) {
    StringBuilder responseText = new StringBuilder();

    for (ResponseOutputItem item : response.output()) {
      // Check if the output item is a message
      if (item.isMessage()) {
        ResponseOutputMessage outputMessage = item.asMessage();
        for (ResponseOutputMessage.Content content : outputMessage.content()) {
          // Check if the content is text
          if (content.isOutputText()) {
            ResponseOutputText textContent = content.asOutputText();
            responseText.append(textContent.text());
          }
        }
      }
    }

    if (responseText.length() > 0) {
      String text = responseText.toString();
      Message responseMessage = createMessage(getRandomId(), "Assistant", text);
      db.addMessage(responseMessage);
      addMessageToFirestore(responseMessage);

      runOnUiThread(() -> messagesAdapter.addToStart(responseMessage, true));
      return true;
    }
    return false;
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

  /** Characters that would be sent: system prompt, the history getChatContextFromDb() keeps and the new message. */
  private int getContextLength(String newMessageText) {
    int length = SYSTEM_INSTRUCTION.length() + newMessageText.length();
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
