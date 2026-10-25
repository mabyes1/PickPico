package com.mcpocket.poc;

import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.PowerManager;
import com.google.firebase.messaging.FirebaseMessagingService;
import com.google.firebase.messaging.RemoteMessage;
import java.time.Instant;

public final class RelayMessagingService extends FirebaseMessagingService {
    @Override public void onNewToken(String token) {
        getSharedPreferences(McpNodeService.PREFS, MODE_PRIVATE).edit().putString("push_token", token).apply();
        // The live node picks up the refreshed token without restarting its socket.
        McpNodeService.refreshPushToken(token);
    }

    @Override public void onMessageReceived(RemoteMessage message) {
        if (!"relay_wake".equals(message.getData().get("type"))) return;
        SharedPreferences prefs = getSharedPreferences(McpNodeService.PREFS, MODE_PRIVATE);
        // An explicit STOP always wins over a delayed push.
        if (!prefs.getBoolean(McpNodeService.KEY_DESIRED_RUNNING, false)) return;
        long sentAt;
        try { sentAt = Long.parseLong(message.getData().get("sentAt")); } catch (Exception error) { return; }
        if (Math.abs(System.currentTimeMillis() - sentAt) > 60_000L) return;
        RelayPush.record(this, "lastWakeAt", Instant.now().toString());
        RelayPush.record(this, "priority", message.getPriority() == RemoteMessage.PRIORITY_HIGH ? "high" : "normal");
        NotificationManager notifications = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (notifications != null) {
            Intent open = getPackageManager().getLaunchIntentForPackage(getPackageName());
            PendingIntent tap = open == null ? null : PendingIntent.getActivity(this, 8772, open,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            // Keep FCM's user-visible receipt without sounding an alert for
            // every reconnect/tool call. No owner response is needed here.
            notifications.notify(8772, NotificationPolicy.status(this,
                            NotificationPolicy.RELAY_STATUS, "PICO 連線狀態", "relay_requests")
                    .setSmallIcon(android.R.drawable.ic_dialog_info).setContentTitle("PICO 收到遠端請求")
                    .setContentText("正在恢復連線，準備處理你的請求")
                    .setContentIntent(tap).setAutoCancel(true).setTimeoutAfter(60_000L).build());
        }
        if (message.getPriority() != RemoteMessage.PRIORITY_HIGH) {
            // A downgraded push cannot grant a foreground-service-start exemption.
            if (McpNodeService.wakeExistingRelay()) return;
            RelayPush.record(this, "error", "push_priority_lowered_open_app");
            return;
        }
        PowerManager power = (PowerManager) getSystemService(POWER_SERVICE);
        if (power != null) {
            PowerManager.WakeLock lock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MCPocket:pushWake");
            lock.setReferenceCounted(false);
            // Transfer a bounded CPU window to the foreground service. No screen wake.
            lock.acquire(30_000L);
        }
        try {
            Intent wake = new Intent(this, McpNodeService.class).setAction(McpNodeService.ACTION_RELAY_WAKE);
            startForegroundService(wake);
            RelayPush.record(this, "error", "");
        } catch (RuntimeException error) {
            RelayPush.record(this, "error", error.getClass().getSimpleName());
        }
    }
}
