# PickPico 文件

## 系統與產品

- [系統分析（SA）](../docs/system-analysis.md) — 系統範圍、角色、操作與失敗情境
- [系統設計（SD）](../docs/system-design.md) — MCP 分派、OAuth、Relay、HUMAN HELP、任務及 UI 操作
- [系統架構圖](system-architecture.md) — Android、Relay、FCM、儲存與人工操作端
- [產品與能力](product-spec-v0.1.md) · [車機產品規格](pico-car-product-spec.md)
- [App 資訊架構](ia-ux-structure.md) · [操作指南](operation-guides.md)

## 連線、部署與操作

- [Android 與 MCP Client 連線](remote-access-setup.md) · [Relay 自架與更新發布](relay-deployment.md)
- [遠端傳輸與安全](remote-transport.md) · [OAuth 授權與撤銷](relay-oauth.md) · [FCM 喚醒與恢復](relay-fcm-wake-2026-10-22.md)
- [手機端 UI 操作](ui-perform.md) · [UI 操作政策](ui-operation-policy.md) · [Agent 指紋授權](agent-temporary-unlock.md)
- [通知政策](notification-policy.md) · [Pico 浮球返回來源](pico-orb-return-to-caller.md)
- [手機端開發](mobile-development.md) · [PicoADB 指令](picoadb-commands.md) · [ESP32 BLE 按鈕](ble-button-pad.md)
- [Demo 操作步驟](demo-runbook.md) · [展示頁](../docs/index.html)

## 版本與驗收紀錄

- [0.17.47 發行紀錄](releases/0.17.47.md) · [較早的發行紀錄](releases/)
- [Pico 行為驗收基準](testing/pico-behavior-benchmark-v1.md) · [手機端開發驗收](mobile-development-verification.md)
- PicoADB 驗收 [0.17.10](adb-guide-0.17.10-validation.md) · [0.17.16 開發者控制](developer-control-0.17.16-validation.md) · [0.17.19 授權](adb-authorization-0.17.19-validation.md) · [引擎整合](picoadb-validation-2026-10-08.md) · [安裝與推拉](picoadb-validation-2026-10-10.md)
- [手機管家](butler-workflow-2026-09-22.md) · [Phone Care](phone-care-2026-10-12.md) · [UI 系統權限](ui-system-access-2026-10-11.md) · [中英介面](bilingual-ui-2026-10-11.md)
- [Pico Benchmark 報告](../artifacts/pico-benchmark/) · [SurfaceView 交叉檢查](../artifacts/surfaceview-crosscheck/SURFACEVIEW-CROSSCHECK-20260912-172616/report.md) · [視覺 UI 報告](../artifacts/visual-ui-dev/VISUAL-20260912-1800-report.md)

## 設計沿革與素材

- [UI 決策](ui-decisions.md) · [Home V2](home-v2.md) · [UI／UX 改版簡報](uiux-remake-brief-2026-09-22.md) · [Pico 球小規格](PickPico-Pico球小規格.docx)
- [手機端 UI 操作提案](ui-action-on-device-proposal-2026-10-28.md) · [亮屏恢復方案](screen-awake-recovery-plan.md) · [OpenAI Tunnel 探索](openai-tunnel-spike.md)
- [工具曝光方案](mcp-tool-exposure-plan-2026-09-12.md) · [工具稽核](mcp-tool-audit-2026-09-12.md) · [Review 決策](review-decisions-2026-09-12.md) · [Review Backlog](review-backlog.md)
- [燈籠素材](art/lantern-png.md) · [Pico Frenzy 原型](prototypes/pico-frenzy/README.md)
- [第三方授權聲明](../THIRD_PARTY_NOTICES.md) · [商業授權](../COMMERCIAL-LICENSING.md)

版本紀錄、原型和提案保留各自當時的狀態。查目前的架構與行為時，從上面的 SA／SD 開始。
