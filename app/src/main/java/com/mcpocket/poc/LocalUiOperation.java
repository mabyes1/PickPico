package com.mcpocket.poc;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Bounded phone-side wait/resolve/act/verify. Never retries a dispatched action. */
final class LocalUiOperation {
    interface Driver {
        // Each call checks readiness and resolves a unique live node before acting.
        JSONObject step(JSONObject request, boolean execute) throws Exception;
        long now();
        void pause(long millis) throws Exception;
        void checkCancelled();
    }

    /** Only for the read-only probe after acting; actions always name their package. */
    static final String ANY_PACKAGE = "*";

    static void validate(JSONObject args) throws JSONException {
        ToolSchemaValidator.validate(schema(), args, "arguments");
        if (!args.optString("packageName").matches("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+"))
            fail("packageName must identify the target Android app");
        String action = args.optString("action");
        if (!java.util.Arrays.asList("click", "long_click", "type", "scroll", "wait").contains(action))
            fail("unsupported action");
        selector(args.optJSONObject("selector"), "scroll".equals(action));
        if ("type".equals(action) && !args.has("text")) fail("type requires text");
        if (!"type".equals(action) && args.has("text")) fail("text is only for type");
        if (args.optInt("maxScrolls", 0) > 0 && "scroll".equals(action)) fail("scroll cannot also search by scrolling");
        if (args.has("scrollSelector")) {
            if (args.optInt("maxScrolls", 0) == 0) fail("scrollSelector requires maxScrolls");
            selector(args.getJSONObject("scrollSelector"), false);
        }
        if (args.has("expect")) {
            JSONObject expect = args.getJSONObject("expect");
            selector(expect.optJSONObject("selector"), false);
        }
    }

    private static void selector(JSONObject selector, boolean container) {
        if (selector == null) { if (container) return; fail("selector is required"); }
        if (selector.has("path") || selector.has("instance")) fail("use stable text/viewId/contentDescription, not path/instance");
        if (selector.optString("text").isEmpty() && selector.optString("viewId").isEmpty()
                && selector.optString("contentDescription").isEmpty()) fail("selector needs text, viewId or contentDescription");
    }

    static JSONObject run(JSONObject args, Driver driver) throws Exception {
        validate(args);
        long started = driver.now(), deadline = started + args.optInt("timeoutMs", 5000);
        int scrolls = 0, maxScrolls = args.optInt("maxScrolls", 0);
        boolean searchedToEnd = false;
        JSONObject step = new JSONObject();
        boolean first = true;
        while (true) {
            driver.checkCancelled();
            if (!first && driver.now() >= deadline) return finish(timeout(step, false), started, scrolls, driver);
            first = false;
            step = driver.step(args, !"wait".equals(args.getString("action")));
            String state = step.optString("status");
            // Right after app_launch the previous app is still in front for a moment.
            if ("blocked".equals(state) && "APP_NOT_FOREGROUND".equals(step.optString("errorCode"))
                    && driver.now() < deadline) {
                driver.pause(Math.min(150, Math.max(1, deadline - driver.now())));
                // Still not in front at the deadline: report that, not a generic timeout.
                if (driver.now() >= deadline) return finish(step, started, scrolls, driver);
                continue;
            }
            if ("blocked".equals(state) || "ambiguous".equals(state) || "failed".equals(state)
                    || "unknown".equals(state)) return finish(step, started, scrolls, driver);
            if ("performed".equals(state) || "observed".equals(state)) break;
            if (driver.now() >= deadline) return finish(timeout(step, false), started, scrolls, driver);
            if ("not_found".equals(state) && scrolls < maxScrolls && !searchedToEnd) {
                JSONObject scroll = new JSONObject(args.toString()).put("action", "scroll");
                scroll.remove("selector"); scroll.remove("text"); scroll.remove("expect");
                if (args.has("scrollSelector")) scroll.put("selector", args.getJSONObject("scrollSelector"));
                driver.checkCancelled();
                JSONObject moved = driver.step(scroll, true);
                scrolls++;
                if ("blocked".equals(moved.optString("status")) || "ambiguous".equals(moved.optString("status"))
                        || "unknown".equals(moved.optString("status")))
                    return finish(moved.put("searchScroll", true), started, scrolls, driver);
                searchedToEnd = !moved.optBoolean("performed");
            }
            driver.pause(Math.min(150, Math.max(1, deadline - driver.now())));
        }

        boolean performed = step.optBoolean("performed");
        JSONObject result = new JSONObject(step.toString()).put("verified", "wait".equals(args.getString("action")) ? true : JSONObject.NULL);
        JSONObject expect = args.optJSONObject("expect");
        // A postcondition that already held before acting proves nothing about the action.
        if (expect != null && performed && shownIn(step.optJSONArray("screen"), expect.getJSONObject("selector"))) {
            result.put("expectMatchedBeforeAction", true).put("warning",
                    "expect.selector was already on screen before acting; choose something only the result shows.");
        }
        JSONObject probe = new JSONObject(args.toString()).put("action", "wait");
        probe.remove("text");
        if (expect == null && args.optJSONObject("selector") == null) {
            // A container-only scroll has no semantic target for an after probe.
            probe.put("action", "scroll");
        }
        if (expect != null) probe.put("selector", expect.getJSONObject("selector"));
        // Looking is safe in any app: a tap often lands in another package (share sheet,
        // browser, a vendor settings page). expect.packageName pins where it must land.
        probe.put("packageName", expect != null && expect.has("packageName") ? expect.getString("packageName") : ANY_PACKAGE);
        Object before = step.opt("screen");
        do {
            driver.checkCancelled();
            JSONObject after = driver.step(probe, false);
            result.put("after", after);
            if (expect == null) {
                if (performed) settle(driver, probe, result, before, deadline);
                break;
            }
            boolean matched = "observed".equals(after.optString("status"));
            JSONObject target = after.optJSONObject("target");
            if (expect.has("checked")) matched &= target != null && target.optBoolean("checkable")
                    && target.optBoolean("checked") == expect.getBoolean("checked");
            if (expect.has("enabled")) matched &= target != null && target.optBoolean("enabled") == expect.getBoolean("enabled");
            if (matched) return finish(result.put("status", "completed").put("verified", true), started, scrolls, driver);
            // A tap that opens or returns to another app passes through other windows first.
            boolean switching = "blocked".equals(after.optString("status"))
                    && "APP_NOT_FOREGROUND".equals(after.optString("errorCode"));
            if (!switching && ("blocked".equals(after.optString("status")) || "ambiguous".equals(after.optString("status")))) break;
            if (driver.now() >= deadline) break;
            driver.pause(Math.min(150, Math.max(1, deadline - driver.now())));
        } while (true);
        if (expect != null) {
            result.put("status", performed ? "unverified" : "timed_out").put("verified", false).put("isError", true)
                    .put("next", "Read after before retrying; the action was not repeated.");
        }
        return finish(result, started, scrolls, driver);
    }

