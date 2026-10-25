# Agent 指紋授權

`phone.unlock(action=request)` 顯示 Android 原生驗證。手機鎖定時用系統鎖屏指紋，已解鎖時用 BiometricPrompt；系統要求裝置密碼時由 Android 處理。PICO 沒有 PIN 欄位，也不保存密碼。

驗證一次後，指令和 task 更新會接續同一段工作授權；task 結束、關屏和 App 更新不打斷。閒置 15 分鐘才結束。只保存 session ID、活動時間、開機識別與驗證種類，手機重新開機不恢復授權。

| action | 行為 |
| --- | --- |
| request | 要求本機 Android 驗證，成功後開始這次工作 |
| unlock | 沿用授權，移除可直接滑開的鎖屏遮罩 |
| status / prepare | 讀取驗證狀態及剩餘時間 |
| revoke | 結束操作，恢復原本鎖屏設定，不呼叫鎖屏 |

工作期間保持關屏解鎖，完成後由 Agent 呼叫 revoke 收尾，或持有人從通知結束；閒置到期恢復原設定。使用者可從通知或設定頁隨時結束。通知與原生驗證頁在工具呼叫逾時後仍可使用，重試即可接續。

App 更新先驗證 APK 與簽章；沿用已配對且允許自動重連的 ADB 背景安裝，其餘使用 Android 安裝確認。ADB 開關保持使用者設定。
