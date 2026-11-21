# MCPocket／PickPico 專案規則

工作區的 `D:\coding-tools-mcp\AGENTS.md` 照樣適用。這份只寫這個專案的結構規則：小修補可以，但要放在對的地方，不要往大檔案或散落的清單裡疊。

## 新增或修改能力

- 能力的中繼資料只寫在 `CapabilityCatalog`：標籤、描述、分類、風險、工具名、Hyper、畫面等級、提示、預設值、搜尋別名。
- `CommandRuntime` 只寫 `register(id, schema, handler)`；實作放在 `McpToolActions` 的對應方法或獨立的類別。
- 不要在其他檔案用 id 寫 `switch`、`if ("x.y".equals(id))` 或 id 清單。需要新的每個能力屬性，就在 `CapabilityCatalog.Spec` 加欄位。
- 目錄和 binding 對不上，啟動時會直接報錯；這是故意的。

## Agent 看得到的變化

- `CapabilityCatalogSnapshotTest` 會釘住工具列表、描述、schema、群組、畫面等級和搜尋結果。
- 有意改變時，確認 `app/build/capability-snapshot.json` 的差異只有你要的部分，再複製到 `app/src/test/resources/`，並在 commit 說明差在哪。
- 不是有意的差異就是 bug。

## 大類別

- `McpNodeService` 只負責服務生命週期、relay 和通知。新的子系統開自己的類別（例如 `WorkspaceProcesses`），服務只轉呼叫。
- 碰到超過約 1500 行的檔案時，新邏輯放進新的類別，不要再往裡加。
- 搬移程式碼時，行為不變：測試和 snapshot 全過，再裝上手機實測碰到的路徑。

## 建置、測試、安裝

- 測試：`gradlew.bat testDebugUnitTest`；正式 APK：`scripts\build-debug.ps1`（會先跑測試）。
- 安裝：`adb mdns services` 找手機的無線偵錯 port（會變），`adb connect` 後 `adb install -r`。
- 建置期的第三方 binary（`libadb.so`、nodejs-mobile）有 SHA-256 鎖定；升版時更新 hash，不要拿掉檢查。
