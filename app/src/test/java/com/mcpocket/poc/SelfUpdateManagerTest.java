package com.mcpocket.poc;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.assertThrows;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

import android.content.pm.ServiceInfo;

import org.json.JSONObject;
import org.junit.Test;

public final class SelfUpdateManagerTest {
    @Test public void completedAdbUpdateIsNotReportedAsInterruptedAfterRestart() throws Exception {
        android.content.Context context = mock(android.content.Context.class);
        android.content.pm.PackageManager packages = mock(android.content.pm.PackageManager.class);
        android.content.pm.PackageInfo installed = mock(android.content.pm.PackageInfo.class);
        installed.versionCode = 42; when(installed.getLongVersionCode()).thenReturn(42L);
        when(context.getPackageName()).thenReturn("com.mcpocket.poc"); when(context.getPackageManager()).thenReturn(packages);
        when(packages.getPackageInfo("com.mcpocket.poc", 0)).thenReturn(installed);
        JSONObject state = new JSONObject().put("status", "staging").put("running", true).put("candidateVersionCode", 42);
        SelfUpdateManager.markFinished();
        try (var storage = mockStatic(SelfUpdateState.class, CALLS_REAL_METHODS)) {
            storage.when(() -> SelfUpdateState.read(context)).thenReturn(state);
            storage.when(() -> SelfUpdateState.candidateFile(context)).thenReturn(mock(java.io.File.class));
            storage.when(() -> SelfUpdateState.write(eq(context), any())).thenAnswer(call -> null);
            JSONObject result = SelfUpdateManager.status(context, 1);
            assertEquals("installed", result.getString("status")); assertFalse(result.has("interrupted")); assertFalse(result.has("error"));
            storage.verify(() -> SelfUpdateState.write(eq(context), any()), times(1));
            var installer = mock(android.content.pm.PackageInstaller.class);
            when(packages.getPackageInstaller()).thenReturn(installer);
            when(installer.getSessionInfo(8)).thenReturn(mock(android.content.pm.PackageInstaller.SessionInfo.class));
            state.put("status", "installing").put("running", true).put("candidateVersionCode", 43).put("sessionId", 8);
            assertTrue(SelfUpdateManager.status(context, 2).getBoolean("active"));
            assertEquals("installing", state.getString("status"));
            SelfUpdateManager.markFinished();
        }
    }

    @Test
    public void detectsOnlyInterruptedInFlightStates() throws Exception {
        assertTrue(SelfUpdateManager.isInFlightState(new JSONObject().put("status", "downloading")));
        assertTrue(SelfUpdateManager.isInFlightState(new JSONObject().put("status", "staging")));
        assertTrue(SelfUpdateManager.isInFlightState(new JSONObject().put("status", "installing")));
        assertFalse(SelfUpdateManager.isInFlightState(new JSONObject().put("status", "failed")));
        assertFalse(SelfUpdateManager.isInFlightState(new JSONObject().put("status", "pending_user_action")));
        assertFalse(SelfUpdateManager.isInFlightState(null));
    }

    @Test
    public void updateChannelUsesConfiguredRelayOrExplicitManifest() throws Exception {
        assertEquals(
                "https://relay.example.test/v1/update/latest",
                SelfUpdateManager.updateManifestForRelay("https://relay.example.test/"));
        assertEquals(
                "https://updates.example.test/latest.json",
                SelfUpdateManager.resolveManifestUrl(
                        null,
                        new JSONObject().put("manifestUrl", "https://updates.example.test/latest.json")));
    }

    @Test(expected = CommandRuntime.CommandInputException.class)
    public void missingUpdateSourceDoesNotUseProjectInfrastructure() {
        SelfUpdateManager.updateManifestForRelay("");
    }

    @Test
    public void marksAnInstalledCandidateOnlyOnce() throws Exception {
        JSONObject pending = new JSONObject().put("status", "pending_user_action");
        JSONObject installed = new JSONObject().put("status", "installed");

        assertTrue(SelfUpdateManager.shouldMarkInstalled(pending, 64L, 64L));
        assertTrue(SelfUpdateManager.shouldMarkInstalled(pending, 65L, 64L));
        assertFalse(SelfUpdateManager.shouldMarkInstalled(installed, 64L, 64L));
        assertFalse(SelfUpdateManager.shouldMarkInstalled(pending, 63L, 64L));
        assertFalse(SelfUpdateManager.shouldMarkInstalled(pending, 64L, -1L));
    }

    @Test
    public void android10DoesNotRequireCameraOrMicrophoneForegroundTypes() {
        assertFalse(AndroidDeviceCapabilities.requiresForegroundTypeOnSdk(
                29, ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA));
        assertFalse(AndroidDeviceCapabilities.requiresForegroundTypeOnSdk(
                29, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE));
        assertTrue(AndroidDeviceCapabilities.requiresForegroundTypeOnSdk(
                29, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION));
        assertTrue(AndroidDeviceCapabilities.requiresForegroundTypeOnSdk(
                30, ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA));
        assertTrue(AndroidDeviceCapabilities.requiresForegroundTypeOnSdk(
                30, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE));
    }

    @Test
    public void capabilityRegistryRequiresTheActualMediaForegroundType() {
        assertTrue(AndroidCapabilityRegistry.foregroundTypeReady(
                29,
                0,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA));
        assertFalse(AndroidCapabilityRegistry.foregroundTypeReady(
                30,
                0,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA));
        assertTrue(AndroidCapabilityRegistry.foregroundTypeReady(
                30,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA));
        assertFalse(AndroidCapabilityRegistry.foregroundTypeReady(
                30,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA));
    }
}
