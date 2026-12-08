package com.mcpocket.poc;

import java.util.LinkedHashMap;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Bounded, one-action observations; no Android dependencies so guards can be tested. */
final class UiObservationStore {
    private static final long MAX_AGE_MS = 120_000L;
    private final LinkedHashMap<String, Observation> observations = new LinkedHashMap<>();
    synchronized String record(JSONObject snapshot, long now) {
        String id = "ui-" + UUID.randomUUID();
        observations.put(id, new Observation(snapshot, now));
        while (observations.size() > 16) observations.remove(observations.keySet().iterator().next());
        return id;
    }
    synchronized void consume(String id, JSONObject snapshot, JSONObject selector, long now) throws JSONException {
        consume(id, snapshot, selector, now, false);
    }
    synchronized void consume(String id, JSONObject snapshot, JSONObject selector, long now, boolean scrolling) throws JSONException {
        Observation observation = observations.remove(id);
        if (observation == null || now < observation.at || now - observation.at > MAX_AGE_MS
                || !guard(observation.snapshot, selector, scrolling).equals(guard(snapshot, selector, scrolling)))
            throw new CommandRuntime.CommandInputException("STALE_OBSERVATION: call ui_inspect and choose a current target; no action was performed");
    }
    private static String guard(JSONObject snapshot, JSONObject selector, boolean scrolling) throws JSONException {
        JSONObject guarded = guardSnapshot(snapshot);
        if (selector == null) return new JSONObject(guarded.toString()).put("nodes", new JSONArray()).toString();
        JSONArray nodes = guarded.getJSONArray("nodes"), matches = new JSONArray();
        for (int i = 0; i < nodes.length(); i++) {
            JSONObject node = nodes.getJSONObject(i);
            boolean match = true;
            for (String key : new String[]{"path", "viewId", "text", "contentDescription", "className"})
                if (!selector.optString(key).isEmpty() && !selector.optString(key).equals(node.optString(key))) match = false;
            if (selector.optBoolean("scrollable") && !node.optBoolean("scrollable")) match = false;
            if (match) matches.put(node);
        }
        int instance = selector.optInt("instance", 0);
        if ((!selector.has("instance") && matches.length() != 1) || instance < 0 || instance >= matches.length())
            throw new CommandRuntime.CommandInputException("STALE_OBSERVATION: target missing or ambiguous; inspect again");
        String path = matches.getJSONObject(instance).getString("path");
        JSONArray target = new JSONArray();
        if (scrolling) {
            JSONObject node = matches.getJSONObject(instance), identity = new JSONObject();
            for (String key : new String[]{"path", "packageName", "className", "viewId", "enabled", "visible", "scrollable"})
                if (node.has(key)) identity.put(key, node.get(key));
            target.put(identity);
        }
        for (int i = 0; i < nodes.length(); i++) {
            if (scrolling) break;
            JSONObject node = nodes.getJSONObject(i);
            String candidate = node.getString("path");
            if (candidate.equals(path) || candidate.startsWith(path + "/") || path.startsWith(candidate + "/")) {
                JSONObject identity = new JSONObject(node.toString());
                identity.remove("bounds"); identity.remove("focused");
                target.put(identity);
            }
        }
        JSONArray windows = new JSONArray();
        for (int i = 0; i < guarded.getJSONArray("windows").length(); i++) {
            JSONObject window = new JSONObject(guarded.getJSONArray("windows").getJSONObject(i).toString());
            if (window.optInt("type") == 2 && !path.startsWith("w" + window.optInt("id") + "/")) continue;
            window.remove("layer"); windows.put(window);
        }
        return new JSONObject(guarded.toString()).put("nodes", target).put("windows", windows).toString();
    }
    /** Passive system bars and overlays change independently of the target app. */
    static JSONObject guardSnapshot(JSONObject snapshot) throws JSONException {
        JSONArray windows = snapshot.optJSONArray("windows");
        if (windows == null) return snapshot;
        Set<Integer> ignored = new HashSet<>();
        JSONArray guardedWindows = new JSONArray();
        for (int i = 0; i < windows.length(); i++) {
            JSONObject window = windows.getJSONObject(i);
            if (i > 0 && (window.optInt("type") == 3 || window.optInt("type") == -1)
                    && !window.optBoolean("active") && !window.optBoolean("focused")) {
                ignored.add(window.getInt("id"));
            } else guardedWindows.put(window);
        }
        if (ignored.isEmpty()) return snapshot;
        JSONArray guardedNodes = new JSONArray();
        JSONArray nodes = snapshot.getJSONArray("nodes");
        for (int i = 0; i < nodes.length(); i++) {
            JSONObject node = nodes.getJSONObject(i);
            String path = node.optString("path");
            boolean skip = false;
            for (int id : ignored) if (path.startsWith("w" + id + "/")) { skip = true; break; }
            if (!skip) guardedNodes.put(node);
        }
        return new JSONObject(snapshot.toString()).put("windows", guardedWindows).put("nodes", guardedNodes);
    }
    static JSONObject compact(JSONObject node) throws JSONException {
        JSONObject result = new JSONObject().put("path", node.getString("path"));
        for (String key : new String[]{"text", "contentDescription", "viewId"})
            if (!node.optString(key).isEmpty()) result.put(key, node.optString(key));
        JSONArray actions = new JSONArray();
        if (node.optBoolean("clickable")) actions.put("click");
        if (node.optBoolean("longClickable")) actions.put("long_click");
        if (node.optBoolean("editable")) actions.put("type");
        if (node.optBoolean("scrollable")) actions.put("scroll");
        if (actions.length() > 0) result.put("actions", actions);
        if (!node.optBoolean("enabled", true)) result.put("enabled", false);
        if (!node.optBoolean("visible", true)) result.put("visible", false);
        if (node.optBoolean("focused")) result.put("focused", true);
        if (node.optBoolean("checkable")) result.put("checkable", true).put("checked", node.optBoolean("checked"));
        return result;
    }
    /**
     * Status bar, edge-panel handles and floating overlays repeat on every screen. Hide them
     * unless they hold the active window (an open shade or system dialog stays visible).
     */
    static java.util.Set<String> backgroundSystemWindows(JSONArray windows) throws JSONException {
        java.util.Set<String> hidden = new java.util.HashSet<>();
        for (int i = 0; windows != null && i < windows.length(); i++) {
            JSONObject window = windows.getJSONObject(i);
            int type = window.optInt("type");
            boolean appOrKeyboard = type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION
                    || type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD;
            if (!window.optBoolean("active") && !appOrKeyboard) hidden.add("w" + window.optInt("id") + "/");
        }
        return hidden;
    }
    static boolean inWindows(String path, java.util.Set<String> windowPrefixes) {
        for (String prefix : windowPrefixes) if (path.startsWith(prefix)) return true;
        return false;
    }
    /**
     * Text of the row a node sits in: the nearest clickable ancestor (up to six levels) and
     * every text under it, e.g. "TikTok · 13.2%". Empty when there is no such row.
     */
    static String rowText(JSONArray nodes, String path) throws JSONException {
        java.util.Map<String, JSONObject> byPath = new java.util.HashMap<>();
        for (int i = 0; i < nodes.length(); i++) byPath.put(nodes.getJSONObject(i).optString("path"), nodes.getJSONObject(i));
        String row = null, current = path;
        for (int level = 0; level < 6 && current.lastIndexOf('/') > 0; level++) {
            current = current.substring(0, current.lastIndexOf('/'));
            JSONObject ancestor = byPath.get(current);
            if (ancestor != null && ancestor.optBoolean("clickable")) { row = current; break; }
        }
        if (row == null) return "";
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < nodes.length(); i++) {
            JSONObject node = nodes.getJSONObject(i);
            String nodePath = node.optString("path");
            if (!nodePath.equals(row) && !nodePath.startsWith(row + "/")) continue;
            String value = node.optString("text").isEmpty() ? node.optString("contentDescription") : node.optString("text");
            if (value.isEmpty() || text.indexOf(value) >= 0) continue;
            if (text.length() > 0) text.append(" · ");
            text.append(value);
            if (text.length() > 200) break;
        }
        return text.length() > 200 ? text.substring(0, 199) + "…" : text.toString();
    }

    /** A ui.perform target: what it is, what it can do and where it is, without raw action ids. */
    static JSONObject briefTarget(JSONObject node) throws JSONException {
        JSONObject brief = compact(node);
        if (brief.optString("path").isEmpty()) brief.remove("path");
        String className = node.optString("className");
        if (!className.isEmpty()) brief.put("className", className.substring(className.lastIndexOf('.') + 1));
        if (node.has("bounds")) brief.put("bounds", node.get("bounds"));
        return brief;
    }

    static boolean meaningful(JSONObject node) {
        return !node.optString("text").isEmpty() || !node.optString("contentDescription").isEmpty()
                || node.optBoolean("clickable") || node.optBoolean("editable")
                || node.optBoolean("scrollable") || node.optBoolean("longClickable");
    }
    private static final class Observation {
        final JSONObject snapshot; final long at;
        Observation(JSONObject snapshot, long at) { this.snapshot = snapshot; this.at = at; }
    }
}
