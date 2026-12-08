package com.mcpocket.poc;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * The one place that says what each capability is: how it is described, which MCP tool
 * exposes it, whether it is a Hyper Mode capability, how search finds it and whether it
 * needs the unlocked screen. CommandRuntime binds each id to its schema and handler; a
 * capability missing from either side fails at startup.
 */
final class CapabilityCatalog {
    static final class Spec {
        final String id;
        final String category;
        final String risk;
        final boolean sideEffect;
        String label;
        String description = "";
        String tool = "command_run";
        boolean direct;
        boolean hyper;
        boolean interactive;
        boolean requiresObservation;
        String hint = "";
        String aliases = "";
        final Map<String, Object> directDefaults = new LinkedHashMap<>();

        private Spec(String id, String category, String risk, boolean sideEffect) {
            this.id = id;
            this.category = category;
            this.risk = risk;
            this.sideEffect = sideEffect;
            this.label = id;
        }

        /** Short line for capability_list and the command_run index. */
        Spec label(String value) { label = value; return this; }
        /** Full description for capability_status and search. */
        Spec describe(String value) { description = value; return this; }
        /** Published as its own MCP tool named after the id (dots become underscores). */
        Spec direct() { direct = true; tool = id.replace('.', '_'); return this; }
        /** Published as a differently named top-level tool. */
        Spec tool(String name) { tool = name; return this; }
        /** Hyper Mode group: screen, notifications, ADB and other high-trust controls. */
        Spec hyper() { hyper = true; return this; }
        /** Needs the display on and the phone unlocked while it runs. */
        Spec interactive() { interactive = true; return this; }
        /** Selector actions must name the ui_inspect observation they were chosen from. */
        Spec requiresObservation() { requiresObservation = true; return this; }
        /** Argument default the direct tool applies when the Agent omits it. */
        Spec directDefault(String key, Object value) { directDefaults.put(key, value); return this; }
        /** Extra usage guidance appended to the direct tool description. */
        Spec hint(String value) { hint = value; return this; }
        /** Extra search words, including Chinese, for capability_search. */
        Spec aliases(String value) { aliases = value; return this; }

        String directDescription() {
            return label + "." + (hint.isEmpty() ? "" : " " + hint);
        }
    }

    private static final Map<String, Spec> SPECS = new LinkedHashMap<>();
    /** Direct tools in catalog order. */
    static final Set<String> DIRECT;

