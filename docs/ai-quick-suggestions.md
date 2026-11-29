# GOD AI quick suggestions in the Messages app — v0.44

Feature ID: `app-suggestion-chips` (Android side of GOD AI's
`POST /api/v1/app/suggestions`). Contract source:
`god-ai/docs/delivery/v044-app-quick-suggestions.md` §Android.

Status: implemented in the current app build (**versionName 3.11.4,
versionCode 162**, branch `feature/xr-ga-008-ai-device`). Additive only: the
existing `/cN` quick replies and notification quick-reply actions are untouched.
This document is the app-side source of truth for the feature.

---

## 1. What the operator sees

When the feature is configured **and** the open conversation has at least one
inbound (received) SMS, a compact row appears above the message composer:

```
پیشنهاد GOD AI  [↻]  [ به‌روزرسانی اشتراک … ] [💳 کارت اعتباری …]
```

* label: «پیشنهاد GOD AI» (English: "GOD AI suggestion");
* a refresh icon (or a small spinner while a fetch is in flight);
* one tappable suggestion chip per returned suggestion: the reply text excerpt
  (max 40 characters, direction resolved by the platform bidi algorithm, so a
  Persian body renders RTL inside an otherwise-English UI and vice versa);
* a small card icon when the backend attached a bank card to the suggestion.
  The badge says only that a card is included — the masked digits stay in the
  suggestion data class (`cardMasked`) and are not painted in the chip.

**Tapping a chip sends the FULL text immediately** through the conversation
screen's existing `ConversationViewModel.sendMessage(threadId, phone, message)`
path — the same optimistic-bubble, delayed-send, SIM-preference and segment
machinery the Send button uses. No SMS logic is duplicated in the AI row. After
the send, the app POSTs the suggestion id to `.../sent` (fire-and-forget) and
shows the snackbar «پیشنهاد GOD AI ارسال شد». The tapped chip disappears and is
not offered again for the same inbound message until the newest inbound changes
or the user refreshes.

There is **no long-press** action in this build; the chip is send-only.

## 2. Human approval, not automation

GOD AI remains human-in-the-loop. The app:

* never sends a suggestion on its own;
* never sends the last suggestion automatically when a message arrives;
* never retries a send; a failed SMS is the normal send path's failure and is
  reported by the normal bubble/status UI;
* drops any suggestion with `needs_human = true` (GOD AI itself abstained):
  `AiSuggestionsProtocol.sendable()` filters those rows so they can never be
  shown as a one-tap reply.

The tap is the approval. Nothing leaves the phone until then.

## 3. What leaves the phone, and when

Requests go **only** to the HTTPS base URL configured in Settings → GOD AI
(default `https://evechat.rooteam.ir/god-app`), and only while the conversation
screen is composed/visible:

| Request | Body | When |
|---|---|---|
| `POST <base>/api/v1/app/suggestions` | `{"phone": "<conversation number>", "last_message_id": "<newest inbound id>"}` — the id is optional and omitted when unknown | screen opened, newest inbound changed, or refresh tapped — after an 800 ms debounce |
| `POST <base>/api/v1/app/suggestions/{id}/sent` | empty body | once per human tap, after the SMS send call |

What is sent: **the phone number of the open conversation** (the backend needs
it to resolve the SMS conversation) plus the optional provider message id. No
message body, no contact name, no token in the body, no device identifiers.

Request metadata also leaves (IP address, TLS). **Never sent:** other
conversations, SMS bodies, attachments, the bearer token (it is only in the
`Authorization` header), and no phone number/message text/token ever appears in
logcat — `AiSuggestionsClient` logs only a class-level event and an HTTP status
or the exception class name.

The response can contain the **full bank-card number** inside the suggestion
text (backend card-rotation behaviour). That text lives only in memory, in the
optimistic outbound SMS after the operator taps, and — at most — in the encrypted
last-suggestion cache (see §5). It is never logged and never written in
plaintext.

