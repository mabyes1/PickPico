package com.mcpocket.poc;

import static org.junit.Assert.assertEquals;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

/**
 * Everything an Agent can see about capabilities: tool lists, descriptions, schemas,
 * groups, tools, screen tiers and search results. Refactors of where this metadata lives
 * must leave the snapshot byte-for-byte identical.
 */
public final class CapabilityCatalogSnapshotTest {
    private static final String[] QUERIES = {
            "battery", "電量 耗電 診斷", "screenshot", "看畫面", "click button", "點擊 按鈕", "type text", "輸入文字",
            "scroll", "wait for element", "notification reply", "清除通知", "notification buttons", "calendar create",
            "刪除行事曆", "contacts", "clipboard set", "location", "camera photo", "open app", "打開相機", "volume lower",
            "speak aloud", "wireless debugging pair", "adb shell command", "install apk", "授權 開發者", "lock screen",
            "unlock", "extend unlock", "update pickpico", "node program", "workspace file", "human help", "share file",
            "pick photo", "ring phone", "record microphone", "process output", "guide"};

    @Test public void agentVisibleCapabilityMetadataIsUnchanged() throws Exception {
        McpToolActions actions = mock(McpToolActions.class, CALLS_REAL_METHODS);
        McpToolRegistry tools = new McpToolRegistry(actions);
        CommandRuntime runtime = new CommandRuntime(actions);
        JSONObject snapshot = new JSONObject();
        snapshot.put("toolsThin", tools.list(true, "thin-v1"));
        snapshot.put("toolsFull", tools.list(true, null));
        snapshot.put("capabilityList", call(tools, "capability_list", new JSONObject()));
        JSONObject perId = new JSONObject();
        JSONArray ids = runtime.commandIds();
        for (int i = 0; i < ids.length(); i++) {
            String id = ids.getString(i);
            perId.put(id, new JSONObject()
                    .put("status", call(tools, "capability_status", new JSONObject().put("id", id)))
                    .put("tool", CapabilityIndex.tool(id))
                    .put("label", CapabilityIndex.label(id))
                    .put("direct", CapabilityIndex.DIRECT.contains(id))
                    .put("hyper", AndroidCapabilityRegistry.isHyperCommand(id))
                    .put("tier", ScreenPolicy.tier(id, null).name())
                    .put("interactiveDisplay", ScreenPolicy.requiresInteractiveDisplay(id, null))
                    .put("holdsScreen", ScreenPolicy.holdsScreen(id)));
        }
        snapshot.put("capabilities", perId);
        JSONObject searches = new JSONObject();
        for (String query : QUERIES) {
            searches.put(query, call(tools, "capability_search", new JSONObject().put("query", query).put("limit", 5)));
            searches.put(query + " #ids", new JSONArray(CapabilityIndex.preferred(query)));
        }
        snapshot.put("searches", searches);

        String actual = snapshot.toString(1);
        File out = new File("build/capability-snapshot.json");
        out.getParentFile().mkdirs();
        Files.write(out.toPath(), actual.getBytes(StandardCharsets.UTF_8));
        File golden = new File("src/test/resources/capability-snapshot.json");
        assertEquals("Agent-visible capability metadata changed; diff build/capability-snapshot.json against the golden file",
                new String(Files.readAllBytes(golden.toPath()), StandardCharsets.UTF_8).replace("\r\n", "\n"), actual);
    }

    private static JSONObject call(McpToolRegistry tools, String name, JSONObject args) throws Exception {
        return tools.call(new JSONObject().put("name", name).put("arguments", args), true, "thin-v1", 1);
    }
}
