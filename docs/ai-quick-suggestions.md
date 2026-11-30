# GOD AI quick suggestions in the Messages app — v0.44 (settings UX v0.45, full-text preview + local context v0.45b, live auto-provisioning + privacy-safe context v0.49)

Feature ID: `app-suggestion-chips` (Android side of GOD AI's
`POST /api/v1/app/suggestions`). Contract source:
`god-ai/docs/delivery/v044-app-quick-suggestions.md` §Android.

Status: implemented in the current app build (**versionName 3.11.25**,
branch `release/ai-quick-suggestions-v3.11.20`). Additive only: the existing
`/cN` quick replies and notification quick-reply actions are untouched.
This document is the app-side source of truth for the feature.

---

## 1. What the operator sees

When the feature is configured **and** the open conversation has at least one
inbound (received) SMS, a preview appears above the message composer:

```
پیشنهاد GOD AI  [↻]
┌──────────────────────────────────────────────────────────────┐
│ 💳 همراه با کارت بانکی                                        │
│ مشتری گرامی، برای تمدید اشتراک مبلغ … را به کارت … واریز کنید │
│                                      [ درج در کادر پاسخ ]    │
└──────────────────────────────────────────────────────────────┘
```

* label: «پیشنهاد GOD AI» (English: "GOD AI suggestion");
* a refresh icon (or a small spinner while a fetch is in flight);
* ONE full-width card per returned suggestion showing the **COMPLETE** reply
  text, wrapped across as many lines as it needs. There is no `maxLines`, no
  ellipsis and no horizontal scrolling (v0.45b owner feedback: the old one-line
  chip clipped the reply so it could not be read before sending). The text uses
  the same content-aware RTL/LTR style as the chat bubbles, so a Persian reply
  starts at the right and reads correctly even in an English UI;
* a card badge («همراه با کارت بانکی» / "Includes bank card") when the backend
  attached a bank card. The badge says only that a card is included — the masked
  digits stay in the suggestion data class (`cardMasked`) and are not painted;
* exactly one explicit action, and the card body is tappable too:
  * **tap the card / «درج در کادر پاسخ»** — copy the FULL text into the
    composer and dismiss only that card. **Nothing is sent.** The operator can
    edit/re-read and then use the normal Send button. There is no Send button on
    the card, so a suggestion can never leave the phone directly.

A sent/edited suggestion is not offered again for the same inbound message until
the newest inbound changes or the user refreshes. There is **no long-press**
action; the card is insert-only.

## 2. Human approval, not automation

GOD AI remains human-in-the-loop. The app:

* never sends a suggestion on its own;
* never sends the last suggestion automatically when a message arrives;
* never retries a send; a failed SMS is the normal send path's failure and is
  reported by the normal bubble/status UI;
* drops any suggestion with `needs_human = true` (GOD AI itself abstained):
  `AiSuggestionsProtocol.sendable()` filters those rows so they can never be
  shown as a one-tap reply;
* never sends a **LOCAL_ONLY** body (OTP/bank/user-blacklisted, ADR-006): the
  conversation screen re-uses the same `ThreadLocalOnlyPolicy` firewall verdict
  that hides the in-thread suggestion slot. v0.49 selects the newest inbound and
  the newest outbound whose body is **NOT** LOCAL_ONLY, so a bank receipt or OTP
  can never become `last_inbound`/`last_outbound`; a thread with no usable
  inbound behaves exactly as before (no request, no row) — fail closed.
* v0.49 does not *hide* the whole row just because a LOCAL_ONLY receipt is the
  newest inbound: the real customer follow-up underneath it still produces the
  suggestion, and no bank/OTP text leaves the phone.

The operator's **Send button** is the approval. A suggestion card can only fill the composer; it
has no send action, and nothing leaves the phone until the operator presses Send.

## 3. What leaves the phone, and when

Requests go **only** to the HTTPS base URL typed by the operator in
Settings → GOD AI. There is **no compiled-in default address** (v0.45 owner
feedback: the prefilled address was removed); until the operator saves one,
`isConfigured` is false and nothing is sent. A value already stored by an older
build keeps working unchanged. Requests exist only while the conversation screen
is composed/visible:

