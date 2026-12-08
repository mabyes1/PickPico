# MCPocket／PickPico 專案規則

工作區的 `D:\coding-tools-mcp\AGENTS.md` 照樣適用。小修補可以，但要放對地方，不要往大檔案或散落的清單裡疊。

現況、待辦和踩過的坑在 `CURRENT-STATUS.md`，開工前先看，狀態變了就更新。

## 結構

- 能力的中繼資料只放 `CapabilityCatalog`；`CommandRuntime` 只寫 `register(id, schema, handler)`，實作放 `McpToolActions` 或獨立類別。
- `McpNodeService` 只管服務生命週期、relay 和通知；新子系統開自己的類別（如 `WorkspaceProcesses`），服務只轉呼叫。
- 搬移程式碼要行為不變：測試和 snapshot 全過，再上手機實測碰到的路徑。
- `CapabilityCatalogSnapshotTest` 失敗而改變是有意的：確認 `app/build/capability-snapshot.json` 只差你要的部分，複製到 `app/src/test/resources/`，commit 說明差在哪。不是有意的差異就是 bug。

## 建置、測試、安裝

- 測試 `gradlew.bat testDebugUnitTest`；正式 APK 用 `scripts\build-debug.ps1`（會先跑測試）。
- 安裝：`adb mdns services` 找無線偵錯 port（會變），`adb connect` 後 `adb install -r`。
- `libadb.so`、nodejs-mobile 在 `app/build.gradle` 鎖 SHA-256；升版時更新 hash，不要拿掉檢查。
