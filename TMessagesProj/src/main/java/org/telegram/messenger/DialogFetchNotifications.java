package org.telegram.messenger;

import android.Manifest;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.text.TextUtils;

import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;

import java.util.ArrayList;

final class DialogFetchNotifications {
    private static final String TAG = "dialog_fetch";

    private DialogFetchNotifications() {
    }

    static String categorySummary(int categoryFlags) {
        int[] flags = {
                MessagesController.DIALOG_FILTER_FLAG_CONTACTS,
                MessagesController.DIALOG_FILTER_FLAG_NON_CONTACTS,
                MessagesController.DIALOG_FILTER_FLAG_GROUPS,
                MessagesController.DIALOG_FILTER_FLAG_CHANNELS,
                MessagesController.DIALOG_FILTER_FLAG_BOTS
        };
        int[] labels = {
                R.string.FilterContacts, R.string.FilterNonContacts, R.string.FilterGroups,
                R.string.FilterChannels, R.string.FilterBots
        };
        ArrayList<String> categories = new ArrayList<>();
        for (int i = 0; i < flags.length; i++) {
            if ((categoryFlags & flags[i]) != 0) {
                categories.add(LocaleController.getString(labels[i]));
            }
        }
        return categories.isEmpty() ? "" : LocaleController.formatString(R.string.DialogFetchCategories,
                TextUtils.join(LocaleController.getString(R.string.DialogFetchCategorySeparator), categories));
    }

    static void show(int account, int processed, int categoryFlags, boolean reusedResults, boolean terminal, boolean failed) {
        Utilities.globalQueue.postRunnable(() -> {
            Context context = ApplicationLoader.applicationContext;
            NotificationManagerCompat manager = NotificationManagerCompat.from(context);
            try {
                if (!manager.areNotificationsEnabled() || (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)) {
                    return;
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    // The shared helper (also called during class initialization) replaces blocked channels.
                    String channelId = context.getSharedPreferences("Notifications", Context.MODE_PRIVATE).getString("OtherKey", "Other3");
                    NotificationChannel channel = manager.getNotificationChannel(channelId);
                    if (channel != null && channel.getImportance() == NotificationManager.IMPORTANCE_NONE) {
                        return;
                    }
                }
                NotificationsController.checkOtherNotificationsChannel();
                int title = !terminal ? R.string.DialogFetchUpdating : failed ? R.string.DialogFetchFailed : R.string.DialogFetchUpdated;
                NotificationCompat.Builder builder = new NotificationCompat.Builder(context, NotificationsController.OTHER_NOTIFICATIONS_CHANNEL)
                        .setSmallIcon(R.drawable.notification)
                        .setContentTitle(LocaleController.getString(title))
                        .setShowWhen(false)
                        .setPriority(NotificationCompat.PRIORITY_LOW)
                        .setSilent(true)
                        .setOnlyAlertOnce(true)
                        .setOngoing(!terminal)
                        .setAutoCancel(terminal)
                        .setProgress(0, 0, !terminal);
                if (processed >= 0) {
                    String result = terminal && !failed && reusedResults
                            ? LocaleController.getString(R.string.DialogFetchReused)
                            : LocaleController.formatString(R.string.DialogFetchProcessed, processed);
                    builder.setContentText(result);
                    if (terminal) {
                        String categories = categorySummary(categoryFlags);
                        if (!categories.isEmpty()) {
                            builder.setStyle(new NotificationCompat.BigTextStyle().bigText(result + "\n" + categories));
                        }
                    }
                }
                manager.notify(TAG, account, builder.build());
            } catch (SecurityException e) {
                FileLog.e(e);
            }
        });
    }

    static void cancel(int account) {
        Utilities.globalQueue.postRunnable(() -> {
            try {
                NotificationManagerCompat.from(ApplicationLoader.applicationContext).cancel(TAG, account);
            } catch (SecurityException e) {
                FileLog.e(e);
            }
        });
    }
}