| Request | Body | When |
|---|---|---|
| `POST <base>/api/v1/app/suggestions` | `{"phone": "<conversation number>", "last_message_id": "<newest usable inbound id>", "last_inbound": "<newest NON-LOCAL_ONLY inbound body>", "last_outbound": "<newest NON-LOCAL_ONLY outbound body>"}` — all but `phone` are optional and omitted when unknown/blank; the two bodies are trimmed and capped at 2000 characters | screen opened, the newest usable inbound/outbound changed, or refresh tapped — after an 800 ms debounce |
| `GET <base>/api/v1/app/live-config` | none (no phone, no message) | Settings → GOD AI: section opened while configured, a successful Save, or a successful **Test connection** — ONE debounced background call (v0.49, see §4.1). The bearer is the same token; the response carries the live-webhook URL + HMAC secret, which are stored in GatewayPreferences (secret encrypted) and never rendered or logged |
| `POST <base>/api/v1/app/suggestions/{id}/sent` | empty body | no longer called by this build; a card cannot send, so there is no pre-send/sent event. The server may keep the route for older clients. |

What is sent: **the phone number of the open conversation** (the backend needs
it to resolve the SMS conversation), the optional provider message id, and — since
v0.45b — the two newest SMS bodies already visible on this screen
(`last_inbound`/`last_outbound`). Those bodies are what make the suggestion match
the handset even when GOD AI's SMS import lags it: a bare «بله» after our renewal
prompt must get the renewal/payment-card reply, not a thank-you built from a stale
imported inbound. Nothing else is sent: no contact name, no other conversation,
no token in the body, no device identifiers.

Request metadata also leaves (IP address, TLS). **Never sent:** other
conversations, SMS bodies, attachments, the bearer token (it is only in the
`Authorization` header), and no phone number/message text/token ever appears in
logcat — `AiSuggestionsClient` logs only a class-level event and an HTTP status
or the exception class name.

The response can contain the **full bank-card number** inside the suggestion
text (backend card-rotation behaviour). That text lives only in memory, in the
optimistic outbound SMS after the operator presses Send, and — at most — in the encrypted
last-suggestion cache (see §5). It is never logged and never written in
plaintext.

## 4. Settings (Settings → GOD AI)

| Control | Meaning |
|---|---|
| **Enable reply suggestions** | master switch, default OFF (opt-in) |
| **Server address** | raw base URL typed by the user — **no prefilled default**; must start with `https://`; a trailing slash is stripped; the `/api/v1/…` paths are appended by the app. When the switch is ON an empty/invalid address is rejected inline, but other settings still save (Configured stays false). |
| **Access token** | bearer token issued for this phone. When one is stored the field is a **locked read-only mask** («••••••••», never the real token) with «تغییر توکن» / «حذف توکن» actions; changing it unlocks an empty password field whose hint says "empty = keep the current token". Stored encrypted with the Android Keystore, never logged. On save the field returns to the masked state and a compact «توکن ذخیره شد» line confirms it. |
| **Save** | persists switch/URL/token; shows a compact inline confirmation (no toast). |
| **تست اتصال / Test connection** | one real HTTPS POST to the dedicated `POST <base>/api/v1/app/probe` route with the usual bearer and an empty JSON body. The backend answers 200 `{"ok":true,"configured":true}` for a valid token, 401 for a rejected token, 503 when it has no app token configured. The result renders as ONE status card below the fields: green check «اتصال برقرار است و توکن معتبر است», red shield «توکن رد شد؛ توکن را بررسی کنید», amber «سرور در دسترس نیست؛ آدرس/اینترنت را بررسی کنید», neutral for disabled/not-configured and for unexpected HTTP statuses (shown with the code). No phone number and no conversation data are sent; the old fake-phone suggestions probe was removed. |

### 4.1 Automatic live-inbound provisioning (v0.49)

Suggestions and the live webhook use the SAME GOD AI deployment and token, so the
app now configures the webhook itself — the owner never types the Gateway URL or
secret (the manual card is not even exposed in the current build). After a
successful Save, a successful Test connection, or simply opening this section
while configured, the app makes ONE debounced background
`GET <base>/api/v1/app/live-config` (8 s connect / 12 s read, same bearer) and,
only when the current stored values are **blank or exactly equal to the server
values**, writes them through the existing `GatewayPreferences` setters (the
secret stays Keystore-encrypted; the URL stays plain and is never rendered with
the secret).

* idempotent: an already-matching pair writes nothing; a non-blank manual value
  that differs is **never overwritten** (the plan reports a manual conflict);
* user consent is untouched: the live webhook still requires accepted Gateway
  consent + an enabled gateway (`GatewayAccessPolicy.canTransmit`), and the
  status line says so instead of enabling anything;
