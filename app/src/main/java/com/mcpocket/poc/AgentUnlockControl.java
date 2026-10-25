package com.mcpocket.poc;

import android.app.AlarmManager;
import android.app.KeyguardManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import java.util.UUID;
import org.json.JSONException;
import org.json.JSONObject;

/** Native owner authentication starts a work session; no credentials are retained. */
final class AgentUnlockControl {
    private static final String PREFS = "agent_unlock_control";
    private static final int NOTIFICATION = 8771;
    private static AgentUnlockControl instance;
    private final Context context;
    private final AgentUnlockLease lease = new AgentUnlockLease();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable expiry = this::checkExpiry;
    private String authenticationMethod = "none", lastReason = "not_authorized", sessionId = "";
    private int pendingOwnerRequests;
    private boolean ownerDeclined;

    static synchronized AgentUnlockControl get(Context context) {
        if (instance == null) instance = new AgentUnlockControl(context.getApplicationContext());
        return instance;
    }
    private AgentUnlockControl(Context context) {
        this.context = context;
        long now = SystemClock.elapsedRealtime(), at = prefs().getLong("granted_at", -1);
        if (enabled() && boot() >= 0 && prefs().getInt("boot", -1) == boot() && at >= 0 && now >= at && now - at < AgentUnlockLease.IDLE_MS) {
            lease.grant(at); authenticationMethod = prefs().getString("authentication", "system_unlock");
            sessionId = prefs().getString("session_id", UUID.randomUUID().toString());
            prefs().edit().putString("session_id", sessionId).commit();
            lastReason = "session_restored";
            if (ExtendUnlockControl.apply(context, lease.remaining(now))) {
                scheduleExpiry(); showNotification(true); return;
            }
        }
        lease.clear();
        prefs().edit().remove("granted_at").remove("deadline").remove("generation").remove("relock_pending").remove("session_id").apply();
        ExtendUnlockControl.release(context);
    }
    private SharedPreferences prefs() { return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE); }
    private int boot() { return Settings.Global.getInt(context.getContentResolver(), Settings.Global.BOOT_COUNT, -1); }
    boolean enabled() { return prefs().getBoolean("enabled", false); }
    boolean requestsAllowed() { return !prefs().getBoolean("requests_blocked", false); }
    synchronized void setRequestsAllowed(boolean allowed) {
        prefs().edit().putBoolean("requests_blocked", !allowed).commit();
        if (!allowed) { declineOwner(); setEnabled(false); }
    }
    synchronized void setEnabled(boolean enabled) {
        if (!enabled) revoke("disabled_by_owner");
        prefs().edit().putBoolean("enabled", enabled).commit();
    }
    synchronized boolean active() { checkExpiry(); return lease.active(SystemClock.elapsedRealtime()); }
    synchronized long remainingMs() { checkExpiry(); return lease.remaining(SystemClock.elapsedRealtime()); }
    boolean needsAuthentication() {
        KeyguardManager keyguard = context.getSystemService(KeyguardManager.class);
        return !active() || keyguard == null || keyguard.isDeviceLocked();
    }
    /** Called only by the local activity after Android reports successful authentication. */
    synchronized void acceptOwnerAuthentication(String method) {
        KeyguardManager keyguard = context.getSystemService(KeyguardManager.class);
        if (!requestsAllowed() || keyguard == null || keyguard.isDeviceLocked())
            throw new IllegalStateException("Complete Android authentication first");
        if (!ExtendUnlockControl.hasPermission(context) || !McpNodeService.isNodeRunning())
            throw new IllegalStateException("Enable unlock extension and start PickPico first");
        long now = SystemClock.elapsedRealtime();
        pendingOwnerRequests = 0; lease.grant(now); authenticationMethod = method; lastReason = "owner_authenticated"; sessionId = UUID.randomUUID().toString();
        prefs().edit().putBoolean("enabled", true).putLong("granted_at", now)
                .putInt("boot", boot()).putString("authentication", method).putString("session_id", sessionId).commit();
        try {
            if (!ExtendUnlockControl.apply(context, AgentUnlockLease.IDLE_MS)) throw new IllegalStateException("Unlock extension unavailable");
            scheduleExpiry(); showNotification(true);
        } catch (RuntimeException error) { revoke("session_setup_failed"); throw error; }
    }
    synchronized void keepWorking() {
        if (!active()) return;
        long now = SystemClock.elapsedRealtime();
        lease.grant(now); prefs().edit().putLong("granted_at", now).commit(); scheduleExpiry();
    }
    synchronized void checkExpiry() {
        if (prefs().contains("granted_at") && (!enabled() || !ExtendUnlockControl.hasPermission(context)
                || !lease.active(SystemClock.elapsedRealtime()))) revoke("authorization_expired");
    }
    synchronized void revoke(String reason) {
        lease.clear(); authenticationMethod = "none"; sessionId = ""; lastReason = reason;
        handler.removeCallbacks(expiry);
        AlarmManager alarms = context.getSystemService(AlarmManager.class);
        if (alarms != null) alarms.cancel(alarmIntent());
        cancelNotification();
        prefs().edit().remove("granted_at").remove("deadline").remove("boot").remove("authentication")
                .remove("generation").remove("relock_pending").remove("session_id").commit();
        ExtendUnlockControl.release(context);
    }
    synchronized void alarmFired() { checkExpiry(); if (active()) scheduleExpiry(); }
    private PendingIntent alarmIntent() {
        return PendingIntent.getBroadcast(context, NOTIFICATION, new Intent(context, AgentUnlockExpiryReceiver.class),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }
    private void scheduleExpiry() {
        long remaining = lease.remaining(SystemClock.elapsedRealtime());
        prefs().edit().putLong("deadline", SystemClock.elapsedRealtime() + remaining).commit();
        AlarmManager alarms = context.getSystemService(AlarmManager.class);
        long deadline = SystemClock.elapsedRealtime() + remaining;
        if (alarms != null) alarms.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, deadline, alarmIntent());
        handler.removeCallbacks(expiry); handler.postDelayed(expiry, Math.max(1, remaining));
    }
    boolean tryUnlock() {
        KeyguardManager keyguard = context.getSystemService(KeyguardManager.class);
        if (!active() || keyguard == null || keyguard.isDeviceLocked()) return false;
        if (keyguard.isKeyguardLocked()) {
            context.startActivity(new Intent(context, HyperUnlockActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            for (int i = 0; i < 30 && keyguard.isKeyguardLocked(); i++) {
                RelayRequestScope.checkCurrent(); SystemClock.sleep(100);
            }
        }
        return !keyguard.isKeyguardLocked() && !keyguard.isDeviceLocked();
    }
    synchronized void requestOwner() {
        if (!requestsAllowed()) return;
        boolean first = pendingOwnerRequests++ == 0;
        boolean posted = NotificationPolicy.isActive(context.getSystemService(NotificationManager.class), NOTIFICATION);
        if (first) ownerDeclined = false;
        showNotification(false);
        if (first) handler.post(() -> {
            synchronized (this) { if (!ownerRequestWaiting() || !needsAuthentication()) return; }
            if (!posted) AgentAttention.nudge(context);
            try { context.startActivity(new Intent(context, AgentUnlockActivity.class)
                    .putExtra(AgentUnlockActivity.EXTRA_REQUEST, true)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP)); }
            catch (RuntimeException ignored) { }
        });
    }
    synchronized boolean ownerRequestWaiting() { return pendingOwnerRequests > 0 && !ownerDeclined && requestsAllowed(); }
    synchronized void declineOwner() { pendingOwnerRequests = 0; ownerDeclined = true; cancelNotification(); }
    synchronized void finishOwnerRequest() { pendingOwnerRequests = Math.max(0, pendingOwnerRequests - 1); }
    private void cancelNotification() { context.getSystemService(NotificationManager.class).cancel(NOTIFICATION); }
    private void showNotification(boolean granted) {
        NotificationManager notifications = context.getSystemService(NotificationManager.class);
        if (!granted) notifications.createNotificationChannel(new NotificationChannel("agent_unlock", "Agent 解鎖要求", NotificationManager.IMPORTANCE_HIGH));
        PendingIntent open = PendingIntent.getActivity(context, NOTIFICATION, new Intent(context, AgentUnlockActivity.class)
                        .putExtra(AgentUnlockActivity.EXTRA_REQUEST, !granted), PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder builder = granted
                ? NotificationPolicy.status(context, NotificationPolicy.UNLOCK_STATUS, "Agent 操作狀態", "agent_unlock")
                : new Notification.Builder(context, "agent_unlock").setOnlyAlertOnce(true);
        builder.setSmallIcon(android.R.drawable.ic_lock_lock).setContentIntent(open)
                .setVisibility(Notification.VISIBILITY_PUBLIC).setOngoing(granted)
                .setContentTitle(granted ? "Agent 操作授權中" : "使用指紋讓 Agent 接著做")
                .setContentText(granted ? "工作中接續解鎖；閒置 15 分鐘結束。點此停止。" : "由 Android 驗證，不需在 PICO 輸入 PIN。");
        if (granted) builder.addAction(new Notification.Action.Builder(null, "結束授權", PendingIntent.getBroadcast(context, 8772,
                new Intent(context, AgentUnlockExpiryReceiver.class).setAction("revoke"), PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE)).build());
        notifications.notify(NOTIFICATION, builder.build());
    }
    synchronized JSONObject status() throws JSONException {
        return new JSONObject().put("enabled", enabled()).put("requestsAllowed", requestsAllowed())
                .put("authorized", active()).put("remainingMs", remainingMs()).put("idleTimeoutSeconds", 900).put("sessionId", sessionId)
                .put("authenticationMethod", authenticationMethod).put("credentialsStored", false)
                .put("ownerRequestWaiting", ownerRequestWaiting())
                .put("unlockExtensionAvailable", ExtendUnlockControl.hasPermission(context))
                .put("lastReason", lastReason).put("scope", "all_authenticated_clients_of_this_phone")
                .put("next", "request: authenticate once for this work; commands/task activity renew the idle window; revoke ends the session.");
    }
}
