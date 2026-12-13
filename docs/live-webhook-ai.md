# Live inbound SMS webhook (Messages app → GOD AI) — v0.41

Feature ID: `messages-live-webhook-v1` (app side). Receiver: `godai-live-inbound-v1`
(GOD AI repo, `POST /api/v1/webhooks/messages/sms`). Contract source:
`god-ai/docs/delivery/v041-live-inbound-webhook.md` §B.

Status: implemented in app version **3.11.4** (versionCode **162**), on top of the
local webhook that already existed in `gateway/WebhookEngine.kt` (the cloud
fire-and-forget path was deleted in PR-02; only the user-configured LOCAL webhook
remains). This document is the app-side source of truth for that webhook.

---

## 1. Purpose

When an SMS is received, the app already persists the provider row and fans out
to the UI, notifications and the user-configured local webhook. v0.41 makes that
one local webhook the **live inbound feed for GOD AI**: one signed HTTPS POST per
received message, fired while the SMS radio is already awake. No second socket,
no linked E2EE device, no new foreground service, no polling, no WorkManager
loop — the battery cost is one short HTTP request per inbound SMS.

The phone's Messages app stays the single source of truth. This is an
**accelerator**, not a durable transport (see §6).

## 2. What leaves the phone

Only to the **user-configured HTTPS URL**, and only while the user's gateway
consent is accepted and the gateway is enabled/running:

| Field | Example | Notes |
|---|---|---|
| `sender` | `+98912…` | address exactly as the provider stored it |
| `message` | full body text | full row body, never truncated |
| `timestamp` | `1730000000000` | provider `DATE` (epoch ms) |
| `threadId` | `123` | provider thread id |
| `archived` | `false` | always `false` on the wire in this build |

v0.48 adds one **visibility** event after a local hide/show decision, to the
same URL: `{"event":"conversation_hidden"|"conversation_shown","phone":"+98912…","timestamp":<epoch ms>}`.
It carries no message body and no threadId.

v3.11.29 adds **sent** messages, to the same URL: `{"event":"sms_sent","recipient":"+98912…",
"message":"…","timestamp":<provider DATE ms>,"threadId":123,"archived":false,"status":"sent"|"unverified"}`.
It is posted once the radio accepted every part (`SmsStatusReceiver`, the common end of every send
path); a refused send posts nothing. The archive, hide-from-web and blocklist gates apply to the
recipient, and sent messages have their own cap of 30 posts/minute.

Request metadata also leaves (IP address, `User-Agent: Android-SMS-Gateway/3.11.4`,
TLS). **Never** sent: blocked senders (§4.3), archived/HIDDEN conversations (§3),
MMS attachments (the hook carries text rows only), the webhook signing secret,
and no message body/phone number/URL ever appears in the app's logcat — only
code tokens such as `webhook_skipped_archived`.

The signing secret is stored encrypted at rest (Android Keystore via
`SecureStore`) in `sms_gateway_prefs`. The webhook URL itself is stored in the
same preferences (not encrypted) and is visible in the app's gateway settings.

