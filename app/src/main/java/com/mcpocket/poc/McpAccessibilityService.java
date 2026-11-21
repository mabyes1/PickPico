package com.mcpocket.poc;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.graphics.Path;
import android.hardware.HardwareBuffer;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.Display;
import android.view.ViewConfiguration;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import android.util.Base64;

/** Hyper Mode bridge for semantic cross-app Android UI inspection and actions. */
public final class McpAccessibilityService extends AccessibilityService {
    private static volatile McpAccessibilityService activeInstance;
    private static final UiObservationStore OBSERVATIONS = new UiObservationStore();
    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        activeInstance = this;
        VisualUiController.invalidate();
    }

    @Override
    @android.annotation.TargetApi(33)
    public android.accessibilityservice.InputMethod onCreateInputMethod() {
        return new android.accessibilityservice.InputMethod(this) {
            @Override public void onStartInput(android.view.inputmethod.EditorInfo info, boolean restarting) {
                super.onStartInput(info, restarting);
                VisualUiController.editorChanged();
            }
            @Override public void onFinishInput() {
                super.onFinishInput();
                VisualUiController.editorChanged();
            }
        };
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // Phase A is command-driven. Event streaming is a later Hyper capability.
    }

    @Override
    public void onInterrupt() {
    }

    @Override
    public boolean onUnbind(Intent intent) {
        VisualUiController.invalidate();
        activeInstance = null;
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        VisualUiController.invalidate();
        activeInstance = null;
        super.onDestroy();
    }

    static boolean hasAccess(Context context) {
        if (activeInstance != null) {
            return true;
        }
        String expected = context.getPackageName() + "/" + McpAccessibilityService.class.getName();
        String enabled = Settings.Secure.getString(
                context.getContentResolver(),
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        if (TextUtils.isEmpty(enabled)) {
            return false;
        }
        for (String entry : enabled.split(":")) {
            if (expected.equalsIgnoreCase(entry)) {
                return true;
            }
        }
        return false;
    }

    static boolean canTakeScreenshot(Context context) {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                && activeInstance != null
                && hasAccess(context);
    }

    static synchronized JSONObject screenCapture(JSONObject arguments, long callCount) throws JSONException {
        McpAccessibilityService service = requireService();
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return unavailable("Accessibility screenshots require Android 11 or newer", callCount);
        }

        String context = VisualUiController.context(service);
        JSONObject result = screenCapture(service, arguments, callCount, 2500L);
        return attachVisualMetadata(result, context);
    }

    static String visualContext() {
        return activeInstance == null ? "" : VisualUiController.context(activeInstance);
    }

    static synchronized JSONObject attachVisualMetadata(JSONObject result, String context) throws JSONException {
        try { VisualUiController.attach(requireService(), result, context); }
        catch (Exception error) {
            VisualUiController.invalidate();
            result.remove("observationId");
            result.put("visualActionsAvailable", false).put("visualActionReason", "Unable to confirm screen/input context; capture again.");
        }
        JSONArray content = result.optJSONArray("_mcpContent");
        if (content != null) {
            JSONObject metadata = new JSONObject();
            for (String key : new String[]{"observationId", "width", "height", "coordinateSpace", "displayId", "rotation",
                    "visualActionsAvailable", "visualActionReason", "visualActionHint", "focusedInput"})
                if (result.has(key)) metadata.put(key, result.get(key));
            content.put(new JSONObject().put("type", "text").put("text", metadata.toString()));
        }
        return result;
    }

    @android.annotation.TargetApi(30)
    static JSONObject screenCapture(McpAccessibilityService service, JSONObject arguments,
                                    long callCount, long timeoutMs) throws JSONException {
        try (CaptureResources resources = new CaptureResources()) {
            return screenCaptureWithResources(service, arguments, callCount, timeoutMs, resources);
        }
    }

    @android.annotation.TargetApi(30)
    private static JSONObject screenCaptureWithResources(
            McpAccessibilityService service, JSONObject arguments, long callCount,
            long timeoutMs, CaptureResources resources) throws JSONException {

        int quality = clamp(arguments.optInt("quality", 82), 50, 100);
        boolean returnContent = arguments.optBoolean("returnContent", true);
        CountDownLatch latch = new CountDownLatch(1);
        ScreenshotResult[] resultHolder = new ScreenshotResult[1];
        int[] failureCode = new int[]{-1};

        try {
            service.takeScreenshot(
                    Display.DEFAULT_DISPLAY,
                    service.getMainExecutor(),
                    new TakeScreenshotCallback() {
                        @Override
                        public void onSuccess(ScreenshotResult screenshotResult) {
                            // add() closes late resources immediately after a timeout
                            // or interruption. A delivered result stays owned until
                            // bitmap conversion and encoding have both finished.
                            if (resources.add(screenshotResult.getHardwareBuffer())) {
                                resultHolder[0] = screenshotResult;
                            }
                            latch.countDown();
                        }

                        @Override
                        public void onFailure(int errorCode) {
                            failureCode[0] = errorCode;
                            latch.countDown();
                        }
                    });
        } catch (RuntimeException error) {
            return new JSONObject()
                    .put("captured", false)
                    .put("error", "accessibility_screen_capture_failed")
                    .put("message", error.getClass().getSimpleName() + ": " + String.valueOf(error.getMessage()))
                    .put("captureMode", "accessibility")
                    .put("toolCallCount", callCount);
        }

        try {
            if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                return new JSONObject()
                        .put("captured", false)
                        .put("error", "accessibility_screen_capture_timeout")
                        .put("captureMode", "accessibility")
                        .put("toolCallCount", callCount);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return new JSONObject()
                    .put("captured", false)
                    .put("error", "accessibility_screen_capture_interrupted")
                    .put("captureMode", "accessibility")
                    .put("toolCallCount", callCount);
        }

        ScreenshotResult screenshotResult = resultHolder[0];
        if (screenshotResult == null) {
            return new JSONObject()
                    .put("captured", false)
                    .put("error", "accessibility_screen_capture_failed")
                    .put("errorCode", failureCode[0])
                    .put("captureMode", "accessibility")
                    .put("toolCallCount", callCount);
        }

        HardwareBuffer buffer = screenshotResult.getHardwareBuffer();
        Bitmap hardwareBitmap = null;
        Bitmap bitmap = null;
        try {
            hardwareBitmap = Bitmap.wrapHardwareBuffer(buffer, screenshotResult.getColorSpace());
            if (hardwareBitmap == null) {
                throw new IllegalStateException("Android returned an unreadable screenshot buffer");
            }
            bitmap = hardwareBitmap.copy(Bitmap.Config.ARGB_8888, false);
            if (bitmap == null) {
                throw new IllegalStateException("Unable to copy accessibility screenshot bitmap");
            }

            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, quality, bytes)) {
                throw new IllegalStateException("Unable to encode accessibility screenshot as JPEG");
            }
            byte[] jpeg = bytes.toByteArray();
            String relativePath = "captures/screen-" + System.currentTimeMillis() + ".jpg";
            File root = new File(service.getFilesDir(), "workspaces");
            File output = new File(root, relativePath);
            File parent = output.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs() && !parent.isDirectory()) {
                throw new IllegalStateException("Unable to create screen capture directory");
            }
            try (FileOutputStream stream = new FileOutputStream(output, false)) {
                stream.write(jpeg);
                stream.getFD().sync();
            }

            JSONObject result = new JSONObject()
                    .put("captured", true)
                    .put("width", bitmap.getWidth())
                    .put("height", bitmap.getHeight())
                    .put("mimeType", "image/jpeg")
                    .put("path", relativePath)
                    .put("sizeBytes", jpeg.length)
                    .put("freshFrame", true)
                    .put("frameAgeMs", 0)
                    .put("captureMode", "accessibility")
                    .put("timestamp", Instant.now().toString())
                    .put("toolCallCount", callCount);
            if (returnContent) {
                result.put("_mcpContent", new JSONArray()
                        .put(new JSONObject()
                                .put("type", "text")
                                .put("text", ScreenFramePolicy.describe(true, 0L, relativePath)))
                        .put(new JSONObject()
                                .put("type", "image")
                                .put("mimeType", "image/jpeg")
                                .put("data", Base64.encodeToString(jpeg, Base64.NO_WRAP))));
            }
            return result;
        } catch (Throwable error) {
            return new JSONObject()
                    .put("captured", false)
                    .put("error", "accessibility_screen_capture_failed")
                    .put("message", error.getClass().getSimpleName() + ": " + String.valueOf(error.getMessage()))
                    .put("captureMode", "accessibility")
                    .put("toolCallCount", callCount);
        } finally {
            if (bitmap != null && !bitmap.isRecycled()) bitmap.recycle();
            if (hardwareBitmap != null && !hardwareBitmap.isRecycled()) hardwareBitmap.recycle();
            // HardwareBuffer belongs to CaptureResources, including early returns.
        }
    }

    static synchronized JSONObject inspect(JSONObject arguments, long callCount) throws JSONException {
        McpAccessibilityService service = requireService();
        JSONObject snapshot = snapshot(service, arguments.optBoolean("includeInvisible", false));
        if (!snapshot.optBoolean("available")) return snapshot;
        int maxNodes = arguments.optInt("maxNodes", 200);
        int maxDepth = arguments.optInt("maxDepth", 30);
        int offset = arguments.optInt("offset", 0);
        boolean compact = arguments.optBoolean("compact", false);
        String query = arguments.optString("query", "").toLowerCase(java.util.Locale.ROOT);
        java.util.Set<String> hiddenWindows = arguments.optBoolean("includeSystemWindows", false)
                ? java.util.Collections.emptySet()
                : UiObservationStore.backgroundSystemWindows(snapshot.getJSONArray("windows"));
        JSONArray all = snapshot.getJSONArray("nodes");
        JSONArray result = new JSONArray();
        int matched = 0, systemNodesHidden = 0;
        for (int i = 0; i < all.length(); i++) {
            JSONObject node = all.getJSONObject(i);
            if (node.optInt("depth") > maxDepth) continue;
            if (compact && !UiObservationStore.meaningful(node)) continue;
            if (UiObservationStore.inWindows(node.optString("path"), hiddenWindows)) { systemNodesHidden++; continue; }
            String searchable = (node.optString("text") + " " + node.optString("contentDescription") + " " + node.optString("viewId")).toLowerCase(java.util.Locale.ROOT);
            if (!query.isEmpty() && !searchable.contains(query)) continue;
            if (matched++ < offset) continue;
            if (result.length() < maxNodes) {
                JSONObject item = compact ? UiObservationStore.compact(node) : new JSONObject(node.toString());
                // "13.2%" alone is useless; say which row it belongs to.
                if (!query.isEmpty()) {
                    String row = UiObservationStore.rowText(all, node.optString("path"));
                    if (!row.isEmpty()) item.put("row", row);
                }
                result.put(item);
            }
        }
        JSONObject visible = arguments.optBoolean("includeInvisible", false) ? snapshot(service, false) : snapshot;
        String observationId = OBSERVATIONS.record(visible, android.os.SystemClock.elapsedRealtime());
        JSONObject response = new JSONObject().put("available", true)
                .put("packageName", snapshot.optString("packageName"))
                .put("windowTitle", snapshot.optString("windowTitle"))
                .put("observationId", observationId).put("nodes", result).put("count", result.length())
                .put("matchedCount", matched).put("truncated", offset + result.length() < matched || snapshot.optBoolean("truncated"));
        if (offset + result.length() < matched) response.put("nextOffset", offset + result.length());
        if (systemNodesHidden > 0) response.put("systemNodesHidden", systemNodesHidden);
        if (!compact) response.put("windows", snapshot.getJSONArray("windows"));
        return response;
    }

    private static JSONObject snapshot(McpAccessibilityService service, boolean includeInvisible) throws JSONException {
        List<WindowRoot> roots = windowRoots(service);
        if (roots.isEmpty()) return unavailable("No active accessibility window/root is available", 0);
        JSONArray nodes = new JSONArray();
        JSONArray windows = new JSONArray();
        Counter counter = new Counter(4000);
        boolean multiWindow = roots.size() > 1;
        for (WindowRoot root : roots) {
            if (counter.remaining <= 0) { counter.truncated = true; break; }
            appendNode(root.root, multiWindow ? "w" + root.windowId + "/0" : "0", 0, 30, includeInvisible, nodes, counter);
            windows.put(root.describe());
        }
        return new JSONObject().put("available", true).put("packageName", safe(roots.get(0).root.getPackageName()))
                .put("windowTitle", roots.get(0).title).put("windows", windows).put("nodes", nodes).put("truncated", counter.truncated);
    }

    private static void requireObservation(McpAccessibilityService service, JSONObject arguments) throws JSONException {
        requireObservation(service, arguments, false);
    }
    private static void requireObservation(McpAccessibilityService service, JSONObject arguments, boolean scrolling) throws JSONException {
        if (arguments.has("observationId")) OBSERVATIONS.consume(arguments.getString("observationId"),
                snapshot(service, false), arguments.has("selector") ? arguments.getJSONObject("selector")
                        : arguments.has("direction") ? new JSONObject().put("scrollable", true) : null,
                android.os.SystemClock.elapsedRealtime(), scrolling);
    }

    static synchronized JSONObject action(JSONObject arguments, long callCount) throws JSONException {
        McpAccessibilityService service = requireService();
        String requested = arguments.optString("action", "");
        boolean global = "back".equals(requested) || "home".equals(requested) || "recents".equals(requested);
        if (!global && !arguments.has("observationId")) {
            throw new CommandRuntime.CommandInputException(arguments.has("point")
                    ? "Point actions need the observationId from the screen_capture the point was read from"
                    : "Selector actions need the observationId from the ui_inspect that chose the target; back/home/recents need none");
        }
        if (arguments.has("point")) return visualOperation(service, arguments, callCount, "point");
        VisualUiController.invalidate();
        requireObservation(service, arguments);
        String action = arguments.optString("action", "");
        if ("back".equals(action) || "home".equals(action) || "recents".equals(action)) {
            int globalAction = "back".equals(action)
                    ? GLOBAL_ACTION_BACK
                    : ("home".equals(action) ? GLOBAL_ACTION_HOME : GLOBAL_ACTION_RECENTS);
            boolean performed = service.performGlobalAction(globalAction);
            return new JSONObject()
                    .put("performed", performed)
                    .put("action", action)
                    .put("scope", "global")
                    .put("toolCallCount", callCount);
        }

        AccessibilityNodeInfo node = findNode(service, arguments.optJSONObject("selector"));
        if (node == null) {
            return notFound(arguments.optJSONObject("selector"), callCount);
        }
        int androidAction;
        if ("click".equals(action)) {
            AccessibilityNodeInfo clickable = clickableNode(node);
            boolean performed = clickable != null && clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK);
            return nodeActionResult(clickable == null ? node : clickable, action, performed, callCount);
        } else if ("long_click".equals(action)) {
            JSONObject gesture = performTouchLongPress(service, node);
            if ("unknown".equals(gesture.optString("status"))) return gesture.put("method", "touch_gesture").put("toolCallCount", callCount);
            boolean performed = gesture.optBoolean("performed");
            if (!performed && "gesture_not_accepted".equals(gesture.optString("error")))
                performed = node.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK);
            JSONObject result = nodeActionResult(node, action, performed, callCount);
            result.put("method", performed ? "touch_gesture_or_accessibility" : "failed");
            return result;
        } else if ("focus".equals(action)) {
            androidAction = AccessibilityNodeInfo.ACTION_FOCUS;
        } else if ("accessibility_focus".equals(action)) {
            androidAction = AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS;
        } else {
            throw new CommandRuntime.CommandInputException(
                    "ui.action action must be click, long_click, focus, accessibility_focus, back, home, or recents");
        }
        return nodeActionResult(node, action, node.performAction(androidAction), callCount);
    }

    private static JSONObject performTouchLongPress(McpAccessibilityService service, AccessibilityNodeInfo node) throws JSONException {
        Rect bounds = new Rect();
        node.getBoundsInScreen(bounds);
        if (bounds.isEmpty()) return new JSONObject().put("performed", false).put("error", "gesture_not_accepted");
        float x = bounds.exactCenterX();
        float y = bounds.exactCenterY();
        Path path = new Path();
        path.moveTo(x, y);
        try {
            return VisualUiController.dispatch(service, path, VisualUiController.longPressDuration());
        } catch (Exception error) {
            return new JSONObject().put("status", "unknown").put("error", "gesture_dispatch_exception")
                    .put("next", "Observe before retrying; the long press may have happened.");
        }
    }

    static synchronized JSONObject type(JSONObject arguments, long callCount) throws JSONException {
        McpAccessibilityService service = requireService();
        if (arguments.optBoolean("focused", false)) return visualOperation(service, arguments, callCount, "type");
        VisualUiController.invalidate();
        requireObservation(service, arguments);
        AccessibilityNodeInfo node = findNode(service, arguments.optJSONObject("selector"));
        if (node == null) {
            return notFound(arguments.optJSONObject("selector"), callCount);
        }
        if (!node.isEditable()) {
            return nodeActionResult(node, "set_text", false, callCount)
                    .put("isError", true).put("errorCode", "TARGET_NOT_EDITABLE")
                    .put("next", "This is a label or button, not an input. Click it to open the field, inspect again, then type into the editable node.");
        }
        String value = arguments.optString("text", "");
        if (arguments.optBoolean("append", false)) {
            CharSequence existing = node.getText();
            value = (existing == null ? "" : existing.toString()) + value;
        }
        Bundle bundle = new Bundle();
        bundle.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value);
        boolean performed = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, bundle);
        JSONObject result = nodeActionResult(node, "set_text", performed, callCount);
        result.put("textCharacters", value.length());
        return result;
    }

    static synchronized JSONObject scroll(JSONObject arguments, long callCount) throws JSONException {
        McpAccessibilityService service = requireService();
        if (arguments.has("swipe")) return visualOperation(service, arguments, callCount, "swipe");
        VisualUiController.invalidate();
        requireObservation(service, arguments, true);
        JSONObject selector = arguments.optJSONObject("selector");
        AccessibilityNodeInfo node = selector == null ? findFirstScrollable(service) : findNode(service, selector);
        if (node == null) {
            return notFound(selector, callCount);
        }
        String direction = arguments.optString("direction", "forward");
        int androidAction;
        if ("forward".equals(direction) || "down".equals(direction) || "right".equals(direction)) {
            androidAction = AccessibilityNodeInfo.ACTION_SCROLL_FORWARD;
        } else if ("backward".equals(direction) || "up".equals(direction) || "left".equals(direction)) {
            androidAction = AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD;
        } else {
            throw new CommandRuntime.CommandInputException(
                    "ui.scroll direction must be forward, backward, up, down, left, or right");
        }
        JSONObject result = nodeActionResult(node, "scroll_" + direction, node.performAction(androidAction), callCount);
        result.put("direction", direction);
        return result;
    }

    private static McpAccessibilityService requireService() {
        if (AgentUnlockActivity.ownerUiVisible) {
            throw new CommandRuntime.CommandInputException("OWNER_SECURITY_UI: close temporary-unlock settings before Agent UI operations");
        }
        McpAccessibilityService service = activeInstance;
        if (service == null) {
            throw new CommandRuntime.CommandInputException(
                    "PickPico Accessibility Service is not connected. Enable Hyper Mode and Accessibility access locally.");
        }
        return service;
    }

    private static JSONObject visualOperation(McpAccessibilityService service, JSONObject args, long count, String kind) throws JSONException {
        try {
            if ("type".equals(kind)) return VisualUiController.type(service, args, count);
            return VisualUiController.gesture(service, args, "swipe".equals(kind), count);
        } catch (CommandRuntime.CommandInputException error) {
            throw error;
        } catch (Exception error) {
            if (error instanceof InterruptedException) Thread.currentThread().interrupt();
            VisualUiController.invalidate();
            return new JSONObject().put("status", "unknown").put("isError", true)
                    .put("error", "visual_action_result_unknown").put("message", error.getClass().getSimpleName())
                    .put("next", "Capture again before retrying; the action may have happened.");
        }
    }

    private static void appendNode(
            AccessibilityNodeInfo node,
            String path,
            int depth,
            int maxDepth,
            boolean includeInvisible,
            JSONArray output,
            Counter counter) throws JSONException {
        if (node == null || counter.remaining <= 0) {
            if (counter.remaining <= 0) {
                counter.truncated = true;
            }
            return;
        }
        if (includeInvisible || node.isVisibleToUser()) {
            output.put(describeNode(node, path, depth));
            counter.remaining--;
            if (counter.remaining <= 0) {
                counter.truncated = node.getChildCount() > 0;
                return;
            }
        }
        if (depth >= maxDepth) {
            if (node.getChildCount() > 0) {
                counter.truncated = true;
            }
            return;
        }
        for (int index = 0; index < node.getChildCount(); index++) {
            AccessibilityNodeInfo child = node.getChild(index);
            if (child != null) {
                appendNode(
                        child,
                        path + "/" + index,
                        depth + 1,
                        maxDepth,
                        includeInvisible,
                        output,
                        counter);
                if (counter.remaining <= 0) {
                    return;
                }
            }
        }
    }

    private static JSONObject describeNode(AccessibilityNodeInfo node, String path, int depth) throws JSONException {
        Rect bounds = new Rect();
        node.getBoundsInScreen(bounds);
        JSONArray actions = new JSONArray();
        for (AccessibilityNodeInfo.AccessibilityAction action : node.getActionList()) {
            CharSequence label = action.getLabel();
            actions.put(new JSONObject()
                    .put("id", action.getId())
                    .put("label", label == null ? "" : label.toString()));
        }
        return new JSONObject()
                .put("path", path)
                .put("depth", depth)
                .put("className", safe(node.getClassName()))
                .put("packageName", safe(node.getPackageName()))
                .put("viewId", safe(node.getViewIdResourceName()))
                .put("text", node.isPassword() ? "" : safe(node.getText()))
                .put("contentDescription", node.isPassword() ? "" : safe(node.getContentDescription()))
                .put("visible", node.isVisibleToUser())
                .put("enabled", node.isEnabled())
                .put("clickable", node.isClickable())
                .put("longClickable", node.isLongClickable())
                .put("focusable", node.isFocusable())
                .put("focused", node.isFocused())
                .put("editable", node.isEditable())
                .put("checkable", node.isCheckable())
                .put("checked", node.isChecked())
                .put("scrollable", node.isScrollable())
                .put("bounds", new JSONObject()
                        .put("left", bounds.left)
                        .put("top", bounds.top)
                        .put("right", bounds.right)
                        .put("bottom", bounds.bottom))
                .put("actions", actions);
    }

    static JSONObject perform(JSONObject arguments, long callCount) throws JSONException {
        McpAccessibilityService service = requireService();
        LocalUiOperation.validate(arguments);
        try {
            return LocalUiOperation.run(arguments, new LocalUiOperation.Driver() {
                public JSONObject step(JSONObject request, boolean execute) throws Exception {
                    synchronized (McpAccessibilityService.class) {
                        return localStep(service, request, execute);
                    }
                }
                public long now() { return android.os.SystemClock.elapsedRealtime(); }
                public void pause(long millis) throws InterruptedException { Thread.sleep(millis); }
                public void checkCancelled() { RelayRequestScope.checkCurrent(); }
            }).put("toolCallCount", callCount);
        } catch (RuntimeException error) { throw error; }
        catch (Exception error) { throw new IllegalStateException(error); }
    }

    // Resolve and act on the same live node in this call, without an old snapshot ticket.
    static JSONObject localStep(McpAccessibilityService service, JSONObject args, boolean execute) throws JSONException {
        android.os.PowerManager power = (android.os.PowerManager) service.getSystemService(Context.POWER_SERVICE);
        android.app.KeyguardManager keyguard = (android.app.KeyguardManager) service.getSystemService(Context.KEYGUARD_SERVICE);
        if (keyguard != null && (keyguard.isKeyguardLocked() || keyguard.isDeviceLocked())) return localBlocked("UNLOCK_REQUIRED", "");
        if (power == null || !power.isInteractive()) return localBlocked("SCREEN_OFF", "");
        AccessibilityNodeInfo root = service.getRootInActiveWindow();
        String pkg = root == null ? "" : safe(root.getPackageName());
        boolean anyPackage = LocalUiOperation.ANY_PACKAGE.equals(args.getString("packageName")) && !execute;
        if (!anyPackage && !args.getString("packageName").equals(pkg)) return localBlocked("APP_NOT_FOREGROUND", pkg);
        JSONObject result = new JSONObject().put("packageName", pkg);
        JSONArray evidence = new JSONArray();
        appendNode(root, "0", 0, 30, false, evidence, new Counter(4000));
        JSONArray compact = new JSONArray();
        for (int i = 0; i < evidence.length() && compact.length() < 120; i++) {
            JSONObject item = evidence.getJSONObject(i);
            if (UiObservationStore.meaningful(item)) compact.put(UiObservationStore.compact(item));
        }
        result.put("screen", compact).put("screenTruncated", evidence.length() >= 4000 || compact.length() >= 120);
        List<AccessibilityNodeInfo> found = new ArrayList<>();
        String action = args.getString("action");
        Counter targetBudget = new Counter(4000);
        if ("scroll".equals(action) && args.optJSONObject("selector") == null) {
            // No container named: scroll the page's main list, not its scrolling wrapper.
            AccessibilityNodeInfo main = mainScrollable(root, pkg);
            if (main != null) found.add(main);
        } else {
            collectLocalTargets(root, args.optJSONObject("selector"), pkg, "scroll".equals(action), found, targetBudget, 0);
        }
        if (found.size() < 2 && (targetBudget.remaining <= 0 || targetBudget.truncated)) return localBlocked("UI_TREE_TRUNCATED", pkg);
        if (found.size() != 1) return result.put("status", found.isEmpty() ? "not_found" : "ambiguous")
                .put("performed", false).put("isError", !found.isEmpty())
                .put("errorCode", found.isEmpty() ? "UI_TARGET_NOT_FOUND" : "AMBIGUOUS_TARGET");
        AccessibilityNodeInfo target = found.get(0);
        result.put("target", UiObservationStore.briefTarget(describeNode(target, "", 0)));
        if (!execute) return result.put("status", "observed").put("performed", false);
        if (!target.refresh() || (args.has("selector") && !matches(target, args.getJSONObject("selector"))))
            return result.put("status", "not_ready").put("performed", false);
        if (!target.isEnabled() || !target.isVisibleToUser()) return result.put("status", "not_ready").put("performed", false);
        AccessibilityNodeInfo receiver = "click".equals(action) ? clickableNode(target) : target;
        if (receiver == null || !receiver.isEnabled() || !receiver.isVisibleToUser()
                || !pkg.equals(safe(receiver.getPackageName())))
            return result.put("status", "not_ready").put("performed", false);
        // Recheck foreground and screen after traversal, immediately before dispatch.
        root = service.getRootInActiveWindow();
        if (root == null || !pkg.equals(safe(root.getPackageName())) || target.getWindowId() != root.getWindowId())
            return localBlocked("APP_NOT_FOREGROUND", root == null ? "" : safe(root.getPackageName()));
        if (!power.isInteractive() || (keyguard != null && (keyguard.isKeyguardLocked() || keyguard.isDeviceLocked())))
            return localBlocked("SCREEN_NOT_READY", pkg);
        RelayRequestScope.checkCurrent();
        VisualUiController.invalidate();
        boolean performed;
        if ("click".equals(action)) performed = receiver.performAction(AccessibilityNodeInfo.ACTION_CLICK);
        else if ("long_click".equals(action)) performed = receiver.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK);
        else if ("type".equals(action)) {
            if (!receiver.isEditable()) return result.put("status", "failed").put("isError", true).put("errorCode", "TARGET_NOT_EDITABLE").put("performed", false);
            Bundle bundle = new Bundle();
            bundle.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, args.getString("text"));
            performed = receiver.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, bundle);
        } else if ("scroll".equals(action)) performed = receiver.performAction("backward".equals(args.optString("direction"))
                ? AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD : AccessibilityNodeInfo.ACTION_SCROLL_FORWARD);
        else throw new CommandRuntime.CommandInputException("ui.perform unsupported action");
        return result.put("status", performed ? "performed" : "failed").put("performed", performed)
                .put("isError", !performed).put("action", action).put("receiver", UiObservationStore.briefTarget(describeNode(receiver, "", 0)));
    }

    private static void collectLocalTargets(AccessibilityNodeInfo node, JSONObject selector, String pkg,
            boolean scroll, List<AccessibilityNodeInfo> found, Counter budget, int depth) {
        if (node == null || found.size() >= 2) return;
        if (budget.remaining-- <= 0 || depth > 30) { budget.truncated = true; return; }
        if (node.isVisibleToUser() && pkg.equals(safe(node.getPackageName()))
                && (selector == null || matches(node, selector)) && (!scroll || node.isScrollable())) found.add(node);
        for (int i = 0; i < node.getChildCount() && found.size() < 2; i++)
            collectLocalTargets(node.getChild(i), selector, pkg, scroll, found, budget, depth + 1);
    }

    /**
     * Apps nest scrollables (a CoordinatorLayout around a RecyclerView). The main list is an
     * innermost scrollable, and the largest one when there are several (list vs carousel).
     */
    private static AccessibilityNodeInfo mainScrollable(AccessibilityNodeInfo root, String pkg) {
        List<AccessibilityNodeInfo> innermost = new ArrayList<>();
        collectInnermostScrollables(root, pkg, innermost, new Counter(4000), 0);
        AccessibilityNodeInfo best = null;
        long bestArea = -1;
        Rect bounds = new Rect();
        for (AccessibilityNodeInfo node : innermost) {
            node.getBoundsInScreen(bounds);
            long area = (long) Math.max(0, bounds.width()) * Math.max(0, bounds.height());
            if (area > bestArea) { best = node; bestArea = area; }
        }
        return best;
    }

    /** Returns true when node or a descendant is a visible scrollable of pkg. */
    private static boolean collectInnermostScrollables(AccessibilityNodeInfo node, String pkg,
            List<AccessibilityNodeInfo> found, Counter budget, int depth) {
        if (node == null || budget.remaining-- <= 0 || depth > 30) return false;
        boolean below = false;
        for (int i = 0; i < node.getChildCount(); i++) {
            below |= collectInnermostScrollables(node.getChild(i), pkg, found, budget, depth + 1);
        }
        boolean self = node.isScrollable() && node.isVisibleToUser() && pkg.equals(safe(node.getPackageName()));
        if (self && !below) found.add(node);
        return self || below;
    }

    private static JSONObject localBlocked(String code, String pkg) throws JSONException {
        JSONObject blocked = new JSONObject().put("status", "blocked").put("isError", true).put("performed", false)
                .put("errorCode", code).put("packageName", pkg).put("executionState", "not_started");
        if ("APP_NOT_FOREGROUND".equals(code) && !pkg.isEmpty()) blocked.put("next",
                "Foreground app is " + pkg + ". If your previous step opened it, retry with packageName " + pkg + ".");
        return blocked;
    }

    private static AccessibilityNodeInfo findNode(McpAccessibilityService service, JSONObject selector) {
        List<WindowRoot> roots = windowRoots(service);
        if (roots.isEmpty()) return null;
        if (selector == null || selector.length() == 0)
            throw new CommandRuntime.CommandInputException("INVALID_SELECTOR: supply a path or identifying field from ui_inspect");
        String path = selector.optString("path", "");
        if (!path.isEmpty()) {
            WindowPath windowPath = parseWindowPath(path);
            WindowRoot windowRoot = windowPath == null ? roots.get(0) : findWindowRoot(roots, windowPath.windowId);
            AccessibilityNodeInfo byPath = windowRoot == null ? null : nodeByPath(windowRoot.root, windowPath == null ? path : windowPath.nodePath);
            if (byPath != null && matches(byPath, selector)) return byPath;
            // A supplied path is authoritative. Never fall back to an unrelated node.
            return null;
        }
        boolean identifying = false;
        for (String key : new String[]{"viewId", "text", "contentDescription", "className"}) identifying |= !selector.optString(key).isEmpty();
        if (!identifying) throw new CommandRuntime.CommandInputException("INVALID_SELECTOR: instance alone does not identify a target");
        int wantedInstance = selector.optInt("instance", 0);
        int limit = selector.has("instance") ? wantedInstance + 1 : 2;
        List<AccessibilityNodeInfo> matches = new ArrayList<>();
        for (WindowRoot root : roots) {
            collectMatches(root.root, selector, matches, limit);
            if (matches.size() >= limit) break;
        }
        if (!selector.has("instance") && matches.size() > 1)
            throw new CommandRuntime.CommandInputException("AMBIGUOUS_TARGET: multiple nodes match; use a unique path from ui_inspect; no action was performed");
        return matches.size() > wantedInstance ? matches.get(wantedInstance) : null;
    }

    private static List<WindowRoot> windowRoots(McpAccessibilityService service) {
        List<WindowRoot> result = new ArrayList<>();
        AccessibilityNodeInfo activeRoot = service.getRootInActiveWindow();
        int activeWindowId = windowId(activeRoot);
        if (activeRoot != null) {
            result.add(new WindowRoot(activeRoot, activeRoot.getWindow()));
        }
        List<AccessibilityWindowInfo> windows = service.getWindows();
        if (windows == null) return result;
        for (AccessibilityWindowInfo window : windows) {
            if (window == null) continue;
            AccessibilityNodeInfo root = window.getRoot();
            if (root == null) continue;
            int id = window.getId();
            if (id == activeWindowId) continue;
            result.add(new WindowRoot(root, window));
        }
        return result;
    }

    private static int windowId(AccessibilityNodeInfo root) {
        if (root == null || root.getWindow() == null) return Integer.MIN_VALUE;
        return root.getWindow().getId();
    }

    private static WindowRoot findWindowRoot(List<WindowRoot> roots, int windowId) {
        for (WindowRoot root : roots) {
            if (root.windowId == windowId) return root;
        }
        return null;
    }

    private static WindowPath parseWindowPath(String path) {
        if (path == null || path.length() < 4 || path.charAt(0) != 'w') return null;
        int slash = path.indexOf('/');
        if (slash <= 1 || slash >= path.length() - 1) return null;
        try {
            int windowId = Integer.parseInt(path.substring(1, slash));
            return new WindowPath(windowId, path.substring(slash + 1));
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static AccessibilityNodeInfo nodeByPath(AccessibilityNodeInfo root, String path) {
        if (path == null || !path.matches("0(?:/[0-9]+)*")) return null;
        String[] parts = path.split("/");
        AccessibilityNodeInfo current = root;
        int start = parts.length > 0 && "0".equals(parts[0]) ? 1 : 0;
        for (int index = start; index < parts.length; index++) {
            if (parts[index].isEmpty()) {
                continue;
            }
            try {
                int childIndex = Integer.parseInt(parts[index]);
                if (current == null || childIndex < 0 || childIndex >= current.getChildCount()) {
                    return null;
                }
                current = current.getChild(childIndex);
            } catch (NumberFormatException error) {
                return null;
            }
        }
        return current;
    }

    private static void collectMatches(
            AccessibilityNodeInfo node,
            JSONObject selector,
            List<AccessibilityNodeInfo> output,
            int limit) {
        if (node == null || output.size() >= limit) {
            return;
        }
        if (matches(node, selector)) {
            output.add(node);
            if (output.size() >= limit) {
                return;
            }
        }
        for (int index = 0; index < node.getChildCount(); index++) {
            collectMatches(node.getChild(index), selector, output, limit);
            if (output.size() >= limit) {
                return;
            }
        }
    }

    private static boolean matches(AccessibilityNodeInfo node, JSONObject selector) {
        return matchesField(selector, "viewId", node.getViewIdResourceName())
                && matchesField(selector, "text", node.getText())
                && matchesField(selector, "contentDescription", node.getContentDescription())
                && matchesField(selector, "className", node.getClassName());
    }

    private static boolean matchesField(JSONObject selector, String key, CharSequence actual) {
        String expected = selector.optString(key, "");
        return expected.isEmpty() || expected.equals(actual == null ? "" : actual.toString());
    }

    private static AccessibilityNodeInfo clickableNode(AccessibilityNodeInfo node) {
        AccessibilityNodeInfo current = node;
        for (int depth = 0; current != null && depth < 6; depth++) {
            if (current.isClickable()) {
                return current;
            }
            current = current.getParent();
        }
        return node;
    }

    private static AccessibilityNodeInfo findFirstScrollable(McpAccessibilityService service) {
        List<AccessibilityNodeInfo> found = new ArrayList<>();
        for (WindowRoot root : windowRoots(service)) collectScrollable(root.root, found, 0);
        if (found.size() > 1) throw new CommandRuntime.CommandInputException("AMBIGUOUS_TARGET: multiple scroll containers; use a selector from ui_inspect");
        return found.isEmpty() ? null : found.get(0);
    }

    private static void collectScrollable(AccessibilityNodeInfo node, List<AccessibilityNodeInfo> found, int depth) {
        if (node == null || depth > 30 || found.size() > 1) return;
        if (node.isScrollable() && node.isVisibleToUser()) found.add(node);
        for (int i = 0; i < node.getChildCount() && found.size() < 2; i++) collectScrollable(node.getChild(i), found, depth + 1);
    }

    private static AccessibilityNodeInfo findFirstScrollable(AccessibilityNodeInfo node) {
        if (node == null) {
            return null;
        }
        if (node.isScrollable()) {
            return node;
        }
        for (int index = 0; index < node.getChildCount(); index++) {
            AccessibilityNodeInfo found = findFirstScrollable(node.getChild(index));
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    private static final class WindowRoot {
        final AccessibilityNodeInfo root;
        final int windowId;
        final String title;
        final int type;
        final int layer;
        final boolean active;
        final boolean focused;

        WindowRoot(AccessibilityNodeInfo root, AccessibilityWindowInfo window) {
            this.root = root;
            this.windowId = window == null ? windowId(root) : window.getId();
            this.title = window == null ? "" : safe(window.getTitle());
            this.type = window == null ? 0 : window.getType();
            this.layer = window == null ? 0 : window.getLayer();
            this.active = window != null && window.isActive();
            this.focused = window != null && window.isFocused();
        }

        JSONObject describe() throws JSONException {
            return new JSONObject()
                    .put("id", windowId)
                    .put("title", title)
                    .put("type", type)
                    .put("layer", layer)
                    .put("active", active)
                    .put("focused", focused)
                    .put("packageName", safe(root.getPackageName()));
        }
    }

    private static final class WindowPath {
        final int windowId;
        final String nodePath;

        WindowPath(int windowId, String nodePath) {
            this.windowId = windowId;
            this.nodePath = nodePath;
        }
    }

    private static JSONObject nodeActionResult(
            AccessibilityNodeInfo node,
            String action,
            boolean performed,
            long callCount) throws JSONException {
        Rect bounds = new Rect();
        if (node != null) {
            node.getBoundsInScreen(bounds);
        }
        return new JSONObject()
                .put("performed", performed)
                .put("action", action)
                .put("target", node == null ? JSONObject.NULL : new JSONObject()
                        .put("className", safe(node.getClassName()))
                        .put("viewId", safe(node.getViewIdResourceName()))
                        .put("text", safe(node.getText()))
                        .put("contentDescription", safe(node.getContentDescription()))
                        .put("bounds", new JSONObject()
                                .put("left", bounds.left)
                                .put("top", bounds.top)
                                .put("right", bounds.right)
                                .put("bottom", bounds.bottom)))
                .put("toolCallCount", callCount);
    }

    private static JSONObject notFound(JSONObject selector, long callCount) throws JSONException {
        return new JSONObject()
                .put("performed", false)
                .put("errorCode", "ui_target_not_found")
                .put("selector", selector == null ? new JSONObject() : new JSONObject(selector.toString()))
                .put("toolCallCount", callCount);
    }

    private static JSONObject unavailable(String reason, long callCount) throws JSONException {
        return new JSONObject()
                .put("available", false)
                .put("errorCode", "accessibility_window_unavailable")
                .put("reason", reason)
                .put("toolCallCount", callCount);
    }

    private static String safe(CharSequence value) {
        return value == null ? "" : value.toString();
    }

    private static int clamp(int value, int minimum, int maximum) {
        return Math.max(minimum, Math.min(maximum, value));
    }

    private static final class Counter {
        int remaining;
        boolean truncated;

        Counter(int remaining) {
            this.remaining = remaining;
        }
    }
}
