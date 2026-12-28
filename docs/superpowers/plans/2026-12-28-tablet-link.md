# Tablet Link Implementation Plan (Messages app)

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development to implement this plan task-by-task.

**Goal:** Link the Messages app on a tablet to the phone, so it reads and answers the phone's messages in a separate space.

**Architecture:** A new `companion` package holds everything tablet-side: keys, pairing, API client, own Room database, sync engine, foreground sync service and UI. It ports the web client's protocol (`GMweb-API/web/src/lib`) to Kotlin. Existing gateway code changes only by guards that keep it off on a linked tablet.

**Tech Stack:** Kotlin 2.2, Compose Material3, Room 2.8.4, Tink 1.18.0, okhttp3 4.12, WorkManager; JUnit4 JVM tests, org.json.

**Spec:** docs/superpowers/specs/2026-12-28-tablet-link-design.md

## Global Constraints

- Package root `com.autonomousone.messages.companion`; path `app/src/main/java/com/autonomousone/messages/companion/`.
- Web reference (authoritative protocol behaviour): `/home/user/GMweb-API/web/src/lib/` and `/home/user/GMweb-API/docs/`. Port behaviour, including its fail-closed checks; do not invent wire formats.
- Device type string `ANDROID_TABLET`. minSdk 26. No new dependencies.
- `protocol/pairing-protocol-v1.json` stays byte-identical with `/home/user/GMweb-API/shared/pairing-protocol-v1.json`.
- Never log tokens, keys, message bodies, phone numbers or ciphertext.
- Secrets at rest only through the existing `utils/SecureStore.kt` pattern (Keystore AES).
- Pure logic lives in classes with no Android imports, tested on the JVM; Android glue stays thin.
- Never skip, delete or weaken an existing test. No model names in code, comments or commits.
- Every user-visible string exists in both `res/values/strings.xml` and `res/values-fa/strings.xml`. Persian: natural, short, ZWNJ where due, Persian digits, no em-dashes.
- The app behaves exactly as before when no link exists.

## Review Focus

- Two sync triggers at once (SSE + worker + foreground): one drain runs, no duplicates or skipped events.
- HTTP 401 from a proxy/captive portal or 5xx: must not wipe data. Only the server's own `invalid_device_token` / `device.revoked` unlinks.
- Process death between saving an outgoing message and the HTTP reply: retry reuses the same idempotency key and payload, one SMS.
- Alphanumeric sender (bank): reply box disabled, no command created.
- A device already enrolled as Primary or running the gateway tries to become a tablet: refused with an explanation, nothing changed.

---

### Task 1: ANDROID_TABLET in the shared contract and phone approval

**Files:** Modify `protocol/pairing-protocol-v1.json` (copy from GMweb-API), `security/PairingCapabilityContract.kt`, `security/PairingClient.kt`, `security/TrustedDeviceRegistry.kt`, `ui/screens/LinkedDevicesScreen.kt`; Test `PairingCapabilityContractTest` and its neighbours.

**Produces:** `PairingCapabilityContract.DEVICE_TYPE_ANDROID_TABLET = "ANDROID_TABLET"`; `ANDROID_TABLET_FORBIDDEN_CAPABILITIES = listOf("AI_SUGGEST", "MANAGE_DEVICES")`.

- [ ] Tests: JSON policy for ANDROID_TABLET equals Kotlin lists; `capabilitiesFor(ANDROID_TABLET, ["READ_OTP"])` = base + READ_OTP; `historyGrantFor(ANDROID_TABLET, true)` = FULL_HISTORY, `false` = FROM_NOW_ON; `capabilitiesAreValidFor` false with MANAGE_DEVICES or AI_SUGGEST or without SEND_MESSAGES; `isSupportedDeviceType("ANDROID_TV")` false.
- [ ] Implement. Everywhere the code compares with WEB_PWA to allow full history or treat as a normal (non-AI) device, a tablet behaves like WEB_PWA. In `approve`, replace the WEB_PWA-only history rule by a contract function `historyGrantAllowed(deviceType, grant): Boolean`.
- [ ] Approval dialog for a tablet: title "Link tablet?", text says the tablet will be able to read this phone's messages and send SMS from its lines, and can be unlinked at any time; sensitive categories and history choice stay as for browsers; stored `displayName` "Android tablet". New strings go to resources (en + fa).
- [ ] Commit.

