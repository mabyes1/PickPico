package com.mcpocket.poc;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.RemoteInput;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;

import androidx.core.app.NotificationManagerCompat;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;

public final class McpNotificationListenerService extends NotificationListenerService {
    private static volatile McpNotificationListenerService activeInstance;

    @Override
    public void onListenerConnected() {
        activeInstance = this;
        super.onListenerConnected();
    }

    @Override
    public void onListenerDisconnected() {
        if (activeInstance == this) {
            activeInstance = null;
        }
        super.onListenerDisconnected();
    }

    static boolean hasAccess(Context context) {
        Set<String> enabled = NotificationManagerCompat.getEnabledListenerPackages(context);
        return enabled.contains(context.getPackageName());
    }

    static void requestReconnect(Context context) {
        try {
            requestRebind(new ComponentName(context, McpNotificationListenerService.class));
        } catch (Throwable ignored) {
        }
    }

    static JSONObject list(Context context, int limit, boolean includeOwn, long callCount) throws JSONException {
        JSONObject availability = availability(context, callCount);
        if (!availability.optBoolean("available")) {
            return availability;
        }
        List<StatusBarNotification> items = activeNotifications();
        items.sort(Comparator.comparingLong(StatusBarNotification::getPostTime).reversed());
        List<JSONObject> visible = new java.util.ArrayList<>();
        java.util.Map<String, Integer> seen = new java.util.HashMap<>();
        int summariesHidden = 0, duplicatesHidden = 0;
        for (StatusBarNotification sbn : items) {
            if (!includeOwn && context.getPackageName().equals(sbn.getPackageName())) {
                continue;
            }
            JSONObject full = toJson(context, sbn);
            Notification notification = sbn.getNotification();
            // Group summaries ("3 new messages") carry no title or text of their own.
            if (notification != null && (notification.flags & Notification.FLAG_GROUP_SUMMARY) != 0
                    && full.optString("title").isEmpty() && full.optString("text").isEmpty()) {
                summariesHidden++;
                continue;
            }
            JSONObject item = listItem(full);
            // Some apps post one message twice (plain + conversation style); keep the one with actions.
            String sameMessage = sbn.getPackageName() + "\u0000" + full.optString("title") + "\u0000"
                    + full.optString("text") + "\u0000" + (sbn.getPostTime() / 2000L);
            Integer previous = seen.get(sameMessage);
            if (previous != null) {
                duplicatesHidden++;
                if (item.optInt("actionCount") > visible.get(previous).optInt("actionCount")) visible.set(previous, item);
                continue;
            }
            seen.put(sameMessage, visible.size());
            visible.add(item);
        }
        JSONArray notifications = new JSONArray();
        for (int i = 0; i < visible.size() && i < limit; i++) notifications.put(visible.get(i));
        JSONObject result = new JSONObject()
                .put("available", true)
                .put("accessGranted", true)
                .put("listenerConnected", activeInstance != null)
                .put("notifications", notifications)
                .put("count", notifications.length())
                .put("totalCount", visible.size())
                .put("truncated", visible.size() > notifications.length())
                .put("toolCallCount", callCount);
        if (summariesHidden > 0) result.put("groupSummariesHidden", summariesHidden);
        if (duplicatesHidden > 0) result.put("duplicatesHidden", duplicatesHidden);
        return result;
    }

    /** What an Agent needs to triage a notification; notification.get returns every field. */
    static JSONObject listItem(JSONObject full) throws JSONException {
        JSONObject item = new JSONObject()
                .put("key", full.getString("key"))
                .put("appLabel", full.optString("appLabel"))
                .put("packageName", full.optString("packageName"))
                .put("postedAt", TimeText.iso(full.optLong("postTime")))
                .put("postTime", full.optLong("postTime"))
                .put("title", full.optString("title"))
                .put("text", full.optString("text"));
        String bigText = full.optString("bigText");
        if (!bigText.isEmpty() && !bigText.equals(full.optString("text"))) item.put("bigText", bigText);
        if (!full.optString("subText").isEmpty()) item.put("subText", full.optString("subText"));
        if (full.optInt("actionCount") > 0) item.put("actionCount", full.optInt("actionCount"));
        if (!full.isNull("category") && !full.optString("category").isEmpty()) item.put("category", full.optString("category"));
        if (full.optBoolean("ongoing")) item.put("ongoing", true);
        if (!full.optBoolean("clearable", true)) item.put("clearable", false);
        return item;
    }

