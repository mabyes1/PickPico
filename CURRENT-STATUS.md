# PickPico 目前狀態

規則在 AGENTS.md，架構在 docs/。這份只記現況和坑，過時就改。

## 現況（2026-12-08）

- 分支 `feat/picoadb-screen-lifecycle`：有 2 個 commit 還沒 push（`85add73` 0.17.48、`3916ed8` 結構測試），比 `main` 多 55 個 commit，尚未合併。
- 0.17.48（code 174）已發布到 Relay 的 stable 更新通道，測試手機上跑的也是這版。
- 還沒做：
  1. Agent 任務只存在記憶體裡（`AgentTaskRuntime`）。PickPico 更新或重啟後，`task_status` 會回 `Unknown taskId`。要改成持久化。
  2. 拆大檔：`McpNodeService` 的螢幕／解鎖 lease 和手機動作、`CommandRuntime` 的 schema／validator、`DashboardActivity`（要上手機看畫面）。
  3. Relay keepalive，見下面「Relay 斷線」。使用者說不急。

## 注意事項

- 改完直接裝到手機（覆蓋安裝，不要清資料），再 push 目前分支，不用先問。開 PR、合併到 main、force push 要先問。
- 驗收不能只看單元測試。要實際拿 PickPico 當 Agent 做事，卡手就修，目標是用起來「像多一支手機」。
- Remote MCP 一律走 Relay v4 + OAuth，不要改回區網 `:8765` 的 bearer。Codex 已經在 `~/.codex/config.toml` 註冊了 `pickpico`。
- 手機上的驗收優先用 MCP 工具（`picoadb_status`、`picoadb_shell`），少用電腦端的 adb。動 ADB 開關前，先用 `task_status` 看有沒有其他 Agent 正在用。
- Firebase Android API key 在公開 repo 裡（`app/src/main/assets/firebase-options.json`），已在 GCP Credentials 限制成只能用 Firebase Installations 和 FCM Registration。要加 Remote Config、Auth、App Check、Firestore 這類功能，得先把對應的 API 加進 key 的允許清單，不然會回 403。FCM 發送用的 service account 放在 Cloudflare secret `FCM_SERVICE_ACCOUNT`，不在 repo 裡。
- repo 是公開的：node URL、區網 IP、裝置識別不要寫進要 commit 的檔案。
- `phone.lock`（`lockNow`）之後，Smart Lock 會失效到持有人下次用 PIN 或指紋解鎖。

## 怎麼裝／查

- 最省事的安裝方式：手機一睡著，無線偵錯就會斷，所以不要走 ADB。在電腦上開 `python -m http.server 8799 --bind <電腦區網 IP>` 放 APK，再呼叫 `command_run app.update {url, sha256, allowSameVersion:true}`。PicoADB 沒連上時，會自動改用 Android installer session，不用點畫面。手機鎖著的時候，安裝會等到持有人解鎖才完成。用 `server_info.processStartedAt` 確認跑的是新版。
- PicoADB 配對掉了（`picoadb_not_connected`）：Android 超過 7 天沒連線就會撤銷 adb 授權（手機已開「停用 adb 授權逾時」）。debug build 重新配對的步驟：
  1. 電腦先 `adb pair`，配對碼在手機的「使用配對碼配對裝置」。
  2. 以 App 身分執行 PickPico 自己的引擎：`adb shell "run-as com.mcpocket.poc sh -c 'cd <home> && HOME=<home> ANDROID_SDK_HOME=<home> TMPDIR=/data/user/0/com.mcpocket.poc/cache ADB_MDNS_AUTO_CONNECT=0 <enginePath> pair 127.0.0.1:<pairPort> <code>'"`，`<home>` 是 `/data/user/0/com.mcpocket.poc/files/picoadb`，`enginePath` 從 `picoadb_status` 取得。
  3. `picoadb_shell id` 回 uid 2000 就是成功。
- 無線偵錯顯示「IP 位址和通訊埠：無法使用 (不允許)」：從設定或 `picoadb_set_enabled` 切換都不會再跳出詢問，只能請使用者手動切開關，再允許這個網路。
- Relay 斷線：先看 `server_info.relay.heartbeatGaps`。gap 很大，代表手機 CPU 睡著了；gap 正常卻出現 `EOFException`，代表 Cloudflare edge 把閒置的 WebSocket 斷掉（門檻不固定）。可以讓 DO alarm 每 50 秒左右送一次 keepalive，還沒做。FCM 喚醒和亮屏時的 wake probe 已經上線。
- 解鎖提示沒跳出來：看 diagnostics 裡的 `fullScreenIntentAllowed`。之前是 app-op 擋住，用 `appops set com.mcpocket.poc USE_FULL_SCREEN_INTENT allow` 修好過；12/08 查又變成 `false`。
