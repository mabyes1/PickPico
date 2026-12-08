package com.mcpocket.poc;

import android.app.KeyguardManager;
import android.content.Context;
import android.os.PowerManager;
import android.view.accessibility.AccessibilityNodeInfo;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class LocalUiAndroidTest {
    McpAccessibilityService service;
    PowerManager power;
    KeyguardManager lock;
    AccessibilityNodeInfo root, button;
    @Before public void setup() {
        service = mock(McpAccessibilityService.class); power = mock(PowerManager.class); lock = mock(KeyguardManager.class);
        when(service.getSystemService(Context.POWER_SERVICE)).thenReturn(power);
        when(service.getSystemService(Context.KEYGUARD_SERVICE)).thenReturn(lock);
        when(power.isInteractive()).thenReturn(true);
        root = node("root"); button = node("開啟每日關心");
        when(service.getRootInActiveWindow()).thenReturn(root);
        when(root.getChildCount()).thenReturn(1); when(root.getChild(0)).thenReturn(button);
        when(button.isClickable()).thenReturn(true); when(button.performAction(AccessibilityNodeInfo.ACTION_CLICK)).thenReturn(true);
    }
    private AccessibilityNodeInfo node(String text) {
        AccessibilityNodeInfo node = mock(AccessibilityNodeInfo.class);
        when(node.getPackageName()).thenReturn("test.app"); when(node.getText()).thenReturn(text);
        when(node.isVisibleToUser()).thenReturn(true); when(node.isEnabled()).thenReturn(true);
        when(node.refresh()).thenReturn(true);
        when(node.getWindowId()).thenReturn(1);
        return node;
    }
    private JSONObject args() throws Exception {
        return new JSONObject().put("packageName", "test.app").put("action", "click")
                .put("selector", new JSONObject().put("text", "開啟每日關心"));
    }
    @Test public void freshlyResolvedNodeIsClickedAndCheckedStateIsExposed() throws Exception {
        when(button.isCheckable()).thenReturn(true); when(button.isChecked()).thenReturn(true);
        JSONObject result = McpAccessibilityService.localStep(service, args(), true);
        assertTrue(result.getBoolean("performed")); assertTrue(result.getJSONObject("target").getBoolean("checked"));
        verify(button, times(1)).performAction(AccessibilityNodeInfo.ACTION_CLICK);
    }
    @Test public void lockedDarkWrongAppDuplicateOrDisabledNeverClicks() throws Exception {
        when(lock.isDeviceLocked()).thenReturn(true);
        assertEquals("UNLOCK_REQUIRED", McpAccessibilityService.localStep(service, args(), true).getString("errorCode"));
        when(lock.isDeviceLocked()).thenReturn(false); when(power.isInteractive()).thenReturn(false);
        assertEquals("SCREEN_OFF", McpAccessibilityService.localStep(service, args(), true).getString("errorCode"));
        when(power.isInteractive()).thenReturn(true); when(root.getPackageName()).thenReturn("other.app");
        assertEquals("APP_NOT_FOREGROUND", McpAccessibilityService.localStep(service, args(), true).getString("errorCode"));
        when(root.getPackageName()).thenReturn("test.app"); when(root.getChildCount()).thenReturn(2);
        AccessibilityNodeInfo duplicate = node("開啟每日關心");
        when(root.getChild(1)).thenReturn(duplicate);
        assertEquals("ambiguous", McpAccessibilityService.localStep(service, args(), true).getString("status"));
        when(root.getChildCount()).thenReturn(1); when(button.isEnabled()).thenReturn(false);
        assertEquals("not_ready", McpAccessibilityService.localStep(service, args(), true).getString("status"));
        verify(button, never()).performAction(anyInt());
    }
    @Test public void foregroundChangeDuringTraversalStopsDispatch() throws Exception {
        AccessibilityNodeInfo other = node("other"); when(other.getPackageName()).thenReturn("other.app");
        when(service.getRootInActiveWindow()).thenReturn(root, other);
        assertEquals("APP_NOT_FOREGROUND", McpAccessibilityService.localStep(service, args(), true).getString("errorCode"));
        verify(button, never()).performAction(anyInt());
    }
    @Test public void liveScrollIgnoresChangingDescendantText() throws Exception {
        when(root.isScrollable()).thenReturn(true);
        when(root.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)).thenReturn(true);
        when(button.getText()).thenReturn("待送1900", "待送1899", "待送1898");
        JSONObject request = args().put("action", "scroll"); request.remove("selector");
        assertTrue(McpAccessibilityService.localStep(service, request, true).getBoolean("performed"));
        verify(root).performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD);
    }
}
