package com.mcpocket.poc;
import org.junit.Test;
import org.json.JSONObject;
import org.json.JSONArray;
import static org.junit.Assert.*;
public final class UiObservationStoreTest {
    @Test public void scrollContainerSurvivesChangingCountersAndChildren() throws Exception {
        UiObservationStore store = new UiObservationStore();
        JSONObject before = screen("container", "orb", false), after = screen("container", "orb", false);
        for (JSONObject snapshot : new JSONObject[]{before, after}) {
            snapshot.getJSONArray("nodes").getJSONObject(0).put("scrollable", true).put("enabled", true);
            snapshot.getJSONArray("nodes").put(new JSONObject().put("path", "w1/0/0").put("text", "待送 1900"));
        }
        after.getJSONArray("nodes").getJSONObject(2).put("text", "待送 1899");
        after.getJSONArray("nodes").put(new JSONObject().put("path", "w1/0/1").put("text", "new sample"));
        JSONObject selector = new JSONObject().put("path", "w1/0");
        store.consume(store.record(before, 0), after, selector, 5000, true);
        after.getJSONArray("nodes").getJSONObject(0).put("enabled", false);
        assertThrows(CommandRuntime.CommandInputException.class,
                () -> store.consume(store.record(before, 0), after, selector, 5000, true));
    }
    @Test public void observationIsSingleUseAndRejectsChangedExpiredOrUnknownScreens() throws Exception {
        UiObservationStore store=new UiObservationStore();
        JSONObject screen = screen("Launcher", "ready", false);
        String id=store.record(screen,100); store.consume(id,screen,null,101);
        assertThrows(CommandRuntime.CommandInputException.class,()->store.consume(id,screen,null,102));
        String stale=store.record(screen,100);
        assertThrows(CommandRuntime.CommandInputException.class,()->store.consume(stale,screen("changed","ready",false),new JSONObject().put("text","Launcher"),101));
        String expired=store.record(screen,100);
        assertThrows(CommandRuntime.CommandInputException.class,()->store.consume(expired,screen,null,120101));
    }
    @Test public void compactNodesPreserveTargetsAndMeaningfulFalseState() throws Exception {
        JSONObject node=new JSONObject().put("path","0/1").put("text","Send").put("clickable",true).put("enabled",false).put("visible",true).put("className","android.widget.Button");
        JSONObject compact=UiObservationStore.compact(node);
        assertEquals("0/1",compact.getString("path")); assertFalse(compact.getBoolean("enabled"));
        assertEquals("click",compact.getJSONArray("actions").getString(0)); assertFalse(compact.has("className"));
    }
    @Test public void passiveUpdatesKeepTheObservation() throws Exception {
        for (String pkg : new String[]{"com.mcpocket.poc", "com.android.systemui", "com.samsung.android.sidegesturepad"}) {
            JSONObject before = screen("Launcher", "ready", false), after = screen("Launcher", "changed", false);
            for (JSONObject s : new JSONObject[]{before, after})
                s.getJSONArray("windows").getJSONObject(1).put("packageName", pkg).put("type", pkg.endsWith("sidegesturepad") ? -1 : 3);
            assertEquals(UiObservationStore.guardSnapshot(before).toString(), UiObservationStore.guardSnapshot(after).toString());
        }
    }
    @Test public void actualAppChangesStillInvalidateObservation() throws Exception {
        assertNotEquals(UiObservationStore.guardSnapshot(screen("Launcher", "ready", false)).toString(),
                UiObservationStore.guardSnapshot(screen("Permission dialog", "working", false)).toString());
    }
    @Test public void activePicoWindowRemainsGuarded() throws Exception {
        assertNotEquals(UiObservationStore.guardSnapshot(screen("Launcher", "Settings", true)).toString(),
                UiObservationStore.guardSnapshot(screen("Launcher", "Delete pairing", true)).toString());
    }
    @Test public void targetSurvivesUnrelatedStatusAndLayoutUpdates() throws Exception {
        UiObservationStore store = new UiObservationStore();
        JSONObject before = screen("status: ready", "orb", false), after = screen("status: working", "orb", false);
        for (JSONObject s : new JSONObject[]{before, after}) s.getJSONArray("nodes").put(
                new JSONObject().put("path", "w1/0/1").put("text", "設定").put("clickable", true));
        after.getJSONArray("nodes").getJSONObject(2).put("bounds", new JSONObject().put("top", 900));
        // The status is a sibling, not an ancestor of the target.
        before.getJSONArray("nodes").getJSONObject(0).put("path", "w1/0/0");
        after.getJSONArray("nodes").getJSONObject(0).put("path", "w1/0/0");
        store.consume(store.record(before, 0), after, new JSONObject().put("text", "設定"), 1);
    }
    @Test public void changedTargetOrWindowAndNewAmbiguityStillBlock() throws Exception {
        for (String change : new String[]{"text", "window", "duplicate", "enabled", "child"}) {
            UiObservationStore store = new UiObservationStore();
            JSONObject before = screen("Settings", "orb", false), after = screen("Settings", "orb", false);
            JSONObject target = after.getJSONArray("nodes").getJSONObject(0);
            if (change.equals("text")) target.put("text", "Delete");
            if (change.equals("enabled")) target.put("enabled", false);
            if (change.equals("window")) after.getJSONArray("windows").getJSONObject(0).put("id", 99);
            if (change.equals("duplicate")) after.getJSONArray("nodes").put(new JSONObject(target.toString()).put("path", "w1/1"));
            if (change.equals("child")) after.getJSONArray("nodes").put(new JSONObject().put("path", "w1/0/1").put("text", "Delete"));
            String id = store.record(before, 0);
            assertThrows(change, CommandRuntime.CommandInputException.class,
                    () -> store.consume(id, after, new JSONObject().put("text", "Settings"), 1));
        }
    }
    @Test public void globalActionsUseWindowContextAndDefaultScrollUsesItsContainer() throws Exception {
        UiObservationStore store = new UiObservationStore();
        JSONObject before = screen("Ready", "orb", false), after = screen("Working", "orb", false);
        store.consume(store.record(before, 0), after, null, 1);
        after.put("packageName", "different.app");
        String id = store.record(before, 0);
        assertThrows(CommandRuntime.CommandInputException.class, () -> store.consume(id, after, null, 1));
        for (JSONObject s : new JSONObject[]{before, after}) s.getJSONArray("nodes").put(
                new JSONObject().put("path", "w1/1").put("scrollable", true));
        after.put("packageName", before.getString("packageName"));
        store.consume(store.record(before, 0), after, new JSONObject().put("scrollable", true), 1);
    }
    @Test public void keyboardUpdatesDoNotInvalidateSemanticTargetsButStillGuardGlobalActions() throws Exception {
        UiObservationStore store = new UiObservationStore();
        JSONObject before = screen("Field", "orb", false), after = screen("Field", "orb", false);
        after.getJSONArray("windows").put(new JSONObject().put("id", 3).put("type", 2).put("packageName", "keyboard"));
        after.getJSONArray("windows").getJSONObject(0).put("layer", 2);
        store.consume(store.record(before, 0), after, new JSONObject().put("text", "Field"), 1);
        String global = store.record(before, 0);
        assertThrows(CommandRuntime.CommandInputException.class, () -> store.consume(global, after, null, 1));
        after.getJSONArray("windows").getJSONObject(2).put("type", 1);
        String dialog = store.record(before, 0);
        assertThrows(CommandRuntime.CommandInputException.class,
                () -> store.consume(dialog, after, new JSONObject().put("text", "Field"), 1));
    }
    @Test public void inspectHidesOnlyBackgroundSystemWindows() throws Exception {
        JSONArray windows = new JSONArray()
                .put(new JSONObject().put("id", 5424).put("type", 1).put("active", true))
                .put(new JSONObject().put("id", 23).put("type", 3).put("active", false))
                .put(new JSONObject().put("id", 11).put("type", 3).put("active", false))
                .put(new JSONObject().put("id", 40).put("type", 2).put("active", false));
        java.util.Set<String> hidden = UiObservationStore.backgroundSystemWindows(windows);
        assertTrue(UiObservationStore.inWindows("w11/0/2/0", hidden));
        assertTrue(UiObservationStore.inWindows("w23/0", hidden));
        assertFalse(UiObservationStore.inWindows("w5424/0/1", hidden));
        assertFalse("keyboard stays visible", UiObservationStore.inWindows("w40/0", hidden));
        assertFalse("w1 must not match w11/", UiObservationStore.inWindows("w1/0", hidden));
        windows.getJSONObject(2).put("active", true);
        assertFalse("an open shade is the active window",
                UiObservationStore.inWindows("w11/0", UiObservationStore.backgroundSystemWindows(windows)));
    }
    private JSONObject screen(String appText, String picoText, boolean picoActive) throws Exception {
        return new JSONObject().put("packageName", "launcher").put("windows", new JSONArray()
                .put(new JSONObject().put("id", 1).put("type", 1).put("packageName", "launcher").put("active", true))
                .put(new JSONObject().put("id", 2).put("type", 3).put("packageName", "com.mcpocket.poc").put("active", picoActive)))
                .put("nodes", new JSONArray().put(new JSONObject().put("path", "w1/0").put("text", appText))
                        .put(new JSONObject().put("path", "w2/0").put("text", picoText)));
    }
}