## 4. Settings (Settings → GOD AI)

| Control | Meaning |
|---|---|
| **Enable reply suggestions** | master switch, default OFF (opt-in) |
| **Server address** | raw base URL; must start with `https://`; a trailing slash is stripped; the `/api/v1/…` paths are appended by the app. Default `https://evechat.rooteam.ir/god-app` |
| **Access token** | bearer token issued for this phone. Write-only in the UI (an existing value is never shown back), stored encrypted with the Android Keystore, never logged |
| **Save** | persists switch/URL/token; shows a toast |
| **تست اتصال / Test connection** | one real HTTPS POST to the suggestions route using a reserved test number (`+10000000000`). It distinguishes "server reachable + token accepted", "token rejected" (401/403), "network error" and an unexpected status. It sends **no** SMS, contains no customer data, and no dedicated health route is used (the backend has none for the app). |

Configuration is considered **configured** only when all three hold:
enabled **and** a token is stored **and** the base URL is a real
`https://` URL (`AiSuggestionsPreferences.isConfigured`). Until then the
conversation row is not composed at all and no request is ever attempted.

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
* The UI never displays the saved token again (leak-by-shoulder mitigation); the
  field is `PasswordVisualTransformation` while typing.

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
* The "test connection" request uses a fake test number; a backend that rejects
  the number with `400` is reported as "server answered unexpectedly (HTTP 400)"
  even if the token is valid. The test proves reachability, not full correctness.
* Suggestions are per-inbound-message; there is no proactive suggestion for a
  conversation whose last message is outbound (nothing to reply to).
* The optional `last_message_id` hint is sent in string form (the backend's
  external message id). If the backend expects a different JSON type and answers
  `400`, the client retries once **without** the hint; the backend then resolves
  the newest inbound itself.
* A tapped suggestion is hidden locally for that inbound; a manual refresh can
  bring it back if the backend still returns it.
* Two-segment (`segments > 1`) suggestions are shown as one chip but consume two
  SMS segments when sent — the normal composer segment accounting still applies.
* Debug builds are debug-signed; a release install needs the real release
  keystore. No device install/uninstall is performed by the build step.
* Single backend replica caveat (rate limiting and the suggestion TTL cache are
  in-memory) is documented on the GOD AI side, not by the app.

## 8. Code map

| File | Responsibility |
|---|---|
| `messaging/AiSuggestionsProtocol.kt` | pure JVM logic: URL building, tolerant response mapping, `needs_human` filter, request body, encrypted-cache payload, safe `toString` redaction |
| `messaging/AiSuggestionsPreferences.kt` | SharedPreferences settings, Keystore-encrypted token/cache, `isConfigured` (no decrypt) |
| `messaging/AiSuggestionsClient.kt` | `HttpURLConnection` fetch/feedback/probe, IO dispatcher, timeouts, class-only logs, quiet failures |
| `ui/screens/SettingsScreen.kt` | «GOD AI» settings section (switch, URL, token, Save, Test connection) |
| `ui/screens/ConversationScreen.kt` | debounced fetch + chip row + tap-to-send via the existing ViewModel send path + feedback + snackbar |
| `res/values/strings.xml`, `res/values-fa/strings.xml` | fa + en strings (RTL-safe) |
| `app/src/test/java/com/autonomousone/messages/AiSuggestionsProtocolTest.kt` | JVM unit tests (URL/JSON/config/redaction/cache) |

## 9. Verification

```
./gradlew :app:testDebugUnitTest --tests '*AiSuggest*'
./gradlew :app:assembleDebug
```

The unit tests are pure JVM (no Robolectric, no network); the APK is a debug
build for device testing. End-to-end verification (signed-in backend, real
token, real inbound SMS, card present in the response) is a device-only step:
set the URL + token in Settings, tap Test connection, open a conversation with a
new inbound message, wait for the chip, tap it, confirm the SMS and the
`/sent` feedback in the GOD AI counts-only audit.
