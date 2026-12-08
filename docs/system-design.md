# PickPico 系統設計（SD）

對應目前工作樹中的 Android 0.17.47 與 Relay 原始碼。[需求規格](requirements.md) · [系統分析（SA）](system-analysis.md)

## 系統架構

```mermaid
flowchart TB
    Agent["AI Agent／MCP Client"]
    Owner["手機持有人"]
    Pad["選配 ESP32 BLE 按鈕"]
    Firebase["選配 Firebase Cloud Messaging"]

    subgraph Cloud["自架 Cloudflare Relay"]
        Worker["Worker<br/>MCP 路由／OAuth／更新入口"]
        DO["NodeRelay Durable Object<br/>每支手機的連線／授權／請求狀態"]
        OAuthKV[("OAUTH_KV")]
        UpdateKV[("UPDATE_KV<br/>更新清單／APK 分塊")]
        Worker <-->|"依 Node ID 路由"| DO
        Worker <--> OAuthKV
        Worker --> UpdateKV
    end

    subgraph Phone["PickPico Android 裝置"]
        RelayClient["RelayClient"]
        PushService["RelayMessagingService"]
        Node["McpNodeService<br/>前景服務"]
        HTTP["McpHttpServer :8765<br/>Local Bearer"]
        Protocol["McpProtocol<br/>McpToolRegistry"]
        Runtime["CommandRuntime<br/>能力狀態／解鎖／核准"]
        Tasks["AgentTaskRuntime<br/>進度／Pico 狀態"]
        Help["HumanHelpStore<br/>通知／回覆／附件"]
        UI["McpAccessibilityService<br/>UI 觀察與操作"]
        Media["Android 能力<br/>MediaProjection／相機／通知／資料"]
        Dev["開發與維護<br/>Node.js／工作區／PicoADB／App 更新"]
        Panel["App／Pico 浮球／人工回覆畫面"]

        PushService --> Node
        Node --> RelayClient
        Node --> HTTP
        RelayClient -->|"127.0.0.1 的 /mcp"| HTTP
        HTTP --> Protocol
        Protocol --> Runtime
        Protocol --> Tasks
        Runtime --> Help
        Runtime --> UI
        Runtime --> Media
        Runtime --> Dev
        Tasks --> Panel
        Help <--> Panel
    end

    Agent <-->|"Local HTTP／Bearer"| HTTP
    Agent <-->|"Remote HTTPS／OAuth"| Worker
    RelayClient <-->|"手機主動建立 WSS／Relay secret"| DO
    DO -->|"喚醒訊號"| Firebase
    Firebase --> PushService
    Owner <--> Panel
    Pad -->|"BLE 事件"| Node
    Dev -->|"取得更新清單與 APK"| Worker
```

- Local 和 Remote 共用手機的 `/mcp`、工具登錄與能力執行器。Remote 的 OAuth 在 Relay 處理，手機上的 RelayClient 使用手機的 Local Bearer 走 loopback。
- Relay 的 HTTP 回應與 WebSocket 封包都會經過自架服務。圖中的 HTTPS／WSS 是使用 HTTPS Relay 網址時的傳輸方式。
- FCM 只傳送喚醒訊號。手機重新連線後，實際工具內容經 WebSocket 送達。
- `McpToolRegistry` 直接處理部分管理入口，例如 task。裝置能力，包括 `ui_perform`，走 `CommandRuntime`。

程式入口見 [Android 服務](../app/src/main/java/com/mcpocket/poc/McpNodeService.java)、[MCP 協定](../app/src/main/java/com/mcpocket/poc/McpProtocol.java)、[RelayClient](../app/src/main/java/com/mcpocket/poc/RelayClient.java) 與 [Relay Worker](../relay/src/index.js)。

## MCP 入口與工具分派

