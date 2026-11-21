package com.mcpocket.poc;

import android.Manifest;
import android.app.ActivityManager;
import android.app.KeyguardManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.app.admin.DevicePolicyManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.Ringtone;
import android.media.RingtoneManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.StatFs;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.provider.Settings;
import android.system.Os;
import android.system.OsConstants;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.graphics.PixelFormat;

import org.json.JSONException;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

public final class McpNodeService extends Service implements McpToolActions {
    public static final String ACTION_RELAY_WAKE = "com.mcpocket.poc.action.RELAY_WAKE";
    private static volatile McpNodeService activeInstance;

    static void refreshPushToken(String token) {
        McpNodeService service = activeInstance;
        if (service != null && service.relayClient != null) service.relayClient.registerPushToken(token);
    }

    static boolean wakeExistingRelay() {
        McpNodeService service = activeInstance;
        if (service == null || service.relayClient == null || !service.nodeActive) return false;
        service.relayClient.wakeFromPush();
        return true;
    }
    public static final String ACTION_START = "com.mcpocket.poc.action.START";
    public static final String ACTION_STOP = "com.mcpocket.poc.action.STOP";
    public static final String ACTION_RESET_RELAY_IDENTITY = "com.mcpocket.poc.action.RESET_RELAY_IDENTITY";
    public static final String ACTION_REFRESH_MEDIA_FOREGROUND = "com.mcpocket.poc.action.REFRESH_MEDIA_FOREGROUND";
    public static final String ACTION_REFRESH_PICO_ORB = "com.mcpocket.poc.action.REFRESH_PICO_ORB";
    public static final String ACTION_REFRESH_BUTTON_PAD = "com.mcpocket.poc.action.REFRESH_BUTTON_PAD";
    public static final String EXTRA_TOKEN = "token";
    public static final String EXTRA_ENABLE_MEDIA_FGS = "enableMediaForegroundCapabilities";

    public static final String PREFS = "mcpocket_node";
    public static final String KEY_RUNNING = "running";
    public static final String KEY_DESIRED_RUNNING = "desired_running";
    public static final String KEY_MEDIA_FOREGROUND_REQUESTED = "media_foreground_requested";
    public static final String KEY_ENDPOINT = "endpoint";
    public static final String KEY_REMOTE_ENDPOINT = "remote_endpoint";
    public static final String KEY_RELAY_BASE_URL = "relay_base_url";
    public static final String KEY_RELAY_STATUS = "relay_status";
    private static final String KEY_RELAY_HEARTBEAT = "relay_heartbeat_elapsed";

    static String relayStatus(SharedPreferences prefs) {
        String status = prefs.getString(KEY_RELAY_STATUS, "disabled");
        long age = SystemClock.elapsedRealtime() - prefs.getLong(KEY_RELAY_HEARTBEAT, -1L);
        if ("connected".equals(status) && (age < 0 || age > 35_000L
                || !prefs.contains(KEY_RELAY_HEARTBEAT))) return "stale";
        return status;
    }
    public static final String KEY_TOKEN = "token";
    public static final String KEY_RECENT = "recent";
    public static final String KEY_CALL_COUNT = "call_count";
    public static final String KEY_ERROR = "error";

    private static final int PORT = 8765;
    private static final int NOTIFICATION_ID = 8765;
    private static final String CHANNEL_ID = "mcpocket_node";
    private static final int UNLOCK_NOTIFICATION_ID = 8769;
    private static final String UNLOCK_CHANNEL_ID = "mcpocket_unlock_requests";
    // Agents give up on a tool call after roughly a minute, so answer UNLOCK_REQUIRED before that.
    static final long DEFAULT_UNLOCK_WAIT_MS = 45_000L;
    private static final int MAX_PROCESS_SESSIONS = 20;
    private static final long AUTO_UPDATE_INITIAL_DELAY_MS = 10_000L;
    private static final long AUTO_UPDATE_INTERVAL_MS = TimeUnit.MINUTES.toMillis(5L);
    private static volatile boolean nodeActive;