    /**
     * Without expect the after screen is the only evidence, so do not hand back a frame from
     * the middle of a transition: wait for the screen to change from before the action and
     * then hold still for one poll, at most SETTLE_MS.
     */
    private static void settle(Driver driver, JSONObject probe, JSONObject result, Object before, long deadline) throws Exception {
        JSONObject after = result.getJSONObject("after");
        if (!after.has("screen")) return;
        long until = Math.min(deadline, driver.now() + SETTLE_MS);
        String previous = after.get("screen").toString();
        boolean changed = before == null || !previous.equals(before.toString());
        for (int polls = 0; polls < 12 && driver.now() < until; polls++) {
            driver.pause(Math.min(150, Math.max(1, until - driver.now())));
            driver.checkCancelled();
            JSONObject next = driver.step(probe, false);
            if (!next.has("screen")) return;
            result.put("after", next);
            String current = next.get("screen").toString();
            if (changed && current.equals(previous)) return;
            changed |= before == null || !current.equals(before.toString());
            previous = current;
        }
    }

    private static final long SETTLE_MS = 1200;

    /** Whether a compact screen has a node with every text/viewId/contentDescription the selector names. */
    static boolean shownIn(JSONArray screen, JSONObject selector) throws JSONException {
        if (screen == null || selector == null || selector.has("className")) return false;
        for (int i = 0; i < screen.length(); i++) {
            JSONObject node = screen.optJSONObject(i);
            if (node == null) continue;
            boolean all = true;
            for (String key : new String[]{"text", "viewId", "contentDescription"}) {
                if (selector.has(key) && !selector.getString(key).equals(node.optString(key))) all = false;
            }
            if (all) return true;
        }
        return false;
    }

    private static JSONObject timeout(JSONObject step, boolean performed) throws JSONException {
        return step.put("status", "timed_out").put("performed", performed).put("isError", true)
                .put("errorCode", "UI_TARGET_TIMEOUT");
    }
    private static JSONObject finish(JSONObject result, long started, int scrolls, Driver driver) throws JSONException {
        JSONObject after = result.optJSONObject("after");
        if (after != null) {
            // The screen after acting is the evidence; the one before it is stale by definition.
            if (after.has("screen")) {
                result.put("screen", after.remove("screen"));
                result.put("screenTruncated", after.optBoolean("screenTruncated"));
            }
            after.remove("screenTruncated");
            after.remove("packageName");
            Object target = after.opt("target");
            if (target != null && result.has("target") && target.toString().equals(result.get("target").toString())) {
                after.remove("target");
            }
        }
        return result.put("elapsedMs", Math.max(0, driver.now() - started)).put("searchScrolls", scrolls);
    }
    private static void fail(String message) { throw new CommandRuntime.CommandInputException("ui.perform: " + message); }

    static JSONObject schema() throws JSONException {
        JSONObject selector = new JSONObject().put("type", "object").put("properties", new JSONObject()
                .put("text", string(500)).put("viewId", string(500)).put("contentDescription", string(500)).put("className", string(255)))
                .put("additionalProperties", false);
        return new JSONObject().put("type", "object").put("properties", new JSONObject()
                .put("packageName", string(255))
                .put("action", new JSONObject().put("type", "string").put("enum", new JSONArray().put("click").put("long_click").put("type").put("scroll").put("wait")))
                .put("selector", selector)
                .put("scrollSelector", selector)
                .put("text", new JSONObject().put("type", "string").put("maxLength", 8192))
                .put("direction", new JSONObject().put("type", "string").put("enum", new JSONArray().put("forward").put("backward")).put("default", "forward"))
                .put("timeoutMs", new JSONObject().put("type", "integer").put("minimum", 0).put("maximum", 15000).put("default", 5000))
                .put("maxScrolls", new JSONObject().put("type", "integer").put("minimum", 0).put("maximum", 10).put("default", 0))
                .put("expect", new JSONObject().put("type", "object").put("properties", new JSONObject()
                        .put("selector", selector).put("packageName", string(255)).put("checked", new JSONObject().put("type", "boolean"))
                        .put("enabled", new JSONObject().put("type", "boolean")))
                        .put("required", new JSONArray().put("selector")).put("additionalProperties", false)))
                .put("required", new JSONArray().put("packageName").put("action")).put("additionalProperties", false);
    }
    private static JSONObject string(int max) throws JSONException {
        return new JSONObject().put("type", "string").put("minLength", 1).put("maxLength", max);
    }
}
