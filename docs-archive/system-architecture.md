# PickPico 系統架構

依目前工作樹中的 Android 0.17.47 與 Relay 原始碼繪製。[系統分析（SA）](../docs/system-analysis.md) · [系統設計（SD）](../docs/system-design.md) · [文件索引](README.md)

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