    private McpHttpServer server;
    private String endpoint = "";
    private long startedElapsed;
    private String nodeStartedAt = "";
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Runnable ringStopRunnable = this::stopAlertSound;
    private final AtomicBoolean autoUpdateCheckRunning = new AtomicBoolean(false);
    private final Runnable autoUpdateCheckRunnable = this::runAutoUpdateCheck;
    private final LinkedHashMap<String, ProcessSession> processSessions = new LinkedHashMap<>();
    private Ringtone activeRing;
    private int previousAlarmVolume = -1;
    private AndroidDeviceCapabilities deviceCapabilities;
    private boolean mediaForegroundRequested;
    private PowerManager.WakeLock agentScreenWakeLock;
    private final AgentScreenLease agentScreenLease = new AgentScreenLease();
    private volatile int awakeTaskCount;
    volatile long unlockWaitTimeoutMs = DEFAULT_UNLOCK_WAIT_MS;
    // Loopback server recovery must not orphan task IDs or their screen holds.
    private final AgentTaskRuntime agentTasks = new AgentTaskRuntime(this::onAgentTasksChanged);
    @Override public AgentTaskRuntime agentTaskRuntime() { return agentTasks; }
    private boolean agentScreenDestroyed;
    private final Runnable agentScreenRetryRunnable = this::refreshAgentScreenAwakeState;
    private WindowManager agentScreenWindowManager;
    private View agentScreenKeepAwakeView;
    private final Runnable agentScreenIdleReleaseRunnable = this::refreshAgentScreenAwakeState;
    private final Runnable agentTaskExpiryRunnable = this::expireIdleTasks;
    private final android.content.BroadcastReceiver screenStateReceiver = new android.content.BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            String action = intent == null ? null : intent.getAction();
            if (Intent.ACTION_USER_PRESENT.equals(action)) {
                cancelUnlockNotification();
                postAgentScreenAction(McpNodeService.this::refreshAgentScreenAwakeState);
            } else if (Intent.ACTION_SCREEN_ON.equals(action)) {
                postAgentScreenAction(McpNodeService.this::refreshAgentScreenAwakeState);
            } else if (Intent.ACTION_SCREEN_OFF.equals(action)) {
                postAgentScreenAction(() -> {
                    releaseAgentScreenKeepAwakeWindow();
                    releaseAgentScreenLease();
                });
            }
        }
    };
    private RelayClient relayClient;
    private BleButtonBridge buttonBridge;
    private PicoOrbOverlayController picoOrbOverlay;
    private HumanHelpDelivery humanHelpDelivery;

    @Override
    public void onCreate() {
        super.onCreate();
        HomePulse.reset();
        DeveloperOptionsControl.watch(this);
        AgentUnlockControl.get(this).checkExpiry();
        createNotificationChannel();
        android.content.IntentFilter screenFilter = new android.content.IntentFilter(Intent.ACTION_USER_PRESENT);
        screenFilter.addAction(Intent.ACTION_SCREEN_ON);
        screenFilter.addAction(Intent.ACTION_SCREEN_OFF);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(screenStateReceiver, screenFilter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(screenStateReceiver, screenFilter);
        }
        deviceCapabilities = new AndroidDeviceCapabilities(this, workspaceRoot());
        buttonBridge = new BleButtonBridge(this);
        picoOrbOverlay = new PicoOrbOverlayController(this, this::picoOrbSnapshot);
        picoOrbOverlay.start();
        humanHelpDelivery = new HumanHelpDelivery(this);
        humanHelpDelivery.start();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        activeInstance = this;
        if (intent != null && ACTION_RELAY_WAKE.equals(intent.getAction())) {
            SharedPreferences saved = getSharedPreferences(PREFS, MODE_PRIVATE);
            if (!saved.getBoolean(KEY_DESIRED_RUNNING, false)) { stopSelf(); return START_NOT_STICKY; }
            if (nodeActive) {
                startAsForeground("PICO 收到遠端請求");
                if (relayClient != null) relayClient.wakeFromPush();
                return START_STICKY;
            }
            intent = new Intent(this, McpNodeService.class).setAction(ACTION_START)
                    .putExtra(EXTRA_TOKEN, saved.getString(KEY_TOKEN, ""))
                    .putExtra(EXTRA_ENABLE_MEDIA_FGS, false);
        }
        if (intent == null) {
            SharedPreferences saved = getSharedPreferences(PREFS, MODE_PRIVATE);
            if (!saved.getBoolean(KEY_DESIRED_RUNNING, false)) { stopSelf(); return START_NOT_STICKY; }
            intent = new Intent(this, McpNodeService.class).setAction(ACTION_START)
                    .putExtra(EXTRA_TOKEN, saved.getString(KEY_TOKEN, ""))
                    .putExtra(EXTRA_ENABLE_MEDIA_FGS, false);
        }
        String action = intent == null ? null : intent.getAction();
        if (ACTION_RESET_RELAY_IDENTITY.equals(action)) {
            resetRelayIdentity(this);
            if (nodeActive) {
                startRelayIfConfigured();
            }
            return nodeActive ? START_STICKY : START_NOT_STICKY;
        }
        if (ACTION_STOP.equals(action)) {
            getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                    .putBoolean(KEY_DESIRED_RUNNING, false)
                    .putBoolean(KEY_MEDIA_FOREGROUND_REQUESTED, false)
                    .apply();
            stopNode();
            return START_NOT_STICKY;
        }
        if (ACTION_REFRESH_MEDIA_FOREGROUND.equals(action)) {
            if (server != null && nodeActive) {
                mediaForegroundRequested = true;
                getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                        .putBoolean(KEY_MEDIA_FOREGROUND_REQUESTED, true)
                        .apply();
                try {
                    startAsForeground("Listening on " + endpoint);
                } catch (RuntimeException error) {
                    // Android can reject while-in-use access during an activity transition.
                    // Keep the existing node alive; discovery reads the actual service types
                    // and will continue reporting setup_required until a later refresh succeeds.
                    android.util.Log.w("PickPico", "Media foreground refresh was declined", error);
                }
            }
            return nodeActive ? START_STICKY : START_NOT_STICKY;
        }
        if (ACTION_REFRESH_PICO_ORB.equals(action)) {
            if (picoOrbOverlay != null) picoOrbOverlay.refreshNow();
            return nodeActive ? START_STICKY : START_NOT_STICKY;
        }
        if (ACTION_REFRESH_BUTTON_PAD.equals(action)) {
            if (buttonBridge != null) {
                if (intent.getBooleanExtra("searchNow", false)) buttonBridge.stop();
                if (McpocketPolicySettings.isButtonPadEnabled(this)) buttonBridge.start();
                else buttonBridge.stop();
            }
            return nodeActive ? START_STICKY : START_NOT_STICKY;
        }
        if (!ACTION_START.equals(action) || server != null || nodeActive) {
            return nodeActive ? START_STICKY : START_NOT_STICKY;
        }

        String token = intent.getStringExtra(EXTRA_TOKEN);
        if (TextUtils.isEmpty(token)) {
            recordFailure("Missing bearer token");
            stopSelf();
            return START_NOT_STICKY;
        }

        mediaForegroundRequested = intent.getBooleanExtra(EXTRA_ENABLE_MEDIA_FGS, false);
        nodeActive = true;
        if (picoOrbOverlay != null) picoOrbOverlay.refreshNow();
        startAsForeground("Starting local MCP server…");
        try {
            endpoint = "http://" + findLanAddress() + ":" + PORT + "/mcp";
            server = new McpHttpServer(PORT, token, this);
            server.start();
            startedElapsed = SystemClock.elapsedRealtime();
            nodeStartedAt = Instant.now().toString();
            getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                    .putBoolean(KEY_RUNNING, true)
                    .putBoolean(KEY_DESIRED_RUNNING, true)
                    .putBoolean(KEY_MEDIA_FOREGROUND_REQUESTED, mediaForegroundRequested)
                    .putString(KEY_ENDPOINT, endpoint)
                    .putString(KEY_TOKEN, token)
                    .putString(KEY_RECENT, "Node started at " + Instant.now())
                    .putLong(KEY_CALL_COUNT, 0L)
                    .remove(KEY_ERROR)
                    .apply();
            startRelayIfConfigured();
            if (buttonBridge != null) {
                buttonBridge.start();
            }
            updateNotification("Listening on " + endpoint);
            scheduleAutoUpdateCheck(AUTO_UPDATE_INITIAL_DELAY_MS);
        } catch (Exception error) {
            nodeActive = false;
            if (server != null) {
                server.stop();
                server = null;
            }
            recordFailure(error.getClass().getSimpleName() + ": " + error.getMessage());
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
        }
        return nodeActive ? START_STICKY : START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        AgentUnlockControl.get(this).revoke("service_stopped");
        if (activeInstance == this) activeInstance = null;
        nodeActive = false;
        HomePulse.reset();
        agentScreenDestroyed = true;
        mainHandler.removeCallbacks(agentScreenRetryRunnable);
        mainHandler.removeCallbacks(autoUpdateCheckRunnable);
        mainHandler.removeCallbacks(agentScreenIdleReleaseRunnable);
        mainHandler.removeCallbacks(agentTaskExpiryRunnable);
        cancelUnlockNotification();
        try {
            unregisterReceiver(screenStateReceiver);
        } catch (RuntimeException ignored) {
        }
        agentScreenLease.reset();
        ExtendUnlockControl.release(this);
        releaseAgentScreenKeepAwakeWindow();
        releaseAgentScreenLease();
        if (humanHelpDelivery != null) humanHelpDelivery.stop();
        if (picoOrbOverlay != null) {
            picoOrbOverlay.destroy();
            picoOrbOverlay = null;
        }
        stopAlertSound();
        stopAllProcessSessions();
        if (buttonBridge != null) {
            buttonBridge.stop();
            buttonBridge = null;
        }
        if (deviceCapabilities != null) {
            deviceCapabilities.shutdown();
            deviceCapabilities = null;
        }
        stopRelay();
        if (server != null) {
            server.stop();
            server = null;
        }
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(KEY_RUNNING, false).apply();
        super.onDestroy();
    }

    private HomePulse.Snapshot picoOrbSnapshot() {
        SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        boolean relayConfigured = !TextUtils.isEmpty(prefs.getString(KEY_RELAY_BASE_URL, ""));
        JSONObject pending = null;
        try {
            pending = HumanHelpStore.latestWaiting(this);
        } catch (Exception ignored) {
        }
        return HomePulse.snapshot(AppLanguage.wrap(this), nodeActive, relayConfigured, relayStatus(prefs), pending, System.currentTimeMillis());
    }

    private boolean isKeyguardLocked() {
        KeyguardManager keyguard = (KeyguardManager) getSystemService(KEYGUARD_SERVICE);
        return keyguard != null && keyguard.isKeyguardLocked();
    }

    @Override
    public void onAgentCommandDispatched(String commandId, String agent) {
        try {
            if (!commandId.endsWith(".status") && !"phone.unlock".equals(commandId)) AgentUnlockControl.get(this).keepWorking();
            agentTasks.touch(agent, System.currentTimeMillis());
            postAgentScreenAction(() -> {
                agentScreenLease.touchTask(SystemClock.elapsedRealtime());
                refreshAgentScreenAwakeState();
            });
            scheduleTaskIdleExpiryCheck();
        } catch (Exception ignored) {
        }
    }

    @Override
    public JSONObject awaitUnlockIfRequired(
            String commandId,
            String description,
            JSONObject arguments,
            long callCount) throws JSONException {
        ScreenPolicy.Tier tier = ScreenPolicy.tier(commandId, arguments);
        if (tier == ScreenPolicy.Tier.BACKGROUND) {
            return null;
        }
        boolean needsInteractiveDisplay = tier == ScreenPolicy.Tier.INTERACTIVE_UNLOCKED;
        if (!isKeyguardLocked()) {
            if (needsInteractiveDisplay) {
                ensureInteractiveDisplay(callCount);
            }
            postAgentScreenAction(this::refreshAgentScreenAwakeState);
            return null;
        }

        long waitStarted = SystemClock.elapsedRealtime();
        AgentUnlockControl temporaryUnlock = AgentUnlockControl.get(this);
        boolean sessionMode = temporaryUnlock.enabled() && temporaryUnlock.requestsAllowed()
                && KeyguardTrust.current(this) != KeyguardTrust.State.TRUSTED_DISMISSIBLE;
        boolean ownerRequest = sessionMode && temporaryUnlock.needsAuthentication();
        long deadline = waitStarted + Math.max(0L, unlockWaitTimeoutMs);
        // Keep Samsung's unlock screen visible for the wait, with one owner
        // alert. Waiting is not a reason to buzz again every twelve seconds.
        PowerManager.WakeLock screenHold = holdScreenForUnlock(Math.max(0L, unlockWaitTimeoutMs) + 3000L);
        if (ownerRequest) temporaryUnlock.requestOwner();
        else if (!sessionMode) requestOwnerUnlock(commandId, description);
        try {
            while (isKeyguardLocked() && SystemClock.elapsedRealtime() < deadline) {
                if (Thread.currentThread().isInterrupted()) break;
                RelayRequestScope.checkCurrent();
                if (ownerRequest && !temporaryUnlock.ownerRequestWaiting()) break;
                if (sessionMode && temporaryUnlock.active() && !temporaryUnlock.needsAuthentication()) {
                    if (!temporaryUnlock.tryUnlock())
                        return temporaryUnlockBlocked(temporaryUnlock, "UNLOCK_FAILED_OR_UNKNOWN", callCount);
                    break;
                }
                long remaining = deadline - SystemClock.elapsedRealtime();
                if (remaining <= 0L) break;
                SystemClock.sleep(Math.min(200L, Math.max(1L, remaining)));
            }
        } finally {
            cancelUnlockNotification();
            if (screenHold != null && screenHold.isHeld()) {
                try {
                    screenHold.release();
                } catch (RuntimeException ignored) {
                }
            }
        }

        if (!isKeyguardLocked()) {
            if (needsInteractiveDisplay) {
                ensureInteractiveDisplay(callCount);
            }
            postAgentScreenAction(this::refreshAgentScreenAwakeState);
            return null;
        }

        long waitedMs = Math.max(0L, SystemClock.elapsedRealtime() - waitStarted);
        return new JSONObject()
                .put("isError", true)
                .put("status", "blocked")
                .put("tier", tier.name())
                .put("keyguardLocked", true)
                .put("unlockRequested", true)
                .put("waitedMs", waitedMs)
                .put("error", new JSONObject()
                        .put("code", "UNLOCK_REQUIRED")
                        .put("message", "Phone is locked; owner unlock required before running " + commandId)
                        .put("retryable", true)
                        .put("executionState", "not_started"))
                .put("next", "Unlock the phone and retry " + commandId)
                .put("toolCallCount", callCount);
    }

    private void ensureInteractiveDisplay(long callCount) {
        PowerManager power = (PowerManager) getSystemService(POWER_SERVICE);
        if (power != null && !power.isInteractive()) {
            try {
                phoneWake(callCount);
                // Give SystemUI / WindowManager a brief moment to restore the
                // top activity window after waking an unlocked dark display.
                SystemClock.sleep(250L);
            } catch (Exception ignored) {
            }
        }
    }

    @SuppressWarnings("deprecation")
    private PowerManager.WakeLock holdScreenForUnlock(long durationMs) {
        PowerManager power = (PowerManager) getSystemService(POWER_SERVICE);
        if (power == null) return null;
        try {
            PowerManager.WakeLock lock = power.newWakeLock(
                    PowerManager.SCREEN_BRIGHT_WAKE_LOCK
                            | PowerManager.ACQUIRE_CAUSES_WAKEUP
                            | PowerManager.ON_AFTER_RELEASE,
                    "PickPico:awaitUnlock");
            lock.setReferenceCounted(false);
            lock.acquire(durationMs);
            return lock;
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private void requestOwnerUnlock(String commandId, String description) {
        Intent unlock = new Intent(this, HyperUnlockActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                        | Intent.FLAG_ACTIVITY_CLEAR_TOP
                        | Intent.FLAG_ACTIVITY_NO_HISTORY);
        // A trusted device (Smart Lock) only has the lock screen cover left; dismissing it
        // needs no owner input, so skip the notification and the attention alert.
        boolean trusted = KeyguardTrust.current(this) == KeyguardTrust.State.TRUSTED_DISMISSIBLE;
        NotificationManager notifications = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        boolean alreadyPosted = notifications != null && NotificationPolicy.isActive(notifications, UNLOCK_NOTIFICATION_ID);
        if (!trusted) postUnlockNotification(commandId, description, unlock);
        try {
            startActivity(unlock);
        } catch (RuntimeException ignored) {
        }
        if (!trusted && !alreadyPosted) AgentAttention.alert(this);
    }

    private void postUnlockNotification(String commandId, String description, Intent unlockIntent) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            return;
        }
        NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (manager == null) return;
        NotificationChannel channel = new NotificationChannel(
                UNLOCK_CHANNEL_ID,
                "PickPico unlock requests",
                NotificationManager.IMPORTANCE_HIGH);
        channel.setDescription("Alerts when an Agent is pending on screen unlock");
        channel.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
        AgentAttention.configureUrgentChannel(channel);
        manager.createNotificationChannel(channel);

        String agent = AgentIdentity.current();
        String who = agent == null || agent.isEmpty() ? "Agent" : agent;
        String detail = who + " 正在等待解鎖以執行 " + commandId
                + (description == null || description.isEmpty() ? "" : "\n" + description);
        PendingIntent pending = PendingIntent.getActivity(
                this,
                UNLOCK_NOTIFICATION_ID,
                unlockIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder builder = new Notification.Builder(this, UNLOCK_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_lock_idle_lock)
                .setContentTitle("PickPico 需要解鎖螢幕")
                .setContentText(who + " · " + commandId)
                .setStyle(new Notification.BigTextStyle().bigText(detail))
                .setCategory(Notification.CATEGORY_CALL)
                .setPriority(Notification.PRIORITY_HIGH)
                .setOnlyAlertOnce(true)
                .setAutoCancel(true)
                .setOngoing(true)
                .setTimeoutAfter(60_000L)
                .setContentIntent(pending);
        AgentAttention.applyUrgentBehavior(this, builder, UNLOCK_NOTIFICATION_ID, null);
        AgentAttention.applyPublicLockscreen(builder);
        manager.notify(UNLOCK_NOTIFICATION_ID, builder.build());
    }

    private void cancelUnlockNotification() {
        NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (manager != null) {
            try {
                manager.cancel(UNLOCK_NOTIFICATION_ID);
            } catch (RuntimeException ignored) {
            }
        }
    }

    private void scheduleTaskIdleExpiryCheck() {
        postAgentScreenAction(() -> {
            mainHandler.removeCallbacks(agentTaskExpiryRunnable);
            if (awakeTaskCount > 0) {
                mainHandler.postDelayed(agentTaskExpiryRunnable, AgentTaskRuntime.TASK_IDLE_EXPIRY_MS + 250L);
            }
        });
    }

    private void expireIdleTasks() {
        try {
            if (agentTasks.expireIdle(System.currentTimeMillis())) {
                onAgentTasksChanged(agentTasks.awakeTaskCount());
            } else if (agentTasks.awakeTaskCount() > 0) {
                scheduleTaskIdleExpiryCheck();
            }
        } catch (Exception ignored) {
        }
    }

    @Override
    public void onAgentCommandStarted(String commandId) {
        if (!AgentScreenLease.isActivity(commandId)) return;
        postAgentScreenAction(() -> {
            boolean firstOperation = agentScreenLease.started(commandId, SystemClock.elapsedRealtime());
            if (firstOperation
                    && ScreenPolicy.requiresInteractiveDisplay(commandId, null)
                    && (!isKeyguardLocked() || "phone.wake".equals(commandId) || "phone.home".equals(commandId))) {
                try { phoneWake(0L); } catch (Exception ignored) { }
            }
            refreshAgentScreenAwakeState();
            // phoneWake can become interactive asynchronously. Re-check once so
            // the display hold is installed as soon as the display is available.
            mainHandler.removeCallbacks(agentScreenRetryRunnable);
            mainHandler.postDelayed(agentScreenRetryRunnable, 750L);
        });
    }

    @Override
    public void onAgentTasksChanged(int activeTasks) {
        postAgentScreenAction(() -> {
            if (activeTasks > 0) AgentUnlockControl.get(this).keepWorking();
            awakeTaskCount = activeTasks;
            agentScreenLease.tasksChanged(activeTasks, SystemClock.elapsedRealtime());
            // Active tasks extend the unlock timeout for 3 minutes instead of
            // forcing the display to stay bright between commands.
            refreshAgentScreenAwakeState();
            mainHandler.removeCallbacks(agentScreenRetryRunnable);
            if (activeTasks > 0 && !isKeyguardLocked()) {
                mainHandler.postDelayed(agentScreenRetryRunnable, 750L);
            }
            scheduleTaskIdleExpiryCheck();
        });
    }

    private void postAgentScreenAction(Runnable action) {
        mainHandler.post(() -> { if (!agentScreenDestroyed) action.run(); });
    }

    @Override
    public void onAgentCommandFinished(String commandId) {
        if (!AgentScreenLease.isActivity(commandId)) return;
        postAgentScreenAction(() -> {
            agentScreenLease.finished(commandId);
            refreshAgentScreenAwakeState();
        });
    }

    private synchronized void refreshAgentScreenAwakeState() {
        if (agentScreenDestroyed) return;
        mainHandler.removeCallbacks(agentScreenIdleReleaseRunnable);
        long now = SystemClock.elapsedRealtime();
        agentScreenLease.expireIfNeeded(now);

        long screenHoldMs = agentScreenLease.remainingScreenHold(now);
        long unlockExtendMs = unlockExtensionRemaining();

        if (screenHoldMs > 0L) {
            refreshAgentScreenLease(Math.max(1L, screenHoldMs));
        } else {
            releaseAgentScreenKeepAwakeWindow();
            releaseAgentScreenLease();
        }

        if (unlockExtendMs > 0L) {
            if (!isKeyguardLocked()) {
                ExtendUnlockControl.apply(this, Math.max(ExtendUnlockControl.DEFAULT_EXTEND_MS, unlockExtendMs));
            }
        } else {
            ExtendUnlockControl.release(this);
        }

        long nextCheckMs = minPositive(screenHoldMs, unlockExtendMs);
        if (nextCheckMs > 0L) {
            mainHandler.postDelayed(agentScreenIdleReleaseRunnable, Math.max(1L, nextCheckMs));
        }
    }

    private long unlockExtensionRemaining() {
        long now = SystemClock.elapsedRealtime();
        AgentUnlockControl owner = AgentUnlockControl.get(this);
        long task = !owner.enabled() || agentScreenLease.hasManualUnlockLease(now)
                ? agentScreenLease.remainingUnlockExtension(now) : 0;
        return Math.max(task, owner.remainingMs());
    }

    private static long minPositive(long a, long b) {
        if (a <= 0L) return Math.max(0L, b);
        if (b <= 0L) return a;
        return Math.min(a, b);
    }

    private synchronized boolean ensureAgentScreenKeepAwakeWindow() {
        PowerManager power = (PowerManager) getSystemService(POWER_SERVICE);
        if (power == null || !power.isInteractive()) {
            return false;
        }
        if (agentScreenKeepAwakeView != null) {
            return true;
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || !Settings.canDrawOverlays(this)) {
            return false;
        }
        try {
            WindowManager manager = (WindowManager) getSystemService(WINDOW_SERVICE);
            if (manager == null) {
                return false;
            }
            View marker = new View(this);
            marker.setAlpha(0.01f);
            WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                    1,
                    1,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                            | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
                    PixelFormat.TRANSLUCENT);
            params.gravity = Gravity.TOP | Gravity.START;
            manager.addView(marker, params);
            agentScreenWindowManager = manager;
            agentScreenKeepAwakeView = marker;
            return true;
        } catch (RuntimeException ignored) {
            releaseAgentScreenKeepAwakeWindow();
            return false;
        }
    }

    private synchronized void releaseAgentScreenKeepAwakeWindow() {
        View marker = agentScreenKeepAwakeView;
        WindowManager manager = agentScreenWindowManager;
        agentScreenKeepAwakeView = null;
        agentScreenWindowManager = null;
        if (marker == null || manager == null) {
            return;
        }
        try {
            manager.removeView(marker);
        } catch (RuntimeException ignored) {
        }
    }

    @SuppressWarnings("deprecation")
    private synchronized void refreshAgentScreenLease(long leaseMs) {
        PowerManager power = (PowerManager) getSystemService(POWER_SERVICE);
        if (power == null) {
            return;
        }
        if (!power.isInteractive() || isKeyguardLocked()) {
            releaseAgentScreenLease();
            return;
        }
        try {
            if (agentScreenWakeLock == null) {
                agentScreenWakeLock = power.newWakeLock(
                        PowerManager.SCREEN_BRIGHT_WAKE_LOCK | PowerManager.ON_AFTER_RELEASE,
                        "PickPico:agentOperation");
                agentScreenWakeLock.setReferenceCounted(false);
            }
            // One hold, one deadline owner. Repeated acquire(timeout) can leave
            // earlier timeout callbacks queued on Android; the lease runnable
            // above owns renewal, idle/watchdog expiry and terminal release.
            if (!agentScreenWakeLock.isHeld()) agentScreenWakeLock.acquire();
        } catch (RuntimeException ignored) {
        }
    }

    private synchronized void releaseAgentScreenLease() {
        if (agentScreenWakeLock == null) {
            return;
        }
        try {
            if (agentScreenWakeLock.isHeld()) {
                agentScreenWakeLock.release();
            }
        } catch (RuntimeException ignored) {
        }
        agentScreenWakeLock = null;
    }

    private void scheduleAutoUpdateCheck(long delayMs) {
        mainHandler.removeCallbacks(autoUpdateCheckRunnable);
        if (nodeActive && server != null) {
            mainHandler.postDelayed(autoUpdateCheckRunnable, Math.max(0L, delayMs));
        }
    }

    private void runAutoUpdateCheck() {
        if (!nodeActive || server == null) {
            return;
        }
        if (!autoUpdateCheckRunning.compareAndSet(false, true)) {
            scheduleAutoUpdateCheck(AUTO_UPDATE_INTERVAL_MS);
            return;
        }

        Context appContext = getApplicationContext();
        new Thread(() -> {
            try {
                JSONObject status = SelfUpdateManager.status(appContext, 0L);
                if (status.optBoolean("active", false) || status.optBoolean("running", false)) {
                    return;
                }

                JSONObject latest = SelfUpdateManager.checkLatest(appContext, new JSONObject(), 0L);
                if (!latest.optBoolean("updateAvailable", false)) {
                    return;
                }

                long latestVersionCode = latest.optLong("latestVersionCode", -1L);
                long stagedVersionCode = status.optLong("candidateVersionCode", -1L);
                boolean hasCandidate = SelfUpdateManager.hasInstallableCandidate(appContext);

                // Unknown-app install setup must still be initiated by the human from the UI.
                // Once setup exists, future updates are downloaded and staged automatically.
                if (!status.optBoolean("canRequestPackageInstalls", false)) {
                    return;
                }

                if (!hasCandidate || stagedVersionCode < latestVersionCode) {
                    SelfUpdateManager.startLatest(appContext, new JSONObject(), 0L);
                }
            } catch (Throwable ignored) {
                // Auto-check is best effort. Manual update/check surfaces detailed errors.
            } finally {
                autoUpdateCheckRunning.set(false);
                if (nodeActive) {
                    mainHandler.postDelayed(autoUpdateCheckRunnable, AUTO_UPDATE_INTERVAL_MS);
                }
            }
        }, "pickpico-auto-update-check").start();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    public static boolean isNodeRunning() {
        return nodeActive;
    }

    @Override
    public JSONObject capabilityState(String commandId) throws JSONException {
        return AndroidCapabilityRegistry.state(this, commandId);
    }

    @Override
    public boolean isCommandExposed(String commandId) {
        return AndroidCapabilityRegistry.isCommandExposed(this, commandId);
    }

    @Override
    public String approvalMode() {
        return McpocketPolicySettings.approvalMode(this);
    }

    @Override
    public JSONObject policyStatus(long callCount) throws JSONException {
        return McpocketPolicySettings.status(this, callCount);
    }

    @Override
    public JSONObject requestApproval(
            String commandId,
            String description,
            String risk,
            JSONObject arguments,
            long callCount) throws JSONException {
        JSONObject requestArguments = new JSONObject()
                .put("requestType", "approval")
                .put("title", "Agent approval required")
                .put("instruction",
                        description
                                + "\n\nCommand: " + commandId
                                + "\nRisk: " + risk
                                + approvalArgumentSummary(commandId, arguments))
                .put("actions", new JSONArray().put("允許").put("拒絕"))
                .put("allowTextReply", false)
                .put("allowImages", false)
                .put("maxImages", 0)
                .put("idleTimeoutSeconds", 120);
        JSONObject response = HumanHelpStore.createAndWait(this, requestArguments, callCount);
        JSONObject humanResponse = response.optJSONObject("response");
        String action = humanResponse == null ? "" : humanResponse.optString("action", "");
        boolean approved = "completed".equals(response.optString("status"))
                && ("允許".equals(action) || "Allow".equalsIgnoreCase(action));
        AgentInboxStore.add(
                this,
                "human.approval.result",
                approved ? "Approval granted" : "Approval not granted",
                commandId + " · " + response.optString("status", "unknown"));
        return new JSONObject()
                .put("approved", approved)
                .put("status", response.optString("status", "unknown"))
                .put("requestId", response.optString("requestId", ""))
                .put("action", action)
                .put("commandId", commandId)
                .put("toolCallCount", callCount);
    }

    @Override
    public JSONObject serverInfo(long callCount) throws JSONException {
        refreshLocalEndpoint();
        if (agentTasks.expireIdle(System.currentTimeMillis())) {
            awakeTaskCount = agentTasks.awakeTaskCount();
            agentScreenLease.tasksChanged(awakeTaskCount, SystemClock.elapsedRealtime());
        }
        long uptimeMs = startedElapsed == 0L ? 0L : SystemClock.elapsedRealtime() - startedElapsed;
        JSONObject result = new JSONObject()
                .put("name", "PickPico")
                .put("version", BuildConfig.VERSION_NAME)
                .put("device", Build.MANUFACTURER + " " + Build.MODEL)
                .put("androidRelease", Build.VERSION.RELEASE)
                .put("apiLevel", Build.VERSION.SDK_INT)
                .put("endpoint", endpoint)
                .put("remoteEndpoint", getSharedPreferences(PREFS, MODE_PRIVATE)
                        .getString(KEY_REMOTE_ENDPOINT, ""))
                .put("relayStatus", relayStatus(getSharedPreferences(PREFS, MODE_PRIVATE)))
                .put("workspaceRoot", workspaceRoot().getAbsolutePath())
                .put("uptimeSeconds", uptimeMs / 1000L)
                .put("nodeStartedAt", nodeStartedAt)
                .put("processStartedAt", PickPicoApplication.processStartedAt())
                .put("connectionDiagnostics", ConnectionDiagnostics.snapshot(this))
                .put("processUptimeSeconds", PickPicoApplication.processUptimeSeconds())
                .put("picoAdb", PicoAdbManager.get(this).status())
                .put("buttonPad", buttonBridge == null ? new JSONObject()
                        .put("enabled", McpocketPolicySettings.isButtonPadEnabled(this))
                        .put("scanning", false).put("connected", false) : buttonBridge.status())
                .put("screenAwake", new JSONObject().put("activeTasks", awakeTaskCount)
                        .put("activeOperations", agentScreenLease.activeOperations())
                        .put("requested", agentScreenLease.holdsScreen(SystemClock.elapsedRealtime()))
                        .put("extendUnlockActive", unlockExtensionRemaining() > 0)
                        .put("remainingExtendUnlockMs", unlockExtensionRemaining())
                        .put("taskIdleTimeoutMs", AgentScreenLease.IDLE_MS)
                        .put("watchdogMs", AgentScreenLease.WATCHDOG_MS)
                        .put("remainingWatchdogMs", agentScreenLease.remainingScreenHold(SystemClock.elapsedRealtime()))
                        .put("overlayHeld", agentScreenKeepAwakeView != null)
                        .put("wakeLockHeld", agentScreenWakeLock != null && agentScreenWakeLock.isHeld())
                        .put("extendUnlock", ExtendUnlockControl.status(
                                this,
                                unlockExtensionRemaining() > 0,
                                unlockExtensionRemaining(),
                                agentScreenLease.hasTaskLease(SystemClock.elapsedRealtime()),
                                agentScreenLease.hasManualUnlockLease(SystemClock.elapsedRealtime())))
                        .put("restoration", "One owner authentication spans active work and updates; idle expires after 15 minutes; screen holds last only during operations."))
                .put("toolCallCount", callCount);
        if (relayClient != null) {
            result.put("relay", relayClient.diagnostics());
        }
        return result;
    }

    @Override
    public JSONObject phoneStatus(long callCount) throws JSONException {
        refreshLocalEndpoint();
        long uptimeMs = startedElapsed == 0L ? 0L : SystemClock.elapsedRealtime() - startedElapsed;
        BatteryManager battery = (BatteryManager) getSystemService(BATTERY_SERVICE);
        int batteryPercent = battery == null
                ? -1
                : battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY);

        PowerManager power = (PowerManager) getSystemService(POWER_SERVICE);
        ConnectivityManager connectivity = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
        Network activeNetwork = connectivity == null ? null : connectivity.getActiveNetwork();
        NetworkCapabilities capabilities = connectivity == null || activeNetwork == null
                ? null
                : connectivity.getNetworkCapabilities(activeNetwork);

        StatFs storage = new StatFs(getFilesDir().getAbsolutePath());
        return new JSONObject()
                .put("device", new JSONObject()
                        .put("manufacturer", Build.MANUFACTURER)
                        .put("model", Build.MODEL)
                        .put("androidRelease", Build.VERSION.RELEASE)
                        .put("apiLevel", Build.VERSION.SDK_INT))
                .put("battery", new JSONObject()
                        .put("percent", batteryPercent)
                        .put("charging", battery != null && battery.isCharging())
                        .put("powerSaveMode", power != null && power.isPowerSaveMode()))
                .put("network", new JSONObject()
                        .put("transport", activeTransport(capabilities))
                        .put("ipv4", findLanAddress())
                        .put("metered", connectivity != null && connectivity.isActiveNetworkMetered()))
                .put("storage", new JSONObject()
                        .put("appDataFreeBytes", storage.getAvailableBytes())
                        .put("appDataTotalBytes", storage.getTotalBytes()))
                .put("capabilities", deviceCapabilities == null
                        ? new JSONObject()
                        : deviceCapabilities.status())
                .put("temporaryUnlock", AgentUnlockControl.get(this).status())
                .put("node", new JSONObject()
                        .put("endpoint", endpoint)
                        .put("remoteEndpoint", getSharedPreferences(PREFS, MODE_PRIVATE)
                                .getString(KEY_REMOTE_ENDPOINT, ""))
                        .put("relayStatus", relayStatus(getSharedPreferences(PREFS, MODE_PRIVATE)))
                        .put("uptimeSeconds", uptimeMs / 1000L)
                        .put("nodeStartedAt", nodeStartedAt)
                        .put("processStartedAt", PickPicoApplication.processStartedAt())
                        .put("processUptimeSeconds", PickPicoApplication.processUptimeSeconds())
                        .put("relay", relayClient == null ? new JSONObject() : relayClient.diagnostics())
                        .put("toolCallCount", callCount));
    }

    @Override
    public JSONObject picoAdbStatus(long callCount) throws JSONException {
        PicoAdbManager manager = PicoAdbManager.get(this);
        manager.refreshConnectionNow();
        return manager.status()
                .put("toolCallCount", callCount);
    }

    @Override
    public JSONObject picoAdbDiscover(JSONObject arguments, long callCount) throws JSONException {
        int durationSeconds = arguments == null ? 15 : arguments.optInt("durationSeconds", 15);
        if (durationSeconds < 5 || durationSeconds > 60) {
            throw new CommandRuntime.CommandInputException(
                    "picoadb.discover durationSeconds must be between 5 and 60");
        }
        PicoAdbManager manager = PicoAdbManager.get(this);
        manager.discover(durationSeconds * 1000L);
        return manager.status()
                .put("scanRequested", true)
                .put("durationSeconds", durationSeconds)
                .put("toolCallCount", callCount);
    }

    @Override
    public JSONObject picoAdbBatteryDiagnostics(long callCount) throws JSONException {
        return PicoAdbManager.get(this).batteryDiagnostics(callCount);
    }

    @Override
    public JSONObject picoAdbExecute(JSONObject arguments, boolean shell, long callCount) throws JSONException {
        return PicoAdbManager.get(this).execute(arguments, shell, callCount);
    }

    @Override public JSONObject picoAdbSetEnabled(boolean enabled, long callCount) throws JSONException {
        JSONObject result = DeveloperOptionsControl.setEnabled(this, enabled);
        if (enabled && result.optBoolean("verified", false)) {
            PicoAdbManager.get(this).discover();
            PicoAdbManager.get(this).connect(ignored -> {});
        } else if (!enabled) {
            PicoAdbManager.get(this).stopDiscovery();
        }
        return result.put("toolCallCount", callCount);
    }

    @Override public JSONObject picoAdbAuthorizeControl(long callCount) throws JSONException {
        return DeveloperOptionsControl.authorize(this).put("toolCallCount", callCount);
    }

    @Override
    public JSONObject phoneExec(String command, long callCount) throws JSONException {
        List<String> argv = commandArgv(command);
        if (argv == null) {
            return new JSONObject()
                    .put("command", command)
                    .put("executed", false)
                    .put("error", "Command is not allowlisted")
                    .put("toolCallCount", callCount);
        }

        long started = SystemClock.elapsedRealtime();
        Process process = null;
        try {
            process = new ProcessBuilder(argv)
                    .redirectErrorStream(true)
                    .start();
            boolean finished = process.waitFor(3, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                recordExec(command, callCount, "timed out");
                return new JSONObject()
                        .put("command", command)
                        .put("argv", new org.json.JSONArray(argv))
                        .put("executed", true)
                        .put("timedOut", true)
                        .put("durationMs", SystemClock.elapsedRealtime() - started)
                        .put("toolCallCount", callCount);
            }

            String output = readProcessOutput(process.getInputStream(), 32 * 1024);
            int exitCode = process.exitValue();
            recordExec(command, callCount, "exit " + exitCode);
            return new JSONObject()
                    .put("command", command)
                    .put("argv", new org.json.JSONArray(argv))
                    .put("executed", true)
                    .put("timedOut", false)
                    .put("exitCode", exitCode)
                    .put("stdout", output)
                    .put("durationMs", SystemClock.elapsedRealtime() - started)
                    .put("timestamp", Instant.now().toString())
                    .put("toolCallCount", callCount);
        } catch (Exception error) {
            recordExec(command, callCount, error.getClass().getSimpleName());
            return new JSONObject()
                    .put("command", command)
                    .put("argv", new org.json.JSONArray(argv))
                    .put("executed", false)
                    .put("error", error.getClass().getSimpleName() + ": " + error.getMessage())
                    .put("durationMs", SystemClock.elapsedRealtime() - started)
                    .put("toolCallCount", callCount);
        } finally {
            if (process != null) {
                process.destroy();
            }
        }
    }

    @Override
    public JSONObject execCommand(JSONObject arguments, long callCount) throws JSONException {
        String command = arguments.optString("command", "");
        String cwd = arguments.optString("cwd", "");
        String stdin = arguments.optString("stdin", "");
        int timeoutMs = arguments.optInt("timeoutMs", 30000);
        int maxOutputBytes = arguments.optInt("maxOutputBytes", 65536);
        boolean background = arguments.optBoolean("background", false);
        JSONObject env = arguments.optJSONObject("env");

        long started = SystemClock.elapsedRealtime();
        Process process = null;
        StreamCapture stdoutCapture = null;
        StreamCapture stderrCapture = null;
        Thread stdoutThread = null;
        Thread stderrThread = null;
        ProcessExecution execution = null;
        boolean keepAlive = false;
        File pidFile = null;
        int processGroupId = -1;
        long deadlineNanos = 0L;
        try {
            File directory = resolveExecDirectory(cwd);
            if (!directory.isDirectory()) {
                return execFailure(
                        command,
                        directory.getAbsolutePath(),
                        "Working directory does not exist or is not a directory",
                        started,
                        callCount);
            }

            pidFile = File.createTempFile("mcpocket-proc-", ".pid", getCacheDir());
            String wrappedCommand = "printf '%s' $$ > "
                    + shellQuote(pidFile.getAbsolutePath())
                    + "; "
                    + command;
            ProcessBuilder builder = new ProcessBuilder(
                    "/system/bin/toybox",
                    "setsid",
                    "/system/bin/sh",
                    "-c",
                    wrappedCommand);
            builder.directory(directory);

            if (env != null) {
                Iterator<String> keys = env.keys();
                while (keys.hasNext()) {
                    String key = keys.next();
                    builder.environment().put(key, env.getString(key));
                }
            }

            deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
            process = builder.start();
            long setupBudgetMs = Math.max(1L, Math.min(750L,
                    TimeUnit.NANOSECONDS.toMillis(ProcessExecution.remainingNanos(deadlineNanos))));
            processGroupId = waitForProcessGroupId(pidFile, setupBudgetMs);
            stdoutCapture = new StreamCapture(process.getInputStream(), maxOutputBytes);
            stderrCapture = new StreamCapture(process.getErrorStream(), maxOutputBytes);
            stdoutThread = new Thread(stdoutCapture, "mcpocket-exec-stdout");
            stderrThread = new Thread(stderrCapture, "mcpocket-exec-stderr");
            stdoutThread.setDaemon(true);
            stderrThread.setDaemon(true);
            stdoutThread.start();
            stderrThread.start();

            final Process managedProcess = process;
            final int managedGroupId = processGroupId;
            execution = new ProcessExecution(process, stdin.getBytes(StandardCharsets.UTF_8),
                    deadlineNanos, background,
                    force -> terminateProcessGroup(managedProcess, managedGroupId, force));

            if (background) {
                String sessionId = "proc-" + UUID.randomUUID();
                ProcessSession session = new ProcessSession(
                        sessionId,
                        command,
                        directory.getAbsolutePath(),
                        processGroupId,
                        process,
                        stdoutCapture,
                        stderrCapture,
                        stdoutThread,
                        stderrThread,
                        execution,
                        started);
                rememberProcessSession(session);
                recordExec(command, callCount, "background " + sessionId);
                JSONObject result = processSessionResult(session, callCount);
                keepAlive = true;
                return result;
            }

            execution.await();
            boolean timedOut = execution.timedOut();

            joinCapture(stdoutThread);
            joinCapture(stderrThread);

            int exitCode = process.isAlive() ? -1 : process.exitValue();
            String resultLabel = timedOut ? "timed out" : "exit " + exitCode;
            recordExec(command, callCount, resultLabel);

            return new JSONObject()
                    .put("command", command)
                    .put("shell", "/system/bin/sh")
                    .put("cwd", directory.getAbsolutePath())
                    .put("executed", true)
                    .put("background", false)
                    .put("timedOut", timedOut)
                    .put("stdinState", execution.stdinState())
                    .put("stdinError", execution.stdinError())
                    .put("error", execution.error().isEmpty() ? JSONObject.NULL : execution.error())
                    .put("exitCode", exitCode)
                    .put("stdout", stdoutCapture == null ? "" : stdoutCapture.text())
                    .put("stderr", stderrCapture == null ? "" : stderrCapture.text())
                    .put("stdoutTruncated", stdoutCapture != null && stdoutCapture.truncated())
                    .put("stderrTruncated", stderrCapture != null && stderrCapture.truncated())
                    .put("durationMs", SystemClock.elapsedRealtime() - started)
                    .put("timestamp", Instant.now().toString())
                    .put("toolCallCount", callCount);
        } catch (Exception error) {
            if (error instanceof InterruptedException) Thread.currentThread().interrupt();
            recordExec(command, callCount, error.getClass().getSimpleName());
            return execFailure(
                    command,
                    cwd,
                    error.getClass().getSimpleName() + ": " + error.getMessage(),
                    started,
                    callCount)
                    .put("timedOut", process != null && deadlineNanos != 0L
                            && ProcessExecution.remainingNanos(deadlineNanos) == 0L);
        } finally {
            if (pidFile != null) {
                pidFile.delete();
            }
            if (process != null && !keepAlive) {
                if (execution != null) {
                    if (process.isAlive() || !execution.inputFinished()) execution.stop(true);
                } else {
                    // No stdin writer exists yet. Kill before closing any pipe.
                    terminateProcessGroup(process, processGroupId, true);
                    closeQuietly(process.getOutputStream());
                }
                closeQuietly(process.getInputStream());
                closeQuietly(process.getErrorStream());
            }
        }
    }

    @Override
    public JSONObject readProcessOutput(JSONObject arguments, long callCount) throws JSONException {
        String sessionId = arguments.optString("sessionId", "");
        return PagedOutput.process(processSessionResult(requireProcessSession(sessionId), callCount), arguments);
    }

    @Override
    public JSONObject killProcessSession(JSONObject arguments, long callCount) throws JSONException {
        String sessionId = arguments.optString("sessionId", "");
        boolean force = arguments.optBoolean("force", false);
        ProcessSession session = requireProcessSession(sessionId);
        boolean wasRunning = session.process.isAlive() || !session.execution.inputFinished();
        if (wasRunning) {
            terminateProcessGroup(session, force);
        }
        JSONObject result = processSessionResult(session, callCount);
        result.put("stopRequested", wasRunning);
        result.put("force", force);
        recordExec(session.command, callCount, "stopped " + sessionId);
        return result;
    }

    @Override
    public JSONObject workspaceInfo(long callCount) throws JSONException {
        File root = workspaceRoot();
        StatFs storage = new StatFs(root.getAbsolutePath());
        JSONArray runtimes = new JSONArray();
        String[] candidates = {"sh", "toybox", "git", "node", "npm", "python3", "python", "java"};
        for (String candidate : candidates) {
            String executable = findExecutable(candidate);
            if (executable != null) {
                runtimes.put(new JSONObject()
                        .put("name", candidate)
                        .put("path", executable));
            }
        }
        return new JSONObject()
                .put("root", root.getAbsolutePath())
                .put("privateAppStorage", true)
                .put("relativeExecCwd", true)
                .put("backgroundProcesses", true)
                .put("freeBytes", storage.getAvailableBytes())
                .put("totalBytes", storage.getTotalBytes())
                .put("detectedExecutables", runtimes)
                .put("toolCallCount", callCount);
    }

    @Override
    public JSONObject workspaceList(JSONObject arguments, long callCount) throws JSONException {
        String path = arguments.optString("path", ".");
        int maxDepth = arguments.optInt("maxDepth", 2);
        int maxEntries = arguments.optInt("maxEntries", 500);
        try {
            File target = resolveWorkspacePath(path);
            if (!target.exists()) {
                throw new CommandRuntime.CommandInputException("Workspace path does not exist: " + path);
            }
            if (!target.isDirectory()) {
                throw new CommandRuntime.CommandInputException("Workspace path is not a directory: " + path);
            }
            JSONArray entries = new JSONArray();
            boolean truncated = appendWorkspaceEntries(target, maxDepth, maxEntries, entries);
            return new JSONObject()
                    .put("path", workspaceRelativePath(target))
                    .put("entries", entries)
                    .put("count", entries.length())
                    .put("truncated", truncated)
                    .put("toolCallCount", callCount);
        } catch (IOException error) {
            throw new CommandRuntime.CommandInputException("Invalid workspace path: " + error.getMessage());
        }
    }

    @Override
    public JSONObject workspaceReadFile(JSONObject arguments, long callCount) throws JSONException {
        String path = arguments.optString("path", "");
        try {
            File target = resolveWorkspacePath(path);
            if (!target.isFile()) throw new CommandRuntime.CommandInputException("Workspace file does not exist: " + path);
            return PagedOutput.file(target, arguments).put("path", workspaceRelativePath(target)).put("toolCallCount", callCount);
        } catch (IOException error) {
            throw new CommandRuntime.CommandInputException("Unable to read workspace file: " + error.getMessage());
        }
    }

    @Override
    public JSONObject workspaceWriteFile(JSONObject arguments, long callCount) throws JSONException {
        String path = arguments.optString("path", "");
        String content = arguments.optString("content", "");
        boolean append = arguments.optBoolean("append", false);
        boolean createParents = arguments.optBoolean("createParents", true);
        try {
            File target = resolveWorkspacePath(path);
            File parent = target.getParentFile();
            if (parent != null && !parent.isDirectory()) {
                if (!createParents || (!parent.mkdirs() && !parent.isDirectory())) {
                    throw new CommandRuntime.CommandInputException(
                            "Workspace parent directory does not exist: " + workspaceRelativePath(parent));
                }
            }
            byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
            long sizeBytes = WorkspaceFileWriter.write(target, bytes, append);
            return new JSONObject()
                    .put("path", workspaceRelativePath(target))
                    .put("bytesWritten", bytes.length)
                    .put("sizeBytes", sizeBytes)
                    .put("append", append)
                    .put("toolCallCount", callCount);
        } catch (IOException error) {
            throw new CommandRuntime.CommandInputException("Unable to write workspace file: " + error.getMessage());
        }
    }

    @Override
    public JSONObject nodeStart(JSONObject arguments, long callCount) throws JSONException {
        String entryPath = arguments.optString("entry", "");
        try {
            File entry = resolveWorkspacePath(entryPath);
            if (!entry.isFile()) {
                throw new CommandRuntime.CommandInputException("Node entry does not exist: " + entryPath);
            }

            if (findNodeRuntimePid() > 0) {
                JSONObject current = nodeStatus(callCount);
                current.put("started", false).put("alreadyRunning", true);
                return current;
            }

            File cwd = entry.getParentFile();
            Intent intent = new Intent(this, NodeRuntimeService.class)
                    .setAction(NodeRuntimeService.ACTION_START)
                    .putExtra(NodeRuntimeService.EXTRA_ENTRY, entry.getAbsolutePath())
                    .putExtra(NodeRuntimeService.EXTRA_CWD, cwd.getAbsolutePath());
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent);
            } else {
                startService(intent);
            }

            return new JSONObject()
                    .put("started", true)
                    .put("alreadyRunning", false)
                    .put("status", "starting")
                    .put("running", true)
                    .put("entry", workspaceRelativePath(entry))
                    .put("cwd", workspaceRelativePath(cwd))
                    .put("runtime", "nodejs-mobile")
                    .put("nodeVersion", "18.20.4")
                    .put("toolCallCount", callCount);
        } catch (IOException error) {
            throw new CommandRuntime.CommandInputException("Invalid Node entry: " + error.getMessage());
        }
    }

    private DevWorkbench developmentWorkbench;
    @Override public JSONObject development(JSONObject arguments, long callCount) throws JSONException {
        try {
            synchronized (this) {
                if (developmentWorkbench == null) developmentWorkbench = new DevWorkbench(this);
            }
            return developmentWorkbench.call(arguments).put("toolCallCount", callCount);
        } catch (Exception error) {
            return new JSONObject().put("isError",true).put("error",error.getMessage() == null ? error.toString() : error.getMessage());
        }
    }

    @Override
    public JSONObject nodeStatus(long callCount) throws JSONException {
        JSONObject state = NodeRuntimeState.read(this);
        boolean stateClaimedRunning = state.optBoolean("running", false);
        int pid = findNodeRuntimePid();
        boolean running = pid > 0;

        state.put("running", running)
                .put("runtime", "nodejs-mobile")
                .put("nodeVersion", "18.20.4")
                .put("toolCallCount", callCount);
        if (running) {
            state.put("pid", pid);
            if (!"starting".equals(state.optString("status"))) {
                state.put("status", "running");
            }
        } else if (stateClaimedRunning) {
            state.put("status", "stopped");
        }
        return state;
    }

    @Override
    public JSONObject nodeStop(JSONObject arguments, long callCount) throws JSONException {
        boolean force = arguments.optBoolean("force", false);
        int pid = findNodeRuntimePid();
        boolean wasRunning = pid > 0;

        if (wasRunning) {
            try {
                Os.kill(pid, force ? OsConstants.SIGKILL : OsConstants.SIGTERM);
            } catch (Exception error) {
                return new JSONObject()
                        .put("stopped", false)
                        .put("wasRunning", true)
                        .put("pid", pid)
                        .put("error", error.getClass().getSimpleName() + ": " + error.getMessage())
                        .put("toolCallCount", callCount);
            }

            long deadline = SystemClock.elapsedRealtime() + 1000L;
            while (findNodeRuntimePid() > 0 && SystemClock.elapsedRealtime() < deadline) {
                SystemClock.sleep(25L);
            }

            int remainingPid = findNodeRuntimePid();
            if (remainingPid > 0 && !force) {
                try {
                    Os.kill(remainingPid, OsConstants.SIGKILL);
                } catch (Exception ignored) {
                }
            }
        }

        JSONObject stopped = new JSONObject()
                .put("status", "stopped")
                .put("running", false)
                .put("stopped", true)
                .put("wasRunning", wasRunning)
                .put("force", force)
                .put("runtime", "nodejs-mobile")
                .put("nodeVersion", "18.20.4")
                .put("completedAt", Instant.now().toString())
                .put("toolCallCount", callCount);
        NodeRuntimeState.write(this, stopped);
        return stopped;
    }

    @Override
    public JSONObject appUpdate(JSONObject arguments, long callCount) throws JSONException {
        return SelfUpdateManager.start(this, arguments, callCount);
    }

    @Override
    public JSONObject appUpdateCheck(JSONObject arguments, long callCount) throws JSONException {
        return SelfUpdateManager.checkLatest(this, arguments, callCount);
    }

    @Override
    public JSONObject appUpdateLatest(JSONObject arguments, long callCount) throws JSONException {
        return SelfUpdateManager.startLatest(this, arguments, callCount);
    }

    @Override
    public JSONObject appUpdateStatus(long callCount) throws JSONException {
        return SelfUpdateManager.status(this, callCount);
    }

    @Override
    public synchronized JSONObject phoneRing(String action, int durationSeconds, long callCount) throws JSONException {
        if ("stop".equals(action)) {
            boolean wasPlaying = activeRing != null && activeRing.isPlaying();
            stopAlertSound();
            recordRing(callCount, "stopped");
            return new JSONObject()
                    .put("action", "stop")
                    .put("wasPlaying", wasPlaying)
                    .put("timestamp", Instant.now().toString())
                    .put("toolCallCount", callCount);
        }

        stopAlertSound();
        AudioManager audio = (AudioManager) getSystemService(AUDIO_SERVICE);
        if (audio != null) {
            previousAlarmVolume = audio.getStreamVolume(AudioManager.STREAM_ALARM);
            audio.setStreamVolume(
                    AudioManager.STREAM_ALARM,
                    audio.getStreamMaxVolume(AudioManager.STREAM_ALARM),
                    0);
        }

        android.net.Uri uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM);
        if (uri == null) {
            uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE);
        }
        activeRing = uri == null ? null : RingtoneManager.getRingtone(this, uri);
        if (activeRing == null) {
            restoreAlarmVolume();
            return new JSONObject()
                    .put("action", "start")
                    .put("playing", false)
                    .put("error", "No system alarm or ringtone is available")
                    .put("toolCallCount", callCount);
        }

        activeRing.setAudioAttributes(new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build());
        activeRing.play();
        mainHandler.postDelayed(ringStopRunnable, durationSeconds * 1000L);
        vibrate();
        recordRing(callCount, "playing for " + durationSeconds + "s");
        return new JSONObject()
                .put("action", "start")
                .put("playing", true)
                .put("durationSeconds", durationSeconds)
                .put("volume", "alarm_max_temporarily")
                .put("timestamp", Instant.now().toString())
                .put("toolCallCount", callCount);
    }

    @Override
    public JSONObject phoneLock(long callCount) throws JSONException {
        AgentUnlockControl.get(this).revoke("explicit_lock");
        DevicePolicyManager policy = (DevicePolicyManager) getSystemService(DEVICE_POLICY_SERVICE);
        ComponentName admin = new ComponentName(this, McpDeviceAdminReceiver.class);
        boolean adminActive = policy != null && policy.isAdminActive(admin);
        if (!adminActive) {
            return new JSONObject()
                    .put("locked", false)
                    .put("adminActive", false)
                    .put("requiresSetup", true)
                    .put("setupAction", "enable_device_admin")
                    .put("timestamp", Instant.now().toString())
                    .put("toolCallCount", callCount);
        }

        policy.lockNow();
        return new JSONObject()
                .put("locked", true)
                .put("adminActive", true)
                .put("requiresSetup", false)
                .put("timestamp", Instant.now().toString())
                .put("toolCallCount", callCount);
    }

    @Override public JSONObject phoneUnlock(JSONObject arguments, long callCount) throws JSONException {
        String action = arguments.optString("action", "status");
        AgentUnlockControl control = AgentUnlockControl.get(this);
        if ("status".equals(action)) return control.status().put("toolCallCount", callCount);
        if ("revoke".equals(action)) {
            control.revoke("revoked_by_agent");
            return control.status().put("toolCallCount", callCount);
        }
        if ("prepare".equals(action)) return control.status().put("toolCallCount", callCount);
        if (!control.requestsAllowed()) return temporaryUnlockBlocked(control, "UNLOCK_DISABLED_BY_OWNER", callCount);
        if ("request".equals(action) && control.needsAuthentication()) {
            control.requestOwner();
            return control.status().put("status", "pending_user_action").put("requiresUserAction", true)
                    .put("toolCallCount", callCount);
        }
        RelayRequestScope.checkCurrent();
        if (!control.active()) return temporaryUnlockBlocked(control, "UNLOCK_CONSENT_REQUIRED", callCount);
        if (!"request".equals(action) && !"unlock".equals(action))
            throw new CommandRuntime.CommandInputException("Unknown phone.unlock action");
        phoneWake(callCount);
        PowerManager.WakeLock hold = holdScreenForUnlock(15_000L);
        boolean unlocked;
        try { unlocked = control.tryUnlock(); }
        finally { if (hold != null && hold.isHeld()) hold.release(); }
        if (!unlocked) return temporaryUnlockBlocked(control, "UNLOCK_FAILED_OR_UNKNOWN", callCount);
        return control.status().put("unlocked", true).put("toolCallCount", callCount);
    }

    private JSONObject temporaryUnlockBlocked(AgentUnlockControl control, String code, long callCount) throws JSONException {
        boolean unknown = "UNLOCK_FAILED_OR_UNKNOWN".equals(code);
        return control.status().put("isError", true).put("status", "blocked")
                .put("error", new JSONObject().put("code", code)
                        .put("message", "Owner authorization or manual unlock is required. Never ask the owner to send a PIN.")
                        .put("retryable", false).put("executionState", "not_started"))
                .put("unlockExecutionState", unknown ? "unknown" : "not_started")
                .put("toolCallCount", callCount);
    }

    @Override
    public synchronized JSONObject phoneExtendUnlock(JSONObject arguments, long callCount) throws JSONException {
        String action = arguments == null ? "extend" : arguments.optString("action", "extend");
        long now = SystemClock.elapsedRealtime();
        agentScreenLease.expireIfNeeded(now);

        if ("status".equals(action)) {
            return ExtendUnlockControl.status(
                    this,
                    unlockExtensionRemaining() > 0,
                    unlockExtensionRemaining(),
                    agentScreenLease.hasTaskLease(now),
                    agentScreenLease.hasManualUnlockLease(now))
                    .put("action", "status")
                    .put("timestamp", Instant.now().toString())
                    .put("toolCallCount", callCount);
        }

        if ("release".equals(action)) {
            agentScreenLease.releaseManualUnlock();
            refreshAgentScreenAwakeState();
            return ExtendUnlockControl.status(
                    this,
                    unlockExtensionRemaining() > 0,
                    unlockExtensionRemaining(),
                    agentScreenLease.hasTaskLease(now),
                    agentScreenLease.hasManualUnlockLease(now))
                    .put("action", "release")
                    .put("releasedManualLease", true)
                    .put("timestamp", Instant.now().toString())
                    .put("toolCallCount", callCount);
        }

        int durationSeconds = arguments == null ? 180 : arguments.optInt("durationSeconds", 180);
        long durationMs = durationSeconds * 1000L;
        if (!ExtendUnlockControl.hasPermission(this)) {
            return ExtendUnlockControl.status(
                    this,
                    unlockExtensionRemaining() > 0,
                    unlockExtensionRemaining(),
                    agentScreenLease.hasTaskLease(now),
                    agentScreenLease.hasManualUnlockLease(now))
                    .put("action", "extend")
                    .put("extended", false)
                    .put("requiresSetup", true)
                    .put("setupAction", "write_secure_settings")
                    .put("timestamp", Instant.now().toString())
                    .put("toolCallCount", callCount);
        }

        long remainingMs = agentScreenLease.extendUnlock(durationMs, now);
        boolean applied = !isKeyguardLocked()
                && ExtendUnlockControl.apply(this, Math.max(ExtendUnlockControl.DEFAULT_EXTEND_MS, remainingMs));
        refreshAgentScreenAwakeState();
        return ExtendUnlockControl.status(
                this,
                unlockExtensionRemaining() > 0,
                unlockExtensionRemaining(),
                agentScreenLease.hasTaskLease(now),
                agentScreenLease.hasManualUnlockLease(now))
                .put("action", "extend")
                .put("extended", applied)
                .put("durationSeconds", durationSeconds)
                .put("timestamp", Instant.now().toString())
                .put("toolCallCount", callCount);
    }

    @Override
    @SuppressWarnings("deprecation")
    public JSONObject phoneWake(long callCount) throws JSONException {
        PowerManager power = (PowerManager) getSystemService(POWER_SERVICE);
        if (power == null) {
            return new JSONObject()
                    .put("woke", false)
                    .put("supported", false)
                    .put("error", "PowerManager is unavailable")
                    .put("timestamp", Instant.now().toString())
                    .put("toolCallCount", callCount);
        }

        boolean wasInteractive = power.isInteractive();
        long observationStartedAt = android.os.SystemClock.elapsedRealtime();
        boolean interactive = wasInteractive;
        if (!wasInteractive) {
            int flags = PowerManager.SCREEN_BRIGHT_WAKE_LOCK
                    | PowerManager.ACQUIRE_CAUSES_WAKEUP
                    | PowerManager.ON_AFTER_RELEASE;
            PowerManager.WakeLock wakeLock = power.newWakeLock(flags, "MCPocket:phoneWake");
            wakeLock.setReferenceCounted(false);
            try {
                wakeLock.acquire(3000L);
                long deadline = observationStartedAt + 1000L;
                do {
                    interactive = power.isInteractive();
                    if (interactive) {
                        break;
                    }
                    android.os.SystemClock.sleep(50L);
                } while (android.os.SystemClock.elapsedRealtime() < deadline);

                if (!interactive) {
                    interactive = power.isInteractive();
                }
            } finally {
                if (wakeLock.isHeld()) {
                    wakeLock.release();
                }
            }
        }

        long observationMs = android.os.SystemClock.elapsedRealtime() - observationStartedAt;
        boolean woke = !wasInteractive && interactive;
        KeyguardManager keyguard = (KeyguardManager) getSystemService(KEYGUARD_SERVICE);
        boolean keyguardLocked = keyguard != null && keyguard.isKeyguardLocked();
        return new JSONObject()
                .put("woke", woke)
                .put("wasInteractive", wasInteractive)
                .put("interactive", interactive)
                .put("observationMs", observationMs)
                .put("keyguardLocked", keyguardLocked)
                .put("unlocked", !keyguardLocked)
                // Lock screen still covering a trusted device: any screen command dismisses it, no owner input needed.
                .put("deviceLocked", keyguard != null && keyguard.isDeviceLocked())
                .put("trustedDismissible", keyguard != null && KeyguardTrust.classify(keyguardLocked, keyguard.isDeviceLocked())
                        == KeyguardTrust.State.TRUSTED_DISMISSIBLE)
                .put("keepsScreenAwake", false)
                .put("backgroundKeepAlive", false)
                .put("timestamp", Instant.now().toString())
                .put("toolCallCount", callCount);
    }

    @Override
    public JSONObject phoneHome(long callCount) throws JSONException {
        JSONObject wake = phoneWake(callCount);
        boolean interactive = wake.optBoolean("interactive", false);
        KeyguardManager keyguard = (KeyguardManager) getSystemService(KEYGUARD_SERVICE);
        boolean keyguardLocked = keyguard != null && keyguard.isKeyguardLocked();
        boolean secureKeyguard = keyguard != null && keyguard.isDeviceSecure();

        Intent home = new Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_HOME)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);

        if (keyguardLocked) {
            Intent unlock = new Intent(this, HyperUnlockActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                            | Intent.FLAG_ACTIVITY_CLEAR_TOP
                            | Intent.FLAG_ACTIVITY_NO_HISTORY)
                    .putExtra(AgentAttention.EXTRA_FORWARD_INTENT, home);
            try {
                startActivity(unlock);
                return new JSONObject()
                        .put("woke", wake.optBoolean("woke", false))
                        .put("interactive", interactive)
                        .put("keyguardLocked", true)
                        .put("secureKeyguard", secureKeyguard)
                        .put("dismissRequested", true)
                        .put("homeRequested", true)
                        .put("atHome", false)
                        // A secure keyguard may dismiss automatically via Extend Unlock.
                        // Starting the asynchronous transition does not prove owner input is needed.
                        .put("transitionPending", true)
                        .put("transition", "keyguard_dismiss_requested")
                        .put("next", "Recheck phone.status and ui_inspect after the transition before requesting owner authentication")
                        .put("toolCallCount", callCount);
            } catch (RuntimeException error) {
                return new JSONObject()
                        .put("woke", wake.optBoolean("woke", false))
                        .put("interactive", interactive)
                        .put("keyguardLocked", true)
                        .put("secureKeyguard", secureKeyguard)
                        .put("dismissRequested", false)
                        .put("homeRequested", false)
                        .put("atHome", false)
                        .put("requiresUserAction", true)
                        .put("reason", "keyguard_transition_blocked")
                        .put("toolCallCount", callCount);
            }
        }

        boolean homeRequested = false;
        String method = "launcher_intent";
        if (McpAccessibilityService.hasAccess(this)) {
            try {
                JSONObject result = McpAccessibilityService.action(
                        new JSONObject().put("action", "home"),
                        callCount);
                homeRequested = result.optBoolean("performed", false);
                method = "accessibility_home";
            } catch (RuntimeException ignored) {
            }
        }
        if (!homeRequested) {
            try {
                startActivity(home);
                homeRequested = true;
                method = "launcher_intent";
            } catch (RuntimeException ignored) {
            }
        }

        return new JSONObject()
                .put("woke", wake.optBoolean("woke", false))
                .put("interactive", interactive)
                .put("keyguardLocked", false)
                .put("secureKeyguard", secureKeyguard)
                .put("dismissRequested", false)
                .put("homeRequested", homeRequested)
                .put("atHome", homeRequested)
                .put("requiresUserAction", !homeRequested)
                .put("method", method)
                .put("toolCallCount", callCount);
    }

    @Override
    public JSONObject cameraCapture(JSONObject arguments, long callCount) throws JSONException {
        if (deviceCapabilities == null) {
            return capabilityRuntimeUnavailable("captured", callCount);
        }
        JSONObject result = deviceCapabilities.captureCamera(arguments, callCount);
        recordCapabilityAction("camera.capture", result, callCount);
        return result;
    }

    @Override
    public JSONObject phoneNotify(JSONObject arguments, long callCount) throws JSONException {
        if (deviceCapabilities == null) {
            return capabilityRuntimeUnavailable("notified", callCount);
        }
        JSONObject result = deviceCapabilities.notifyUser(arguments, callCount);
        recordCapabilityAction("phone.notify", result, callCount);
        return result;
    }

    @Override
    public JSONObject phoneSpeak(JSONObject arguments, long callCount) throws JSONException {
        if (deviceCapabilities == null) {
            return capabilityRuntimeUnavailable("speaking", callCount);
        }
        JSONObject result = deviceCapabilities.speak(arguments, callCount);
        recordCapabilityAction("phone.speak", result, callCount);
        return result;
    }

    @Override
    public JSONObject audioStatus(long callCount) throws JSONException {
        if (deviceCapabilities == null) {
            return capabilityRuntimeUnavailable("audio", callCount);
        }
        return deviceCapabilities.audioStatus(callCount);
    }

    @Override
    public JSONObject audioSet(JSONObject arguments, long callCount) throws JSONException {
        if (deviceCapabilities == null) {
            return capabilityRuntimeUnavailable("audio", callCount);
        }
        JSONObject result = deviceCapabilities.audioSet(arguments, callCount);
        recordCapabilityAction("audio.set", result, callCount);
        return result;
    }

    @Override
    public JSONObject microphoneRecord(JSONObject arguments, long callCount) throws JSONException {
        if (deviceCapabilities == null) {
            return capabilityRuntimeUnavailable("recorded", callCount);
        }
        JSONObject result = deviceCapabilities.recordMicrophone(arguments, callCount);
        recordCapabilityAction("microphone.record", result, callCount);
        return result;
    }

    @Override
    public JSONObject humanHelp(JSONObject arguments, long callCount) throws JSONException {
        JSONObject result = HumanHelpStore.createAndWait(this, arguments, callCount);
        recordCapabilityAction("human.help", result, callCount);
        return result;
    }

    @Override
    public JSONObject humanHelpStatus(JSONObject arguments, long callCount) throws JSONException {
        return HumanHelpStore.status(
                this,
                arguments.optString("requestId", ""),
                arguments.optBoolean("includeAttachmentData", true),
                arguments.optInt("waitMs", 0),
                callCount);
    }

    @Override
    public JSONObject notificationList(JSONObject arguments, long callCount) throws JSONException {
        return McpNotificationListenerService.list(
                this,
                Math.max(1, Math.min(200, arguments.optInt("limit", 50))),
                arguments.optBoolean("includeOwn", false),
                callCount);
    }

    @Override
    public JSONObject notificationGet(JSONObject arguments, long callCount) throws JSONException {
        return McpNotificationListenerService.get(this, arguments.optString("key", ""), callCount);
    }

    @Override
    public JSONObject notificationDismiss(JSONObject arguments, long callCount) throws JSONException {
        if (arguments.optBoolean("all"))
            return McpNotificationListenerService.dismissAll(this, arguments.getString("requestId"), callCount);
        return McpNotificationListenerService.dismiss(this, arguments.optString("key", ""), callCount);
    }

    @Override
    public JSONObject notificationActions(JSONObject arguments, long callCount) throws JSONException {
        return McpNotificationListenerService.actions(this, arguments.optString("key", ""), callCount);
    }

    @Override
    public JSONObject notificationInvokeAction(JSONObject arguments, long callCount) throws JSONException {
        JSONObject result = McpNotificationListenerService.invokeAction(
                this,
                arguments.optString("key", ""),
                arguments.optInt("actionIndex", -1),
                callCount);
        recordCapabilityAction("notification.invoke_action", result, callCount);
        return result;
    }

    @Override
    public JSONObject notificationReply(JSONObject arguments, long callCount) throws JSONException {
        Integer actionIndex = arguments.has("actionIndex")
                ? arguments.optInt("actionIndex", -1)
                : null;
        JSONObject result = McpNotificationListenerService.reply(
                this,
                arguments.optString("key", ""),
                actionIndex,
                arguments.optString("text", ""),
                callCount);
        recordCapabilityAction("notification.reply", result, callCount);
        return result;
    }

    @Override
    public JSONObject uiInspect(JSONObject arguments, long callCount) throws JSONException {
        return McpAccessibilityService.inspect(arguments, callCount);
    }

    @Override
    public JSONObject uiAction(JSONObject arguments, long callCount) throws JSONException {
        JSONObject result = McpAccessibilityService.action(arguments, callCount);
        recordCapabilityAction("ui.action", result, callCount);
        return result;
    }

    @Override
    public JSONObject uiPerform(JSONObject arguments, long callCount) throws JSONException {
        JSONObject result = McpAccessibilityService.perform(arguments, callCount);
        recordCapabilityAction("ui.perform", result, callCount);
        return result;
    }

    @Override
    public JSONObject uiType(JSONObject arguments, long callCount) throws JSONException {
        JSONObject result = McpAccessibilityService.type(arguments, callCount);
        recordCapabilityAction("ui.type", result, callCount);
        return result;
    }

    @Override
    public JSONObject uiScroll(JSONObject arguments, long callCount) throws JSONException {
        JSONObject result = McpAccessibilityService.scroll(arguments, callCount);
        recordCapabilityAction("ui.scroll", result, callCount);
        return result;
    }

    @Override
    public JSONObject screenCapture(JSONObject arguments, long callCount) throws JSONException {
        if (McpAccessibilityService.canTakeScreenshot(this)) {
            JSONObject accessibility = McpAccessibilityService.screenCapture(arguments, callCount);
            if (accessibility.optBoolean("captured", false) || !ScreenCaptureService.isActive()) {
                return accessibility;
            }
        }
        String visualContext = McpAccessibilityService.visualContext();
        return McpAccessibilityService.attachVisualMetadata(ScreenCaptureService.capture(arguments, callCount), visualContext);
    }

    @Override
    public JSONObject appList(JSONObject arguments, long callCount) throws JSONException {
        return AndroidAgentActions.appList(this, arguments, callCount);
    }

    @Override
    public JSONObject appLaunch(JSONObject arguments, long callCount) throws JSONException {
        JSONObject result = AndroidAgentActions.appLaunch(this, arguments, callCount);
        recordCapabilityAction("app.launch", result, callCount);
        return result;
    }

    @Override
    public JSONObject urlOpen(JSONObject arguments, long callCount) throws JSONException {
        JSONObject result = AndroidAgentActions.urlOpen(this, arguments, callCount);
        recordCapabilityAction("url.open", result, callCount);
        return result;
    }

    @Override
    public JSONObject locationGet(JSONObject arguments, long callCount) throws JSONException {
        return AndroidAgentActions.locationGet(this, arguments, callCount);
    }

    @Override
    public JSONObject clipboardGet(long callCount) throws JSONException {
        return AndroidAgentActions.clipboardGet(this, callCount);
    }

    @Override
    public JSONObject clipboardSet(JSONObject arguments, long callCount) throws JSONException {
        JSONObject result = AndroidAgentActions.clipboardSet(this, arguments, callCount);
        recordCapabilityAction("clipboard.set", result, callCount);
        return result;
    }

    @Override
    public JSONObject contactsSearch(JSONObject arguments, long callCount) throws JSONException {
        return AndroidPersonalDataActions.contactsSearch(this, arguments, callCount);
    }

    @Override
    public JSONObject contactsGet(JSONObject arguments, long callCount) throws JSONException {
        return AndroidPersonalDataActions.contactsGet(this, arguments, callCount);
    }

    @Override
    public JSONObject calendarList(JSONObject arguments, long callCount) throws JSONException {
        return AndroidPersonalDataActions.calendarList(this, arguments, callCount);
    }

    @Override
    public JSONObject calendarGet(JSONObject arguments, long callCount) throws JSONException {
        return AndroidPersonalDataActions.calendarGet(this, arguments, callCount);
    }

    @Override
    public JSONObject calendarCreate(JSONObject arguments, long callCount) throws JSONException {
        JSONObject result = AndroidPersonalDataActions.calendarCreate(this, arguments, callCount);
        recordCapabilityAction("calendar.create", result, callCount);
        return result;
    }

    @Override
    public JSONObject calendarUpdate(JSONObject arguments, long callCount) throws JSONException {
        JSONObject result = AndroidPersonalDataActions.calendarUpdate(this, arguments, callCount);
        recordCapabilityAction("calendar.update", result, callCount);
        return result;
    }

    @Override
    public JSONObject calendarDelete(JSONObject arguments, long callCount) throws JSONException {
        JSONObject result = AndroidPersonalDataActions.calendarDelete(this, arguments, callCount);
        recordCapabilityAction("calendar.delete", result, callCount);
        return result;
    }

    @Override
    public JSONObject filePick(JSONObject arguments, long callCount) throws JSONException {
        JSONObject result = PickerRequestStore.createAndWait(this, arguments, false, callCount);
        recordCapabilityAction("file.pick", result, callCount);
        return result;
    }

    @Override
    public JSONObject mediaPick(JSONObject arguments, long callCount) throws JSONException {
        JSONObject result = PickerRequestStore.createAndWait(this, arguments, true, callCount);
        recordCapabilityAction("media.pick", result, callCount);
        return result;
    }

    @Override
    public JSONObject shareSend(JSONObject arguments, long callCount) throws JSONException {
        JSONObject result = AndroidPersonalDataActions.shareSend(this, workspaceRoot(), arguments, callCount);
        recordCapabilityAction("share.send", result, callCount);
        return result;
    }

    private static String approvalArgumentSummary(String commandId, JSONObject arguments) {
        if (arguments == null || arguments.length() == 0) {
            return "";
        }
        try {
            JSONObject summary = new JSONObject();
            if ("process.exec".equals(commandId)) {
                summary.put("command", arguments.optString("command", ""));
                if (!arguments.optString("cwd", "").isEmpty()) {
                    summary.put("cwd", arguments.optString("cwd", ""));
                }
            } else if ("workspace.write".equals(commandId)) {
                summary.put("path", arguments.optString("path", ""));
                summary.put("append", arguments.optBoolean("append", false));
                summary.put("contentCharacters", arguments.optString("content", "").length());
            } else if ("app.update".equals(commandId)) {
                summary.put("url", arguments.optString("url", ""));
                String sha = arguments.optString("sha256", "");
                if (!sha.isEmpty()) summary.put("sha256", sha.length() > 16 ? sha.substring(0, 16) + "…" : sha);
            } else {
                Iterator<String> keys = arguments.keys();
                while (keys.hasNext() && summary.length() < 8) {
                    String key = keys.next();
                    String lower = key.toLowerCase();
                    if (lower.contains("token")
                            || lower.contains("secret")
                            || lower.contains("password")
                            || lower.contains("authorization")
                            || "stdin".equals(lower)
                            || "env".equals(lower)) {
                        summary.put(key, "<redacted>");
                        continue;
                    }
                    Object value = arguments.opt(key);
                    String rendered = value == null || value == JSONObject.NULL
                            ? "null"
                            : String.valueOf(value);
                    summary.put(key, rendered.length() > 240
                            ? rendered.substring(0, 240) + "…"
                            : rendered);
                }
            }
            return summary.length() == 0 ? "" : "\nArguments: " + summary.toString();
        } catch (JSONException ignored) {
            return "";
        }
    }

    private JSONObject capabilityRuntimeUnavailable(String resultKey, long callCount) throws JSONException {
        return new JSONObject()
                .put(resultKey, false)
                .put("errorCode", "capability_runtime_unavailable")
                .put("toolCallCount", callCount);
    }

    private void recordCapabilityAction(String capability, JSONObject result, long callCount) {
        String detail = result.optString("path", result.optString("errorCode", "ok"));
        String summary = capability + " #" + callCount + ": " + abbreviate(detail, 80);
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .putString(KEY_RECENT, summary + "\n" + Instant.now())
                .putLong(KEY_CALL_COUNT, callCount)
                .apply();
    }

    private void stopNode() {
        AgentUnlockControl.get(this).revoke("node_stopped");
        nodeActive = false;
        stopAlertSound();
        stopRelay();
        if (server != null) {
            server.stop();
            server = null;
        }
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .putBoolean(KEY_RUNNING, false)
                .putBoolean(KEY_DESIRED_RUNNING, false)
                .putBoolean(KEY_MEDIA_FOREGROUND_REQUESTED, false)
                .putString(KEY_ENDPOINT, "")
                .putString(KEY_REMOTE_ENDPOINT, "")
                .putString(KEY_RELAY_STATUS, "stopped")
                .putString(KEY_TOKEN, "")
                .putString(KEY_RECENT, "Node stopped at " + Instant.now())
                .remove(KEY_ERROR)
                .apply();
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    private void startRelayIfConfigured() {
        SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        String relayBaseUrl = prefs.getString(KEY_RELAY_BASE_URL, "");
        if (TextUtils.isEmpty(relayBaseUrl)) {
            prefs.edit()
                    .putString(KEY_RELAY_STATUS, "disabled")
                    .putString(KEY_REMOTE_ENDPOINT, "")
                    .apply();
            return;
        }
        relayBaseUrl = RelayClient.migrateLegacyRelayIfNeeded(prefs, relayBaseUrl);
        stopRelay();
        relayClient = new RelayClient(this, relayBaseUrl, new RelayClient.Listener() {
            @Override
            public void onRelayState(String status, String remoteEndpoint, String detail) {
                refreshLocalEndpoint();
                SharedPreferences.Editor editor = getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                        .putString(KEY_RELAY_STATUS, status)
                        .putString(KEY_REMOTE_ENDPOINT, remoteEndpoint == null ? "" : remoteEndpoint);
                if ("connected".equals(status)) {
                    editor.putLong(KEY_RELAY_HEARTBEAT, SystemClock.elapsedRealtime());
                }
                if (detail != null && !detail.isEmpty()) {
                    editor.putString(KEY_RECENT, "relay: " + detail + "\n" + Instant.now());
                }
                editor.apply();
            }

            @Override
            public void onLoopbackProxyFailure(String requestId, Exception error) {
                mainHandler.post(() -> recoverLocalMcpServer(requestId, error));
            }
        });
        relayClient.start();
    }

    private void recoverLocalMcpServer(String requestId, Exception error) {
        if (!nodeActive) return;
        // Recovery is serialized on the main thread by the RelayClient listener.
        String detail = error == null ? "unknown" : error.getClass().getSimpleName();
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .putString(KEY_RECENT, "loopback recovery: " + detail + " request=" + requestId + "\n" + Instant.now())
                .apply();
        try {
            if (server != null) {
                server.stop();
            }
            String token = getSharedPreferences(PREFS, MODE_PRIVATE).getString(KEY_TOKEN, "");
            server = new McpHttpServer(PORT, token, this);
            server.start();
            refreshLocalEndpoint();

            // Drop the current relay socket after local recovery so the next public
            // request is only accepted through a fresh, end-to-end healthy path.
            stopRelay();
            startRelayIfConfigured();
        } catch (Exception restartError) {
            recordFailure("Loopback recovery failed: " + restartError.getClass().getSimpleName()
                    + ": " + restartError.getMessage());
        }
    }

    private void stopRelay() {
        if (relayClient != null) {
            relayClient.close();
            relayClient = null;
        }
    }

    public static void resetRelayIdentity(Context context) {
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        RelayClient.resetIdentity(prefs);
        prefs.edit()
                .putString(KEY_REMOTE_ENDPOINT, "")
                .putString(KEY_RELAY_STATUS, "reset")
                .remove(KEY_RELAY_HEARTBEAT)
                .apply();
    }

    private void recordFailure(String message) {
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .putBoolean(KEY_RUNNING, false)
                .putString(KEY_ERROR, message)
                .apply();
    }

    private void startAsForeground(String message) {
        Notification notification = buildNotification(message);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            int types = 0;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                types |= ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE;
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                if (mediaForegroundRequested
                        && checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                    types |= ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA;
                }
                if (mediaForegroundRequested
                        && checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                    types |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
                }
            }
            if (mediaForegroundRequested
                    && (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
                    || checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED)) {
                types |= ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION;
            }
            if (types != 0) {
                startForeground(NOTIFICATION_ID, notification, types);
                return;
            }
        }
        startForeground(NOTIFICATION_ID, notification);
    }

    private void updateNotification(String message) {
        NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        manager.notify(NOTIFICATION_ID, buildNotification(message));
    }

    private Notification buildNotification(String message) {
        Intent openIntent = new Intent(this, DashboardActivity.class);
        PendingIntent pendingIntent = PendingIntent.getActivity(
                this,
                0,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_upload)
                .setContentTitle("PickPico node is running")
                .setContentText(message)
                .setStyle(new Notification.BigTextStyle().bigText(message))
                .setContentIntent(pendingIntent)
                .setOngoing(true)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setOnlyAlertOnce(true)
                .build();
    }

    private void createNotificationChannel() {
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID,
                "PickPico node",
                NotificationManager.IMPORTANCE_LOW);
        channel.setDescription("Shows when the local MCP execution node is reachable");
        NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        manager.createNotificationChannel(channel);
    }

    private void vibrate() {
        Vibrator vibrator = (Vibrator) getSystemService(VIBRATOR_SERVICE);
        if (vibrator != null && vibrator.hasVibrator()) {
            vibrator.vibrate(VibrationEffect.createOneShot(120L, VibrationEffect.DEFAULT_AMPLITUDE));
        }
    }

    private synchronized void stopAlertSound() {
        // This Handler also owns screen leases, updates and recovery work.
        mainHandler.removeCallbacks(ringStopRunnable);
        if (activeRing != null) {
            try {
                activeRing.stop();
            } catch (Exception ignored) {
            }
            activeRing = null;
        }
        restoreAlarmVolume();
    }

    private void restoreAlarmVolume() {
        if (previousAlarmVolume < 0) {
            return;
        }
        AudioManager audio = (AudioManager) getSystemService(AUDIO_SERVICE);
        if (audio != null) {
            audio.setStreamVolume(AudioManager.STREAM_ALARM, previousAlarmVolume, 0);
        }
        previousAlarmVolume = -1;
    }

    private void recordRing(long callCount, String state) {
        String summary = "phone_ring #" + callCount + ": " + state;
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .putString(KEY_RECENT, summary + "\n" + Instant.now())
                .putLong(KEY_CALL_COUNT, callCount)
                .apply();
        updateNotification(summary);
    }

    private synchronized void refreshLocalEndpoint() {
        if (!nodeActive) return;
        String current = "http://" + findLanAddress() + ":" + PORT + "/mcp";
        if (current.equals(endpoint)) return;
        endpoint = current;
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(KEY_ENDPOINT, current).apply();
        updateNotification("Listening on " + current);
    }

    private static String findLanAddress() {
        String siteLocalFallback = null;
        String publicFallback = null;
        try {
            for (NetworkInterface network : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!network.isUp() || network.isLoopback()) {
                    continue;
                }
                for (java.net.InetAddress address : Collections.list(network.getInetAddresses())) {
                    if (address instanceof Inet4Address && !address.isLoopbackAddress()) {
                        String candidate = address.getHostAddress();
                        String interfaceName = network.getName().toLowerCase(java.util.Locale.ROOT);
                        if ((interfaceName.startsWith("wlan") || interfaceName.startsWith("wifi"))
                                && address.isSiteLocalAddress()) {
                            return candidate;
                        }
                        if (address.isSiteLocalAddress() && siteLocalFallback == null) {
                            siteLocalFallback = candidate;
                        } else if (publicFallback == null) {
                            publicFallback = candidate;
                        }
                    }
                }
            }
        } catch (Exception ignored) {
            // The server still starts; the UI falls back to loopback until networking is available.
        }
        if (siteLocalFallback != null) {
            return siteLocalFallback;
        }
        return publicFallback == null ? "127.0.0.1" : publicFallback;
    }

    private static String activeTransport(NetworkCapabilities capabilities) {
        if (capabilities == null) {
            return "none";
        }
        if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
            return "wifi";
        }
        if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) {
            return "ethernet";
        }
        if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
            return "cellular";
        }
        if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
            return "vpn";
        }
        if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH)) {
            return "bluetooth";
        }
        return "other";
    }

    private File workspaceRoot() {
        File root = new File(getFilesDir(), "workspaces");
        if (!root.isDirectory() && !root.mkdirs() && !root.isDirectory()) {
            throw new IllegalStateException("Unable to create PickPico workspace root");
        }
        return root;
    }

    private int findNodeRuntimePid() {
        ActivityManager activityManager = (ActivityManager) getSystemService(ACTIVITY_SERVICE);
        if (activityManager == null) {
            return -1;
        }
        List<ActivityManager.RunningAppProcessInfo> processes = activityManager.getRunningAppProcesses();
        if (processes == null) {
            return -1;
        }

        String expectedProcessName = getPackageName() + ":node";
        for (ActivityManager.RunningAppProcessInfo process : processes) {
            if (expectedProcessName.equals(process.processName)) {
                return process.pid;
            }
        }
        return -1;
    }

    private File resolveExecDirectory(String cwd) throws IOException {
        if (cwd == null || cwd.isEmpty() || ".".equals(cwd)) {
            return workspaceRoot().getCanonicalFile();
        }
        File requested = new File(cwd);
        if (requested.isAbsolute()) {
            return requested.getCanonicalFile();
        }
        return resolveWorkspacePath(cwd);
    }

    private File resolveWorkspacePath(String path) throws IOException {
        File root = workspaceRoot().getCanonicalFile();
        String relative = path == null || path.isEmpty() ? "." : path;
        File candidate = new File(root, relative).getCanonicalFile();
        String rootPath = root.getPath();
        String candidatePath = candidate.getPath();
        if (!candidatePath.equals(rootPath)
                && !candidatePath.startsWith(rootPath + File.separator)) {
            throw new CommandRuntime.CommandInputException("Workspace path escapes the workspace root: " + relative);
        }
        return candidate;
    }

    private String workspaceRelativePath(File file) throws IOException {
        File root = workspaceRoot().getCanonicalFile();
        File canonical = file.getCanonicalFile();
        String rootPath = root.getPath();
        String candidatePath = canonical.getPath();
        if (candidatePath.equals(rootPath)) {
            return ".";
        }
        if (!candidatePath.startsWith(rootPath + File.separator)) {
            throw new CommandRuntime.CommandInputException("Path is outside the workspace root");
        }
        return candidatePath.substring(rootPath.length() + 1).replace(File.separatorChar, '/');
    }

    private boolean appendWorkspaceEntries(
            File directory,
            int maxDepth,
            int maxEntries,
            JSONArray entries) throws IOException, JSONException {
        return appendWorkspaceEntries(directory, 0, maxDepth, maxEntries, entries);
    }

    private boolean appendWorkspaceEntries(
            File directory,
            int depth,
            int maxDepth,
            int maxEntries,
            JSONArray entries) throws IOException, JSONException {
        File[] children = directory.listFiles();
        if (children == null) {
            return false;
        }
        Arrays.sort(children, (left, right) -> left.getName().compareToIgnoreCase(right.getName()));
        for (File child : children) {
            if (entries.length() >= maxEntries) {
                return true;
            }
            File canonical = child.getCanonicalFile();
            String relative;
            try {
                relative = workspaceRelativePath(canonical);
            } catch (CommandRuntime.CommandInputException ignored) {
                continue;
            }
            entries.put(new JSONObject()
                    .put("path", relative)
                    .put("name", child.getName())
                    .put("type", canonical.isDirectory() ? "directory" : "file")
                    .put("sizeBytes", canonical.isFile() ? canonical.length() : 0L)
                    .put("modifiedEpochMs", canonical.lastModified()));
            if (canonical.isDirectory() && depth < maxDepth) {
                if (appendWorkspaceEntries(canonical, depth + 1, maxDepth, maxEntries, entries)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static String findExecutable(String name) {
        String path = System.getenv("PATH");
        if (path == null || path.isEmpty()) {
            path = "/system/bin:/system/xbin";
        }
        for (String directory : path.split(":")) {
            if (directory.isEmpty()) {
                continue;
            }
            File candidate = new File(directory, name);
            if (candidate.isFile() && candidate.canExecute()) {
                return candidate.getAbsolutePath();
            }
        }
        return null;
    }

    private synchronized void rememberProcessSession(ProcessSession session) {
        Iterator<Map.Entry<String, ProcessSession>> iterator = processSessions.entrySet().iterator();
        while (processSessions.size() >= MAX_PROCESS_SESSIONS && iterator.hasNext()) {
            ProcessSession candidate = iterator.next().getValue();
            if (!candidate.process.isAlive()) {
                if (!candidate.execution.inputFinished()) candidate.execution.stop(true);
                iterator.remove();
            }
        }
        if (processSessions.size() >= MAX_PROCESS_SESSIONS) {
            session.execution.stop(true);
            throw new CommandRuntime.CommandInputException(
                    "Too many running PickPico process sessions; stop one before starting another");
        }
        processSessions.put(session.sessionId, session);
    }

    private synchronized ProcessSession requireProcessSession(String sessionId) {
        ProcessSession session = processSessions.get(sessionId);
        if (session == null) {
            throw new CommandRuntime.CommandInputException("Unknown process session: " + sessionId);
        }
        return session;
    }

    private JSONObject processSessionResult(ProcessSession session, long callCount) throws JSONException {
        boolean running = session.process.isAlive();
        if (!running) {
            try {
                joinCapture(session.stdoutThread);
                joinCapture(session.stderrThread);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
            }
        }
        JSONObject result = new JSONObject()
                .put("sessionId", session.sessionId)
                .put("command", session.command)
                .put("shell", "/system/bin/sh")
                .put("cwd", session.cwd)
                .put("background", true)
                .put("status", running ? "running" : "exited")
                .put("running", running)
                .put("timedOut", session.execution.timedOut())
                .put("stdinState", session.execution.stdinState())
                .put("stdinError", session.execution.stdinError())
                .put("error", session.execution.error().isEmpty() ? JSONObject.NULL : session.execution.error())
                .put("stdout", session.stdout.text())
                .put("stderr", session.stderr.text())
                .put("stdoutTruncated", session.stdout.truncated())
                .put("stderrTruncated", session.stderr.truncated())
                .put("durationMs", SystemClock.elapsedRealtime() - session.startedElapsed)
                .put("startedAt", session.startedAt)
                .put("toolCallCount", callCount);
        if (!running) {
            try {
                result.put("exitCode", session.process.exitValue());
            } catch (IllegalThreadStateException ignored) {
                result.put("exitCode", JSONObject.NULL);
            }
        } else {
            result.put("exitCode", JSONObject.NULL);
        }
        return result;
    }

    private synchronized void stopAllProcessSessions() {
        for (ProcessSession session : processSessions.values()) {
            if (session.process.isAlive() || !session.execution.inputFinished()) {
                terminateProcessGroup(session, true);
            }
        }
        processSessions.clear();
    }

    private static void terminateProcessGroup(ProcessSession session, boolean force) {
        session.execution.stop(force);
    }

    private static void terminateProcessGroup(Process process, int processGroupId, boolean force) {
        int signal = force ? OsConstants.SIGKILL : OsConstants.SIGTERM;
        try {
            if (processGroupId > 0) {
                Os.kill(-processGroupId, signal);
            } else if (force) {
                process.destroyForcibly();
            } else {
                process.destroy();
            }
        } catch (Exception ignored) {
            if (force) {
                process.destroyForcibly();
            } else {
                process.destroy();
            }
        }

        try {
            process.waitFor(750L, TimeUnit.MILLISECONDS);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        }

        if (process.isAlive()) {
            try {
                if (processGroupId > 0) {
                    Os.kill(-processGroupId, OsConstants.SIGKILL);
                } else {
                    process.destroyForcibly();
                }
            } catch (Exception ignored) {
                process.destroyForcibly();
            }
            try {
                process.waitFor(750L, TimeUnit.MILLISECONDS);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static int waitForProcessGroupId(File pidFile, long timeoutMs) throws Exception {
        long deadline = SystemClock.elapsedRealtime() + timeoutMs;
        while (SystemClock.elapsedRealtime() < deadline) {
            if (pidFile.isFile() && pidFile.length() > 0L) {
                String text = readProcessOutput(new FileInputStream(pidFile), 64).trim();
                if (!text.isEmpty()) {
                    int pid = Integer.parseInt(text);
                    if (pid > 0) {
                        return pid;
                    }
                }
            }
            Thread.sleep(10L);
        }
        throw new IOException("Timed out waiting for process group ID");
    }

    private static String shellQuote(String value) {
        return "'" + value.replace("'", "'\"'\"'") + "'";
    }

    private static List<String> commandArgv(String command) {
        switch (command) {
            case "identity":
                return Collections.singletonList("/system/bin/id");
            case "kernel":
                return Arrays.asList("/system/bin/uname", "-a");
            case "model_property":
                return Arrays.asList("/system/bin/getprop", "ro.product.model");
            case "data_disk":
                return Arrays.asList("/system/bin/df", "-h", "/data");
            default:
                return null;
        }
    }

    void recordExec(String command, long callCount, String result) {
        String summary = "exec #" + callCount + ": " + abbreviate(command, 80) + " (" + result + ")";
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .putString(KEY_RECENT, summary + "\n" + Instant.now())
                .putLong(KEY_CALL_COUNT, callCount)
                .apply();
    }

    private static JSONObject execFailure(
            String command,
            String cwd,
            String error,
            long started,
            long callCount) throws JSONException {
        return new JSONObject()
                .put("command", command)
                .put("shell", "/system/bin/sh")
                .put("cwd", cwd.isEmpty() ? JSONObject.NULL : cwd)
                .put("executed", false)
                .put("timedOut", false)
                .put("error", error)
                .put("durationMs", SystemClock.elapsedRealtime() - started)
                .put("timestamp", Instant.now().toString())
                .put("toolCallCount", callCount);
    }

    private static void joinCapture(Thread thread) throws InterruptedException {
        if (thread != null) {
            thread.join(250L);
        }
    }

    private static void closeQuietly(java.io.Closeable closeable) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        } catch (IOException ignored) {
        }
    }

    private static final class ProcessSession {
        final String sessionId;
        final String command;
        final String cwd;
        final int processGroupId;
        final Process process;
        final StreamCapture stdout;
        final StreamCapture stderr;
        final Thread stdoutThread;
        final Thread stderrThread;
        final ProcessExecution execution;
        final long startedElapsed;
        final String startedAt;

        ProcessSession(
                String sessionId,
                String command,
                String cwd,
                int processGroupId,
                Process process,
                StreamCapture stdout,
                StreamCapture stderr,
                Thread stdoutThread,
                Thread stderrThread,
                ProcessExecution execution,
                long startedElapsed) {
            this.sessionId = sessionId;
            this.command = command;
            this.cwd = cwd;
            this.processGroupId = processGroupId;
            this.process = process;
            this.stdout = stdout;
            this.stderr = stderr;
            this.stdoutThread = stdoutThread;
            this.stderrThread = stderrThread;
            this.execution = execution;
            this.startedElapsed = startedElapsed;
            this.startedAt = Instant.now().toString();
        }
    }

    private static final class StreamCapture implements Runnable {
        private final InputStream input;
        private final int maxBytes;
        private final ByteArrayOutputStream captured = new ByteArrayOutputStream();
        private volatile boolean truncated;

        StreamCapture(InputStream input, int maxBytes) {
            this.input = input;
            this.maxBytes = maxBytes;
        }

        @Override
        public void run() {
            byte[] buffer = new byte[4096];
            try {
                int read;
                while ((read = input.read(buffer)) >= 0) {
                    int remaining = maxBytes - captured.size();
                    if (remaining > 0) {
                        int accepted = Math.min(read, remaining);
                        captured.write(buffer, 0, accepted);
                        if (accepted < read) {
                            truncated = true;
                        }
                    } else if (read > 0) {
                        truncated = true;
                    }
                }
            } catch (IOException ignored) {
            }
        }

        String text() {
            try {
                return StandardCharsets.UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.IGNORE)
                        .decode(java.nio.ByteBuffer.wrap(captured.toByteArray())).toString();
            } catch (java.nio.charset.CharacterCodingException impossible) { return ""; }
        }

        boolean truncated() {
            return truncated;
        }
    }

    private static String readProcessOutput(InputStream input, int maxBytes) throws Exception {
        try (InputStream closeable = input; ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[1024];
            int total = 0;
            int read;
            while ((read = closeable.read(buffer)) >= 0) {
                int accepted = Math.min(read, maxBytes - total);
                if (accepted > 0) {
                    output.write(buffer, 0, accepted);
                    total += accepted;
                }
                if (total >= maxBytes) {
                    break;
                }
            }
            return output.toString(StandardCharsets.UTF_8.name());
        }
    }

    private static String abbreviate(String value, int maxLength) {
        if (value.length() <= maxLength) {
            return value;
        }
        return value.substring(0, maxLength - 1) + "…";
    }
}