| 層 | 入口與責任 |
| --- | --- |
| Android HTTP | `POST /mcp`，port 8765，檢查 Local Bearer。另接受 CORS OPTIONS |
| Relay | `POST /v1…v4/nodes/<node-id>/mcp`，先驗 OAuth 與該節點的授權。v3／v4 指定 `thin-v1`，v1／v2 使用完整工具清單 |
| JSON-RPC | `McpProtocol` 支援傳統 `initialize` 和程式中實作的 `server/discover`。兩者共用 `tools/list`、`tools/call` |
| 工具登錄 | `McpToolRegistry` 過濾入口、驗參數、處理 task 等管理工具，直接能力及 `command_run` 轉往 `CommandRuntime` |
| 能力執行 | `CommandRuntime` 查能力可用性、解鎖和核准，再呼叫手機端 handler |

```mermaid
flowchart TD
    A["POST /mcp 通過 Local Bearer"] --> B["解析 JSON-RPC"]
    B --> C{"方法"}
    C -->|探索或列工具| D["依 profile 回傳工具資訊"]
    C -->|tools/call| E["驗證入口、schema 與 agent 欄位"]
    E --> F{"工具種類"}
    E -->|參數、入口或身分欄位不符| O
    F -->|管理或探索| G["工具登錄層處理或查詢狀態"]
    F -->|裝置能力| H["檢查參數及目前能力是否可用"]
    H -->|不可用| I["CAPABILITY_UNAVAILABLE"]
    H -->|可用| J{"需解鎖？"}
    J -->|需要| K["等候手機解鎖"]
    K -->|仍不符合| L["回報解鎖受阻"]
    K -->|已解鎖| M{"需核准？"}
    J -->|免解鎖| M
    M -->|需要| N["以 HUMAN HELP 等候持有人"]
    N -->|未獲准| O["回報失敗"]
    N -->|獲准| P["再確認 Relay 請求仍有效"]
    M -->|免核准| P
    P -->|過期或舊連線| O
    P -->|有效或本地呼叫| Q["執行 handler"]
    Q --> R["包裝工具結果並結束畫面／狀態更新"]
```

能力檢查在解鎖和核准之前。判定需要核准時，手機建立只接受允許／拒絕的 HUMAN HELP；回覆允許且請求仍有效才執行原操作。Auto 會詢問標為 `security_action`、`software_update`、`arbitrary_process`、`filesystem_write` 或 `notification_write` 的適用命令。`phone.unlock` 使用自己的 Android 驗證流程。

程式對照：[McpHttpServer](../app/src/main/java/com/mcpocket/poc/McpHttpServer.java)、[McpProtocol](../app/src/main/java/com/mcpocket/poc/McpProtocol.java)、[McpToolRegistry](../app/src/main/java/com/mcpocket/poc/McpToolRegistry.java)、[CommandRuntime](../app/src/main/java/com/mcpocket/poc/CommandRuntime.java)、[ScreenPolicy](../app/src/main/java/com/mcpocket/poc/ScreenPolicy.java)。

## 遠端授權與請求轉送

```mermaid
sequenceDiagram
    participant C as MCP Client
    participant R as Relay OAuth
    participant D as NodeRelay
    participant P as 手機 HUMAN HELP
    actor U as 手機持有人
    C->>R: 開始 OAuth，帶 PKCE 與指定 resource
    R-->>C: 顯示連線目的地及確認畫面
    C->>R: 使用者在瀏覽器按繼續
    R->>D: 建立限縮的手機確認
    D->>P: 傳送 HUMAN HELP
    P-->>U: 顯示相同六位碼及允許／拒絕
    U->>P: 回覆
    D->>P: 依請求 ID 查回覆
    P-->>D: 回覆結果
    alt 允許
        R-->>C: 導回 callback，提供 authorization code
        C->>R: 用 code 與 verifier 換憑證
        R-->>C: Access token 與 refresh token
    else 拒絕或逾期
        R-->>C: 授權未完成
    end
```