### Task 2: Companion crypto

**Files:** Create `companion/crypto/GrantOpener.kt`, `companion/crypto/EventDecryptor.kt`, `companion/crypto/CommandEncryptor.kt`, `companion/crypto/CertificateVerifier.kt`, `companion/crypto/CompanionKeys.kt`, `companion/crypto/KeyStoreRows.kt` if needed; Test `companion/crypto/*Test.kt`.

**Interfaces (produces):**
```kotlin
data class SyncEvent(val sequence: Long, val eventId: String, val type: String, val aggregateId: String?,
  val messageId: String?, val ciphertext: String, val encoding: String, val schemaVersion: Int,
  val cryptoVersion: Int, val createdAt: Long, val revision: Long?, val sortKey: Long?)
data class PinnedPrimary(val deviceId: String, val rootSpkiB64: String, val webOrigin: String,
  val trustSequence: Long, val transcriptHash: String, val encryptionPublicKeyB64: String)
enum class KeyKind { CONVERSATION, ACCOUNT, HISTORY }
data class ContentKey(val kind: KeyKind, val keyId: String, val scope: String, val raw: ByteArray) // scope = conversationId or domain
sealed interface GrantResult { data class Installed(val key: ContentKey); data object ForOtherDevice; data object PriorPairing; data class Invalid(val reason: String) }
fun interface ContentKeyLookup { fun find(kind: KeyKind, keyId: String): ContentKey? }
sealed interface Decrypted { data class Ok(val payload: JSONObject); data class Locked(val reason: String); data class Invalid(val reason: String) }
class GrantOpener(privateKey: ByteArray /* raw 32 */, publicPoint: ByteArray /* 65 */, pinned: PinnedPrimary) { fun open(event: SyncEvent): GrantResult }
class EventDecryptor(keys: ContentKeyLookup) { fun decrypt(event: SyncEvent): Decrypted }
object CommandEncryptor { fun encrypt(recipientKeyB64: String, format: String?, type: String, idempotencyKey: String, payload: JSONObject): String }
object CertificateVerifier { fun verify(cert: JSONObject, expected: Expected, now: Long): String? /* null = ok, else reason */ }
interface CompanionKeys { val deviceId: String; val signingPublicB64: String; val encryptionPublicB64: String; fun sign(data: ByteArray): ByteArray /* wire format /pairing/complete accepts */; fun encryptionPrivateRaw(): ByteArray; fun wipe() }
```
- Port of `messageCrypto.ts`, `commandCrypto.ts`, `certVerify.ts` (deviceType must be ANDROID_TABLET), including v1/v2/v3 envelopes, the 113-byte wrapped length, trustSequence and binding checks, `eventCryptoPolicy.ts` versions.
- HPKE open: Tink `HpkePrivateKey` proto + `HybridDecrypt`, mirroring `MessageCrypto.wrapForDevice`.
- `AndroidCompanionKeys` (Android glue): software P-256 pairs, private parts in SecureStore, separate from `DeviceIdentity` aliases; deviceId `"tablet-" + 32 hex`.
- [ ] Tests: `protocol/message-crypto-v1.json` grant + message open to the vector payload; round trip with `MessageCrypto.encryptMessage/V2/V3` and `wrapForDevice`; v3 by history key and by live key; wrong conversation, tampered byte, wrong signature, other device → never Ok; older trustSequence → PriorPairing; missing key → Locked; `CommandEncryptor` output decrypts with the same algorithm as `gateway/CommandCrypto` (extract its pure part or do it with a JVM key); both raw-point and SPKI recipient keys; certificate tests: valid, expired, wrong type, swapped keys, bad root signature, each other binding.
- [ ] Implement, run, commit.

### Task 3: Phone mirror database

**Files:** Create `companion/data/PhoneMirrorDatabase.kt`, `companion/data/PhoneMirrorDao.kt`, `companion/data/MirrorEntities.kt`, `companion/data/MirrorProjector.kt`; schema export; Test `companion/data/*Test.kt`.

