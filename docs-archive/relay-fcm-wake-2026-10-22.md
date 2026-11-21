# Relay 喚醒與恢復

FCM 高優先資料推播只帶喚醒識別與時間，不傳工具內容。手機自行登記 token；中繼只接受 OAuth 已授權請求。相同喚醒合併，TTL 30 秒、間隔 15 秒。持有人停止服務後不喚醒。

中繼等手機 heartbeat 再派送。狀態查詢遇斷線可接回一次；寫入結果不明時回傳 requestId 與 executionState=unknown，查結果後再決定。工具失敗保留原 RPC ID，回 MCP 結果，避免客戶端只顯示 Internal error。

CPU lock 只涵蓋喚醒與待處理請求；螢幕依操作需要點亮。背景進度用同一張靜音通知。

Firebase SDK 設定是公開配置；FCM_SERVICE_ACCOUNT 放 Cloudflare Secret，私鑰留在 repo 外。配對、手機身份與 OAuth 授權沿用。

驗證：Relay 測試包含 OAuth、推播、連線替換、狀態查詢接回、寫入不重送與逾時清理；實機記錄放 app/build/outputs。
