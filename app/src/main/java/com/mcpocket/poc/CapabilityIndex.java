package com.mcpocket.poc;

import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Set;

/** Tool names and labels from CapabilityCatalog, plus deterministic intent routing for search. */
final class CapabilityIndex {
    /** Capabilities published as their own MCP tools; see CapabilityCatalog. */
    static final Set<String> DIRECT = CapabilityCatalog.DIRECT;

    static String tool(String id) {
        CapabilityCatalog.Spec spec = CapabilityCatalog.find(id);
        return spec == null ? "command_run" : spec.tool;
    }

    static String label(String id) {
        CapabilityCatalog.Spec spec = CapabilityCatalog.find(id);
        return spec == null ? id : spec.label;
    }

    /** Prefer explicit task intent; no substring matching for English words. */
    static Set<String> preferred(String query) {
        String q = query.toLowerCase(java.util.Locale.ROOT);
        boolean read = has(q, "read view list show inspect 查看 查詢 读取 讀取 看看");
        boolean remove = has(q, "delete remove dismiss clear 刪除 删除 清除 清掉 清理");
        boolean create = has(q, "create add new 新增 建立 添加");
        boolean edit = has(q, "update edit write set change replace lower decrease raise increase 調整 调整 調低 调低 調高 修改 設定 设置 寫入 写入 貼上");
        boolean open = has(q, "open launch 開啟 打開 打开 開");
        if (has(q, "battery 電量 电量 剩多少電 剩多少电")) {
            if (has(q, "diagnostic diagnostics batterystats wakelock doze 耗電 診斷 诊断 待機 待机 喚醒 唤醒")) {
                return ids("picoadb.battery_diagnostics", "phone.status");
            }
            return ids("phone.status");
        }
        if (has(q, "developer development 開發者 開發人員 wireless debugging adb picoadb 無線偵錯 无线调试") ) {
            if (has(q, "authorize grant 授權 授权")) return ids("picoadb.authorize_control", "picoadb.status");
            if (has(q, "toggle enable disable control 開關 開啟 關閉")) return ids("picoadb.set_enabled", "picoadb.status");
            if (has(q, "push pull install apk 傳檔 传文件 安裝 安装")) return ids("picoadb.exec");
            if (has(q, "shell command exec 指令 命令")) return ids("picoadb.shell", "picoadb.exec");
            if (has(q, "scan discover pairing connect 掃描 搜尋 搜索 配對 配对 連線 连接")) {
                return ids("picoadb.discover", "picoadb.status");
            }
            return ids("picoadb.status");
        }
        if (has(q, "extend unlock 延長解鎖 延遲鎖定 保持解鎖")) return ids("phone.extend_unlock");
        if (has(q, "volume audio 音量 音效")) return ids(edit ? "audio.set" : "audio.status");
        if (has(q, "calendar agenda schedule event events 行事曆 日曆 日历 行程")) {
            if (remove) return ids("calendar.delete");
            if (create) return ids("calendar.create");
            if (edit && !read) return ids("calendar.update");
            return ids("calendar.list", "calendar.get");
        }
        if (has(q, "notification notifications 通知")) {
            if (has(q, "reply respond 回覆 回复")) return ids("notification.reply");
            if (remove) return ids("notification.dismiss");
            if (has(q, "button buttons action actions 按鈕 按钮")) return ids("notification.actions", "notification.invoke_action");
            return ids("notification.list", "notification.get");
        }
        if (has(q, "clipboard 剪貼簿 剪贴板")) return ids(edit ? "clipboard.set" : "clipboard.get");
        if (has(q, "contact contacts 聯絡人 联系人 通訊錄 通讯录"))
            return ids(has(q, "details 詳細 详细") ? "contacts.get" : "contacts.search");
        if (open && has(q, "camera app apps application 相機 相机 應用 应用")) return ids("app.list", "app.launch");
        if (has(q, "screenshot 截圖 截图 螢幕截圖 屏幕截图")) return ids("screen.capture");
        if (has(q, "camera photo photograph 拍照 相機 相机")) return ids("camera.capture");
        if (has(q, "location gps 定位 位置 在哪裡 在哪里")) return ids("location.get");
        if (has(q, "speak aloud tts 朗讀 朗读 唸出 念出")) return ids("phone.speak");
        return java.util.Collections.emptySet();
    }
    private static Set<String> ids(String... ids) { return new LinkedHashSet<>(Arrays.asList(ids)); }
    private static boolean has(String q, String words) {
        for (String word : words.split(" ")) {
            if (word.matches("[a-z]+")) {
                if ((" " + q.replaceAll("[^a-z]+", " ") + " ").contains(" " + word + " ")) return true;
            } else if (q.contains(word)) return true;
        }
        return false;
    }
}
