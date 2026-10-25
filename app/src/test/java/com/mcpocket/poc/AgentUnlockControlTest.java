package com.mcpocket.poc;

import android.app.AlarmManager;
import android.app.KeyguardManager;
import android.app.NotificationManager;
import android.app.admin.DevicePolicyManager;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Looper;
import android.provider.Settings;
import java.time.Duration;
import org.junit.Before;
import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.LooperMode;
import org.robolectric.util.ReflectionHelpers;
import static org.robolectric.Shadows.shadowOf;
import static org.junit.Assert.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33)
@LooperMode(LooperMode.Mode.PAUSED)
public class AgentUnlockControlTest {
    private AgentUnlockControl control;
    private Context context;
    private KeyguardManager keyguard;
    private DevicePolicyManager policy;
    @Before public void setup() {
        context = spy(new android.content.ContextWrapper(RuntimeEnvironment.getApplication()));
        doReturn(context).when(context).getApplicationContext();
        doReturn(PackageManager.PERMISSION_GRANTED).when(context).checkSelfPermission(ExtendUnlockControl.PERMISSION);
        keyguard = mock(KeyguardManager.class); policy = mock(DevicePolicyManager.class);
        doReturn(keyguard).when(context).getSystemService(KeyguardManager.class);
        doReturn(policy).when(context).getSystemService(DevicePolicyManager.class);
        AlarmManager alarms = mock(AlarmManager.class);
        doReturn(alarms).when(context).getSystemService(AlarmManager.class);
        doReturn(mock(NotificationManager.class)).when(context).getSystemService(NotificationManager.class);
        Settings.Global.putInt(context.getContentResolver(), Settings.Global.BOOT_COUNT, 1);
        Settings.Secure.putLong(context.getContentResolver(), ExtendUnlockControl.KEY_LOCK_AFTER_TIMEOUT, 5000);
        ReflectionHelpers.setStaticField(AgentUnlockControl.class, "instance", null);
        ReflectionHelpers.setStaticField(McpNodeService.class, "nodeActive", true);
        control = AgentUnlockControl.get(context);
    }
    @After public void cleanup() {
        control.revoke("test_cleanup");
        ReflectionHelpers.setStaticField(AgentUnlockControl.class, "instance", null);
        ReflectionHelpers.setStaticField(McpNodeService.class, "nodeActive", false);
    }
    @Test public void nativeAuthenticationExtendsUnlockWithoutStoringCredentials() throws Exception {
        control.acceptOwnerAuthentication("biometric");
        assertTrue(control.active()); assertFalse(control.status().getBoolean("credentialsStored"));
        assertEquals("biometric", control.status().getString("authenticationMethod"));
        assertEquals(900000, Settings.Secure.getLong(context.getContentResolver(), ExtendUnlockControl.KEY_LOCK_AFTER_TIMEOUT));
        assertFalse(context.getSharedPreferences("agent_unlock_control", 0).getAll().keySet().stream().anyMatch(k -> k.contains("pin")));
        verifyNoInteractions(policy);
    }
    @Test public void expiryRestoresSettingsWithoutExplicitlyLocking() throws Exception {
        control.acceptOwnerAuthentication("biometric");
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(15));
        assertFalse(control.active());
        assertEquals(5000, Settings.Secure.getLong(context.getContentResolver(), ExtendUnlockControl.KEY_LOCK_AFTER_TIMEOUT));
        verify(policy, never()).lockNow();
    }
    @Test public void restartKeepsOnlyTheOriginalRemainingTime() throws Exception {
        control.acceptOwnerAuthentication("biometric");
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(14));
        ReflectionHelpers.setStaticField(AgentUnlockControl.class, "instance", null);
        control = AgentUnlockControl.get(context);
        assertTrue(control.active()); assertEquals(60000, control.remainingMs());
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(1));
        assertFalse(control.active()); verifyNoInteractions(policy);
    }
    @Test public void ongoingWorkKeepsOneSessionBeyondFifteenMinutesAndAcrossRestart() throws Exception {
        control.acceptOwnerAuthentication("biometric");
        String session = control.status().getString("sessionId");
        for (int i = 0; i < 4; i++) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(10));
            control.keepWorking();
        }
        ((android.os.Handler) ReflectionHelpers.getField(control, "handler")).removeCallbacksAndMessages(null);
        ReflectionHelpers.setStaticField(AgentUnlockControl.class, "instance", null);
        control = AgentUnlockControl.get(context);
        assertEquals(session, control.status().getString("sessionId"));
        assertEquals(900000, control.remainingMs());
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(15));
        control.keepWorking();
        assertFalse(control.active()); assertEquals("", control.status().getString("sessionId"));
        verifyNoInteractions(policy);
    }
    @Test public void taskProgressRenewsButStatusDoesNot() throws Exception {
        control.acceptOwnerAuthentication("biometric");
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(10));
        McpNodeService service = org.robolectric.Robolectric.buildService(McpNodeService.class).get();
        service.onAgentTasksChanged(1); shadowOf(Looper.getMainLooper()).idle();
        assertEquals(900000, control.remainingMs());
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(10));
        control.status(); assertEquals(300000, control.remainingMs());
        control.revoke("owner_cancel"); control.keepWorking(); assertFalse(control.active());
    }
    @Test public void fingerprintRequestReturnsImmediatelyAndRemainsUsable() throws Exception {
        McpNodeService service = org.robolectric.Robolectric.buildService(McpNodeService.class).get();
        org.json.JSONObject result = service.phoneUnlock(new org.json.JSONObject().put("action", "request"), 1);
        assertEquals("pending_user_action", result.getString("status"));
        assertTrue(control.ownerRequestWaiting()); assertFalse(control.active());
        control.acceptOwnerAuthentication("biometric");
        assertTrue(control.active()); assertFalse(control.ownerRequestWaiting());
    }
    @Test public void exactAlarmPermissionIsOptionalForOwnerAuthentication() {
        AlarmManager alarms = context.getSystemService(AlarmManager.class);
        control.acceptOwnerAuthentication("biometric"); assertTrue(control.active());
        verify(alarms).setAndAllowWhileIdle(eq(AlarmManager.ELAPSED_REALTIME_WAKEUP), anyLong(), any(android.app.PendingIntent.class));
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(15));
        assertFalse(control.active()); verifyNoInteractions(policy);
    }
    @Test public void rebootDoesNotRestoreAnOldAuthorization() {
        control.acceptOwnerAuthentication("biometric");
        Settings.Global.putInt(context.getContentResolver(), Settings.Global.BOOT_COUNT, 2);
        ReflectionHelpers.setStaticField(AgentUnlockControl.class, "instance", null);
        control = AgentUnlockControl.get(context);
        assertFalse(control.active()); verifyNoInteractions(policy);
    }
    @Test public void revokeDoesNotLockTheOwnerPhone() {
        control.acceptOwnerAuthentication("biometric"); control.revoke("owner_cancel");
        assertFalse(control.active()); verify(policy, never()).lockNow();
    }
    @Test public void secureLockedDeviceCannotGrantFromACallbackAlone() {
        when(keyguard.isDeviceLocked()).thenReturn(true);
        assertThrows(IllegalStateException.class, () -> control.acceptOwnerAuthentication("biometric"));
        assertFalse(control.active());
    }
    @Test public void missingUnlockExtensionPermissionPreventsAnIncompleteGrant() {
        doReturn(PackageManager.PERMISSION_DENIED).when(context).checkSelfPermission(ExtendUnlockControl.PERMISSION);
        assertThrows(IllegalStateException.class, () -> control.acceptOwnerAuthentication("biometric"));
        assertFalse(control.active());
    }
    @Test public void finishingLastTaskKeepsSessionForTheNextTask() {
        control.acceptOwnerAuthentication("biometric");
        McpNodeService service = org.robolectric.Robolectric.buildService(McpNodeService.class).get();
        service.onAgentTasksChanged(1); shadowOf(Looper.getMainLooper()).idle();
        service.onAgentTasksChanged(0); shadowOf(Looper.getMainLooper()).idle();
        assertTrue(control.active()); verifyNoInteractions(policy);
    }
    @Test public void idleGapsAndEarlyAlarmKeepTheFullSession() {
        control.acceptOwnerAuthentication("biometric");
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(14));
        control.alarmFired(); assertTrue(control.active());
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(1));
        assertFalse(control.active());
    }
    @Test public void ownerCanDisableRequestsAndAgentCannotReenableThem() {
        control.setRequestsAllowed(false); control.requestOwner();
        assertFalse(control.ownerRequestWaiting());
        assertThrows(IllegalStateException.class, () -> control.acceptOwnerAuthentication("biometric"));
        assertFalse(control.active());
    }
    @Test public void requestTimeoutKeepsTheOwnerEntryUntilCancelled() {
        NotificationManager notifications = context.getSystemService(NotificationManager.class);
        control.requestOwner(); control.finishOwnerRequest();
        assertFalse(control.ownerRequestWaiting()); verify(notifications, never()).cancel(anyInt());
        control.declineOwner(); verify(notifications).cancel(anyInt());
    }
}
