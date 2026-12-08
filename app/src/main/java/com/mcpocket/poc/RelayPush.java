package com.mcpocket.poc;

import android.content.Context;
import com.google.firebase.FirebaseApp;
import com.google.firebase.FirebaseOptions;
import com.google.firebase.messaging.FirebaseMessaging;
import org.json.JSONObject;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;

/** Optional, self-registering FCM wake channel. No analytics SDK or manual tokens. */
final class RelayPush {
    static boolean initialize(Context context) {
        try {
            if (FirebaseApp.getApps(context).isEmpty()) {
                try (InputStream input = context.getAssets().open("firebase-options.json")) {
                    java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
                    byte[] buffer = new byte[4096];
                    int read;
                    while ((read = input.read(buffer)) != -1) bytes.write(buffer, 0, read);
                    JSONObject config = new JSONObject(bytes.toString("UTF-8"));
                    FirebaseApp.initializeApp(context, new FirebaseOptions.Builder()
                            .setApplicationId(config.getString("applicationId"))
                            .setApiKey(config.getString("apiKey"))
                            .setGcmSenderId(config.getString("senderId"))
                            .setProjectId(config.getString("projectId")).build());
                }
            }
            return true;
        } catch (Exception error) {
            record(context, "error", error.getClass().getSimpleName());
            return false;
        }
    }

    static void register(Context context, RelayClient relay) {
        if (!initialize(context)) return;
        FirebaseMessaging.getInstance().getToken().addOnSuccessListener(token -> {
            context.getSharedPreferences(McpNodeService.PREFS, Context.MODE_PRIVATE).edit()
                    .putString("push_token", token).apply();
            relay.registerPushToken(token);
        }).addOnFailureListener(error -> record(context, "error", error.getClass().getSimpleName()));
    }

    static void record(Context context, String key, String value) {
        context.getSharedPreferences(McpNodeService.PREFS, Context.MODE_PRIVATE).edit()
                .putString("push_" + key, value).apply();
    }

    static JSONObject diagnostics(Context context) throws org.json.JSONException {
        android.content.SharedPreferences prefs = context.getSharedPreferences(McpNodeService.PREFS, Context.MODE_PRIVATE);
        return new JSONObject().put("tokenPresent", !prefs.getString("push_token", "").isEmpty())
                .put("relayRegistered", prefs.getBoolean("push_registered", false))
                .put("lastWakeAt", prefs.getString("push_lastWakeAt", ""))
                .put("lastPriority", prefs.getString("push_priority", ""))
                .put("error", prefs.getString("push_error", ""));
    }
}