**Produces:** Room DB file `phone_mirror.db` v1 (pattern: `evechat/data/EveChatDatabase.kt`) with
- `mirror_conversations(conversationId PK, title, address, contactName, androidThreadId, preferredSimRef, preview, lastAt, unreadCount, lastSequence, metadataSequence, readAtMs, tombstone)`
- `mirror_messages(messageId PK, conversationId, direction, body, dateMs, status, address, contactName, read, clientMessageId, originCommandId, simRef, revision, sequence, locked, tombstone, rawEvent NULL /* event JSON kept only while locked */)`; index (conversationId, dateMs)
- `mirror_contacts(normalizedPhone PK, displayName)`
- `mirror_keys(kind, keyId, scope, wrappedKey, PK(kind,keyId))` (wrappedKey through SecureStore-style wrapping, unwrapped by an injected `KeyWrapper`)
- `mirror_outbox(clientMessageId PK, conversationId, recipient, body, simRef, idempotencyKey, payload, targetAgentId, commandId, state, errorCode, createdAt, updatedAt)`
- `mirror_meta(key PK, value)`

`MirrorProjector` is pure: `fun apply(event: SyncEvent, payload: JSONObject, current: MirrorMessage?): MirrorMessage?` and conversation equivalents, following `inbox.ts` / `replica-sync.ts` / `preferred-sim.ts` / `applyConversationMetadata`: higher revision wins, then higher sequence; partial payloads (status, read) merge into the existing row; deletes tombstone; absent fields never erase; explicit null clears preferredSim.
DAO exposes `observeConversations(): Flow<List<MirrorConversation>>`, `observeMessages(conversationId, limit): Flow<List<MirrorMessage>>`, `search(query)`, `observeUnreadTotal(): Flow<Int>`, `applyPage(rows, meta)` in one transaction, `wipe()`.
- [ ] Tests (JVM; SQL through sqlite-jdbc as existing `*SqlTest` files do): replay of the same page is a no-op; out-of-order revision ignored; status update keeps body; delete then late older create stays deleted; THREAD_READ sets unread 0 for older messages only; conversation title/contact fallback; alphanumeric senders keep separate identity.
- [ ] Implement, commit.

### Task 4: Link state, server client, pairing flow, companion guards

**Files:** Create `companion/CompanionState.kt`, `companion/net/CompanionApi.kt`, `companion/pairing/TabletPairing.kt`, `companion/CompanionUnlinker.kt`; Modify `gateway/GatewayService.kt`, `gateway/GatewayWakeOnSms.kt`, `gateway/RegistrationManager.kt`, `gateway/OutboxPoller.kt`, `gateway/EventUploader.kt`, `gateway/SecureCommandPoller.kt`, `receiver/BootGatewayReceiver.kt`, `MessagesApp.kt` (choose the few real choke points after reading them), and the outbox enqueue path; Test `companion/*Test.kt`.

