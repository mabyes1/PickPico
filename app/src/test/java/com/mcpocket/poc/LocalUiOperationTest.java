package com.mcpocket.poc;

import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

public final class LocalUiOperationTest {
    private static JSONObject request(String action) throws Exception {
        return new JSONObject().put("packageName", "test.app").put("action", action)
                .put("selector", new JSONObject().put("text", "每日關心")).put("timeoutMs", 600);
    }
    private static JSONObject state(String status) throws Exception {
        return new JSONObject().put("status", status).put("performed", "performed".equals(status))
                .put("target", new JSONObject().put("text", "每日關心").put("enabled", true).put("checkable", true).put("checked", true));
    }
    private static final class Phone implements LocalUiOperation.Driver {
        long time; int attempts, clicks, scrolls, reads;
        boolean cancelled, missing, blocked, ambiguous, verifyFails, keepMissingAfterScroll;
        JSONObject scrollSelector;
        public long now() { return time; }
        public void pause(long millis) { time += millis; }
        public void checkCancelled() { if (cancelled) throw new IllegalStateException("cancelled"); }
        public JSONObject step(JSONObject request, boolean execute) throws Exception {
            attempts++;
            if (blocked) return state("blocked").put("errorCode", "APP_NOT_FOREGROUND").put("isError", true);
            if (ambiguous) return state("ambiguous").put("isError", true);
            if ("scroll".equals(request.optString("action"))) {
                scrolls++; scrollSelector = request.optJSONObject("selector");
                missing = keepMissingAfterScroll; return state("performed");
            }
            if (!execute) { reads++; return state(verifyFails ? "not_found" : "observed"); }
            if (missing || attempts == 1) return state("not_found");
            clicks++; return state("performed");
        }
    }
    @Test public void waitsLocallyThenActsOnceAndReturnsAfterEvidence() throws Exception {
        Phone phone = new Phone();
        JSONObject result = LocalUiOperation.run(request("click"), phone);
        assertEquals(1, phone.clicks); assertEquals(150, phone.time);
        assertEquals("performed", result.getString("status")); assertTrue(result.has("after"));
        assertTrue(result.isNull("verified"));
    }
    @Test public void findsOffscreenTargetByBoundedLocalScrolling() throws Exception {
        Phone phone = new Phone(); phone.missing = true;
        JSONObject result = LocalUiOperation.run(request("click").put("maxScrolls", 2), phone);
        assertEquals(1, phone.scrolls); assertEquals(1, phone.clicks);
        assertEquals(1, result.getInt("searchScrolls"));
    }
    @Test public void searchScrollUsesSpecifiedContainerAndStopsAtBudget() throws Exception {
        Phone phone = new Phone(); phone.missing = phone.keepMissingAfterScroll = true;
        JSONObject container = new JSONObject().put("viewId", "test.app:id/feed");
        JSONObject result = LocalUiOperation.run(request("click").put("maxScrolls", 2).put("scrollSelector", container), phone);
        assertEquals(2, phone.scrolls); assertEquals(0, phone.clicks);
        assertEquals(container.toString(), phone.scrollSelector.toString());
        assertEquals("timed_out", result.getString("status"));
    }
    @Test public void verifiesCheckedStateWithoutRepeatingToggle() throws Exception {
        for (boolean fails : new boolean[]{false, true}) {
            Phone phone = new Phone(); phone.verifyFails = fails;
            JSONObject args = request("click");
            args.put("expect", new JSONObject().put("selector", args.getJSONObject("selector")).put("checked", true));
            JSONObject result = LocalUiOperation.run(args, phone);
            assertEquals(1, phone.clicks);
            assertEquals(!fails, result.getBoolean("verified"));
            assertEquals(fails ? "unverified" : "completed", result.getString("status"));
            if (fails) assertTrue(result.getBoolean("isError"));
        }
    }
    @Test public void stopsOnForegroundChangeAmbiguityTimeoutAndCancellation() throws Exception {
        for (String failure : new String[]{"blocked", "ambiguous", "timeout", "cancelled"}) {
            Phone phone = new Phone(); phone.blocked = failure.equals("blocked"); phone.ambiguous = failure.equals("ambiguous");
            phone.missing = failure.equals("timeout"); phone.cancelled = failure.equals("cancelled");
            if (phone.cancelled) assertThrows(IllegalStateException.class, () -> LocalUiOperation.run(request("click"), phone));
            else {
                JSONObject result = LocalUiOperation.run(request("click"), phone);
                assertEquals(failure.equals("timeout") ? "timed_out" : failure, result.getString("status"));
                if (phone.blocked) assertEquals("APP_NOT_FOREGROUND", result.getString("errorCode"));
                assertEquals(0, phone.clicks); assertTrue(phone.time <= 600);
            }
        }
    }
    @Test public void waitReadsWithoutActingAndStableSelectorsAreRequired() throws Exception {
        Phone phone = new Phone();
        assertTrue(LocalUiOperation.run(request("wait"), phone).getBoolean("verified"));
        assertEquals(0, phone.clicks);
        assertThrows(CommandRuntime.CommandInputException.class,
                () -> LocalUiOperation.run(request("click").put("selector", new JSONObject().put("path", "0/1")), phone));
        assertThrows(CommandRuntime.CommandInputException.class,
                () -> LocalUiOperation.run(request("type"), phone));
    }
    @Test public void directToolAndCommandRunExposeSameContractAndScreenPolicy() throws Exception {
        McpToolActions actions = mock(McpToolActions.class, CALLS_REAL_METHODS);
        when(actions.uiPerform(any(), anyLong())).thenReturn(state("performed"));
        CommandRuntime runtime = new CommandRuntime(actions);
        assertFalse(runtime.schema("ui.perform").getJSONArray("required").toString().contains("observationId"));
        assertEquals("ui_perform", CapabilityIndex.tool("ui.perform"));
        assertEquals(ScreenPolicy.Tier.INTERACTIVE_UNLOCKED, ScreenPolicy.tier("ui.perform", request("click")));
        runtime.execute("ui.perform", request("click"), 1);
        verify(actions).uiPerform(any(), eq(1L));
    }
}