    // One snapshot and one Android batch call. Save before changing notifications so a lost
    // response can be recovered without deleting the next set of arriving notifications.
    static synchronized JSONObject dismissAll(Context context, String requestId, long callCount) throws JSONException {
        JSONObject ready = availability(context, callCount);
        if (!ready.optBoolean("available")) return ready;
        java.io.File dir = new java.io.File(context.getFilesDir(), "workspaces/notification-reports");
        java.io.File report = new java.io.File(dir, requestId + ".json");
        try {
            if (report.isFile()) {
                JSONObject saved = new JSONObject(new String(java.nio.file.Files.readAllBytes(report.toPath()), java.nio.charset.StandardCharsets.UTF_8));
                saved.put("replayed", true);
                saved.put("verification", NotificationBatch.verify(NotificationBatch.candidates(saved.getJSONArray("notifications")), activeKeys()));
                return saved;
            }
            JSONObject snapshot = list(context, 200, false, callCount);
            if (!snapshot.optBoolean("available")) return snapshot;
            if (snapshot.optBoolean("truncated")) return new JSONObject().put("isError", true)
                    .put("error", "notification_batch_limit").put("totalCount", snapshot.optInt("totalCount"))
                    .put("message", "More than 200 active notifications; nothing cleared. Use bounded per-key cleanup first.");
            JSONArray full = snapshot.getJSONArray("notifications"), compact = new JSONArray();
            for (int i = 0; i < full.length(); i++) compact.put(NotificationBatch.compact(full.getJSONObject(i)));
            Set<String> keys = NotificationBatch.candidates(full);
            JSONObject result = new JSONObject().put("requestId", requestId).put("snapshotAt", java.time.Instant.now().toString())
                    .put("notifications", compact).put("snapshotCount", full.length())
                    .put("retainedCount", full.length() - keys.size()).put("requestedCount", keys.size())
                    .put("reportPath", "notification-reports/" + requestId + ".json")
                    .put("status", "prepared").put("replayed", false);
            if (!dir.isDirectory() && !dir.mkdirs()) throw new java.io.IOException("Cannot create report directory");
            writeReport(report, result);
            McpNotificationListenerService listener = activeInstance;
            if (listener == null) return result.put("isError", true).put("error", "listener_disconnected_before_dispatch");
            listener.cancelNotifications(keys.toArray(new String[0]));
            result.put("status", "dispatched");
            JSONObject verification = NotificationBatch.verify(keys, activeKeys());
            for (int retry = 0; retry < 5 && !verification.optBoolean("verified"); retry++) {
                try { Thread.sleep(100); } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); break; }
                verification = NotificationBatch.verify(keys, activeKeys());
            }
            result.put("verification", verification);
            result.put("status", verification.getString("status"));
            writeReport(report, result);
            return result;
        } catch (Exception error) {
            return new JSONObject().put("isError", true).put("error", "notification_batch_failed")
                    .put("reportPath", "notification-reports/" + requestId + ".json")
                    .put("message", "Read the saved report and current notifications before retrying with a new requestId.")
                    .put("errorType", error.getClass().getSimpleName());
        }
    }

    private static Set<String> activeKeys() {
        if (activeInstance == null) throw new IllegalStateException("Notification listener disconnected; cannot verify");
        Set<String> keys = new java.util.HashSet<>();
        for (StatusBarNotification sbn : activeNotifications()) keys.add(sbn.getKey());
        return keys;
    }

    private static void writeReport(java.io.File target, JSONObject value) throws java.io.IOException {
        android.util.AtomicFile file = new android.util.AtomicFile(target);
        java.io.FileOutputStream stream = file.startWrite();
        try {
            stream.write(value.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            file.finishWrite(stream);
        } catch (java.io.IOException error) { file.failWrite(stream); throw error; }
    }

    static JSONObject get(Context context, String key, long callCount) throws JSONException {
        JSONObject availability = availability(context, callCount);
        if (!availability.optBoolean("available")) {
            return availability;
        }
        for (StatusBarNotification sbn : activeNotifications()) {
            if (key.equals(sbn.getKey())) {
                return new JSONObject()
                        .put("available", true)
                        .put("notification", toJson(context, sbn))
                        .put("toolCallCount", callCount);
            }
        }
        return new JSONObject()
                .put("available", true)
                .put("found", false)
                .put("key", key)
                .put("toolCallCount", callCount);
    }

    static JSONObject dismiss(Context context, String key, long callCount) throws JSONException {
        JSONObject availability = availability(context, callCount);
        if (!availability.optBoolean("available")) {
            return availability;
        }
        McpNotificationListenerService instance = activeInstance;
        if (instance == null) {
            return new JSONObject()
                    .put("available", false)
                    .put("accessGranted", true)
                    .put("listenerConnected", false)
                    .put("requiresSetup", true)
                    .put("message", "Notification access is granted but Android has not connected the listener yet")
                    .put("toolCallCount", callCount);
        }
        boolean found = false;
        boolean clearable = false;
        for (StatusBarNotification sbn : activeNotifications()) {
            if (key.equals(sbn.getKey())) {
                found = true;
                clearable = sbn.isClearable();
                break;
            }
        }
        if (found && clearable) {
            instance.cancelNotification(key);
        }
        return new JSONObject()
                .put("available", true)
                .put("found", found)
                .put("clearable", clearable)
                .put("dismissed", found && clearable)
                .put("key", key)
                .put("toolCallCount", callCount);
    }

    static JSONObject actions(Context context, String key, long callCount) throws JSONException {
        JSONObject availability = availability(context, callCount);
        if (!availability.optBoolean("available")) {
            return availability;
        }
        StatusBarNotification sbn = findNotification(key);
        if (sbn == null) {
            return new JSONObject()
                    .put("available", true)
                    .put("found", false)
                    .put("key", key)
                    .put("actions", new JSONArray())
                    .put("count", 0)
                    .put("toolCallCount", callCount);
        }
        JSONArray items = actionDescriptors(sbn.getNotification());
        return new JSONObject()
                .put("available", true)
                .put("found", true)
                .put("key", key)
                .put("actions", items)
                .put("count", items.length())
                .put("toolCallCount", callCount);
    }

    static JSONObject invokeAction(Context context, String key, int actionIndex, long callCount) throws JSONException {
        JSONObject availability = availability(context, callCount);
        if (!availability.optBoolean("available")) {
            return availability;
        }
        StatusBarNotification sbn = findNotification(key);
        Notification.Action action = actionAt(sbn, actionIndex);
        if (action == null) {
            return actionNotFound(key, actionIndex, callCount);
        }
        if (action.actionIntent == null) {
            return new JSONObject()
                    .put("available", true)
                    .put("found", true)
                    .put("invoked", false)
                    .put("errorCode", "notification_action_has_no_intent")
                    .put("key", key)
                    .put("actionIndex", actionIndex)
                    .put("toolCallCount", callCount);
        }
        try {
            action.actionIntent.send();
            return new JSONObject()
                    .put("available", true)
                    .put("found", true)
                    .put("invoked", true)
                    .put("key", key)
                    .put("actionIndex", actionIndex)
                    .put("title", chars(action.title))
                    .put("toolCallCount", callCount);
        } catch (PendingIntent.CanceledException error) {
            return new JSONObject()
                    .put("available", true)
                    .put("found", true)
                    .put("invoked", false)
                    .put("errorCode", "notification_action_cancelled")
                    .put("message", error.getMessage())
                    .put("key", key)
                    .put("actionIndex", actionIndex)
                    .put("toolCallCount", callCount);
        }
    }

    static JSONObject reply(
            Context context,
            String key,
            Integer requestedActionIndex,
            String text,
            long callCount) throws JSONException {
        JSONObject availability = availability(context, callCount);
        if (!availability.optBoolean("available")) {
            return availability;
        }
        StatusBarNotification sbn = findNotification(key);
        if (sbn == null || sbn.getNotification() == null || sbn.getNotification().actions == null) {
            return new JSONObject()
                    .put("available", true)
                    .put("found", false)
                    .put("supportsReply", false)
                    .put("replied", false)
                    .put("key", key)
                    .put("toolCallCount", callCount);
        }

        Notification.Action selected = null;
        int selectedIndex = -1;
        Notification.Action[] notificationActions = sbn.getNotification().actions;
        if (requestedActionIndex != null) {
            if (requestedActionIndex >= 0 && requestedActionIndex < notificationActions.length) {
                Notification.Action candidate = notificationActions[requestedActionIndex];
                RemoteInput[] inputs = candidate == null ? null : candidate.getRemoteInputs();
                if (inputs != null && inputs.length > 0) {
                    selected = candidate;
                    selectedIndex = requestedActionIndex;
                }
            }
        } else {
            for (int index = 0; index < notificationActions.length; index++) {
                Notification.Action candidate = notificationActions[index];
                RemoteInput[] inputs = candidate == null ? null : candidate.getRemoteInputs();
                if (inputs != null && inputs.length > 0) {
                    selected = candidate;
                    selectedIndex = index;
                    break;
                }
            }
        }

        if (selected == null || selected.actionIntent == null) {
            return new JSONObject()
                    .put("available", true)
                    .put("found", true)
                    .put("supportsReply", false)
                    .put("replied", false)
                    .put("key", key)
                    .put("actionIndex", requestedActionIndex == null ? JSONObject.NULL : requestedActionIndex)
                    .put("toolCallCount", callCount);
        }

        RemoteInput[] remoteInputs = selected.getRemoteInputs();
        Bundle results = new Bundle();
        for (RemoteInput input : remoteInputs) {
            results.putCharSequence(input.getResultKey(), text);
        }
        Intent fillIn = new Intent();
        RemoteInput.addResultsToIntent(remoteInputs, fillIn, results);
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
            RemoteInput.setResultsSource(fillIn, RemoteInput.SOURCE_FREE_FORM_INPUT);
        }
        try {
            selected.actionIntent.send(context, 0, fillIn);
            return new JSONObject()
                    .put("available", true)
                    .put("found", true)
                    .put("supportsReply", true)
                    .put("replied", true)
                    .put("key", key)
                    .put("actionIndex", selectedIndex)
                    .put("title", chars(selected.title))
                    .put("textCharacters", text.length())
                    .put("toolCallCount", callCount);
        } catch (PendingIntent.CanceledException error) {
            return new JSONObject()
                    .put("available", true)
                    .put("found", true)
                    .put("supportsReply", true)
                    .put("replied", false)
                    .put("errorCode", "notification_reply_cancelled")
                    .put("message", error.getMessage())
                    .put("key", key)
                    .put("actionIndex", selectedIndex)
                    .put("toolCallCount", callCount);
        }
    }

    private static JSONObject availability(Context context, long callCount) throws JSONException {
        boolean granted = hasAccess(context);
        if (!granted) {
            return new JSONObject()
                    .put("available", false)
                    .put("accessGranted", false)
                    .put("listenerConnected", false)
                    .put("requiresSetup", true)
                    .put("setupAction", "android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS")
                    .put("message", "Enable Notification access for PickPico in Android settings")
                    .put("toolCallCount", callCount);
        }
        if (activeInstance == null) {
            requestReconnect(context);
            return new JSONObject()
                    .put("available", false)
                    .put("accessGranted", true)
                    .put("listenerConnected", false)
                    .put("requiresSetup", true)
                    .put("message", "Notification access is enabled; waiting for Android to bind the listener")
                    .put("toolCallCount", callCount);
        }
        return new JSONObject()
                .put("available", true)
                .put("accessGranted", true)
                .put("listenerConnected", true)
                .put("toolCallCount", callCount);
    }

    private static List<StatusBarNotification> activeNotifications() {
        McpNotificationListenerService instance = activeInstance;
        List<StatusBarNotification> result = new ArrayList<>();
        if (instance == null) {
            return result;
        }
        StatusBarNotification[] active = instance.getActiveNotifications();
        if (active != null) {
            java.util.Collections.addAll(result, active);
        }
        return result;
    }

    private static StatusBarNotification findNotification(String key) {
        for (StatusBarNotification sbn : activeNotifications()) {
            if (key.equals(sbn.getKey())) {
                return sbn;
            }
        }
        return null;
    }

    private static Notification.Action actionAt(StatusBarNotification sbn, int actionIndex) {
        if (sbn == null || sbn.getNotification() == null || sbn.getNotification().actions == null) {
            return null;
        }
        Notification.Action[] actions = sbn.getNotification().actions;
        if (actionIndex < 0 || actionIndex >= actions.length) {
            return null;
        }
        return actions[actionIndex];
    }

    private static JSONArray actionDescriptors(Notification notification) throws JSONException {
        JSONArray result = new JSONArray();
        if (notification == null || notification.actions == null) {
            return result;
        }
        for (int index = 0; index < notification.actions.length; index++) {
            Notification.Action action = notification.actions[index];
            if (action == null) {
                continue;
            }
            RemoteInput[] remoteInputs = action.getRemoteInputs();
            JSONArray inputs = new JSONArray();
            if (remoteInputs != null) {
                for (RemoteInput input : remoteInputs) {
                    JSONArray choices = new JSONArray();
                    CharSequence[] rawChoices = input.getChoices();
                    if (rawChoices != null) {
                        for (CharSequence choice : rawChoices) {
                            choices.put(chars(choice));
                        }
                    }
                    inputs.put(new JSONObject()
                            .put("resultKey", input.getResultKey())
                            .put("label", chars(input.getLabel()))
                            .put("allowFreeFormInput", input.getAllowFreeFormInput())
                            .put("choices", choices));
                }
            }
            int semanticAction = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P
                    ? action.getSemanticAction()
                    : Notification.Action.SEMANTIC_ACTION_NONE;
            result.put(new JSONObject()
                    .put("index", index)
                    .put("title", chars(action.title))
                    .put("semanticAction", semanticAction)
                    .put("allowsGeneratedReplies", action.getAllowGeneratedReplies())
                    .put("hasIntent", action.actionIntent != null)
                    .put("supportsReply", inputs.length() > 0)
                    .put("remoteInputs", inputs));
        }
        return result;
    }

    private static JSONObject actionNotFound(String key, int actionIndex, long callCount) throws JSONException {
        return new JSONObject()
                .put("available", true)
                .put("found", false)
                .put("invoked", false)
                .put("errorCode", "notification_action_not_found")
                .put("key", key)
                .put("actionIndex", actionIndex)
                .put("toolCallCount", callCount);
    }

    private static JSONObject toJson(Context context, StatusBarNotification sbn) throws JSONException {
        Notification notification = sbn.getNotification();
        Bundle extras = notification == null ? null : notification.extras;
        String title = extras == null ? "" : chars(extras.getCharSequence(Notification.EXTRA_TITLE));
        String text = extras == null ? "" : chars(extras.getCharSequence(Notification.EXTRA_TEXT));
        String bigText = extras == null ? "" : chars(extras.getCharSequence(Notification.EXTRA_BIG_TEXT));
        String subText = extras == null ? "" : chars(extras.getCharSequence(Notification.EXTRA_SUB_TEXT));
        String appLabel = sbn.getPackageName();
        try {
            appLabel = context.getPackageManager()
                    .getApplicationLabel(context.getPackageManager().getApplicationInfo(sbn.getPackageName(), 0))
                    .toString();
        } catch (Exception ignored) {
        }
        JSONObject result = new JSONObject()
                .put("key", sbn.getKey())
                .put("packageName", sbn.getPackageName())
                .put("appLabel", appLabel)
                .put("id", sbn.getId())
                .put("tag", sbn.getTag() == null ? JSONObject.NULL : sbn.getTag())
                .put("postTime", sbn.getPostTime())
                .put("postedAt", TimeText.iso(sbn.getPostTime()))
                .put("title", title)
                .put("text", text)
                .put("bigText", bigText)
                .put("subText", subText)
                .put("clearable", sbn.isClearable())
                .put("ongoing", notification != null && (notification.flags & Notification.FLAG_ONGOING_EVENT) != 0)
                .put("actionCount", notification == null || notification.actions == null ? 0 : notification.actions.length)
                .put("category", notification == null || notification.category == null
                        ? JSONObject.NULL
                        : notification.category);
        if (notification != null) {
            result.put("channelId", notification.getChannelId())
                    .put("onlyAlertOnce", (notification.flags & Notification.FLAG_ONLY_ALERT_ONCE) != 0);
            if (context.getPackageName().equals(sbn.getPackageName())) {
                NotificationManager manager = context.getSystemService(NotificationManager.class);
                android.app.NotificationChannel channel = manager.getNotificationChannel(notification.getChannelId());
                if (channel != null) result.put("channelImportance", channel.getImportance())
                        .put("channelSoundEnabled", channel.getSound() != null)
                        .put("channelVibrationEnabled", channel.shouldVibrate());
            }
        }
        return result;
    }

    private static String chars(CharSequence value) {
        return value == null ? "" : value.toString();
    }
}
