package com.appcoholic.gpt;

import android.content.Context;
import android.os.Build;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.android.gms.tasks.Task;
import com.google.android.gms.tasks.Tasks;
import com.google.firebase.appcheck.AppCheckProviderFactory;
import com.google.firebase.appcheck.FirebaseAppCheck;
import com.google.firebase.appcheck.playintegrity.PlayIntegrityAppCheckProviderFactory;
import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.functions.FirebaseFunctions;
import com.google.firebase.functions.FirebaseFunctionsException;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;

/**
 * QuranGPT answers come from the backend (Cloud Function `quranGptChat`), which holds the OpenAI
 * key. Before, the app fetched the key from Remote Config, where anyone could read it. Calls carry
 * an App Check token (Play Integrity) and an anonymous Firebase Auth user.
 */
public final class QuranGptBackend {
  private static final String TAG = "QuranGptBackend";
  private static final String REGION = "europe-west1";
  private static final String FUNCTION = "quranGptChat";
  private static final String DEBUG_PROVIDER =
      "com.google.firebase.appcheck.debug.DebugAppCheckProviderFactory";

  private QuranGptBackend() {
  }

  /**
   * Installs App Check once at app start. Debug builds use the debug provider (its token has to
   * be registered in the Firebase console); it is only on the debug classpath, so it is loaded by
   * name.
   */
  public static void installAppCheck(boolean debug) {
    AppCheckProviderFactory factory = PlayIntegrityAppCheckProviderFactory.getInstance();
    if (debug) {
      try {
        factory = (AppCheckProviderFactory) Class.forName(DEBUG_PROVIDER)
            .getMethod("getInstance").invoke(null);
      } catch (ReflectiveOperationException e) {
        Log.w(TAG, "App Check debug provider not available", e);
      }
    }
    FirebaseAppCheck.getInstance().installAppCheckProviderFactory(factory);
  }

  /**
   * Asks QuranGPT; completes with the answer text, or exceptionally. The backend keeps each
   * exchange under the installation ID (the same one the app files its chat copy under) and the
   * app version, so answers can be checked later. A Pro user's purchase token lets the backend
   * check the subscription with Google Play and lift the free users' daily cap.
   */
  static CompletableFuture<String> ask(List<ChatMessage> history, String installId, String appVersion,
      @Nullable String purchaseToken) {
    CompletableFuture<String> result = new CompletableFuture<>();
    signedIn().addOnCompleteListener(auth -> {
      if (!auth.isSuccessful()) {
        result.completeExceptionally(auth.getException() != null
            ? auth.getException() : new IllegalStateException("sign-in failed"));
        return;
      }
      Map<String, Object> data = new HashMap<>();
      data.put("messages", toMessages(history));
      // the backend searches the Quran translation in this language (Arabic for Arabic questions)
      data.put("lang", Locale.getDefault().getLanguage());
      data.put("installId", installId);
      data.put("appVersion", appVersion);
      if (purchaseToken != null) {
        data.put("purchaseToken", purchaseToken);
      }
      FirebaseFunctions.getInstance(REGION)
          .getHttpsCallable(FUNCTION)
          .withTimeout(70, TimeUnit.SECONDS)
          .call(data)
          .addOnSuccessListener(response -> {
            Object answer = response.getData();
            Object text = answer instanceof Map ? ((Map<?, ?>) answer).get("text") : null;
            result.complete(text instanceof String ? (String) text : "");
          })
          .addOnFailureListener(result::completeExceptionally);
    });
    return result;
  }

  /** Whether the backend refused because this user reached its daily cap. */
  static boolean isDailyCapReached(Throwable error) {
    return codeOf(error) == FirebaseFunctionsException.Code.RESOURCE_EXHAUSTED;
  }

  /**
   * Whether the backend refused the caller: no valid App Check token (an app not from Google
   * Play, a modified one, or App Check failing on the device) or no login.
   */
  static boolean isRejected(Throwable error) {
    return codeOf(error) == FirebaseFunctionsException.Code.UNAUTHENTICATED;
  }

  /**
   * Whether this installation came from Google Play, the only source App Check (Play Integrity)
   * accepts. Unknown counts as yes, so nobody is sent to the store by mistake.
   */
  @SuppressWarnings("deprecation")
  static boolean isInstalledFromPlay(Context context) {
    try {
      String pkg = context.getPackageName();
      String installer = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
          ? context.getPackageManager().getInstallSourceInfo(pkg).getInstallingPackageName()
          : context.getPackageManager().getInstallerPackageName(pkg);
      return "com.android.vending".equals(installer);
    } catch (Exception e) {
      return true;
    }
  }

  /**
   * Whether the call failed on the way to the backend (no connection): the Functions SDK then
   * reports INTERNAL with the IOException as cause. A timeout or an error from the backend itself
   * (UNAVAILABLE) is not the user's connection.
   */
  static boolean isConnectionProblem(Throwable error) {
    for (Throwable c = unwrap(error); c != null; c = c.getCause()) {
      if (c instanceof java.io.InterruptedIOException) {
        return false;
      }
      if (c instanceof java.io.IOException) {
        return true;
      }
    }
    return false;
  }

  /** Whether the error is the network's fault (nothing to report to Crashlytics). */
  static boolean isNetworkError(Throwable error) {
    Throwable t = unwrap(error);
    if (t instanceof FirebaseFunctionsException) {
      FirebaseFunctionsException.Code code = ((FirebaseFunctionsException) t).getCode();
      return code == FirebaseFunctionsException.Code.UNAVAILABLE
          || code == FirebaseFunctionsException.Code.DEADLINE_EXCEEDED;
    }
    for (Throwable c = t; c != null; c = c.getCause()) {
      if (c instanceof java.io.IOException) {
        return true;
      }
    }
    return false;
  }

  private static Throwable unwrap(Throwable error) {
    return error instanceof CompletionException && error.getCause() != null ? error.getCause() : error;
  }

  private static FirebaseFunctionsException.Code codeOf(Throwable error) {
    Throwable t = unwrap(error);
    return t instanceof FirebaseFunctionsException ? ((FirebaseFunctionsException) t).getCode() : null;
  }

  private static Task<?> signedIn() {
    FirebaseAuth auth = FirebaseAuth.getInstance();
    return auth.getCurrentUser() != null ? Tasks.forResult(null) : auth.signInAnonymously();
  }

  @NonNull
  static List<Map<String, String>> toMessages(List<ChatMessage> history) {
    List<Map<String, String>> messages = new ArrayList<>();
    for (ChatMessage m : history) {
      if (m.type == ChatMessage.MessageType.SYSTEM || m.message == null || m.message.trim().isEmpty()) {
        continue;
      }
      Map<String, String> message = new HashMap<>();
      message.put("role", m.type == ChatMessage.MessageType.ASSISTANT ? "assistant" : "user");
      message.put("text", m.message);
      messages.add(message);
    }
    return messages;
  }
}
