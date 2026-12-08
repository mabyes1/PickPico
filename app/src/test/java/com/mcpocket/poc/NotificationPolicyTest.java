package com.mcpocket.poc;

import android.app.Application;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.content.Intent;
import com.google.firebase.messaging.RemoteMessage;
import java.util.Map;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.MockedStatic;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.util.ReflectionHelpers;
import static org.junit.Assert.*;
import static org.mockito.Mockito.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33)
public class NotificationPolicyTest {
    private Application app;
    private NotificationManager notifications;

    @Before public void setup() {
        app = RuntimeEnvironment.getApplication();
        notifications = app.getSystemService(NotificationManager.class);
    }

    private void assertQuiet(Notification notification) {
        NotificationChannel channel = notifications.getNotificationChannel(notification.getChannelId());
        assertEquals(NotificationManager.IMPORTANCE_LOW, channel.getImportance());
        assertNull(channel.getSound());
        assertFalse(channel.shouldVibrate());
        assertFalse(channel.canShowBadge());
        assertTrue((notification.flags & Notification.FLAG_ONLY_ALERT_ONCE) != 0);
        assertNull(notification.fullScreenIntent);
    }

    @Test public void upgradeCreatesQuietStatusWithoutReusingTheAudibleChannel() {
        notifications.createNotificationChannel(new NotificationChannel(
                "relay_requests", "Old requests", NotificationManager.IMPORTANCE_DEFAULT));
        Notification notification = NotificationPolicy.status(app,
                NotificationPolicy.RELAY_STATUS, "Connection", "relay_requests").build();
        assertQuiet(notification);
        assertEquals(NotificationManager.IMPORTANCE_DEFAULT,
                notifications.getNotificationChannel("relay_requests").getImportance());
    }

    @Test public void ordinaryExecKeepsItsAuditRecordWithoutRepostingTheServiceNotification() {
        McpNodeService service = Robolectric.buildService(McpNodeService.class).get();
        Notification original = NotificationPolicy.status(app,
                NotificationPolicy.RELAY_STATUS, "Connection", "relay_requests")
                .setContentText("Connected").build();
        notifications.notify(8765, original);
        WorkspaceProcesses processes = new WorkspaceProcesses(service);
        processes.recordExec("echo hello", 1L, "exit 0");
        processes.recordExec("echo again", 2L, "exit 0");
        assertEquals("Connected", shadowOf(notifications).getNotification(8765)
                .extras.getCharSequence(Notification.EXTRA_TEXT));
        assertTrue(service.getSharedPreferences(McpNodeService.PREFS, Context.MODE_PRIVATE)
                .getString(McpNodeService.KEY_RECENT, "").contains("echo again"));
    }

    @Test public void migrationPreservesAnOwnersBlockedChannel() {
        notifications.createNotificationChannel(new NotificationChannel(
                "relay_requests", "Old requests", NotificationManager.IMPORTANCE_NONE));
        Notification notification = NotificationPolicy.status(app,
                NotificationPolicy.RELAY_STATUS, "Connection", "relay_requests").build();
        assertEquals(NotificationManager.IMPORTANCE_NONE,
                notifications.getNotificationChannel(notification.getChannelId()).getImportance());
    }

    @Test public void notificationInspectionReportsTheActualOwnChannelSettings() throws Exception {
        Notification quiet = NotificationPolicy.status(app,
                NotificationPolicy.RELAY_STATUS, "Connection", "relay_requests").build();
        notifications.notify(8772, quiet);
        JSONObject inspection = ReflectionHelpers.callStaticMethod(McpNotificationListenerService.class, "toJson",
                ReflectionHelpers.ClassParameter.from(Context.class, app),
                ReflectionHelpers.ClassParameter.from(android.service.notification.StatusBarNotification.class,
                        notifications.getActiveNotifications()[0]));
        assertEquals(NotificationPolicy.RELAY_STATUS, inspection.getString("channelId"));
        assertEquals(NotificationManager.IMPORTANCE_LOW, inspection.getInt("channelImportance"));
        assertFalse(inspection.getBoolean("channelSoundEnabled"));
        assertFalse(inspection.getBoolean("channelVibrationEnabled"));
        assertTrue(inspection.getBoolean("onlyAlertOnce"));
    }

    @Test public void repeatedPushWakeStaysQuietAndStillStartsRecovery() {
        RelayMessagingService service = Robolectric.buildService(RelayMessagingService.class).create().get();
        service.getSharedPreferences(McpNodeService.PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean(McpNodeService.KEY_DESIRED_RUNNING, true).commit();
        RemoteMessage wake = mock(RemoteMessage.class);
        when(wake.getData()).thenReturn(Map.of("type", "relay_wake",
                "sentAt", Long.toString(System.currentTimeMillis())));
        when(wake.getPriority()).thenReturn(RemoteMessage.PRIORITY_HIGH);
        service.onMessageReceived(wake);
        service.onMessageReceived(wake);
        assertEquals(1, notifications.getActiveNotifications().length);
        assertQuiet(shadowOf(notifications).getNotification(8772));
        Intent recovery = shadowOf(service).getNextStartedService();
        assertNotNull(recovery);
        assertEquals(McpNodeService.ACTION_RELAY_WAKE, recovery.getAction());
    }

    @Test public void helpNeedsOneAlertAndItsCompletionIsQuiet() throws Exception {
        String requestId = "notification-policy-help";
        JSONObject request = new JSONObject().put("requestId", requestId)
                .put("status", "waiting_human").put("title", "Approve this action")
                .put("instruction", "Please choose").put("expiresAtEpochMs", System.currentTimeMillis() + 120000);
        HumanHelpStore.save(app, request);
        try (MockedStatic<AgentAttention> attention = mockStatic(AgentAttention.class)) {
            HumanHelpStore.postRequestNotification(app, request);
            HumanHelpStore.postRequestNotification(app, request);
            attention.verify(() -> AgentAttention.alert(app), times(1));
            Notification pending = shadowOf(notifications).getNotification(requestId.hashCode());
            assertEquals(NotificationManager.IMPORTANCE_HIGH,
                    notifications.getNotificationChannel(pending.getChannelId()).getImportance());
            HumanHelpStore.complete(app, requestId, "approved", "");
            assertQuiet(shadowOf(notifications).getNotification(requestId.hashCode()));
            attention.verify(() -> AgentAttention.alert(app), times(1));
        }
    }
}