* one clear status line: green «همگام‌سازی زنده فعال شد» (live sync active),
  amber «برای همگام‌سازی زنده، Gateway را فعال کنید» (gateway off), neutral
  "manual settings kept" / "automatic live sync unavailable" (e.g. 503 — the
  server has no live-webhook secret yet); the secret is never displayed;
* failure codes are class-only in logcat (`live-config status=<code>`).

Configuration is considered **configured** only when all three hold:
enabled **and** a token is stored **and** the base URL is a real
`https://` URL (`AiSuggestionsPreferences.isConfigured`). Until then the
conversation row is not composed at all and no request is ever attempted.
The settings section states this unambiguously with a chip — «فعال و آماده» /
"Active and ready" vs «تنظیم نشده» / "Not set up" — instead of the old vague
"Configured — suggestions load inside a conversation" sentence.

## 5. Storage and secrets

* `AiSuggestionsPreferences` (`ai_suggestions_prefs`, app-private
  SharedPreferences): `ai_enabled`, `ai_base_url` in clear; `ai_token` and
  `ai_last_cache` **encrypted at rest** (AES-256-GCM, Android Keystore, via the
  existing `utils/SecureStore`, same `enc:v1:` pattern as
  `GatewayPreferences`). If the Keystore refuses to encrypt, the token is not
  persisted (fail closed) — the app never falls back to plaintext.
* The last-suggestion cache is keyed by **phone + newest inbound id**, so a
  cached chip can never be shown (and sent) in a different conversation or for a
  different incoming message. The cache is disposable: it is replaced on every
  successful fetch and ignored on mismatch.
* Token reads happen on IO threads only; the settings screen uses
  `hasToken`/`isConfigured`, which do not decrypt. Token-level logging does not
  exist in the feature at all: no `Log.*` call in the client or preferences ever
  receives the token or a response body.
* v0.49 live-config secret: fetched on IO, written only through
  `GatewayPreferences.webhookSecret` (Keystore-encrypted via the existing
  `SecureStore` fail-closed path), compared on IO, never logged, never returned
  to the UI. A manual Gateway webhook value is never overwritten by the sync.
* The UI never displays the saved token again (leak-by-shoulder mitigation): a
  stored token is painted as a fixed read-only mask in a locked field, and the
  change flow starts from an empty password field (`PasswordVisualTransformation`).
  `prefs.hasToken` (no decryption) drives the masked state, so the Settings screen
  never decrypts the token on the main thread.

## 6. Battery, latency and privacy of polling

* **No background polling.** There is no service, worker, alarm, broadcast
  receiver or FCM hook for suggestions. Fetches exist only as a
  `LaunchedEffect` inside the conversation composable: it starts when the
  screen is composed, when the newest inbound message id changes, or when the
  refresh icon is tapped — and it is cancelled when the screen leaves the
  composition (navigating away disposes the effect; an in-flight blocking socket
  simply times out, its result is discarded).
* **Debounced**: an 800 ms quiet window precedes the request; a burst of new
  inbound messages re-arms it and cancels the previous coroutine instead of
  queueing requests.
* **Bounded**: 8 s connect / 12 s read timeouts, a 64 KiB response cap, and at
  most one in-flight request per conversation screen.
* **Never blocking**: fetching runs on `Dispatchers.IO`; the conversation list,
  composer and sends are unaffected while a fetch is in flight. There is no
  modal, no toast and no snackbar on failure.
* **Failures are quiet**: network/HTTP error → the row keeps the cached chips or
  stays hidden. The user can tap refresh to retry; there is no automatic retry
  and no error spam.

## 7. Failure modes and limitations (honest)

* If the backend is undeployed, misconfigured, or the token is wrong, the row is
  simply absent — the operator sees no error. Use Settings → Test connection to
  diagnose.
* Automatic live sync needs a backend that serves
  `GET /api/v1/app/live-config` and has `GOD_MESSAGES_WEBHOOK_SECRET` set. A 503
  (or any failure) is neutral in Settings and changes nothing: manual Gateway
  configuration, if any, keeps working. Real-time delivery additionally requires
  accepted gateway consent + an enabled gateway; the status line states that.
* The "test connection" request hits the dedicated `/api/v1/app/probe` route and
  proves reachability + token acceptance only (200/401/503); a 404 means the
  deployed backend predates v0.45 and is shown as an unexpected status with its
  HTTP code. The test sends no phone number and touches no conversation data.
* Suggestions are per-inbound-message; there is no proactive suggestion for a
  conversation whose last message is outbound (nothing to reply to).
