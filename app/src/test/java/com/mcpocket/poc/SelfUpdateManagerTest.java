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
        }
    }

    @Test public void pairedSelfUpdateUsesVerifiedApkWithoutAnotherConfirmation() throws Exception {
        android.content.Context context = mock(android.content.Context.class);
        PicoAdbManager manager = mock(PicoAdbManager.class);
        JSONObject state = new JSONObject().put("status", "staging").put("running", true);
        java.io.File apk = new java.io.File("verified.apk");
        try (var settings = mockStatic(android.provider.Settings.Global.class);
             var lookup = mockStatic(PicoAdbManager.class);
             var storage = mockStatic(SelfUpdateState.class, CALLS_REAL_METHODS)) {
            settings.when(() -> android.provider.Settings.Global.getInt(any(), eq(DeveloperOptionsControl.WIFI_ADB), eq(0))).thenReturn(1);
            lookup.when(() -> PicoAdbManager.get(context)).thenReturn(manager);
            storage.when(() -> SelfUpdateState.read(context)).thenReturn(state);
            storage.when(() -> SelfUpdateState.write(eq(context), any())).thenAnswer(call -> null);
            when(manager.status()).thenReturn(new JSONObject().put("connected", false).put("paired", true).put("autoReconnectEnabled", true));
            when(manager.execute(any(), eq(false), eq(0L))).thenReturn(new JSONObject().put("success", true));
            assertTrue(SelfUpdateManager.tryPairedAdbInstall(context, apk));
            assertEquals("paired_adb", state.getString("installMode"));
            var command = org.mockito.ArgumentCaptor.forClass(JSONObject.class);
            verify(manager).execute(command.capture(), eq(false), eq(0L));
            assertEquals(apk.getCanonicalPath(), command.getValue().getJSONArray("args").getString(2));
            when(manager.execute(any(), eq(false), eq(0L))).thenReturn(new JSONObject().put("success", false));
            assertThrows(IllegalStateException.class, () -> SelfUpdateManager.tryPairedAdbInstall(context, apk));
        }
    }
    @Test public void disconnectedOrOwnerDisabledAdbKeepsAndroidConfirmation() throws Exception {
        android.content.Context context = mock(android.content.Context.class);
        PicoAdbManager manager = mock(PicoAdbManager.class);
        try (var settings = mockStatic(android.provider.Settings.Global.class); var lookup = mockStatic(PicoAdbManager.class)) {
            lookup.when(() -> PicoAdbManager.get(context)).thenReturn(manager);
            assertFalse(SelfUpdateManager.tryPairedAdbInstall(context, new java.io.File("unused.apk")));
            lookup.verifyNoInteractions();
            settings.when(() -> android.provider.Settings.Global.getInt(any(), eq(DeveloperOptionsControl.WIFI_ADB), eq(0))).thenReturn(1);
            when(manager.status()).thenReturn(new JSONObject().put("connected", false));
            assertFalse(SelfUpdateManager.tryPairedAdbInstall(context, new java.io.File("unused.apk")));
            verify(manager, never()).execute(any(), anyBoolean(), anyLong());
        }
    }

    @Test
    public void detectsOnlyInterruptedInFlightStates() throws Exception {
        assertTrue(SelfUpdateManager.isInFlightState(new JSONObject().put("status", "downloading")));
        assertTrue(SelfUpdateManager.isInFlightState(new JSONObject().put("status", "staging")));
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