    static {
        add(cap("guide.get", "guide", "read_only", false)
                .label("Read guideId: picoadb.connect, app.operate, ui.find_and_fill, ui.recover")
                .describe("Read an adaptive phone-operation guide discovered by capability_search. Includes decision branches, pitfalls, verification and live capability states; does not execute phone actions."));
        add(cap("node.info", "node", "read_only", false)
                .label("Device and connection information")
                .describe("Return PickPico node and Android device information.")
                .tool("server_info"));
        add(cap("phone.status", "phone", "read_only", false)
                .label("Battery, network and storage")
                .describe("Return live battery, network, storage, and node state.")
                .direct());
        add(cap("picoadb.status", "system", "read_only", false)
                .label("ADB connection, pairing and systemControl; setup guide: guide.get(picoadb.connect)")
                .describe("Return PickPico Wireless Debugging engine, pairing, discovery, and connection state.")
                .direct());
        add(cap("picoadb.discover", "system", "system_access", true)
                .label("Scan for Wireless Debugging endpoints")
                .describe("Temporarily scan this Wi-Fi network for Android Wireless Debugging pairing and connect endpoints. Discovery stops automatically.")
                .direct()
                .hyper());
        add(cap("picoadb.set_enabled", "system", "security_action", true)
                .label("Toggle Developer options and Wi-Fi ADB without opening Settings; requires one-time picoadb.authorize_control")
                .describe("Directly enable Developer options and Wi-Fi ADB, or disable Developer options plus USB/Wi-Fi ADB. Works while ADB is off after one-time WRITE_SECURE_SETTINGS authorization; enabling requires an unlocked phone. Pairing is retained.")
                .direct()
                .hyper());
        add(cap("picoadb.authorize_control", "system", "security_action", true)
                .label("Grant direct Developer options control once through paired ADB; permission persists when ADB is off")
                .describe("One-time grant of WRITE_SECURE_SETTINGS to PickPico through existing paired ADB; ADB must be enabled for this setup only. Afterwards picoadb.set_enabled works without ADB.")
                .direct()
                .hyper());
        add(cap("picoadb.battery_diagnostics", "system", "system_diagnostics", true)
                .label("Collect full privileged battery diagnostics")
                .describe("Use the user-paired local ADB identity to collect full batterystats, power, device-idle, alarm, and job-scheduler dumps into workspace files.")
                .direct()
                .hyper());
        add(cap("picoadb.shell", "system", "arbitrary_process", true)
                .label("Run an ADB shell command with Android shell access")
                .describe("Run an Android shell command through the paired ADB transport with shell UID 2000 access. Automatically reconnects; complete output is saved in the workspace.")
                .direct()
                .hyper());
        add(cap("picoadb.exec", "system", "arbitrary_process", true)
                .label("ADB push/pull/install/shell; self-update: app.update_latest")
                .describe("Run an ADB command using the paired phone: shell, push, pull, install, logcat, package management, forwarding and other ADB operations. Local paths use the phone workspace; target serial is supplied automatically.")
                .direct()
                .hyper());
        add(cap("capability.list", "capability", "read_only", false)
                .label("All capability names and availability")
                .describe("List all implemented PickPico capabilities, including disabled/setup-required capabilities and their runtime state.")
                .tool("capability_list"));
        add(cap("capability.status", "capability", "read_only", false)
                .label("Exact input schema and availability")
                .describe("Return runtime availability, capability group, and setup requirements for one PickPico capability.")
                .tool("capability_status"));
        add(cap("policy.status", "policy", "read_only", false)
                .label("Local approval policy")
                .describe("Return the user-owned Hyper Mode and Agent approval policy. Policy changes are local UI actions, not remotely writable MCP commands.")
                .tool("policy_status"));
        add(cap("phone.ring", "phone", "physical_action", true)
                .label("Start or stop a find-phone ring")
                .describe("Play an audible find-my-phone alert or stop it early."));
        add(cap("phone.lock", "phone", "security_action", true)
                .label("Lock the screen")
                .describe("Immediately lock the phone when PickPico has been explicitly enabled as a device administrator.")
                .hyper());
        add(cap("phone.wake", "phone", "physical_action", true)
                .label("Wake display; does not unlock or navigate")
                .describe("Turn on the phone display only. This does not dismiss keyguard, navigate Home, keep the screen awake for background work, or keep PickPico running.")
                .direct());
        add(cap("phone.home", "phone", "ui_action", true)
                .label("Wake, request system unlock, then go Home")
                .describe("Bring the phone toward an interactive Home state. Wakes the display, asks Android to dismiss keyguard through OS-owned authentication when needed, then navigates Home. Secure authentication is never bypassed.")
                .direct()
                .hyper()
                .interactive()
                .hint("May await the owner's system authentication. Do not use when already in the desired app."));
        add(cap("phone.unlock", "phone", "security_action", true)
                .label("Fingerprint once per work session; activity renews unlock across updates")
                .describe("request opens Android fingerprint authentication once per work session. Commands and task activity renew a 15-minute idle window across updates; no PIN is stored. unlock uses the session; status/prepare read it; revoke ends it."));
        add(cap("phone.extend_unlock", "phone", "security_action", true)
                .label("Extend unlock timeout so the phone stays unlocked when screen turns off")
                .describe("Temporarily extend Android's lock-after-screen-off timeout (and prevent instant power-button lock) so the phone stays unlocked even when the display turns off, or release/inspect the lease. Requires WRITE_SECURE_SETTINGS and an unlocked phone when extending.")
                .hyper()
                .aliases("extend unlock keep unlocked lock timeout delay screen lock 延長解鎖 延遲鎖定 保持解鎖 免解鎖"));
        add(cap("camera.capture", "sensor", "sensor_read", true)
                .label("Take a camera photo, not a screenshot")
                .describe("Capture one JPEG frame from the Android camera and persist it in the PickPico workspace.")
                .direct()
                .aliases("camera photo picture photograph see physical world lens 相機 拍照 照片 攝影"));
        add(cap("phone.notify", "interaction", "physical_action", true)
                .label("Post a phone notification")
                .describe("Post a user-visible Android notification from the Agent."));
        add(cap("phone.speak", "interaction", "physical_action", true)
                .label("Speak text aloud")
                .describe("Speak text through Android TextToSpeech. PickPico inspects media volume first and can raise very low volume to an audible level while respecting silent/DND state.")
                .direct()
                .hint("May raise very low media volume while respecting silent/DND."));
        add(cap("audio.status", "audio", "read_only", false)
                .label("Read media, ring, alarm and notification volume")
                .describe("Inspect Android media, notification, ringtone, and alarm volume separately, plus ringer mode and Do Not Disturb state."));
        add(cap("audio.set", "audio", "physical_action", true)
                .label("Set one audio stream volume percentage")
                .describe("Set one Android audio stream by percentage without changing unrelated streams or Do Not Disturb state."));
        add(cap("microphone.record", "sensor", "sensor_read", true)
                .label("Record a short microphone clip")
                .describe("Record mono 16 kHz WAV audio from the Android microphone and persist it in the MCPocket workspace."));
        add(cap("human.help", "interaction", "human_interaction", true)
                .label("Ask the nearby human for one step")
                .describe("Ask the nearby human for help through PickPico and block until they respond or the renewable idle timeout expires. Human typing, image selection, or camera activity renews the idle timeout.")
                .direct()
                .directDefault("wait", false)
                .hint("Returns requestId immediately by default; use human_help_status to resume. Request only the blocked step.")
                .aliases("human help ask person handoff physical action assistance nearby owner 人類 求助 幫忙 協助 請人"));
        add(cap("human.help.status", "interaction", "read_only", false)
                .label("Read a human-help response by requestId")
                .describe("Return the current human-help request state and, when completed, the human response and optional image attachments.")
                .direct()
                .hint("Supports a bounded wait; after a response verify the task state before continuing."));
        add(cap("notification.list", "notification", "read_only", false)
                .label("List active notifications")
                .describe("List currently active Android notifications visible to MCPocket's Notification Listener.")
                .direct()
                .hyper()
                .aliases("notification notifications alert message inbox read"));
        add(cap("notification.get", "notification", "read_only", false)
                .label("Read one notification by key")
                .describe("Return one active Android notification by notification key.")
                .hyper()
                .aliases("notification notifications alert message inbox read"));
        add(cap("notification.dismiss", "notification", "notification_write", true)
                .label("Clear one notification, or batch-clear all with a saved digest")
                .describe("Dismiss one notification by key, or all=true with requestId to snapshot and batch-clear up to 200 notifications. Returns a compact digest and verified results. Reuse requestId after a lost response; own service notifications are excluded.")
                .hyper());
        add(cap("notification.actions", "notification", "read_only", false)
                .label("Read notification buttons and reply options")
                .describe("List action buttons and RemoteInput reply capabilities exposed by one active Android notification.")
                .hyper()
                .aliases("notification action button interact approve dismiss open"));
        add(cap("notification.invoke_action", "notification", "notification_write", true)
                .label("Invoke a discovered notification button")
                .describe("Invoke one action button exposed by an active Android notification.")
                .hyper()
                .aliases("notification action button interact approve dismiss open"));
        add(cap("notification.reply", "notification", "notification_write", true)
                .label("Send a reply via a notification")
                .describe("Reply through Android RemoteInput when an active notification exposes a compatible reply action.")
                .direct()
                .hyper()
                .hint("Use a real key from notification_list and the intended reply text.")
                .aliases("notification reply respond message remoteinput chat"));
        add(cap("ui.inspect", "ui", "read_only", false)
                .label("Read the current UI and observationId")
                .describe("Inspect the current Android accessibility UI tree and return semantic nodes with paths, text, IDs, bounds, and actions.")
                .direct()
                .hyper()
                .interactive()
                .directDefault("compact", true)
                .hint("Compact; query/offset filter or page nodes. Missing nodes: screen_capture for visual targeting.")
                .aliases("accessibility semantic ui tree inspect understand app screen controls text 介面 結構 元件 讀畫面"));
        add(cap("ui.perform", "ui", "ui_action", true)
                .label("Find/wait/scroll/act/verify on phone in one call; packageName + stable selector")
                .describe("On phone: wait for a unique target in packageName, optionally scroll to find it, act once, and return fresh UI evidence. expect verifies a postcondition; no observationId needed.")
                .direct()
                .hyper()
                .interactive()
                .aliases("wait find click tap type scroll verify dynamic on device 等待 尋找 按鈕 操作 動態 捲動 確認"));
        add(cap("ui.action", "ui", "ui_action", true)
                .label("Click/long-press a UI target or screenshot point; back/home/recents")
                .describe("Act on a unique UI selector, click/long_click a screenshot pixel point, or perform global back/home/recents. Point actions require a fresh screen.capture observationId.")
                .direct()
                .hyper()
                .interactive()
                .hint("Use selector from ui_inspect, or point from screen_capture for click/long_click; both need that observationId. back/home/recents need no observationId.")
                .aliases("click tap press back home recents control interact app ui 點 點擊 按 操作 返回 首頁"));
        add(cap("ui.type", "ui", "ui_action", true)
                .label("Type via a UI selector or the focused input connection")
                .describe("Set/append text using a selector. Without a node, use focused=true with textMode insert/replace and a fresh screen.capture observationId after visually focusing the editor; requires Android 13+ input connection.")
                .direct()
                .hyper()
                .interactive()
                .requiresObservation()
                .hint("Selector: append=false replaces text. Visual: focus the field, capture again, then focused=true and textMode=insert/replace (Android 13+).")
                .aliases("type text enter input edit field keyboard form ui 輸入 打字 文字 表單"));
        add(cap("ui.scroll", "ui", "ui_action", true)
                .label("Scroll a UI container or swipe between screenshot points")
                .describe("Scroll a unique accessibility container, or swipe from start to end screenshot pixels using swipe and a fresh screen.capture observationId. Swipe direction is finger travel, not content travel.")
                .direct()
                .hyper()
                .interactive()
                .requiresObservation()
                .hint("Use selector+direction, or swipe from screen_capture; swipe is finger travel in original pixels.")
                .aliases("scroll swipe move page feed list up down left right ui 捲動 滾動 下滑 上滑 左滑 右滑"));
        add(cap("screen.capture", "ui", "read_only", false)
                .label("Take a screen image")
                .describe("Capture the current Android screen on demand through Hyper Mode Accessibility when available, with an active user-authorized MediaProjection session as fallback, and persist it in the PickPico workspace.")
                .direct()
                .hyper()
                .interactive()
                .hint("Returns original width/height and one-action observationId (60s) when visualActionsAvailable=true; use original pixels for point/swipe, focusedInput for typing.")
                .aliases("screenshot display screen pixels see look observe visual app canvas image 截圖 螢幕 畫面 看 看看 視覺"));
        add(cap("app.list", "app", "read_only", false)
                .label("Find installed apps and package names")
                .describe("List launchable Android apps with labels and package names.")
                .direct()
                .aliases("application apps installed launch open start package"));
        add(cap("app.launch", "app", "physical_action", true)
                .label("Open an installed app by package name")
                .describe("Launch an installed Android app by package name.")
                .direct()
                .interactive()
                .aliases("application apps installed launch open start package"));
        add(cap("url.open", "app", "physical_action", true)
                .label("Open a URL or supported app link")
                .describe("Open a web URL, Android deep link, geo URI, navigation URI, telephone URI, or another registered safe URI scheme.")
                .direct()
                .interactive());
        add(cap("location.get", "location", "read_only", false)
                .label("Read current location and accuracy")
                .describe("Get the phone's current location with timestamp and accuracy. Returns setup guidance when location permission is unavailable.")
                .direct()
                .aliases("gps location position where map coordinates latitude longitude 定位 位置 在哪裡 地圖 經緯度"));
        add(cap("clipboard.get", "clipboard", "read_only", false)
                .label("Read clipboard text")
                .describe("Read plain text from the Android clipboard when Android permits PickPico clipboard access.")
                .aliases("clipboard copy paste text"));
        add(cap("clipboard.set", "clipboard", "clipboard_write", true)
                .label("Replace clipboard text")
                .describe("Put plain text onto the Android clipboard.")
                .aliases("clipboard copy paste text"));
        add(cap("contacts.search", "contacts", "read_only", false)
                .label("Find contacts by name")
                .describe("Search the owner's Android contacts by display name and return stable contact IDs.")
                .aliases("contacts search find lookup address book person people name contact 通訊錄 聯絡人 搜尋 尋找 姓名"));
        add(cap("contacts.get", "contacts", "read_only", false)
                .label("Read contact details by discovered id")
                .describe("Read one Android contact including phone numbers and email addresses.")
                .aliases("contact details phone email address person contact info 聯絡人 詳細 電話 email 地址"));
        add(cap("calendar.list", "calendar", "read_only", false)
                .label("Read calendar events in a time range")
                .describe("List Android calendar events in a time range and return available calendar IDs for future writes.")
                .aliases("calendar event events schedule agenda appointment meeting read 日曆 行事曆 行程 會議 約會"));
        add(cap("calendar.get", "calendar", "read_only", false)
                .label("Read an event by eventId")
                .describe("Read one Android calendar event by event ID.")
                .aliases("calendar event events schedule agenda appointment meeting read 日曆 行事曆 行程 會議 約會"));
        add(cap("calendar.create", "calendar", "calendar_write", true)
                .label("Create a calendar event")
                .describe("Create an Android calendar event. The owner approval policy applies before the write.")
                .aliases("calendar event schedule appointment meeting create update edit delete add 日曆 行事曆 行程 新增 修改 刪除"));
        add(cap("calendar.update", "calendar", "calendar_write", true)
                .label("Edit an event by eventId")
                .describe("Update fields on one Android calendar event. The owner approval policy applies before the write.")
                .aliases("calendar event schedule appointment meeting create update edit delete add 日曆 行事曆 行程 新增 修改 刪除"));
        add(cap("calendar.delete", "calendar", "calendar_write", true)
                .label("Delete an event by eventId")
                .describe("Delete one Android calendar event. The owner approval policy applies before the write.")
                .aliases("calendar event schedule appointment meeting create update edit delete add 日曆 行事曆 行程 新增 修改 刪除"));
        add(cap("file.pick", "files", "human_interaction", false)
                .label("Ask the human to select files")
                .describe("Ask the owner to choose one or more files with Android's system document picker, then import the selections into the PickPico workspace.")
                .aliases("file picker choose select upload document pdf zip browse 檔案 選擇 上傳 文件"));
        add(cap("media.pick", "media", "human_interaction", false)
                .label("Ask the human to select photos or videos")
                .describe("Ask the owner to choose photos or videos with Android's system media picker, then import the selections into the PickPico workspace.")
                .aliases("photo video media picker gallery choose select image 相簿 圖片 照片 影片 選擇"));
        add(cap("share.send", "share", "external_communication", true)
                .label("Open share sheet; human selects destination")
                .describe("Open Android's share sheet for Agent-prepared text, a URL, or a PickPico workspace file. The human chooses the destination app/recipient.")
                .aliases("share send handoff android app text url file line gmail messenger 分享 傳送 傳給"));
        add(cap("workspace.info", "workspace", "read_only", false)
                .label("Phone workspace and installed runtimes")
                .describe("Return the PickPico workspace root, storage state, and available command-line runtimes."));
        add(cap("workspace.list", "workspace", "read_only", false)
                .label("List phone workspace files")
                .describe("List files and directories under PickPico's private workspace root.")
                .aliases("file files filesystem workspace storage read write"));
        add(cap("workspace.read", "workspace", "read_only", false)
                .label("Read a chunk of a workspace text file")
                .describe("Read one UTF-8 text file from PickPico's private workspace root.")
                .aliases("file files filesystem workspace storage read write"));
        add(cap("workspace.write", "workspace", "filesystem_write", true)
                .label("Write or append workspace text")
                .describe("Write one UTF-8 text file below PickPico's private workspace root, creating parent directories by default.")
                .aliases("file files filesystem workspace storage read write"));
        add(cap("dev", "runtime", "arbitrary_process", true)
                .label("Develop projects: install packages, run jobs, logs, snapshots and public tunnels")
                .describe("Development workbench: projects, files, npm registry installation, isolated JavaScript jobs with logs, source snapshots and time-limited public tunnels. Call action=info first. Lifecycle scripts/native builds are unsupported. Stop project jobs before file edits/install/restore. Jobs return jobId; poll job.status and read job.logs. Tunnel allocation is not external verification.")
                .tool("dev"));
        add(cap("node.start", "runtime", "process_start", true)
                .label("Start a workspace Node.js program")
                .describe("Start one Node.js workspace entry point in PickPico's isolated :node runtime process."));
        add(cap("node.status", "runtime", "read_only", false)
                .label("Read Node.js program state")
                .describe("Return the current PickPico Node.js runtime process state."));
        add(cap("node.stop", "runtime", "process_control", true)
                .label("Stop the Node.js program")
                .describe("Stop the isolated PickPico Node.js runtime process."));
        add(cap("app.update", "app", "software_update", true)
                .label("Install a newer PickPico APK from URL with matching package and signing certificate")
                .describe("Download, verify, and hand a newer PickPico APK to Android's package installer.")
                .aliases("pickpico self update upgrade apk install version 更新 升級 自我更新 安裝"));
        add(cap("app.update_check", "app", "read_only", false)
                .label("Check for a PickPico update")
                .describe("Check PickPico's configured update channel and report whether a newer signed APK is available.")
                .aliases("pickpico self update upgrade new version available 更新 升級 新版 檢查"));
        add(cap("app.update_latest", "app", "software_update", true)
                .label("Install latest PickPico update")
                .describe("Resolve the latest PickPico release from the configured update channel and start the verified self-update flow.")
                .aliases("pickpico self update upgrade latest version 更新 升級 自我更新 最新版"));
        add(cap("app.update_status", "app", "read_only", false)
                .label("Read PickPico installation progress")
                .describe("Return PickPico self-update progress, setup requirements, and installer status.")
                .aliases("pickpico self update upgrade progress 更新 升級 進度"));
        add(cap("process.run", "process", "restricted_process", true)
                .label("Run a predefined diagnostic")
                .describe("Run one predefined diagnostic process. Arbitrary shell strings and arguments are rejected.")
                .aliases("shell process command terminal execute linux script runtime"));
        add(cap("process.exec", "process", "arbitrary_process", true)
                .label("Run a phone shell command")
                .describe("Execute a Linux shell command inside MCPocket's Android app sandbox.")
                .aliases("shell process command terminal execute linux script runtime"));
        add(cap("process.output", "process", "read_only", false)
                .label("Read process output using offsets")
                .describe("Read captured stdout/stderr and status for a background process session.")
                .aliases("shell process command terminal execute linux script runtime"));
        add(cap("process.stop", "process", "process_control", true)
                .label("Stop a process session")
                .describe("Stop a background process session started by process.exec with background=true.")
                .aliases("shell process command terminal execute linux script runtime"));
        Set<String> direct = new LinkedHashSet<>();
        for (Spec spec : SPECS.values()) if (spec.direct) direct.add(spec.id);
        DIRECT = Collections.unmodifiableSet(direct);
    }

    private CapabilityCatalog() {
    }

    private static Spec cap(String id, String category, String risk, boolean sideEffect) {
        return new Spec(id, category, risk, sideEffect);
    }

    private static void add(Spec spec) {
        if (SPECS.put(spec.id, spec) != null) throw new IllegalStateException("Duplicate capability: " + spec.id);
    }

    /** The spec for id, or null when no capability has that id. */
    static Spec find(String id) {
        return id == null ? null : SPECS.get(id);
    }

    static Set<String> ids() {
        return Collections.unmodifiableSet(SPECS.keySet());
    }
}
