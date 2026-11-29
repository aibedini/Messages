# GOD AI quick suggestions in the Messages app — v0.44 (settings UX revised in v0.45)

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

Requests go **only** to the HTTPS base URL typed by the operator in
Settings → GOD AI. There is **no compiled-in default address** (v0.45 owner
feedback: the prefilled address was removed); until the operator saves one,
`isConfigured` is false and nothing is sent. A value already stored by an older
build keeps working unchanged. Requests exist only while the conversation screen
is composed/visible:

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
| **Server address** | raw base URL typed by the user — **no prefilled default**; must start with `https://`; a trailing slash is stripped; the `/api/v1/…` paths are appended by the app. When the switch is ON an empty/invalid address is rejected inline, but other settings still save (Configured stays false). |
| **Access token** | bearer token issued for this phone. When one is stored the field is a **locked read-only mask** («••••••••», never the real token) with «تغییر توکن» / «حذف توکن» actions; changing it unlocks an empty password field whose hint says "empty = keep the current token". Stored encrypted with the Android Keystore, never logged. On save the field returns to the masked state and a compact «توکن ذخیره شد» line confirms it. |
| **Save** | persists switch/URL/token; shows a compact inline confirmation (no toast). |
| **تست اتصال / Test connection** | one real HTTPS POST to the dedicated `POST <base>/api/v1/app/probe` route with the usual bearer and an empty JSON body. The backend answers 200 `{"ok":true,"configured":true}` for a valid token, 401 for a rejected token, 503 when it has no app token configured. The result renders as ONE status card below the fields: green check «اتصال برقرار است و توکن معتبر است», red shield «توکن رد شد؛ توکن را بررسی کنید», amber «سرور در دسترس نیست؛ آدرس/اینترنت را بررسی کنید», neutral for disabled/not-configured and for unexpected HTTP statuses (shown with the code). No phone number and no conversation data are sent; the old fake-phone suggestions probe was removed. |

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
* The "test connection" request hits the dedicated `/api/v1/app/probe` route and
  proves reachability + token acceptance only (200/401/503); a 404 means the
  deployed backend predates v0.45 and is shown as an unexpected status with its
  HTTP code. The test sends no phone number and touches no conversation data.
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
| `messaging/AiSuggestionsProtocol.kt` | pure JVM logic: URL building (suggestions/feedback/probe), probe HTTP status mapping, tolerant response mapping, `needs_human` filter, request body, encrypted-cache payload, safe `toString` redaction, "no compiled-in default URL" normalisation |
| `messaging/AiSuggestionsPreferences.kt` | SharedPreferences settings, Keystore-encrypted token/cache, `isConfigured` (no decrypt) |
| `messaging/AiSuggestionsClient.kt` | `HttpURLConnection` fetch/feedback/probe (`POST /api/v1/app/probe`, empty `{}` body), IO dispatcher, timeouts, class-only logs, quiet failures |
| `ui/screens/SettingsScreen.kt` | «GOD AI» settings section: switch, user-typed URL, masked saved-token state + change/remove, Save, Test connection, configured chip and probe status banner |
| `ui/screens/ConversationScreen.kt` | debounced fetch + chip row + tap-to-send via the existing ViewModel send path + feedback + snackbar |
| `res/values/strings.xml`, `res/values-fa/strings.xml` | fa + en strings (RTL-safe) |
| `app/src/test/java/com/autonomousone/messages/AiSuggestionsProtocolTest.kt` | JVM unit tests (URL/JSON/config/redaction/cache + probe URL and status mapping + blank-URL rule) |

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
