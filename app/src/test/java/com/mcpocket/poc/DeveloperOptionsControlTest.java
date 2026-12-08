package com.mcpocket.poc;

import android.app.Application;
import android.app.KeyguardManager;
import android.provider.Settings;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 31)
public class DeveloperOptionsControlTest {
    @Test public void usbWorkaroundIsLimitedToSamsungAndroid16() {
        assertTrue(DeveloperOptionsControl.requiresUsbDebugging("samsung", 36));
        assertFalse(DeveloperOptionsControl.requiresUsbDebugging("google", 36));
        assertFalse(DeveloperOptionsControl.requiresUsbDebugging("samsung", 35));
        assertFalse(DeveloperOptionsControl.requiresUsbDebugging("samsung", 37));
    }

    @Test public void samsungToggleEnablesBothTransportsAndDisablesBoth() throws Exception {
        String manufacturer = android.os.Build.MANUFACTURER;
        int sdk = android.os.Build.VERSION.SDK_INT;
        try {
            org.robolectric.util.ReflectionHelpers.setStaticField(android.os.Build.class, "MANUFACTURER", "samsung");
            org.robolectric.util.ReflectionHelpers.setStaticField(android.os.Build.VERSION.class, "SDK_INT", 36);
            Application app = RuntimeEnvironment.getApplication();
            shadowOf(app).grantPermissions(DeveloperOptionsControl.PERMISSION);
            assertTrue(DeveloperOptionsControl.setEnabled(app, true).getBoolean("verified"));
            assertTrue(DeveloperOptionsControl.status(app).getBoolean("usbDebuggingEnabled"));
            assertTrue(DeveloperOptionsControl.status(app).getBoolean("wirelessDebuggingEnabled"));
            assertTrue(DeveloperOptionsControl.setEnabled(app, false).getBoolean("verified"));
            assertFalse(DeveloperOptionsControl.status(app).getBoolean("usbDebuggingEnabled"));
        } finally {
            org.robolectric.util.ReflectionHelpers.setStaticField(android.os.Build.class, "MANUFACTURER", manufacturer);
            org.robolectric.util.ReflectionHelpers.setStaticField(android.os.Build.VERSION.class, "SDK_INT", sdk);
        }
    }
    @Test public void missingGrantLeavesSettingsUntouched() {
        Application app = RuntimeEnvironment.getApplication();
        shadowOf(app).denyPermissions(DeveloperOptionsControl.PERMISSION);
        Settings.Global.putInt(app.getContentResolver(), Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0);
        assertThrows(CommandRuntime.CommandInputException.class, () -> DeveloperOptionsControl.setEnabled(app, true));
        assertEquals(0, Settings.Global.getInt(app.getContentResolver(), Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, -1));
    }
    @Test public void directControlCanReenableAfterAllAdbTransportsAreOff() throws Exception {
        Application app = RuntimeEnvironment.getApplication();
        shadowOf(app).grantPermissions(DeveloperOptionsControl.PERMISSION);
        Settings.Global.putInt(app.getContentResolver(), Settings.Global.ADB_ENABLED, 1);
        app.getSharedPreferences("picoadb_state", 0).edit().putBoolean("paired", true).putString("last_pair_at", "keep").commit();
        assertTrue(DeveloperOptionsControl.setEnabled(app, false).getBoolean("verified"));
        assertFalse(DeveloperOptionsControl.status(app).getBoolean("usbDebuggingEnabled"));
        assertTrue(DeveloperOptionsControl.setEnabled(app, true).getBoolean("verified"));
        assertTrue(DeveloperOptionsControl.hasPermission(app));
        assertTrue(app.getSharedPreferences("picoadb_state", 0).getBoolean("paired", false));
        assertEquals("keep", app.getSharedPreferences("picoadb_state", 0).getString("last_pair_at", ""));
    }
    @Test public void existingOwnerPermissionWorksWithoutWakingThePhone() throws Exception {
        Application app = RuntimeEnvironment.getApplication();
        shadowOf(app).grantPermissions(DeveloperOptionsControl.PERMISSION);
        shadowOf((KeyguardManager) app.getSystemService(Application.KEYGUARD_SERVICE)).setKeyguardLocked(true);
        assertTrue(DeveloperOptionsControl.setEnabled(app, true).getBoolean("verified"));
    }
    @Test public void networkLossRecoversButManualOffRemainsOff() throws Exception {
        Application app = RuntimeEnvironment.getApplication();
        shadowOf(app).grantPermissions(DeveloperOptionsControl.PERMISSION);
        android.content.Context c = org.mockito.Mockito.spy(new android.content.ContextWrapper(app));
        var networks = org.mockito.Mockito.mock(android.net.ConnectivityManager.class);
        var wifi = org.mockito.Mockito.mock(android.net.Network.class);
        var capabilities = org.mockito.Mockito.mock(android.net.NetworkCapabilities.class);
        org.mockito.Mockito.doReturn(networks).when(c).getSystemService(android.net.ConnectivityManager.class);
        org.mockito.Mockito.when(networks.getActiveNetwork()).thenReturn(wifi);
        DeveloperOptionsControl.setEnabled(c, true);
        Settings.Global.putInt(c.getContentResolver(), DeveloperOptionsControl.WIFI_ADB, 0);
        DeveloperOptionsControl.observe(c);
        assertTrue(DeveloperOptionsControl.status(c).getBoolean("networkInterrupted"));
        org.mockito.Mockito.when(networks.getNetworkCapabilities(wifi)).thenReturn(capabilities);
        org.mockito.Mockito.when(capabilities.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)).thenReturn(true);
        assertTrue(DeveloperOptionsControl.ensureEnabled(c));
        Settings.Global.putInt(c.getContentResolver(), DeveloperOptionsControl.WIFI_ADB, 0);
        DeveloperOptionsControl.observe(c);
        assertFalse(DeveloperOptionsControl.status(c).getBoolean("requestedEnabled"));
        assertFalse(DeveloperOptionsControl.ensureEnabled(c));
        DeveloperOptionsControl.setEnabled(c, false);
        assertFalse(DeveloperOptionsControl.ensureEnabled(c));
    }

}
