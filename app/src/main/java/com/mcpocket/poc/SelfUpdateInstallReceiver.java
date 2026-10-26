package com.mcpocket.poc;

import android.app.*;
import android.content.*;
import android.content.pm.PackageInstaller;
import org.json.JSONObject;
import java.time.Instant;

public final class SelfUpdateInstallReceiver extends BroadcastReceiver {
    private static final int NOTIFICATION = 8768;
    @Override public void onReceive(Context context, Intent intent) {
        int status = intent == null ? PackageInstaller.STATUS_FAILURE
                : intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        String message = intent == null ? "Missing installer result" : intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
        JSONObject state = SelfUpdateState.read(context);
        if (intent != null && intent.hasExtra("sessionId")
                && intent.getIntExtra("sessionId", -1) != state.optInt("sessionId", -1)) return;
        boolean pending = status == PackageInstaller.STATUS_PENDING_USER_ACTION;
        boolean success = status == PackageInstaller.STATUS_SUCCESS;
        SelfUpdateState.put(state, "status", pending ? "pending_user_action" : success ? "installed" : "failed");
        SelfUpdateState.put(state, "running", pending);
        SelfUpdateState.put(state, "installerStatus", status);
        SelfUpdateState.put(state, "updatedAt", Instant.now().toString());
        if (message != null) SelfUpdateState.put(state, "message", message);
        NotificationManager notifications = context.getSystemService(NotificationManager.class);
        if (pending) {
            Intent confirmation = intent.getParcelableExtra(Intent.EXTRA_INTENT);
            if (confirmation != null) {
                confirmation.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                SelfUpdateManager.setPendingConfirmationIntent(confirmation);
                notifications.createNotificationChannel(new NotificationChannel("mcpocket_self_update", "PickPico updates", NotificationManager.IMPORTANCE_HIGH));
                PendingIntent open = PendingIntent.getActivity(context, NOTIFICATION, confirmation,
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
                notifications.notify(NOTIFICATION, new Notification.Builder(context, "mcpocket_self_update")
                        .setSmallIcon(android.R.drawable.stat_sys_download_done).setContentTitle("PickPico update ready")
                        .setContentText("Tap to confirm the Android app update").setContentIntent(open).setAutoCancel(true).build());
                SelfUpdateState.put(state, "confirmationNotification", true);
            }
        } else {
            notifications.cancel(NOTIFICATION);
            SelfUpdateState.put(state, "completedAt", Instant.now().toString());
            if (success) SelfUpdateState.candidateFile(context).delete();
            SelfUpdateManager.markFinished();
        }
        SelfUpdateState.write(context, state);
    }
}