* The optional `last_message_id` hint is sent in string form (the backend's
  external message id). If the backend rejects an optional field with `400`
  (older deployment), the client retries once with `phone` only; the backend then
  resolves the newest inbound itself and the feature still works, just without the
  local-context correction.
* The local-context bodies are capped at 2000 characters each (the backend
  contract) — long enough for any real SMS; a longer body is clipped, never
  rejected.
* A sent/edited suggestion is hidden locally for that inbound; a manual refresh
  can bring it back if the backend still returns it.
* Two-segment (`segments > 1`) suggestions are shown as one full-text card but
  consume two SMS segments when sent — the normal composer segment accounting
  still applies.
* Debug builds are debug-signed; a release install needs the real release
  keystore. No device install/uninstall is performed by the build step.
* Single backend replica caveat (rate limiting and the suggestion TTL cache are
  in-memory) is documented on the GOD AI side, not by the app.

## 8. Code map

| File | Responsibility |
|---|---|
| `messaging/AiSuggestionsProtocol.kt` | pure JVM logic: URL building (suggestions/feedback/probe), probe HTTP status mapping, tolerant response mapping, `needs_human` filter, request body, encrypted-cache payload, safe `toString` redaction, "no compiled-in default URL" normalisation |
| `messaging/AiSuggestionsPreferences.kt` | SharedPreferences settings, Keystore-encrypted token/cache, `isConfigured` (no decrypt) |
| `messaging/AiSuggestionsClient.kt` | `HttpURLConnection` fetch/feedback/probe + v0.49 `GET /api/v1/app/live-config`, IO dispatcher, timeouts, class-only logs, quiet failures |
| `messaging/AiLiveConfigProtocol.kt` | v0.49 pure JVM logic: live-config URL, fail-closed response parse, status→failure-code mapping, idempotent provisioning plan (never overwrite a manual webhook value); redacted data holders |
| `messaging/AiLiveWebhookProvisioner.kt` | v0.49 one background provisioning pass: fetch live-config, plan, write through `GatewayPreferences` (secret Keystore-encrypted), report `AiLiveSyncStatus` (synced / gateway off / manual kept / unavailable) |
| `messaging/AiThreadContextSelector.kt` | v0.49 pure privacy-safe context picker: newest inbound/outbound that are NOT LOCAL_ONLY; no usable inbound → empty (no fetch/row) |
| `ui/screens/SettingsScreen.kt` | «GOD AI» settings section: switch, user-typed URL, masked saved-token state + change/remove, Save, Test connection, configured chip, probe banner + v0.49 live-sync status line and debounced auto-provisioning trigger |
| `ui/screens/ConversationScreen.kt` | debounced fetch (with the phone's newest NON-LOCAL_ONLY inbound/outbound bodies as local thread context) + full-width wrapped preview card; a card tap or “Insert into reply” fills the composer, persists the draft and **never sends** |
| `res/values/strings.xml`, `res/values-fa/strings.xml` | fa + en strings (RTL-safe), incl. the four v0.49 live-sync status lines |
| `app/src/test/java/com/autonomousone/messages/AiSuggestionsProtocolTest.kt` | JVM unit tests (URL/JSON/config/redaction/cache + probe URL and status mapping + blank-URL rule) |
| `app/src/test/java/com/autonomousone/messages/AiSuggestionsLiveConfigTest.kt` | v0.49 JVM tests: live-config URL/parse/status mapping + provisioning plan (manual values never overwritten) |
| `app/src/test/java/com/autonomousone/messages/AiSuggestionsThreadContextTest.kt` | v0.49 JVM tests: bank receipt on top is skipped; newest usable inbound/outbound win; no usable inbound → nothing sent; redacted toString |

## 9. Verification

```
./gradlew :app:testDebugUnitTest --tests '*AiSuggest*' --tests '*Webhook*'
./gradlew :app:assembleDebug
```

v0.49 adds `AiSuggestionsLiveConfigTest` (URL/parse/status/provisioning plan) and
`AiSuggestionsThreadContextTest` (privacy-safe context selection) to the same JVM run;
`WebhookPolicyTest` is unchanged and still proves the transmission gates the live sync
relies on. The debug APK is for device testing only.

The unit tests are pure JVM (no Robolectric, no network); the APK is a debug
build for device testing. End-to-end verification (signed-in backend, real
token, real inbound SMS, card present in the response) is a device-only step:
set the URL + token in Settings, tap Test connection, open a conversation with a
new inbound message, wait for the card, tap it, confirm the text appears in the
composer (editable) and **no SMS is sent**, then press Send yourself.