讀取授權說明頁只提供引導。Worker 檢查 OAuth token 與正確的 MCP resource，Durable Object 另查該手機的 grant。OAuth 憑證保存在客戶端。Access token 有效一小時，refresh token 續期時輪換，成功續期後有效期再延長 180 天。持有人撤銷指定授權後會擋下新請求與續期。

```mermaid
sequenceDiagram
    participant C as MCP Client
    participant W as Relay Worker
    participant D as NodeRelay
    participant F as FCM
    participant R as Android RelayClient
    participant M as Android HTTP MCP
    C->>W: POST 遠端 MCP URL，帶 OAuth bearer
    W->>D: 依 Node ID 轉交已驗證請求
    opt 連線不就緒且符合喚醒條件
        D->>F: 發送喚醒訊號
        F-->>R: Android 接收訊號並探測或重連
        R-->>D: WebSocket heartbeat
    end
    alt 有可用連線
        D->>R: request，附 transport requestId
        R-->>D: request_ack
        R->>M: POST loopback，加本機 Bearer
        M-->>R: JSON-RPC 回應
        R-->>D: response，附相同 requestId
        D-->>W: 回傳狀態及內容
    else 送出前沒有可用連線
        D-->>W: node_offline，executionState=not_started
    end
    W-->>C: HTTP／MCP 結果
```

