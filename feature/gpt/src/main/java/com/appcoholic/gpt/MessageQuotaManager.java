package com.appcoholic.gpt;

import android.content.Context;
import android.content.SharedPreferences;
import android.preference.PreferenceManager;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Helper class that manages the daily message quota for QuranGPT.
 */
public class MessageQuotaManager {

    private static final String KEY_MESSAGE_COUNT = "messageCount";
    private static final String KEY_DATE = "date";

    /**
     * One lock for every instance: the paywall's reward resets through its own instance while the
     * chat's refunds run on network threads.
     */
    private static final Object LOCK = new Object();

    private final SharedPreferences preferences;
    private int maxMessagesPerDay;

    public MessageQuotaManager(Context context, int maxMessagesPerDay) {
        this.preferences = PreferenceManager.getDefaultSharedPreferences(context.getApplicationContext());
        this.maxMessagesPerDay = maxMessagesPerDay;
    }

    /** Whether the user may send another message today. Doesn't count anything. */
    public boolean hasQuotaLeft() {
        synchronized (LOCK) {
            return messagesSentToday() < maxMessagesPerDay;
        }
    }

    /** Counts a message that was actually sent to QuranGPT. */
    public void consume() {
        synchronized (LOCK) {
            store(messagesSentToday() + 1);
        }
    }

    /** Gives a message back whose answer never came (network error, empty answer). */
    public void refund() {
        synchronized (LOCK) {
            int count = messagesSentToday();
            if (count > 0) {
                store(count - 1);
            }
        }
    }

    public int getMaxMessagesPerDay() {
        return maxMessagesPerDay;
    }

    private int messagesSentToday() {
        if (!getCurrentDate().equals(preferences.getString(KEY_DATE, ""))) {
            return 0; // new day
        }
        return preferences.getInt(KEY_MESSAGE_COUNT, 0);
    }

    private void store(int messageCount) {
        preferences.edit()
                .putString(KEY_DATE, getCurrentDate())
                .putInt(KEY_MESSAGE_COUNT, messageCount)
                .apply();
    }

    public void setMaxMessagesPerDay(int maxMessagesPerDay) {
        this.maxMessagesPerDay = maxMessagesPerDay;
    }

    /**
     * Resets the message counter for the current day.
     */
    public void resetQuota() {
        synchronized (LOCK) {
            store(0);
        }
    }

    private String getCurrentDate() {
        return new SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(new Date());
    }
}