Privacy rules enforced at the source (matches GOD AI's invariants):

* `LOCAL_ONLY` classification/OTP-bank handling is the receiver's job — the app
  does not classify, it only drops archived, blocked, oversized and over-cap
  events. Never store or log OTP bodies on the GOD AI side.
* The webhook is **opt-in**: without accepted gateway consent `sendLocalWebhook`
  returns before any network call (`GatewayAccessPolicy.canTransmit`).

## 3. Archived / HIDDEN / hide-from-web conversations

HIDE/archive in the app means "the conversation is hidden from AI too". The
archive store is `repository/ArchiveRepository.kt` (SharedPreferences set of
provider thread ids, key `archived_thread_ids`). The webhook gate is:

```kotlin
val archived = ArchiveRepository(context).isArchived(sms.threadId)
val hiddenAddress = MessagingPreferences(context).isHiddenFromWebAddress(sms.sender)
WebhookDispatchPolicy.eventSkip(
    archived = archived,
    hiddenFromWeb = hiddenAddress,
    messageLength = sms.message.length,
)
// inside the IO coroutine, before the rate limiter and the POST:
if (WebVisibilityRepository.get(context).isHiddenThread(sms.threadId)) { /* skip */ }
```

An archived thread is skipped **before** the rate limiter and before any network
call, with the code-only log line `webhook_skipped_archived`. The thread ids are
the same provider ids the app archives (the archive action in `HomeViewModel`
stores `sms.threadId`), so there is no second id space to reconcile.

**v0.48 — HIDE-FROM-WEB is absolute and is skipped exactly like archived.** A
message whose address is hidden (`MessagingPreferences.isHiddenFromWebAddress`,
every spelling of the number) or whose opaque conversation id is hidden
(`isHiddenFromWebConversation`, resolved from the already-known thread mapping,
never minted) is dropped with the code-only log line
`webhook_skipped_hidden_from_web`. The hidden-from-web state itself is written by
`WebVisibilityRepository.setHidden` → `TelephonySyncCoordinator`
(`CONVERSATION_DELETED` control event for the legacy web replica).

Un-archiving does not replay anything: the event was never queued (it is
best-effort), so history for a conversation un-hidden later comes from the
backup import, not from a webhook backlog.

### 3.1 v0.48 visibility events (hide-from-web → GOD AI)

After `setConversationWebVisibility` returns **true** (local state + control
event durably written), `WebVisibilityRepository.setHidden` asks
`WebhookEngine.sendVisibilityWebhook` to send ONE best-effort signed POST to the
same configured local webhook — no retry queue, no new service, nothing awaited
by the UI:

```json
{"event":"conversation_hidden","phone":"+98912…","timestamp":1730000000000}
```

`conversation_shown` is the same body with the other event kind. The phone-side
decision stays local-first: if the POST is lost the local hide remains in force
for the app/GMweb paths, and GOD AI treats the deletion idempotently if the
event arrives again. GOD AI's receiver (same HMAC headers) deletes the phone's
web copy on `conversation_hidden`, drops future live SMS with the closed outcome
`hidden_ignored`, and only clears the gate on `conversation_shown` (deleted
history is not resurrected).

## 4. Limits and gates

### 4.1 Existing gates (unchanged)

1. Gateway consent accepted **and** gateway runtime state enabled
   (`GatewayPreferences.hasGatewayConsent` / `isEnabled`) — else
   `webhook_skipped_no_consent`.
2. Webhook URL configured — else `webhook_skipped_no_url`.
3. URL starts with `https://` — else `webhook_skipped_not_https`.
   (Plain HTTP is never attempted; there is no downgrade path.)
4. Fire-and-forget: `HttpURLConnection`, 8 s connect + 8 s read timeout, no
   retries, no disk queue.

### 4.2 New in v0.41 (constants in `gateway/WebhookPolicy.kt`)

| Limit | Value | Behaviour |
|---|---|---|
| Message length | **8000 characters** (`MAX_MESSAGE_CHARS`) | messages longer than 8000 are **dropped**, never truncated → `webhook_skipped_too_long` |
| Post rate | **60 posts / minute** (`MAX_POSTS_PER_MINUTE`) | fixed in-process window; beyond it the event is dropped → `webhook_rate_limited` |

The rate limiter is a small synchronized fixed-window counter owned by the
`WebhookEngine` singleton: no persistence, no timer, no wakelock, and it resets
on process restart. This is intentional — a persistent queue/backoff would buy
durability with battery, which v0.41 explicitly does not want.

The 8000-character cap is measured in Kotlin `String.length` (UTF-16 code
units), so 8000 CJK characters can exceed the receiver's 16 KiB JSON body cap;
that boundary case is dropped by the receiver and recovered by the backup
import. Normal SMS bodies (160 chars, max 1 concatenated message ≈ 1530 chars)
are far below both caps.

### 4.3 Blocked senders — verified never reach this path

No new guard was needed. Evidence in
`receiver/IncomingMessageDispatcher.kt`:

* lines **90–94**: the shared fan-out returns early for a blocked sender
  (`BlocklistRepository.isBlocked`) before any side effect;
* line **107**: `WebhookEngine.sendLocalWebhook(context, sms)` is called **after**
  that return.

Both producers of incoming rows — `receiver/SmsReceiver.kt` (SMS) and
`receiver/MmsReceiver.kt` (MMS) — funnel through `IncomingMessageDispatcher.dispatch`,
so there is no second path to the webhook. If a future producer bypasses the
dispatcher it must repeat the blocked check (the dispatcher's "silent handling"
return is the only gate).

### 4.4 v0.49 — automatic provisioning (no manual Gateway setup)

The owner never has to type the Webhook URL/secret by hand. Once Settings → GOD AI is
configured, the app fetches them from GOD AI itself with the SAME scoped bearer token
used by suggestions/probe (the route is token-gated, not gateway-gated):

```
GET <GOD AI base>/api/v1/app/live-config
Authorization: Bearer <GOD_APP_SUGGEST_TOKEN>
```

200 returns `{"ok":true,"enabled":true,"webhook_url":"https://…/god-webhook/sms","webhook_secret":"…"}`;
401 means a rejected token; 503 means the server has no `GOD_MESSAGES_WEBHOOK_SECRET`
configured yet. The client keeps the same 8 s connect / 12 s read timeouts, the same
bounded 64 KiB response read and the class-only logging contract; neither the URL nor the
secret is ever logged, and the secret is never returned to the UI.

The app calls it at most once per debounced burst (GOD AI section opened while configured,
a successful Save, or a successful Test connection), then:

* writes URL+secret only when the stored values are blank or EXACTLY equal to the
  server's (idempotent). A non-blank manual value that differs is never overwritten —
  the status line says the manual settings were kept;
* stores the URL through `GatewayPreferences.webhookUrl` (plain, as today) and the secret
  through `GatewayPreferences.webhookSecret` (Android Keystore, fail-closed SecureStore) —
  identical to a manually entered secret, so the 4.1 gates and HMAC signing are
  unchanged;
* does NOT touch consent or gateway state. The 4.1 gates still apply, so without
  accepted consent / an enabled gateway the settings line is
  «برای همگام‌سازی زنده، Gateway را فعال کنید» and nothing is silently enabled;
* shows exactly one status line: green «همگام‌سازی زنده فعال شد» on success, that amber
  gateway hint, or a neutral "manual settings kept" / "automatic live sync unavailable"
  (503/network).

## 5. Wire contract

### 5.1 Request

```
POST <user-configured URL>
Content-Type: application/json; charset=utf-8
User-Agent: Android-SMS-Gateway/3.11.4
X-Timestamp: <epoch ms>
X-Signature: <hex HMAC-SHA256>
```

### 5.2 Body (additive-only; existing keys unchanged)

```json
{"event":"sms_received","sender":"+15550000001","message":"hello",
 "timestamp":1700000000000,"threadId":7,"archived":false}
```

* `event` is always `sms_received` from this build; receivers should reject
  unknown events.
* `archived` is **additive**: delivered events always carry `false` (archived
  threads are skipped before dispatch). A receiver should accept
  `archived:true` and ignore it — never store an archived event.
* Key order is not significant (the app uses `org.json`, which does not preserve
  insertion order); receivers must parse JSON, not rely on order.

### 5.2.1 v0.48 visibility body (same endpoint, same HMAC headers)

```json
{"event":"conversation_hidden","phone":"+989121234567","timestamp":1700000000000}
{"event":"conversation_shown","phone":"+989121234567","timestamp":1700000000001}
```

* Only these three keys: `event`, `phone`, `timestamp` (epoch ms from the
  phone clock). No message, no threadId, no archived flag.
* `X-Timestamp`/`X-Signature` are computed over this body exactly like
  `sms_received` (`HMAC-SHA256(secret, "<timestamp>.<rawBody>")`).
* The receiver dedupes on `event|canonical phone|timestamp`; an identical replay
  is a duplicate, never a second deletion.
* `conversation_hidden` is idempotent; `conversation_shown` with no matching
  hidden record is accepted and counted (nothing to clear).

### 5.3 Signature (unchanged v1 contract)

If a webhook secret is configured in the app:

```
X-Timestamp = <current epoch milliseconds, decimal string>
X-Signature = lower-hex( HMAC-SHA256( secret, X-Timestamp + "." + rawBody ) )
```

where `rawBody` is the exact UTF-8 request body. The receiver must verify over
the raw bytes, use a constant-time compare, and reject a stale
`X-Timestamp` (GOD AI: ±5 minutes) to stop replay. If the secret is blank the
app sends **no** signature headers (legacy behaviour); a receiver that requires
signatures must therefore have both sides configured with the same secret.
HMAC headers are not part of the JSON body and were not changed by v0.41.

### 5.4 Idempotency expectation

The app sends no event id. The receiver derives its dedupe key from
`sender|timestamp|bodyHash` (GOD AI contract), so a replayed/backfilled copy of
the same message is a duplicate rather than a second stored message. The app
makes no delivery/retry promise (§6).

## 6. Best-effort semantics and recovery (honest limitation)

This path has **no delivery guarantee**. An event is lost if the phone is
offline, the server is down/returns non-2xx, the 8 s timeout fires, the process
dies, the gateway is disabled/stopped, the thread is archived at send time, the
message exceeds 8000 chars, or the 60/min cap is hit. There are no retries and
no local queue.

Recovery is the pre-existing paths, not this hook: GOD AI's **SMS backup
import** and the **GMweb outbound sync** re-read phone history into the
`sms_import` conversation model. The live webhook only makes the same messages
appear within seconds; the backup import remains the durable source for anything
missed. A conversation un-hidden after the fact is likewise recovered by the
backup import (nothing was queued while archived).

The SMS radio being awake for the message is what keeps this cheap; that is the
whole design trade-off.

## 7. Build, test, install

Prerequisites: JDK 17+ (this machine: Gradle-provisioned JDK 21 at
`%USERPROFILE%\.gradle\jdks\eclipse_adoptium-21-amd64-windows.2`), Android SDK
with platform `android-36` (this machine: `C:/Users/Mahna/tools/android-sdk`,
already set in `local.properties`), Gradle wrapper 8.11.1 (downloaded by the
wrapper).

All commands run from `D:\Messages-ai` (PowerShell):

```powershell
# If java is not on PATH on this machine:
$env:JAVA_HOME = "$env:USERPROFILE\.gradle\jdks\eclipse_adoptium-21-amd64-windows.2"
$env:Path = "$env:JAVA_HOME\bin;$env:Path"

# 1) The v0.41 hardening decision tests (pure JVM, no device)
.\gradlew.bat :app:testDebugUnitTest --tests "com.autonomousone.messages.WebhookPolicyTest"

# 2) Compile the app (debug, self-signed with the debug key)
.\gradlew.bat :app:assembleDebug
# APK: app\build\outputs\apk\debug\app-debug.apk
adb install -r app\build\outputs\apk\debug\app-debug.apk
```

### Release build (only with the release keystore — never install an unsigned APK)

The release variant is signed only when a keystore is available: either a
gitignored `keystore.properties` at the repo root:

```properties
storeFile=D:/secure/messages-release.jks
storePassword=…
keyAlias=…
keyPassword=…
```

or the `KEYSTORE_FILE` / `KEYSTORE_PASSWORD` / `KEY_ALIAS` / `KEY_PASSWORD`
environment variables. Then:

```powershell
.\gradlew.bat :app:testDebugUnitTest
.\gradlew.bat :app:assembleRelease
# Signed APK: app\build\outputs\apk\release\app-release.apk
# (without a keystore AGP produces app-release-unsigned.apk — do NOT install it)
adb install -r app\build\outputs\apk\release\app-release.apk
```

CI equivalents: `.github/workflows/build-debug.yml` (`assembleDebug` +
`testDebugUnitTest`), `.github/workflows/release.yml` (`testDebugUnitTest`,
`lintDebug`, `assembleRelease`).

**Install discipline:** never replace the user's installed app unasked. A
debug-signed build cannot be installed over a release-signed app (signature
mismatch) and uninstalling loses app-local preferences (including the archive
set); prefer shipping a correctly signed release APK, or ask the owner first.

## 8. User configuration

1. Accept the SMS Gateway consent in the app (Settings → Gateway) and enable the
   gateway. Without both, no webhook is sent.
2. **v0.49: do nothing else.** Once Settings → GOD AI is configured the app fetches
   both the **Webhook URL** (the GOD AI receiver's public HTTPS endpoint, e.g.
   `https://evechat.rooteam.ir/god-webhook/sms`) and the **Webhook secret**
   (`GOD_MESSAGES_WEBHOOK_SECRET` on the GOD AI side) from
   `GET /api/v1/app/live-config` and stores them idempotently (see 4.4). The GOD AI
   settings section shows the sync status line. The old manual card is not exposed in
   the current build; a value that was already set by hand is preserved and never
   overwritten unless it exactly matches the server's.
3. No new permissions, services or settings screens are added by v0.41/v0.49.

## 9. Remaining device-only verification

Not verifiable by `assembleDebug` / JVM tests; needs the real phone + receiver:

1. On a device build, configure Settings → GOD AI (URL + token + switch ON) and
   open that section: the status line must become «همگام‌سازی زنده فعال شد» (or the
   amber gateway hint when consent is missing / the gateway is off), and
   Gateway → Incoming SMS Webhook must now hold the server's URL + secret without
   the owner typing either. Then send an SMS; confirm the receiver stores exactly one
   message and the phone's `threadId`/body match.
2. Archive (HIDE) the sending conversation, send another SMS → **no** POST
   arrives and logcat shows only `webhook_skipped_archived` (no body/number).
3. Block the sender, send an SMS → no POST (dispatcher gate).
4. Kill the app process / disable the gateway → no POST; backup import still
   recovers the message (honest limitation).
5. Logcat audit: webhook logs contain only code tokens (no body, phone or URL).
6. Cap behaviour is covered by JVM tests; a real 61-SMS/minute burst is optional.
