package com.mcpocket.poc;

import android.Manifest;
import android.content.ComponentName;
import android.content.Context;
import android.content.pm.PackageManager;
import android.provider.Settings;
import android.text.TextUtils;

import java.util.ArrayList;
import java.util.List;

final class AccessibilityServiceSetting {
    private static final String KEY = Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES;

    private AccessibilityServiceSetting() {}

    static boolean isEnabled(Context context) {
        ComponentName own = new ComponentName(context, McpAccessibilityService.class);
        String value = Settings.Secure.getString(context.getContentResolver(), KEY);
        for (String entry : TextUtils.split(value == null ? "" : value, ":")) {
            if (own.equals(ComponentName.unflattenFromString(entry))) return true;
        }
        return false;
    }

    static boolean setEnabled(Context context, boolean enabled) {
        if (context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS)
                != PackageManager.PERMISSION_GRANTED) {
            return !enabled && McpAccessibilityService.disableFromDashboard();
        }
        ComponentName own = new ComponentName(context, McpAccessibilityService.class);
        String value = Settings.Secure.getString(context.getContentResolver(), KEY);
        List<String> services = new ArrayList<>();
        for (String entry : TextUtils.split(value == null ? "" : value, ":")) {
            if (!own.equals(ComponentName.unflattenFromString(entry))) services.add(entry);
        }
        if (enabled) services.add(own.flattenToString());
        try {
            return Settings.Secure.putString(context.getContentResolver(), KEY, TextUtils.join(":", services))
                    && isEnabled(context) == enabled;
        } catch (SecurityException denied) {
            return false;
        }
    }
}
