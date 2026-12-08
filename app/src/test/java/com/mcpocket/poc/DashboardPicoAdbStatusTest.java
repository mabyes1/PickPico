package com.mcpocket.poc;

import org.junit.Test;
import org.json.JSONObject;
import android.widget.TextView;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.LooperMode;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.util.ReflectionHelpers;

import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertEquals;
import static org.mockito.Mockito.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28)
@LooperMode(LooperMode.Mode.PAUSED)
public final class DashboardPicoAdbStatusTest {
    @Test public void settingsAndSystemControlSeparateSavedPairingFromCurrentConnection() throws Exception {
        PicoAdbManager previous = ReflectionHelpers.getStaticField(PicoAdbManager.class, "instance");
        PicoAdbManager manager = mock(PicoAdbManager.class);
        JSONObject status = new JSONObject().put("state", "paired").put("paired", true)
                .put("lastConnectAt", "historic-success").put("connected", false)
                .put("connection", new JSONObject().put("state", "disconnected"));
        when(manager.status()).thenReturn(status);
        ReflectionHelpers.setStaticField(PicoAdbManager.class, "instance", manager);
        try (ActivityController<DashboardActivity> controller =
                     Robolectric.buildActivity(DashboardActivity.class).create()) {
            DashboardActivity activity = controller.get();
            ReflectionHelpers.callInstanceMethod(activity, "showPage", ReflectionHelpers.ClassParameter.from(int.class, 2));
            assertEquals("PAIRING · SAVED", view(activity, "settingsPicoAdbState").getText().toString());
            assertEquals("CONNECTION · NOT CONNECTED", view(activity, "settingsPicoAdbConnectionState").getText().toString());
            ReflectionHelpers.callInstanceMethod(activity, "showPage", ReflectionHelpers.ClassParameter.from(int.class, 6));
            android.widget.Switch adbToggle = ReflectionHelpers.getField(activity, "adbEnabledSwitch");
            android.widget.Switch reconnectToggle = ReflectionHelpers.getField(activity, "adbAutoReconnectSwitch");
            assertEquals("ADB", adbToggle.getContentDescription());
            assertEquals("Automatic reconnection", reconnectToggle.getContentDescription());
            // Three normal controls share one card; refresh must never write settings.
            assertEquals(adbToggle.getParent().getParent(), reconnectToggle.getParent().getParent());
            verify(manager, never()).setAutoReconnectEnabled(anyBoolean());
            assertEquals("PAIRING · SAVED", view(activity, "picoAdbPairingState").getText().toString());
            assertEquals("CONNECTION · NOT CONNECTED", view(activity, "picoAdbState").getText().toString());
            status.put("connected", true).getJSONObject("connection").put("state", "connected");
            ReflectionHelpers.callInstanceMethod(activity, "refreshStatus");
            assertEquals("CONNECTION · CONNECTED", view(activity, "picoAdbState").getText().toString());
            status.put("connected", false).getJSONObject("connection").put("state", "offline");
            ReflectionHelpers.callInstanceMethod(activity, "refreshStatus");
            assertEquals("PAIRING · SAVED", view(activity, "picoAdbPairingState").getText().toString());
            assertEquals("CONNECTION · OFFLINE", view(activity, "picoAdbState").getText().toString());
            status.put("authorizationRequired", true);
            ReflectionHelpers.callInstanceMethod(activity, "refreshStatus");
            assertEquals("PAIRING · AUTHORIZATION REQUIRED", view(activity, "picoAdbPairingState").getText().toString());
            assertEquals(android.view.View.VISIBLE,
                    ((android.view.View) ReflectionHelpers.getField(activity, "picoAdbPairCard")).getVisibility());
            org.junit.Assert.assertTrue(view(activity, "picoAdbDetail").getText().toString().contains("7 days"));
        } finally {
            ReflectionHelpers.setStaticField(PicoAdbManager.class, "instance", previous);
        }
    }

    @Test public void homeUpdateActionInstallsTheCandidateInsteadOfOpeningActivityHistory() throws Exception {
        JSONObject update = new JSONObject().put("status", "pending_user_action");
        HomePulse.Snapshot state = new HomePulse.Snapshot();
        state.agent = state.agentState = state.flow = state.connection = "";
        try (var updates = mockStatic(SelfUpdateManager.class);
             var pulse = mockStatic(HomePulse.class, CALLS_REAL_METHODS)) {
            updates.when(() -> SelfUpdateManager.status(any(), anyLong())).thenReturn(update);
            updates.when(() -> SelfUpdateManager.hasInstallableCandidate(any())).thenReturn(true);
            updates.when(() -> SelfUpdateManager.installStagedFromForeground(any())).thenReturn(update);
            pulse.when(() -> HomePulse.snapshot(any(android.content.Context.class), anyBoolean(), anyBoolean(), anyString(), any(), anyLong())).thenReturn(state);
            try (var controller = Robolectric.buildActivity(DashboardActivity.class).create()) {
                DashboardActivity activity = controller.get();
                ReflectionHelpers.setField(activity, "pulseCounting", true);
                ReflectionHelpers.callInstanceMethod(activity, "refreshPulse",
                        ReflectionHelpers.ClassParameter.from(boolean.class, true),
                        ReflectionHelpers.ClassParameter.from(boolean.class, true),
                        ReflectionHelpers.ClassParameter.from(String.class, "connected"),
                        ReflectionHelpers.ClassParameter.from(int.class, 68));
                view(activity, "pulseAction").performClick();
                updates.verify(() -> SelfUpdateManager.installStagedFromForeground(activity));
            }
        }
    }

    private static TextView view(DashboardActivity activity, String field) {
        return ReflectionHelpers.getField(activity, field);
    }

    @Test public void homeCreationAndRefreshWorkBeforePicoAdbViewsAreInflated() {
        try (ActivityController<DashboardActivity> controller =
                     Robolectric.buildActivity(DashboardActivity.class).create()) {
            DashboardActivity activity = controller.get();
            assertNull(ReflectionHelpers.getField(activity, "settingsPicoAdbState"));
            assertNull(ReflectionHelpers.getField(activity, "picoAdbState"));
            assertNull(ReflectionHelpers.getField(activity, "picoAdbDetail"));

            ReflectionHelpers.callInstanceMethod(activity, "refreshStatus");
        }
    }
}