- `request_ack` 只表示手機已收到封包，發生在排入 loopback 工作之前。
- Relay 在符合條件時可嘗試推播喚醒。`tools/call` 或 `initialize` 才進入這個喚醒分支，且須具備可用的 FCM 設定。傳輸期限見 [連線與逾時](#連線與逾時)。
- 送出後等待 ACK 或回應逾時、連線被替換或 loopback 失敗，Relay 可能回 `executionState=unknown`。程式只對明列的查詢類呼叫等待重連並重試一次。具副作用的命令由 Agent 先確認手機實際狀態。
- Relay transport requestId 供關聯傳輸錯誤。Android `command_status` 接受 `executionId`，省略時列出近期命令摘要。人工回覆用 HUMAN HELP requestId，任務進度用 taskId。

程式對照：[Relay Worker／NodeRelay](../relay/src/index.js)、[RelayClient](../app/src/main/java/com/mcpocket/poc/RelayClient.java)、[RelayRequestScope](../app/src/main/java/com/mcpocket/poc/RelayRequestScope.java)、[Relay 錯誤包裝](../relay/src/offline-result.js)。

## HUMAN HELP 與任務生命週期

```mermaid
stateDiagram-v2
    [*] --> waiting_human: 建立並儲存請求
    waiting_human --> waiting_human: 解鎖後重新呈現或依人員活動續時
    waiting_human --> completed: 持有人送出有效回覆
    waiting_human --> timed_out: 初始化後的投遞或人工閒置期限到期
    completed --> [*]
    timed_out --> [*]
```

手機在工作區保存請求與附件。鎖定待投遞時，`waiting_unlock` 是投遞狀態，請求本身仍為 `waiting_human`。直接工具 `human_help` 預設先回 ID，`human_help_status` 可立即查或短暫等待（最多 25 秒）。要求同步等候的 help 或內部 approval 會在手機端等待回覆。選擇拒絕也是一個已完成的人工回覆，核准層再判定原操作未獲准。

```mermaid
stateDiagram-v2
    state "非終態" as Active {
        [*] --> created
        created --> running: task_update
        running --> blocked: task_update
        running --> waiting_human: task_update
        blocked --> running: task_update
        waiting_human --> running: task_update
    }
    [*] --> Active: task_create
    Active --> completed: task_update
    Active --> failed: task_update
    Active --> cancelled: task_update
    Active --> expired: 閒置 10 分鐘
```

內部箭頭呈現典型任務流程。非終態可透過 `task_update` 指定合法狀態，終態禁止改成另一個狀態。任務是手機程序中的進度記錄和 UI 呈現依據。它不排程工具，結束任務也不替其他入口取消執行中的請求。

程式對照：[HumanHelpStore](../app/src/main/java/com/mcpocket/poc/HumanHelpStore.java)、[HumanHelpDelivery](../app/src/main/java/com/mcpocket/poc/HumanHelpDelivery.java)、[AgentTaskRuntime](../app/src/main/java/com/mcpocket/poc/AgentTaskRuntime.java)。

## UI 操作與結果確認

```mermaid
flowchart TD
    A["ui_perform 或 command_run 的 ui.perform"] --> B["驗參數並通過手機能力、解鎖與核准檢查"]
    B --> C["讀當前可存取的 UI，檢查亮屏、鎖定與前景 App"]
    C --> D{"目標可操作？"}
    D -->|前景不符、歧義或狀態受阻| E["停止並回報狀態"]
    D -->|找不到| F{"時間預算尚未用完？"}
    F -->|有| G["依預算選擇捲動搜尋，短暫等待後重新讀 UI"]
    G --> C
    F -->|用完| H["timed_out"]
    D -->|已定位| I["送出目標操作一次，wait 只觀察"]
    I --> J{"操作成功送出或 wait 已找到目標？"}
    J -->|否| E
    J -->|是| K["再讀畫面放進 after"]
    K --> L{"有 expect？"}
    L -->|無| M["回傳證據，wait 標示 verified"]
    L -->|有| N{"預期條件成立？"}
    N -->|是| O["completed，verified=true"]
    N -->|否，仍可驗證| K
    N -->|驗證結束| P["已送動作回 unverified，否則回 timed_out"]
```

舊 selector 及座標入口沿用 observation 機制。語意 selector 從 `ui_inspect` 取得觀察，座標從 `screen_capture` 取得視覺觀察。舊 `ui.scroll` 的判斷聚焦於捲動容器與其可用狀態，容器內持續變動的文字不會單獨使觀察失效。

`ui_perform` 接受 `packageName`、`action` 和穩定的 `selector`。可選 `maxScrolls`、`timeoutMs` 和 `expect.selector`。例如使用 `{"action":"click","packageName":"com.example.app","selector":{"text":"開啟每日關心"},"expect":{"selector":{"text":"每日關心已開啟"}}}`，再帶上實際的 `agent`。套件名稱和文字依目標 App 替換。無障礙元件不足時，`ui_action` 可用 `point`，`ui_scroll` 可用 `swipe`，都要帶當下 `screen_capture` 的 `observationId`。

程式對照：[LocalUiOperation](../app/src/main/java/com/mcpocket/poc/LocalUiOperation.java)、[McpAccessibilityService](../app/src/main/java/com/mcpocket/poc/McpAccessibilityService.java)、[UiObservationStore](../app/src/main/java/com/mcpocket/poc/UiObservationStore.java)、[VisualObservationStore](../app/src/main/java/com/mcpocket/poc/VisualObservationStore.java)。

## 執行環境、PicoADB 與更新

- 工作區與 Node.js 在手機本地執行。`dev` 提供專案、檔案、相依套件安裝、工作與日誌、快照和暫時公開 tunnel。安裝純 JS 相依套件時停用安裝腳本。執行使用 App 身分，仍受 Android 沙盒和程序生命週期限制。
- PicoADB 使用手機本地保存的無線 ADB 配對和控制授權。已保存配對與已連線是兩種狀態。透過 `picoadb_status` 查狀態，`picoadb_shell` 或 `picoadb_exec` 執行工具。需要設定時，`guide.get` 的 `picoadb.connect` 提供連線步驟。
- `app.update_check` 查更新清單，`app.update_latest` 可下載及安裝，`app.update_status` 回報狀態。Relay 從 `UPDATE_KV` 提供更新清單和 APK 分塊。

```mermaid
flowchart LR
    A["取得候選 APK"] --> B["檢查 SHA-256、套件、簽章憑證與版本"]
    B -->|不符合| F["回報失敗"]
    B -->|符合| C{"PicoADB 可用且已有控制授權？"}
    C -->|是| D["由 PicoADB 提交安裝"]
    C -->|否| E["由 Android PackageInstaller 提交"]
    D --> G["更新安裝狀態"]
    E -->|系統要求確認| H["手機通知持有人"]
    E --> G
    H --> G
```

程式對照：[DevWorkbench](../app/src/main/java/com/mcpocket/poc/DevWorkbench.java)、[PicoAdbManager](../app/src/main/java/com/mcpocket/poc/PicoAdbManager.java)、[SelfUpdateManager](../app/src/main/java/com/mcpocket/poc/SelfUpdateManager.java)。

## 連線與逾時

| 項目 | 設定或限制 |
| --- | --- |
| Local MCP | `http://<手機 IP>:8765/mcp`，加 `Authorization: Bearer <Local Bearer>`。服務啟動後在 Settings 的 Developer／Diagnostics 查看。 |
| Remote MCP | 在手機 Remote Access 儲存 Relay 基底網址，啟動或重啟服務。從 COPY CONNECTION 取得遠端 `/v4/nodes/<node-id>/mcp`，在客戶端選 OAuth，核對手機上的六位碼。 |
| 撤銷遠端連線 | 開啟 Relay 的 `/oauth/<node-id>/manage`，在手機確認管理權限後撤銷指定連線。 |
| 連線診斷 | `/health` 查 Relay 本身，`phone.status` 確認 Agent 已經能呼叫到 Android 裝置。 |
| 傳輸與憑證 | HTTPS Relay 的外部連線使用 HTTPS／WSS，Relay 可處理內容。手機另以 Relay secret 維持 WebSocket。Android 使用自己的 Local Bearer 送 loopback。 |
| 心跳與 ACK | 手機每 10 秒送心跳，15 秒等不到回覆會嘗試重連。Relay 以 35 秒區分新鮮連線，status 使用 120 秒判定在線。ACK 分別等 5 秒或 20 秒。 |
| 請求等待 | Relay 最長等回應 30 分鐘，Android loopback 讀取期限是 31 分鐘。長時間等待會占用工作執行緒，客戶端可有自己的逾時。 |
| HTTP | 手機 HTTP body 上限 64 KiB，單行上限 8 KiB。Server 支援 POST 和 OPTIONS。Relay 流量還受部署平台限制。 |

有新連線時，Relay 會替換同 Node ID 的舊連線。通知、求助、更新與任務各有自己的狀態。查到 `node_offline` 時先確認服務與網路。已送出的操作結果不明時先查實際狀態。

## 自架 Relay 與發布更新

1. 在 `relay/` 複製 `wrangler.jsonc` 成 `wrangler.local.jsonc`。分別設定自己的 `UPDATE_KV` 和 `OAUTH_KV`，保留 `NODE_RELAY` 綁定與 migration。需要喚醒時另設定 FCM 憑證。
2. 在 `relay/` 執行 `npm ci`、`npx wrangler login` 和 `npx wrangler deploy --config wrangler.local.jsonc`。
3. 將部署後的 HTTPS 基底網址填入手機，重啟服務，等 Remote Access 顯示 CONNECTED，再從客戶端查 `phone.status`。
4. 在專案根目錄執行 `pwsh scripts/publish-update.ps1 -RelayBaseUrl 'https://your-relay.example.com'` 發布更新。支援以 `-WranglerConfig` 指定配置或以 `PICKPICO_RELAY_BASE_URL` 傳入來源。未發布更新時不影響 MCP 指令轉送。

## BLE 按鈕

選配 ESP32-S3 按鈕以 BLE 通知傳送 `[version, event, sequence]`，由手機橋接到 HUMAN HELP。事件為允許、拒絕、開啟詳情、語音按下及語音放開。完整配線圖見 [接線圖](../firmware/pickpico-button-pad/wiring.svg)，腳位和事件定義見 [韌體](../firmware/pickpico-button-pad/pickpico_button_pad.ino)。在 `firmware/pickpico-button-pad/` 用 `pio run` 建置。
