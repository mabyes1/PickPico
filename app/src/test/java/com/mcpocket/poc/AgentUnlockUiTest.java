package com.mcpocket.poc;

import android.hardware.biometrics.BiometricPrompt;
import android.os.CancellationSignal;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.ArgumentCaptor;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33)
public class AgentUnlockUiTest {
    @Test public void settingsContainsNoPinFieldAndOpeningItDoesNotAuthorize() throws Exception {
        org.robolectric.Shadows.shadowOf(org.robolectric.RuntimeEnvironment.getApplication())
                .grantPermissions("android.permission.HIDE_OVERLAY_WINDOWS");
        try (var activity = Robolectric.buildActivity(AgentUnlockActivity.class).setup()) {
            assertTrue((activity.get().getWindow().getAttributes().flags & WindowManager.LayoutParams.FLAG_SECURE) != 0);
            java.util.List<View> views = new java.util.ArrayList<>(); collect(activity.get().getWindow().getDecorView(), views);
            assertFalse(views.stream().anyMatch(v -> v instanceof EditText));
            assertFalse(AgentUnlockControl.get(activity.get()).active());
            assertThrows(CommandRuntime.CommandInputException.class, () -> McpAccessibilityService.inspect(new org.json.JSONObject(), 1));
        }
    }
    @Test public void onlyNativeSuccessCanGrantAndLateConsentStillWorks() throws Exception {
        exerciseNativeCallback(true);
    }
    @Test public void nativeCancellationNeverGrants() throws Exception {
        exerciseNativeCallback(false);
    }
    private void exerciseNativeCallback(boolean succeed) throws Exception {
        org.robolectric.Shadows.shadowOf(org.robolectric.RuntimeEnvironment.getApplication())
                .grantPermissions("android.permission.HIDE_OVERLAY_WINDOWS", ExtendUnlockControl.PERMISSION, "android.permission.USE_BIOMETRIC");
        AgentUnlockControl control = mock(AgentUnlockControl.class);
        when(control.requestsAllowed()).thenReturn(true);
        BiometricPrompt prompt = mock(BiometricPrompt.class);
        try (var lookup = mockStatic(AgentUnlockControl.class);
             var builders = mockConstruction(BiometricPrompt.Builder.class, withSettings().defaultAnswer(RETURNS_SELF),
                     (builder, context) -> when(builder.build()).thenReturn(prompt))) {
            lookup.when(() -> AgentUnlockControl.get(any())).thenReturn(control);
            try (var activity = Robolectric.buildActivity(AgentUnlockActivity.class).setup()) {
                java.util.List<View> views = new java.util.ArrayList<>(); collect(activity.get().getWindow().getDecorView(), views);
                Button allow = (Button) views.stream().filter(v -> v instanceof Button && ((Button)v).getText().toString().startsWith("使用指紋")).findFirst().get();
                allow.performClick(); allow.performClick();
                ArgumentCaptor<BiometricPrompt.AuthenticationCallback> callback = ArgumentCaptor.forClass(BiometricPrompt.AuthenticationCallback.class);
                verify(prompt).authenticate(any(CancellationSignal.class), any(java.util.concurrent.Executor.class), callback.capture());
                verify(control, never()).acceptOwnerAuthentication(anyString());
                if (succeed) {
                    callback.getValue().onAuthenticationSucceeded(mock(BiometricPrompt.AuthenticationResult.class));
                    verify(control).acceptOwnerAuthentication("biometric"); assertTrue(activity.get().isFinishing());
                } else {
                    callback.getValue().onAuthenticationError(5, "Cancelled");
                    verify(control, never()).acceptOwnerAuthentication(anyString());
                }
            }
        }
    }
    private static void collect(View view, java.util.List<View> views) {
        views.add(view);
        if (view instanceof android.view.ViewGroup) {
            android.view.ViewGroup group = (android.view.ViewGroup)view;
            for (int i=0;i<group.getChildCount();i++) collect(group.getChildAt(i), views);
        }
    }
}
