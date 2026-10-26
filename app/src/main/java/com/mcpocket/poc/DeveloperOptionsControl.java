package com.mcpocket.poc;

import android.content.Context;
import android.content.pm.PackageManager;
import android.provider.Settings;
import org.json.JSONException;
import org.json.JSONObject;

/** Narrow system-setting control that survives turning the ADB transport off. */
final class DeveloperOptionsControl {
    static final String PERMISSION = "android.permission.WRITE_SECURE_SETTINGS";
    static final String WIFI_ADB = "adb_wifi_enabled";

    static boolean hasPermission(Context context) {
        return context.checkSelfPermission(PERMISSION) == PackageManager.PERMISSION_GRANTED;
    }

    private static android.content.SharedPreferences prefs(Context c) { return c.getSharedPreferences("developer_control", 0); }
    private static boolean wifiConnected(Context c) {
        android.net.ConnectivityManager manager = c.getSystemService(android.net.ConnectivityManager.class);
        android.net.NetworkCapabilities network = manager == null ? null : manager.getNetworkCapabilities(manager.getActiveNetwork());
        return network != null && network.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI);
    }
    private static boolean watching;
    static synchronized void watch(Context c) {
        if (watching) return; watching = true;
        if (!prefs(c).contains("enabled")) prefs(c).edit().putBoolean("enabled", read(c, WIFI_ADB)).apply();
        android.os.Handler handler = new android.os.Handler(android.os.Looper.getMainLooper());
        c.getContentResolver().registerContentObserver(Settings.Global.getUriFor(WIFI_ADB), false,
                new android.database.ContentObserver(handler) {
                    @Override public void onChange(boolean self) { handler.postDelayed(() -> observe(c), 500); }
                });
    }
    static void observe(Context c) {
        boolean on = read(c, WIFI_ADB);
        boolean interrupted = !on && !wifiConnected(c) && prefs(c).getBoolean("enabled", false);
        prefs(c).edit().putBoolean("enabled", on || interrupted).putBoolean("network_interrupted", interrupted).apply();
    }
    static boolean ensureEnabled(Context c) throws JSONException {
        if (read(c, WIFI_ADB)) return true;
        if (!prefs(c).getBoolean("network_interrupted", false) || !prefs(c).getBoolean("enabled", false)
                || !hasPermission(c) || !wifiConnected(c)
                || !read(c, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED)
                || requiresUsbDebugging() && !read(c, Settings.Global.ADB_ENABLED)) return false;
        write(c, WIFI_ADB, true);
        prefs(c).edit().putBoolean("network_interrupted", false).apply();
        return read(c, WIFI_ADB);
    }

    static JSONObject status(Context context) throws JSONException {
        return new JSONObject()
                .put("permissionGranted", hasPermission(context))
                .put("requestedEnabled", prefs(context).getBoolean("enabled", read(context, WIFI_ADB)))
                .put("networkInterrupted", prefs(context).getBoolean("network_interrupted", false))
                .put("developerOptionsEnabled", read(context, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED))
                .put("wirelessDebuggingEnabled", read(context, WIFI_ADB))
                .put("usbDebuggingEnabled", read(context, Settings.Global.ADB_ENABLED))
                .put("usbDebuggingRequiredForWireless", requiresUsbDebugging())
                .put("grantCommand", "adb shell pm grant " + context.getPackageName() + " " + PERMISSION);
    }

    static synchronized JSONObject setEnabled(Context context, boolean enabled) throws JSONException {
        if (!hasPermission(context)) throw new CommandRuntime.CommandInputException(
                "WRITE_SECURE_SETTINGS_REQUIRED: run picoadb.authorize_control once while ADB is connected, or use the grant script");
        prefs(context).edit().putBoolean("enabled", enabled).putBoolean("network_interrupted", false).commit();
        if (enabled) {
            write(context, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, true);
            // Samsung Android 16 stops adbd when the lock-screen USB mode resets
            // to charging if USB debugging is off, even while adb_wifi_enabled=1.
            if (requiresUsbDebugging()) write(context, Settings.Global.ADB_ENABLED, true);
            write(context, WIFI_ADB, true);
        } else {
            write(context, WIFI_ADB, false);
            write(context, Settings.Global.ADB_ENABLED, false);
            write(context, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, false);
        }
        JSONObject state = status(context);
        boolean verified = enabled
                ? state.getBoolean("developerOptionsEnabled") && state.getBoolean("wirelessDebuggingEnabled")
                        && (!requiresUsbDebugging() || state.getBoolean("usbDebuggingEnabled"))
                : !state.getBoolean("developerOptionsEnabled") && !state.getBoolean("wirelessDebuggingEnabled")
                        && !state.getBoolean("usbDebuggingEnabled");
        return state.put("requestedEnabled", enabled).put("verified", verified)
                .put("pendingUserAction", enabled && !state.getBoolean("wirelessDebuggingEnabled"));
    }

    static JSONObject authorize(Context context) throws JSONException {
        if (!hasPermission(context)) {
            JSONObject result = PicoAdbManager.get(context).execute(new JSONObject()
                    .put("command", "pm grant " + context.getPackageName() + " " + PERMISSION)
                    .put("timeoutMs", 30000).put("maxOutputBytes", 2048), true, 0L);
            if (!result.optBoolean("success")) return result.put("permissionGranted", false);
        }
        return status(context).put("success", hasPermission(context));
    }

    static synchronized void restore(Context c, JSONObject before) {
        write(c, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, before.optBoolean("developerOptionsEnabled"));
        write(c, Settings.Global.ADB_ENABLED, before.optBoolean("usbDebuggingEnabled"));
        write(c, WIFI_ADB, before.optBoolean("wirelessDebuggingEnabled"));
        prefs(c).edit().putBoolean("enabled", before.optBoolean("requestedEnabled"))
                .putBoolean("network_interrupted", before.optBoolean("networkInterrupted")).commit();
    }

    static boolean requiresUsbDebugging() {
        return requiresUsbDebugging(android.os.Build.MANUFACTURER, android.os.Build.VERSION.SDK_INT);
    }

    static boolean requiresUsbDebugging(String manufacturer, int sdk) {
        return "samsung".equalsIgnoreCase(manufacturer) && sdk == 36;
    }

    private static boolean read(Context context, String key) {
        return Settings.Global.getInt(context.getContentResolver(), key, 0) != 0;
    }

    private static void write(Context context, String key, boolean enabled) {
        if (!Settings.Global.putInt(context.getContentResolver(), key, enabled ? 1 : 0))
            throw new IllegalStateException("Android rejected setting " + key);
    }
}