**Produces:**
```kotlin
enum class LinkStatus { NONE, LINKED }
class CompanionState { val status: StateFlow<LinkStatus>; val isCompanion: Boolean; serverOrigin; deviceId; pinned: PinnedPrimary?; capabilities: Set<String>; token(): String? }
sealed interface ApiResult<out T> { data class Ok<T>(val value: T); data object Revoked; data object SnapshotRequired; data class Http(val status: Int, val code: String?, val retryAfterMs: Long?); data class Network(val cause: Throwable) }
class CompanionApi(baseUrl, token: () -> String?) // session, status, challenge, complete, sync(after), snapshotStart, snapshotNext, keyring, keyGrants(after), contactsEvents, ack, telemetry, phoneStatus, commandKey, createCommand, command(id), unlink, openSse
class TabletPairing { fun start(serverUrl: String): Flow<PairingStage> }  // Preparing, ShowCode(qrText, code, expiresAt), Verifying, Linked, Failed(reason)
object CompanionGate { fun blocksPrimaryRole(context): Boolean; fun linkBlocker(context): LinkBlocker? /* PRIMARY_ENROLLED, GATEWAY_ON */ }
```
- `CompanionApi` sends `Authorization: Device <token>`; `Revoked` only for 401 with body `error == "invalid_device_token"` or SSE `device.revoked`. HTTPS only (follow `GmwebServerProfile.normalize`).
- Pairing: POST session with `deviceType: "ANDROID_TABLET"`, verify transcript echo and hash, QR text `GMWEB:PAIR:1:<code>`, poll 2 s, verify certificate, sign challenge (`PairingProtocol.challenge`), complete, store token and pinned primary, then flip state.
- Guards: with `isCompanion` the gateway service does not start by any path, Primary enrollment is refused, no event/contact is enqueued or uploaded, no queue is pulled, startup cloud backfill is skipped.
- Unlink: DELETE linked-session best effort, then wipe DB, keys, token, state. Own SMS untouched.
- [ ] Tests with an in-process HTTP server (okhttp mockwebserver is not a dependency; follow the existing okhttp-tls/socket test helpers or `com.sun.net.httpserver`): full pairing happy path with a fake phone; substituted transcript rejected; expired; 401 of a different shape is not Revoked; guards: table test over every start reason; linkBlocker cases.
- [ ] Implement, commit.

### Task 5: Sync engine

**Files:** Create `companion/sync/PhoneMirrorSync.kt`, `companion/sync/KeySync.kt`, `companion/sync/SnapshotBootstrap.kt`; Test `companion/sync/*Test.kt`.

**Produces:** `class PhoneMirrorSync { val state: StateFlow<SyncUiState>; suspend fun sync(reason: String): SyncOutcome }` — `SyncOutcome(newIncoming: List<MirrorMessage>, caughtUp: Boolean)`; mutex: concurrent calls join/serialize, a call during a drain causes one more pass.
- Order: keyring, key grants, snapshot when none/invalid, delta pages, ack after commit, retry locked rows after new keys. Port the page validations of `snapshot-sync.ts`, `replica-sync.ts`, `key-sync.ts`. Cursor and rows commit in one transaction. `SnapshotRequired` or generation/version change restarts the snapshot and keeps outbox, keys and contacts. An unfinished snapshot resumes by token/cursor.
- `newIncoming` contains only incoming, unread, delta (not snapshot) messages.
- [ ] Tests with a fake api: 250-message snapshot over 3 pages interrupted after page 2 resumes; drop in the middle of delta gives no loss and no duplicate; same page twice; message before its key grant becomes readable after the grant; generation change; revoked → unlink and wipe; 5xx keeps everything.
- [ ] Implement, commit.

### Task 6: Sending through the phone

**Files:** Create `companion/send/PhoneLineSender.kt`, `companion/send/PhoneLines.kt`, `companion/send/SendStatus.kt`, `companion/send/OutboxWorker.kt`; Test `companion/send/*Test.kt`.

**Produces:** `suspend fun PhoneLineSender.send(conversationId, body, line: LineChoice): SendAdmission` (`Queued(clientMessageId)`, `Rejected(reason)`), `suspend fun flush()`, `suspend fun markRead(conversationId)`, `suspend fun retry(clientMessageId)`, `suspend fun discard(clientMessageId)`; `PhoneLines.observe(): Flow<PhoneLinesState>` (lines from telemetry, default, freshness, phone presence).
- Port `App.tsx` send/`prepareEncryptedCommand`, `commandOutbox.ts`, `simSelection.ts` (`resolveSimRouting`), `sendReadiness.ts`, `sendEvidence.ts`. Payload keys: type, phone, body, clientMessageId, simRef?, androidThreadId?. targetAgentId from command-key.
- Admission writes text to `mirror_outbox` first; encryption happens when the command key is reachable, then payload + idempotencyKey are saved before HTTP and never regenerated. 429 and network errors retry with backoff (WorkManager, network constraint); 4xx other than 408/425/429 fail visibly.
- State shown: Waiting for connection, Waiting for phone, Phone is sending, Sent, Delivered, Failed. The outbox row is replaced by the synced message with the same clientMessageId.
- [ ] Tests: crash after save before reply → same key and bytes; lost response then replay → one command; pinned SIM inactive → Rejected, no fallback; alphanumeric recipient rejected; status precedence; COMPLETED command alone never shows Delivered; missing SEND_MESSAGES rejected.
- [ ] Implement, commit.

