# Relay FCM wake — 2026-10-22

## Decision and implementation

Use FCM high-priority data messages for authenticated remote work, not a permanent CPU wake lock.
Firebase project `pickpico-16b59` uses Spark ($0/month), without Analytics or a billing upgrade.
Android package stays `com.mcpocket.poc`; the existing node identity and pairing survive the update.

The dedicated `pickpico-relay-fcm` service account has Firebase Cloud Messaging API Admin.
Its private JSON lives outside the repository and is deployed as Cloudflare Secret `FCM_SERVICE_ACCOUNT`.
Do not copy this secret to Android, logs, Git, or chat. The Android Firebase options are public SDK configuration.

The phone obtains and refreshes its own FCM registration, registering it over its authenticated node WebSocket.
Relay persists the token inside that node's Durable Object. Only verified OAuth requests reach the wake path.
Push contains only a wake ID, timestamp and type. No MCP command bodies or phone bearer tokens go through FCM.
Concurrent wake attempts coalesce, accepted sends have a 15-second cooldown, and push TTL is 30 seconds.
The phone rejects expired pushes and respects the user's explicit STOP.

Relay waits for a new heartbeat before sending an undispatched request. It does not replay a request after
dispatch or after losing its response. Push displays a short-lived user-visible remote-request notification.
On high-priority receipt Android grants a short execution window; the phone takes a 30-second partial CPU lock
and restores the foreground node, without waking the display. Actual proxied work has a separate 60-second
CPU lock, renewed only while work is pending, released after the last request, or released on Relay close.
A downgraded push does not attempt a prohibited background foreground-service start; it records the error.

## Before the change

S23 SM-S9110 / Android 16 / PickPico 0.17.20 was alive for approximately 12 hours.
Battery optimization exemption was already true, network validated, but 10-second heartbeat ticks had
271 gaps >=30 seconds and a maximum gap of 430,558 ms. This proves delayed scheduling, not a specific
Samsung freezer mechanism. A phone call could succeed while the next returned an internal transport error.

PicoBridge's Android manifest and README currently do not implement an FCM or CPU wake-lock solution.

## Build and rollout

- PickPico 0.17.22 / versionCode 148, Android 293 tests passed; APK assembled successfully.
- Relay 18 tests passed, including signed FCM OAuth, expired registration, pre-dispatch wake,
  exactly-once dispatch after reconnection and readiness timeout cleanup.
- OTA APK downloaded independently; SHA-256 matches:
  `b1bc2830fe48754b8fe89fb95d9928413f85e4b939735d8a9c89d1ca5786eab7`.
- User confirmed the update and reopening PickPico. Live `server_info` confirmed 0.17.22 on the
  same S23/node with pairing retained, Developer options/USB/Wi-Fi ADB still off.
- The permanent CPU-lock 0.17.21 candidate was superseded in the stable manifest by 0.17.22.
- Initial live FCM send failed because of malformed/BOM-prefixed secret input; native Node stdin upload
  plus BOM-tolerant parsing repaired the deployment. Do not use PowerShell's text pipeline for this secret.
- First real push at `2026-10-22T03:28:56.105710Z`: phone recorded priority `high`, no error,
  reconnected to a new connection ID, and the outer server_info call finished in 2,193 ms with display off.
- Second natural screen-off attempt at `2026-10-22T03:30:33.799928Z`, approximately 98 seconds later:
  high priority, no error, new connection ID, 5,163 ms total. No active tasks, no screen hold;
  Android reported `deviceIdle=false`, so this is not a forced deep-Doze acceptance.
- A repeat build produced the identical published APK SHA-256. Local private-key ACL permits only
  the current Windows user and SYSTEM. Cloudflare trace logs contain wake outcome only, not secrets.
- A controlled `kill -9` targeted only `com.mcpocket.poc`, without force-stop or data clearing.
  Android restarted the sticky service before the next remote call; a subsequent high-priority
  push/call succeeded in 1,089 ms. This verifies recovery after process death, but does not isolate
  FCM as the mechanism that restarted the dead process. Display was on in that follow-up snapshot.

## Acceptance boundary

Final deployed Worker: `8e0e6ba2-ca5b-41a1-bd2b-7d094e4b81b9`.

Basic live FCM receive/reconnect is verified. Natural long-duration standby, deep Doze, changing networks,
device reboot before first unlock, and overnight battery impact need separate evidence.
Google/network availability and Android force-stop remain limits; do not claim guaranteed delivery.

References:
- https://firebase.google.com/docs/projects/billing/firebase-pricing-plans
- https://firebase.google.com/docs/cloud-messaging/android-message-priority
- https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start
