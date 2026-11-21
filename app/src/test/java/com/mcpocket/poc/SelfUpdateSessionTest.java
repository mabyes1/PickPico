package com.mcpocket.poc;

import android.content.Context;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.file.Files;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.ArgumentCaptor;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33)
public class SelfUpdateSessionTest {
    @Test public void selfUpdateStreamsVerifiedApkAndCommitsWithoutAdb() throws Exception {
        Context context = spy(RuntimeEnvironment.getApplication());
        PackageManager packages = mock(PackageManager.class);
        PackageInstaller installer = mock(PackageInstaller.class);
        PackageInstaller.Session session = mock(PackageInstaller.Session.class);
        doReturn(packages).when(context).getPackageManager();
        when(packages.getPackageInstaller()).thenReturn(installer);
        when(installer.createSession(any())).thenReturn(8); when(installer.openSession(8)).thenReturn(session);
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        when(session.openWrite(eq("base.apk"), eq(0L), anyLong())).thenReturn(output);
        File apk = new File(context.getCacheDir(), "self-update-test.apk");
        byte[] bytes = {1, 4, 9}; Files.write(apk.toPath(), bytes);
        JSONObject state = new JSONObject();
        try (var storage = mockStatic(SelfUpdateState.class, CALLS_REAL_METHODS);
             var managers = mockStatic(PicoAdbManager.class)) {
            PicoAdbManager adb = mock(PicoAdbManager.class);
            managers.when(() -> PicoAdbManager.get(context)).thenReturn(adb);
            when(adb.status()).thenReturn(new JSONObject().put("paired", true));
            when(adb.isAutoReconnectEnabled()).thenReturn(false);
            storage.when(() -> SelfUpdateState.read(context)).thenReturn(state);
            storage.when(() -> SelfUpdateState.write(eq(context), any())).thenAnswer(call -> null);
            SelfUpdateManager.installVerified(context, apk);
            var params = ArgumentCaptor.forClass(PackageInstaller.SessionParams.class);
            verify(installer).createSession(params.capture());
            assertEquals(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED, (int) org.robolectric.util.ReflectionHelpers.getField(params.getValue(), "requireUserAction"));
            assertArrayEquals(bytes, output.toByteArray()); verify(session).fsync(output); verify(session).commit(any());
            assertEquals("android_session", state.getString("installMode"));
            assertEquals("installing", state.getString("status"));
            new SelfUpdateInstallReceiver().onReceive(context, new android.content.Intent().putExtra("sessionId", 7));
            assertEquals("installing", state.getString("status"));
            verify(adb, never()).execute(any(), anyBoolean(), anyLong());
        } finally { Files.delete(apk.toPath()); SelfUpdateManager.markFinished(); }
    }

    @Test public void pairedUpdateRestoresSettingsOnReplacementAndFailure() throws Exception {
        Context c = RuntimeEnvironment.getApplication();
        org.robolectric.Shadows.shadowOf((android.app.Application)c).grantPermissions(DeveloperOptionsControl.PERMISSION);
        PicoAdbManager adb = mock(PicoAdbManager.class);
        try (var managers = mockStatic(PicoAdbManager.class)) {
            managers.when(() -> PicoAdbManager.get(c)).thenReturn(adb);
            when(adb.status()).thenReturn(new JSONObject().put("paired", true));
            when(adb.isAutoReconnectEnabled()).thenReturn(true);
            for (boolean success : new boolean[]{true, false}) {
                DeveloperOptionsControl.setEnabled(c, false);
                SelfUpdateState.write(c, new JSONObject());
                doAnswer(call -> {
                    assertTrue(DeveloperOptionsControl.status(c).getBoolean("wirelessDebuggingEnabled"));
                    return new JSONObject().put("success", success);
                }).when(adb).execute(any(), eq(false), eq(0L));
                if (success) {
                    SelfUpdateManager.installVerified(c, new File(c.getCacheDir(), "verified.apk"));
                    assertTrue(SelfUpdateState.read(c).has("debuggingBeforeUpdate"));
                    new NodeRestoreReceiver().onReceive(c, new android.content.Intent(android.content.Intent.ACTION_MY_PACKAGE_REPLACED));
                } else {
                    // ADB failure falls back to the installer session, which has no APK file here.
                    assertThrows(java.io.FileNotFoundException.class,
                            () -> SelfUpdateManager.installVerified(c, new File(c.getCacheDir(), "verified.apk")));
                    assertTrue(SelfUpdateState.read(c).has("pairedAdbError"));
                }
                assertFalse(DeveloperOptionsControl.status(c).getBoolean("wirelessDebuggingEnabled"));
                assertFalse(DeveloperOptionsControl.status(c).getBoolean("developerOptionsEnabled"));
                assertFalse(SelfUpdateState.read(c).has("debuggingBeforeUpdate"));
            }
        }
    }
}