### Task 7: Link screen on the tablet

**Files:** Create `companion/ui/LinkToPhoneScreen.kt`, `companion/ui/LinkToPhoneViewModel.kt`; Modify `navigation/Screen.kt`, `navigation/AppNavigation.kt`, `ui/screens/SettingsScreen.kt`, `AndroidManifest.xml` (telephony feature required=false), onboarding so a device without telephony can pass; strings en/fa. QR drawing: check for a generator already on the classpath; otherwise a small pure Kotlin QR encoder with tests (text is short, alphanumeric mode).

- Not linked: server address (prefilled if known), one button, then QR + 10-character code + countdown + steps "On the phone: Settings, Linked devices, scan". Expired → new code button. Linked: server, linked since, unlink with confirmation that names what is deleted and what stays. Blocked (Primary/gateway on): explain and link to the gateway screen.
- [ ] Tests: view model state transitions; QR encoder against a known matrix or decode check.
- [ ] Implement, commit.

### Task 8: Two tabs, phone conversation list and thread

**Files:** Create `companion/ui/MessagesSpaceTabs.kt`, `companion/ui/PhoneConversationListScreen.kt`, `companion/ui/PhoneThreadScreen.kt`, their view models, `companion/ui/LinePicker.kt`; Modify `HomeScreen.kt` (tab host only), `BottomNav.kt` (unread adds phone unread when linked), navigation; strings en/fa.

- Tabs only when linked; last tab remembered; own search and unread per tab. List: title, preview, time, unread, search, first-sync progress, empty, locked, offline banner with last-seen time. Thread: reuse existing bubble/date/composer components where they accept plain data; pagination; status text from Task 6; line picker showing the phone's SIMs (default preselected) and "This tablet"; queued message actions retry/delete; opening marks read through `markRead` only when MARK_READ is granted.
- Tablet line (spec rule 7): choosing it opens a confirmation, then navigates to `Screen.Conversation`/`createNewRoute` of this device with the text as draft, selects the tablet tab on return, and creates nothing in the phone space. Disabled with a reason when the tablet has no SMS line.
- [ ] Tests: view-model logic for tabs, search, line choice, hand-off target, disabled reasons, offline copy.
- [ ] Implement, commit.

### Task 9: Realtime and notifications when closed

**Files:** Create `companion/sync/PhoneLinkService.kt`, `companion/sync/PhoneLinkWorker.kt`, `companion/sync/SseClient.kt`, `companion/notify/PhoneMessageNotifier.kt`; Modify manifest (foreground service type `remoteMessaging` + its permission), `BootGatewayReceiver`/new boot hook, `MessagesApp.kt`, `MainActivity` deep link; strings en/fa.

- Foreground service holds `GET /api/v1/sse`; `sync.available` → `sync()` then flush outbox; backoff 1 s to 5 min with jitter, reconnect on network change; a 15-minute periodic worker and app resume are the fallback. Runs only when linked, restarts after boot/update, stops on unlink.
- Notification per phone conversation on its own channel "Phone messages", labelled as from the phone, private on the lock screen, tap opens the phone thread; none for the open thread; cancelled when read on the phone. No notifications from the first snapshot. Respect `POST_NOTIFICATIONS`.
- [ ] Tests: SSE parser (split chunks, comments, revoked), backoff, notify policy (open thread, already read, snapshot, dedupe by messageId).
- [ ] Implement, commit.

### Task 10: Docs, version, whole-suite check

**Files:** `docs/tablet-link.md` (how it works, how to link, real-device test list for a dual-SIM phone and a tablet, known limits), CHANGELOG/release notes if the repo has them, version bump to 3.12.0 / versionCode 192 in `app/build.gradle.kts`.

- [ ] Run `./gradlew testDebugUnitTest assembleDebug compileDebugAndroidTestKotlin lintDebug`; fix; commit.
