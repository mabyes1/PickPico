package com.mcpocket.poc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.time.ZoneId;
import java.util.TimeZone;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/** What an Agent reads back: compact, labelled and in local ISO time. */
public final class AgentFacingOutputTest {
    private TimeZone original;

    @Before public void taipei() {
        original = TimeZone.getDefault();
        TimeZone.setDefault(TimeZone.getTimeZone(ZoneId.of("Asia/Taipei")));
    }

    @After public void restore() {
        TimeZone.setDefault(original);
    }

    @Test public void queryMatchesCarryTheirRowText() throws Exception {
        JSONArray nodes = new JSONArray()
                .put(new JSONObject().put("path", "0/1").put("clickable", true))
                .put(new JSONObject().put("path", "0/1/0").put("text", "TikTok"))
                .put(new JSONObject().put("path", "0/1/1").put("text", "13.2%"))
                .put(new JSONObject().put("path", "0/2").put("clickable", true))
                .put(new JSONObject().put("path", "0/2/0").put("text", "Threads"));
        assertEquals("TikTok · 13.2%", UiObservationStore.rowText(nodes, "0/1/1"));
        assertEquals("", UiObservationStore.rowText(nodes, "0/1"));
    }

    @Test public void performTargetsAreBriefButKeepBounds() throws Exception {
        JSONObject node = new JSONObject().put("path", "").put("className", "android.widget.TextView")
                .put("text", "Save").put("clickable", true).put("enabled", true).put("visible", true)
                .put("bounds", new JSONObject().put("left", 1).put("top", 2).put("right", 3).put("bottom", 4))
                .put("actions", new JSONArray().put(new JSONObject().put("id", 16).put("label", "")));
        JSONObject brief = UiObservationStore.briefTarget(node);
        assertEquals("TextView", brief.getString("className"));
        assertEquals("[\"click\"]", brief.getJSONArray("actions").toString());
        assertTrue(brief.has("bounds"));
        assertFalse(brief.has("path"));
    }

    @Test public void performReturnsOneScreenOnly() throws Exception {
        JSONObject screen = new JSONObject().put("text", "after");
        LocalUiOperation.Driver phone = new LocalUiOperation.Driver() {
            public JSONObject step(JSONObject request, boolean execute) throws Exception {
                return new JSONObject().put("status", execute ? "performed" : "observed").put("performed", execute)
                        .put("packageName", "test.app").put("screen", new JSONArray().put(screen))
                        .put("target", new JSONObject().put("text", "Save"));
            }
            public long now() { return 0; }
            public void pause(long millis) { }
            public void checkCancelled() { }
        };
        JSONObject result = LocalUiOperation.run(new JSONObject().put("packageName", "test.app").put("action", "click")
                .put("selector", new JSONObject().put("text", "Save")), phone);
        assertEquals(1, result.getJSONArray("screen").length());
        assertFalse(result.getJSONObject("after").has("screen"));
        assertFalse("same target is not repeated", result.getJSONObject("after").has("target"));
    }

    @Test public void verificationLooksAtWhicheverAppTheTapOpened() throws Exception {
        java.util.List<String> probed = new java.util.ArrayList<>();
        LocalUiOperation.Driver phone = new LocalUiOperation.Driver() {
            public JSONObject step(JSONObject request, boolean execute) throws Exception {
                if (!execute) probed.add(request.getString("packageName"));
                return new JSONObject().put("status", execute ? "performed" : "observed").put("performed", execute);
            }
            public long now() { return 0; }
            public void pause(long millis) { }
            public void checkCancelled() { }
        };
        JSONObject click = new JSONObject().put("packageName", "com.android.settings").put("action", "click")
                .put("selector", new JSONObject().put("text", "Battery"))
                .put("expect", new JSONObject().put("selector", new JSONObject().put("text", "Details")));
        assertTrue(LocalUiOperation.run(click, phone).getBoolean("verified"));
        click.getJSONObject("expect").put("packageName", "com.samsung.android.lool");
        LocalUiOperation.run(click, phone);
        assertEquals(java.util.Arrays.asList(LocalUiOperation.ANY_PACKAGE, "com.samsung.android.lool"), probed);
    }

