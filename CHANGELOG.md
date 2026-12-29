# 🧾 Changelog

All notable changes to **Messages** are recorded here. Every release tag gets a matching
`## vX.Y.Z` section; the release workflow publishes that section as the GitHub Release body.

> ✍️ **Before tagging:** add a `## vX.Y.Z — YYYY-MM-DD` section with emoji and bold feature names.
> The workflow extracts it verbatim; if it is missing, it falls back to the commit list.

---

## v3.12.0 — 2026-12-28

### 📱 Link a tablet to your phone

- **Your phone's messages on a tablet.** Link a tablet from **Settings → Link to phone** by
  scanning its code on the phone. Its **Phone** tab shows the phone's conversations; the tablet's
  own SMS stay apart.
- **Send from either SIM of the phone**, or move a reply to the tablet's own line.
- **Notifications for phone messages**, also with the app closed and after a restart.
- **You choose what the tablet may read**: history, contacts, one-time codes and bank messages are
  granted on the phone when you approve.
- **A code never travels in a conversation preview.** When the phone republishes a conversation,
  the preview is left out if its last message is one the tablet or browser may not read.
- **Changing a tablet's permissions with Manage takes effect on the tablet**, including removing
  contacts. Messages it could already read stay readable.
- **Unlinking on the tablet** does not remove it from the phone's list; the dialog now says to
  remove it there too.
- Needs GMweb server 0.22.0 and this version on both devices. Text only, and without Firebase push,
  so messages can arrive late while the tablet sleeps. See `docs/tablet-link.md`.

---

### 🎯 A chosen SIM stays chosen

- **A send that names a SIM is never moved to the default line.** If that SIM cannot be found, the
  message is not sent.
- **The SIM you chose for a conversation now reaches linked devices**, including choices made
  before this update.

---

### 🛠️ Uploads and calls

- **Large contact books upload again**, split into parts the server accepts.
- **A message held back by a call is no longer marked as failed** while it waits to be sent again.
- **A sender you keep on this phone only, with a name instead of a number, is no longer uploaded**
  by the history upload or its repair pass.
- **Contact photos upload in the background**, so they never hold new messages back.
- **A number you keep on this phone only is matched however it is spaced.**

---

## v3.11.33 — 2026-12-27

### 🔑 A saved device key is used right away

- **Saving a new device key no longer needs a Force stop.** The gateway screen and the running
  service each kept their own copy of the key, so the service went on sending the old one and
  GMweb answered `HTTP 401`. There is now one copy for the whole app.
- The same applies to the webhook secret, the registration secret and the gateway token, and the
  LAN REST server now checks each request against the current API key.

---

## v3.11.32 — 2026-12-26

### 📨 Send results are read correctly again

- **The app no longer reads every send result as `0`.** The SMS and MMS status receivers asked for
  Android's result code after `goAsync()`, which always answers `0`. A successful SMS was recorded
  as "send status unknown", and real failures (radio off, no service, rate limit) lost their reason.
- **A delivery report no longer overwrites the recorded send result** and its failure reason.
- Messages sent before this update keep the status already recorded for them.

---

## v3.11.31 — 2026-12-15

### 🎯 Fewer false positives in the spam shield (MSG-GA-002)

