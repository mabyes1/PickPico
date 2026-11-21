# 手機端 UI 操作

PickPico 0.17.47 新增 `ui_perform`，也可透過 `command_run(commandId="ui.perform")` 呼叫。
手機在一次請求裡檢查亮屏、解鎖與前景 App，重新尋找唯一元件、等待、必要時捲動、操作一次，再讀回畫面。
適合有同步計數、時間或其他持續更新內容的頁面。

## 呼叫

```json
{
  "agent": "your model/version",
  "packageName": "com.example.app",
  "action": "click",
  "selector": {"text": "開啟每日關心"},
  "timeoutMs": 5000,
  "maxScrolls": 3,
  "expect": {"selector": {"text": "每日關心已開啟"}}
}
```

`packageName` 使用 `app.list` 取得的套件名稱。例子中的套件與完成文字都是示意，需依實際 App 選擇。

- `action`：`click`、`long_click`、`type`、`scroll`、`wait`。
- `selector`：精確 `text`、`viewId`、`contentDescription`，可加 `className`。需唯一匹配；不使用舊 path、instance 或 observationId。
- `timeoutMs`：整個等待與驗證的時間預算，預設 5000，最多 15000。0 只做立即檢查。
- `maxScrolls`：找不到目標時，最多捲動幾次，預設 0，最多 10。`direction` 為 `forward` 或 `backward`。
- `scrollSelector`：多個捲動區域時，指定尋找目標所用的容器；搭配 `maxScrolls`。
- `type` 搭配 `text`，取代欄位全部文字。
- `scroll` 可省略 selector，由手機選唯一可見捲動容器。
- `expect.selector`：操作後應出現的唯一元件，可加 `checked` 或 `enabled`。`checked` 需要元件實際提供 checkable 狀態。

`wait` 在手機內等目標出現。這版用有上限的手機端輪詢，不會讓雲端每隔幾秒重新 inspect。
找不到語意元件的 Canvas／SurfaceView 畫面，可沿用截圖與座標工具。

## 結果

- `performed=true`：Android 已接受動作；同一請求不重送點擊或輸入。
- `verified=true`：指定的 expect 已在新讀回的 UI 中成立；wait 則表示目標已出現。
- `verified=null`：沒有提供 expect，回傳操作後的資料供 Agent 判斷。
- `status=unverified`：動作已送出，但在時間內沒有確認 expect；先讀 `after` 再決定下一步。
- `target`、`receiver`：定位的元件與實際收到動作的元件。
- `after`：操作後的前景與精簡 UI 證據，包含可讀開關狀態。
- `searchScrolls`、`elapsedMs`：搜尋捲動次數與手機端耗時。

手機鎖定、螢幕關閉、前景不是指定 App、目標有歧義或樹讀取不完整，都會清楚回報。
命令保留現有使用者授權政策；Relay 中斷後不自動重送有副作用的操作。

## 舊介面修正

`ui.scroll` 的 observation 檢查只比較捲動容器的識別與可用狀態。
容器內時間、待送筆數、增減的子項目不再讓捲動失敗；App／視窗／容器身分或可用狀態改變仍會擋下。

## 驗收場景

在 PicoCare 持續補傳、同步數字持續更新時，使用一次 `ui.perform` 捲到目標並點擊，讀回每日關心的實際開啟狀態。
另檢查晚出現、同名目標、前景切走、逾時與中斷，確認沒有重複點擊。
