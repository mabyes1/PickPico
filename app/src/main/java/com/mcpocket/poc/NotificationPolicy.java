package com.mcpocket.poc;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.service.notification.StatusBarNotification;

/** Background progress is visible without asking the owner to interrupt their day. */
final class NotificationPolicy {
    static final String RELAY_STATUS = "relay_status_v2";
    static final String UNLOCK_STATUS = "agent_unlock_status";
    static final String HELP_STATUS = "mcpocket_human_help_status";

    private NotificationPolicy() { }

    static Notification.Builder status(Context context, String channelId, String name, String legacyId) {
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        NotificationChannel legacy = manager.getNotificationChannel(legacyId);
        // A new channel is necessary: Android keeps the sound/importance of an
        // existing channel across upgrades. Preserve an explicit owner opt-out.
        int importance = legacy != null && legacy.getImportance() == NotificationManager.IMPORTANCE_NONE
                ? NotificationManager.IMPORTANCE_NONE : NotificationManager.IMPORTANCE_LOW;
        NotificationChannel channel = new NotificationChannel(channelId, name, importance);
        channel.setDescription("Background progress and results that do not need a response");
        channel.setSound(null, null);
        channel.enableVibration(false);
        channel.setShowBadge(false);
        manager.createNotificationChannel(channel);
        return new Notification.Builder(context, channelId)
                .setOnlyAlertOnce(true)
                .setPriority(Notification.PRIORITY_LOW)
                .setCategory(Notification.CATEGORY_STATUS);
    }

    static boolean isActive(NotificationManager manager, int id) {
        StatusBarNotification[] active = manager.getActiveNotifications();
        if (active == null) return false;
        for (StatusBarNotification notification : active) {
            if (notification.getId() == id && notification.getTag() == null) return true;
        }
        return false;
    }
}
