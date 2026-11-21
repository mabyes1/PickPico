# PickPico 通知

需要人處理才提醒；一般進度放首頁與 Activity。

| 事件 | 行為 |
| --- | --- |
| 工具開始、完成、錯誤 | 記錄結果，不逐筆貼通知 |
| 背景服務、FCM 喚醒 | 同 ID 的 LOW 靜音通知，不重複震動 |
| 解鎖、HUMAN HELP | 首次提醒一次；完成後靜音 |
| 指紋授權中 | 靜音狀態，保留「結束授權」 |
| APK 等人工確認、選檔、分享 | 保留可操作通知 |
| phone.notify / speak / ring | 執行呼叫者要求的提醒 |

NotificationPolicy 使用新頻道修正舊版聲音設定，保留持有人封鎖。FCM 喚醒保留可見通知，符合 [Firebase 優先推播要求](https://firebase.google.com/docs/cloud-messaging/android/message-priority)。

notification_list 回報 channelId、onlyAlertOnce；PICO 通知再回報實際頻道聲音、震動與重要性。NotificationPolicyTest 驗證頻道升級、封鎖與重複請求。