- **`وام` (loan) and `سهام` (shares) now match only as whole words.** The live backfill caught
  `میخوام` ("I want") being read as a loan and `شرکت سهامی بیمه ایران` ("Insurance Company of
  Iran") as a stock offer. `وام ۵ ساله`, `وام‌ها` and `سهام ارزشمند` still count; `میخوام`,
  `نوامبر`, `وامها` and `سهامی` no longer do. Every other phishing phrase is unchanged.
- **Invoices and insurance notices are service updates, not ads:** `فاکتور`, `مبلغ خرید`,
  `وصول` and `بیمه نامه` now get the same service-update discount as `سفارش شما`/`رهگیری`, so a
  store invoice with a link or an insurance premium receipt with a status link is no longer
  quarantined.
- Loan and investment advertisements (`وام ۵ ساله …`, `صندوق سهام ارزشمند … ipgd.ir/tpl`) are
  still Spam at NORMAL.
- **Upgrading re-judges existing messages once** (algorithm version 3): installs coming from
  v3.11.30 clear only the derived classification tables and rerun the Smart Categories backfill,
  so conversations mis-filed by the old substring rule return to the Inbox; messages, manual spam
  flags, blocks and AI grants are untouched.
- Shared algorithm fix with GOD AI 0.66.x (`MSG-GA-002`); purely local, no network.

---

## v3.11.30 — 2026-12-15

### 🛡️ Promotional campaigns like Filimo / Tapsi Food now land in Spam (MSG-GA-002)

- **The on-device spam shield understands the campaigns Iranian services actually send:**
  bare-domain links (`r.filimo.com/fsb`, `tpfd.ir/pqAUVQ`, `zaya.io/frs`, `b2n.ir/yj1892`,
  `u.sha.tel/1hwbyq`), campaign short links, `تخفیف ویژه` / `تخفیف بیشتر` and percentage
  discounts, plus new call-to-action verbs (`بگیر`, `بخر`, `تماشا`, `استفاده کنید`, …).
- **Bulk-ad footers only count when they prove a campaign.** `لغو 11` / `لغو تبلیغات` /
  `پیامک تبلیغاتی` adds a signal only when the same message also carries a link and promo copy;
  a plain “Reply STOP to unsubscribe” sale stays a Promotion.
- **Existing ads are reclassified once after the upgrade:** the app clears only its derived
  category tables (never messages, manual spam flags, blocks or AI grants) and re-runs the
  checkpointed Smart Categories backfill on an IO thread at start-up.
- **A weak transaction reading no longer hides an installment-sale ad:**
  `خرید قسطی … b2n.ir/yj1892` is filed as Spam, while banks’ strong money-movement messages
  (واریز/برداشت/موجودی/تراکنش), OTPs, tracking updates and known contacts keep their existing
  priority.
- Shared algorithm with GOD AI 0.66 (`MSG-GA-002`); purely local, deterministic, no network.

---

## v3.11.29 — 2026-12-13

### 📤 Sent messages reach GOD AI live

- **Every outgoing SMS is now reported the moment the radio accepts it** (signed event
  `sms_sent`): typed in the app, picked from a suggestion, a notification reply, a scheduled
  message, or sent from the web/gateway. Before this, only received messages were live.
- A message that was not sent is never reported; an ambiguous modem answer is reported as
  `unverified`. Archived, hidden-from-web and blocked conversations stay on the phone.
- Needs GOD AI 0.62.0; an older server rejects the event and nothing else changes.
- Still best effort: a message sent while the phone has no internet is not retried.

---

## v3.11.28 — 2026-12-06

### 📜 Full history upload no longer stalls at 0 / 404k

- **Bound every provider page locally.** Some Telephony providers ignore the
  `limit=` URI parameter and return the whole mailbox. The uploader now closes the
  cursor after `PAGE_SIZE` (500) rows, so `processed` and the durable cursor advance
  page by page instead of waiting for the entire 404,560-message mailbox.
- **Leaving and reopening Settings resumes from the last completed page**, not from
  zero; previously the cursor was only saved after the whole giant first page.
- Privacy filtering and the signed `/history` contract are unchanged.

---

## v3.11.27 — 2026-12-06

### 🔄 GOD AI live webhook + full SMS history

- Auto-provisions the Gateway live webhook from the GOD AI token
  (`GET /api/v1/app/live-config`), and adds the one-time/resumable
  **Full history sync** to `/god-webhook/history`.
- Filters LOCAL_ONLY (OTP/bank), archived and hidden-from-web messages before upload;
  progress is counts-only and survives leaving Settings.

---

## v3.11.26 — 2026-11-30

### 📦 Installable upgrade package

- **Fixes “App not installed” on existing installs.** The branch builds were `-debug` versionCode 183
  (debug-signed); the 3.11.23 GitHub asset was versionCode 181 and release-signed, so Android rejected
  it for both downgrade and signature mismatch. This build is versionCode **184** and is published in
  two variants: a **debug-key** APK for existing debug installs and a normal **release-key** APK.
- Upgrade in place preserves messages, settings and the SMS role; no uninstall is needed when the
  signer matches.
- Includes the GOD AI composer-only fix, the 3.11.24 hidden-conversation webhook privacy fix and the
  3.11.25 auto-provisioning/thread-context work.

---

## v3.11.23 — 2026-11-29

### ✍️ GOD AI suggestions only fill the composer

- **No send from a suggestion card.** Tapping a GOD AI suggestion (or “Insert into reply”) now only
  copies the full text into the message box and persists it as a draft. The normal Send button is
  the only way to send; nothing is auto-sent.
- **Tap-to-send removed.** The card’s Send button and the direct `sendMessage` path were removed, so
  the 3.11.20 one-tap chip behavior cannot return.
- **Editable before sending:** the operator can change the text, re-read it, then press Send.
- **Web companion:** the web/GOD AI suggestion picker must likewise insert into its composer and
  never call a send endpoint; this Android build can only guarantee the phone side.

---

## v3.11.19 — 2026-11-29

### ↩ Home tab survives a conversation round-trip

- **Open a conversation from Unread → Back stays on Unread**, not All. The active Home tab
  (All / Unread / Archived / Spam) now lives in `HomeViewModel`, which survives the pushed
  conversation destination.
- **The Smart Category chip survives too** (e.g. Promotions stays Promotions after Back).
- No database or message state is involved; this is only screen state retention.

---

## v3.11.18 — 2026-11-29

### 🧹 Spam is quarantine-only + bulk actions

- **Marking spam no longer blocks the sender.** It only moves the conversation to the **Spam**
  folder; **no message is deleted**. Blocking remains a separate explicit action.
- **Immediate move:** the conversation leaves the Inbox/Archived list at once and appears under
  **Spam**. An archived conversation is unarchived when marked spam.
- **No noise:** a spam-marked conversation contributes **zero to the unread badge** and posts **no
  notification** for new messages, even though the sender remains unblocked.
- **Select all:** in selection mode the top bar now has a **Select all** action, plus a bulk
  **Mark selected as spam** action. It respects the current tab, search and category.
- **No delete / no unblock:** Not-spam returns the conversation and never removes a manual block.

---

## v3.11.17 — 2026-11-29

### 🚨 Manual spam + message-style learning

- **Mark as spam anywhere:** the Home row **3-dot menu** now offers it in the Inbox, **Archived** and
  Spam folders; the conversation’s **3-dot menu** offers it too. Reporting blocks the sender, moves
  the conversation to **Spam**, and unarchives it if needed.
- **Style learning, not just sender learning:** reporting a message stores **hashed meaningful
  tokens and URL domains** from its body (never the raw body). A new sender ID running the same
  campaign copy can therefore be caught.
- **App-install / referral ads:** app-store links, “کافه بازار/مایکت”, “نصب اپلیکیشن”, referral codes
  and suspicious TLDs now add to the score.
- **Clear learned patterns** also clears the style fingerprints.
- **Important for existing installs:** messages received before this version are not re-judged
  automatically. Use **Settings → Messaging → Spam filter → Re-scan existing messages** once.
- **Version note:** the Spam tab, manual action and level/rules screen were introduced in 3.11.15
  and 3.11.16; 3.11.14 did not have them.

---

## v3.11.16 — 2026-11-28

### 🎛️ Spam filter controls + adaptive learning

- **Filter levels:** **Off** (manual rules only), **Normal** (strong ad/phishing patterns), and
  **Strict** (more suspicious messages quarantined for review). The level is local and applies to
  new messages immediately.
- **Custom rules:** add rules for **sender contains**, **any short code**, **keyword**, **phrase**,
  **contains a link**, or an advanced **regex** pattern. Each rule moves matching received messages
  to **Spam**; rules can be deleted.
- **Adaptive sender learning:** reporting spam or manually blocking a sender teaches a local sender
  pattern (never the message body). Future look-alike senders get a score boost; **Not spam** and
  unblocking forget the pattern.
- **Re-scan existing messages:** after changing the level or rules, one action clears the derived
  categories and re-judges stored conversations in the background. Messages, blocks, preferences and
  AI grants are untouched.
- **Settings entry:** Settings → Messaging → **Spam filter**.
- **Privacy:** all rules, levels and learned sender keys stay on the phone; no message body leaves the
  device and there is no spam-reputation server.

---

## v3.11.15 — 2026-11-28

### 🗂️ Spam and Archived are separate folders

- **Spam is now a Home tab**, not a category chip. It lists every conversation the heuristic or the
  user put in Spam, while **Archived** stays a spam-free list of deliberately archived conversations.
- **Know who flagged it:** each Spam row is badged **Auto-filtered** or **Reported**; an archived spam
  row also shows **Archived**.
- **Direct Not spam:** the row’s 3-dot menu returns an auto- or user-reported conversation to the
  Inbox and teaches the filter to leave it alone.
- **Direct Unarchive:** archived spam keeps its Unarchive action inside the Spam folder (menu or
  swipe), with the same confirm/undo flow as the Archived tab.
- **Category chips** are now Personal / OTP / Transactions / Promotions only; Spam is always one tap
  away as a folder.

---

## v3.11.14 — 2026-11-28

### 🛡️ On-device spam shield

- **Automatic spam category:** a **service sender** (short code or alphanumeric originator) plus
  promotional/phishing language plus a **link or call-to-action** now files the conversation under
  **Spam** — no cloud, no account, no message content leaving the phone.
- **Quiet by default:** a message auto-filed as spam does **not** post a notification. OTP and
  transaction messages are classified first, so bank receipts and verification codes are never
  silenced by a stray word.
- **Persian + English patterns:** discounts, “free”, prizes, loans, crypto, card/dynamic-password
  requests, Telegram/short links and “click/register/buy” actions.
- **Not spam is learned:** pressing **Not spam** pins the conversation to **Personal**; the automatic
  heuristic cannot re-file it, and notifications resume. The override can be reset from
  Conversation Info.
- **Known contacts are never spam**, even when they forward an advertisement.
- **Conservative by design:** a plain discount campaign stays in **Promotion**; only **received**
  messages can be auto-spam (a sent advertisement never hides your own conversation); order/payment/
  tracking updates and bank security warnings are excluded; nothing is ever deleted.

---

## v3.11.13 — 2026-11-25

### 📞 SMS during a phone call

- **Use the call's own line:** if you did not pin a line for the conversation, a message sent during a
  call now goes out on the SIM carrying that call instead of the system-default SIM (which a
  single-radio phone cannot use while the other SIM is on a call).
- **Correct dual-SIM call detection:** the phone now scans the active subscriptions for a non-IDLE
  call state. Previously, the sending SIM reporting `IDLE` was treated as proof that the call was on
  the *other* SIM, which could hold a perfectly valid VoLTE/LTE send.
- **Held messages keep their line:** a message queued behind a call remembers the resolved SIM and is
  released on that same line when the call ends, not re-routed through the system default.
- **Explicit choices still win:** a sticky conversation SIM, a per-message SIM, or the global SIM
  preference is never silently overridden; if that line is blocked by a call, the message waits.

> 📡 **Incoming SMS:** the app has no call-state gate on the receive path. Delivery during a call
> depends on the carrier supporting SMS over IMS (VoLTE). On a 2G/3G call the network cannot deliver
> an SMS until the call ends; if it still does not arrive after hang-up, the issue is outside the
> app (carrier or default-SMS-app state).

---

## v3.11.12 — 2026-11-24

### 🏷️ Sender naming contract

- **`senderKind`** now travels with every message/conversation event: `PHONE`, `SHORT_CODE`,
  `ALPHANUMERIC` or `UNKNOWN`.
- **`displayNameSource`** distinguishes a real **CONTACT** name from an **ADDRESS** fallback, and
  **`namingVersion`** versions the contract.
- **Machine-readable spec:** [`protocol/sender-naming-v1.json`](protocol/sender-naming-v1.json)
  defines the consumer precedence **USER > CONTACT > DIRECTORY > ADDRESS**.
- **No more silent name downgrades:** an `ADDRESS` fallback must never overwrite a user, contact or
  directory name — the exact path that turned a known bank into *“Unknown conversation”*.
- **Test fix:** the preferred-SIM privacy test no longer uses Base64 substring checks (a collision,
  not a leak); the payload-shape fixture includes the new naming fields.

---

## v3.11.10 — 2026-11-24

### 🕵️ Hide from web

- **3-dot menu + contact actions:** hide or show a conversation/contact on the GMweb companion.
- **Web copy removed:** hiding queues a `CONVERSATION_DELETED` event so the conversation and its
  messages disappear from the web replica.
- **Future events suppressed:** messages, conversation upserts, SIM-preference changes and suggestion
  feedback for a hidden conversation never enter the cloud outbox.
- **Contacts excluded:** hidden numbers are omitted from contact snapshots and published as deleted.
- **Reversible locally:** pending rows are retained with a private `HIDDEN_FROM_WEB` marker and are
  restored when you show the conversation again.
- **AI scope safety:** hidden conversations are never offered as AI-device grants.
- **Clearer diagnostics:** the retained historical backlog is labeled separately from live failures.

### 🩹 Fix

- **Lint-clean snackbars:** strings are resolved at composition instead of calling
  `context.getString` from a composable scope.

---

## v3.11.8 — 2026-11-24

### 🔐 Per-conversation AI grants + scope (PR #24)

- **`KEY_GRANT` / revoke per conversation:** HPKE-wrapped to the AI device key and signed by the
  phone’s **ECDSA P-256** trust root, with a monotonic `scopeSequence`.
- **Room v30:** new `linked_device_scope_*` tables and migration, with atomic scope updates.
- **Scope screen:** account-wide or an explicit conversation list; sensitive/`LOCAL_ONLY` threads are
  never listed or grantable.
- **Revocation lifecycle:** pause all access, revoke one conversation, sensitive reclassification,
  and single-device unlink hooks.
- **Existing protections stay:** capability contract, biometric approval, and `SEND_MESSAGES` never
  granted to AI devices.

---

## v3.11.7 — 2026-11-23

### 💾 Export every conversation (for real)

- **Per-thread `_id` paging** replaces the multi-column keyset that a device provider silently
  ignored; the old code could report *“500 messages in 1 conversation”* as success.
- **Hard completeness check:** if fewer messages are read than the provider reported, the archive is
  **discarded** and the export fails with both counts.
- **Same check for XML backups** — no more plausible-looking truncated files.
- **Regression test:** a 500-of-50,000 read must throw.

---

## v3.11.6 — 2026-11-22

### 📈 Streamed backup & export with real progress

- **Staged XML backup:** rows are written to a private staging file, then `<smses count>` is emitted
  from what was actually written, and copied bytes are verified.
- **Streamed JSON export:** one conversation at a time; no whole-inbox `JSONObject` tree and no OOM
  on 40–50k messages.
- **Live progress + cancel:** rows, bytes, percent and a working cancel path in Settings → Data tools.
- **Process-scoped operations:** leaving Settings no longer cancels a backup/export; the result is
  shown when you return.
- **Batched restore:** 200 inserts per transaction with a per-row fallback.
- **Safe text encoding:** XML control characters are stripped; Persian text and emoji round-trip.
- **50k-row tests:** exact counts, short-write failure and both archive formats.

---

## v3.11.5 — 2026-11-16

### 🤖 AI devices, suggestions and supply-chain hardening

- **AI_AGENT linked devices:** QR pairing, explicit capability approval, biometric confirmation and
  a fail-closed capability policy (`READ_MESSAGES` + `AI_SUGGEST` only).
- **Suggestion cards:** `SUGGESTIONS_READY` rendering under the newest inbound message, composer-only
  insertion, expiry and newer-message hiding.
- **Suggestion feedback:** `selected` / `edited` / `rejected` / `reported` through the encrypted
  outbox.
- **Security:** gitleaks secret scanning and stricter release gates.

---

<div align="center">

**Older releases:** see the [GitHub Releases page](https://github.com/aibedini/Messages/releases). 🚀

</div>