    /** A phone whose screen after a tap shows frames from a script, one per observation. */
    private static final class ScriptedPhone implements LocalUiOperation.Driver {
        final String[] frames; final String afterPackage; int observed; long time;
        ScriptedPhone(String afterPackage, String... frames) { this.afterPackage = afterPackage; this.frames = frames; }
        public JSONObject step(JSONObject request, boolean execute) throws Exception {
            if (execute) return new JSONObject().put("status", "performed").put("performed", true)
                    .put("screen", new JSONArray().put("before"));
            String frame = frames[Math.min(observed++, frames.length - 1)];
            if (frame.equals("switching")) return new JSONObject().put("status", "blocked").put("errorCode", "APP_NOT_FOREGROUND");
            return new JSONObject().put("status", "observed").put("screen", new JSONArray().put(frame));
        }
        public long now() { return time; }
        public void pause(long millis) { time += millis; }
        public void checkCancelled() { }
    }

    @Test public void afterScreenIsTakenOnceTheTransitionSettles() throws Exception {
        ScriptedPhone phone = new ScriptedPhone(null, "before", "half", "search", "search");
        JSONObject result = LocalUiOperation.run(new JSONObject().put("packageName", "test.app").put("action", "click")
                .put("selector", new JSONObject().put("text", "Search")), phone);
        assertEquals("[\"search\"]", result.getJSONArray("screen").toString());
        assertTrue(phone.time < 1200);
    }

    @Test public void verificationWaitsThroughAnAppSwitch() throws Exception {
        ScriptedPhone phone = new ScriptedPhone(null, "switching", "switching", "details");
        JSONObject result = LocalUiOperation.run(new JSONObject().put("packageName", "test.app").put("action", "click")
                .put("selector", new JSONObject().put("text", "Battery"))
                .put("expect", new JSONObject().put("selector", new JSONObject().put("text", "Details"))), phone);
        assertTrue(result.getBoolean("verified"));
    }

    @Test public void warnsWhenExpectWasAlreadyTrueBeforeActing() throws Exception {
        JSONArray before = new JSONArray().put(new JSONObject().put("text", "Screen timeout").put("viewId", "android:id/title"));
        assertTrue(LocalUiOperation.shownIn(before, new JSONObject().put("text", "Screen timeout").put("viewId", "android:id/title")));
        assertFalse(LocalUiOperation.shownIn(before, new JSONObject().put("text", "10 minutes")));
        assertFalse("className cannot be checked on a compact screen",
                LocalUiOperation.shownIn(before, new JSONObject().put("text", "Screen timeout").put("className", "TextView")));
    }

    @Test public void notificationItemsDropEmptyAndRepeatedFields() throws Exception {
        JSONObject item = McpNotificationListenerService.listItem(new JSONObject()
                .put("key", "k").put("appLabel", "LINE").put("packageName", "jp.naver.line.android")
                .put("postTime", 1795268677066L).put("title", "Amy").put("text", "hi").put("bigText", "hi")
                .put("subText", "").put("actionCount", 2).put("category", "msg").put("clearable", true)
                .put("ongoing", false).put("id", 7).put("tag", JSONObject.NULL).put("onlyAlertOnce", false));
        assertEquals("2026-11-21T21:44:37+08:00", item.getString("postedAt"));
        assertFalse(item.has("bigText"));
        assertFalse(item.has("subText"));
        assertFalse(item.has("onlyAlertOnce"));
        assertFalse(item.has("clearable"));
        assertEquals(2, item.getInt("actionCount"));
    }

    @Test public void calendarAcceptsLocalIsoTimes() throws Exception {
        JSONObject args = new JSONObject().put("start", "2026-11-22T15:00").put("end", "2026-11-22T16:00+08:00");
        CommandRuntime.normalizeCalendarTimes(args);
        assertFalse(args.has("start"));
        assertEquals(1795330800000L, args.getLong("startEpochMs"));
        assertEquals(1795334400000L, args.getLong("endEpochMs"));
        JSONObject allDay = new JSONObject().put("allDay", true).put("start", "2026-11-22").put("end", "2026-11-23");
        CommandRuntime.normalizeCalendarTimes(allDay);
        assertEquals("2026-11-22", TimeText.eventTime(allDay.getLong("startEpochMs"), true));
        assertEquals("2026-11-22T15:00+08:00", TimeText.iso(1795330800000L));
        assertThrows(CommandRuntime.CommandInputException.class,
                () -> CommandRuntime.normalizeCalendarTimes(new JSONObject().put("start", "tomorrow 3pm")));
        assertThrows(CommandRuntime.CommandInputException.class,
                () -> CommandRuntime.normalizeCalendarTimes(new JSONObject().put("start", "2026-11-22").put("startEpochMs", 1L)));
    }
}
