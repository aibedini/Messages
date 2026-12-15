# MSG-GA-002 — promotional-spam detection parity (Messages Android)

Status: implemented on `feat/spam-ads-2026-12`, release v3.11.30 (versionCode 188).
Companion spec/implementation: GOD AI `docs/delivery/v066-spam-shield.md`.
Owner: root agent, 2026-12-15.

## 1. Goal

Real Iranian campaign SMS (Filimo, Tapsi Food, Snapfood, …) arrive as an
unknown mobile number with a discount offer, a bare-domain campaign link and a
bulk-ad footer (`لغو 11`). The old local heuristic only recognised scheme/www
links and classic shorteners, so those messages scored below the 0.70 spam
threshold and stayed in the Inbox as `PROMOTION`.

The app must classify them as `SPAM` locally and, because Home already hides
auto-`SPAM` conversations, keep them out of the normal conversation list and
show them only in the Spam folder. The same deterministic algorithm is mirrored
by GOD AI so the console hides the same campaigns. Nothing is sent to a server
or model; no provider message, manual spam flag, block or AI grant is deleted.

## 2. Real examples (live GOD AI DB, `phone:989810004044`)

1. `اشتراک رایگان برای شما 🎁 با فیلیمو مدرسه درس‌هاتو راحت‌تر یاد بگیر 🎒 کد تخفیف: flmom r.filimo.com/fsb لغو 11`
2. `تا ۵۰٪ تخفیف بیشتر 🍔 چله تایم تپسی فود 🎈 tpfd.ir/pqAUVQ لغو 11`
3. `160 000 تومان تخفیف سفارش از رستوران فارسی کد 3x9pk فقط امروز سفارش از اسنپفود https zaya.io/frs`
4. `شروع یلدای تلاش نت بازی شانس تخفیف ویژه talashnet.com لغو11`
5. `خرید قسطی انواع تلویزیون اشتراک فیلیمو و100گیگ اینترنت b2n.ir/yj1892`

Scores under the shared algorithm (NORMAL ≥ 0.70): 1.00, 0.94, 0.92, 0.72,
0.92 — all `SPAM`.

## 3. Shared algorithm (mirrored in GOD AI `internal/spam`)

- **Promo vocabulary:** تخفیف، تخفیف ویژه، تخفیف بیشتر، کد تخفیف، فروش ویژه،
  جشنواره، حراج، پیشنهاد ویژه، فقط امروز، رایگان، هدیه، خرید، فروشگاه، اشتراک،
  پکیج، بسته اینترنت، تبلیغ، لغو تبلیغ + English discount vocabulary.
  A percentage discount (`50%`, `۵۰٪`, `۵۰ درصد`) adds one extra hit.
  Score `0.25 + min(0.20, (hits-1)*0.07)`.
- **Phishing vocabulary:** unchanged.
- **Links:** existing scheme/www/Telegram/WhatsApp/Instagram/shortener regex OR
  a bare-domain regex with a curated TLD allowlist
  (`r.filimo.com/fsb`, `tpfd.ir/pqAUVQ`, `zaya.io/frs`, `b2n.ir/yj1892`,
  `u.sha.tel/1hwbyq`). E-mails, prices, dates, IPs, `report.pdf` and
  `track.example` are not bare links. A campaign short link is a known
  shortener or a single 2–12 alphanumeric path token. `hasLink` +0.20,
  `hasShortLink` +0.15.
- **Call to action:** existing verbs plus بگیر/بگیرید/بخر/بخرید/یاد بگیر/تماشا/
  استفاده کن/استفاده کنید; +0.15.
- **Opt-out:** plain footer −0.15. A bulk footer (`لغو 11`, `لغو 11`, `لغو تبلیغ`,
  `لغو تبلیغات`, `پیامک تبلیغاتی`, `unsubscribe`, `reply stop`, `stop to`) adds
  +0.25 **only when a link and promo copy are also present** (`BULK_OPT_OUT`).
- **Sender shape:** short code / alphanumeric → service +0.10; unknown mobile
  +0.10; known contacts return 0 immediately.
- **Service updates:** tracking/order/payment messages −0.35; a neutral message
  with no promo/phishing resets to 0. OTP/bank/transaction priority remains.
- **Integrity:** all scores are clamped to 0..1; exact parity values are pinned
  by tests in both repositories.

Negatives pinned: `Big sale this week only! Reply STOP to unsubscribe` 0.35,
`جشنواره فروش ویژه با ۵۰ درصد تخفیف` 0.55, tracking 0, order confirmation 0.35,
bank warning 0.65, neutral person link 0, known contact 0, and
`تخفیف ویژه https://shop.example` 0.69 (NORMAL-not-spam, STRICT-spam).

## 4. Implementation

- `messaging/SpamFilter.kt`: shared link detection (`schemeUrlPattern`,
  `bareDomainPattern`, `containsLink`, `containsShortLink`, campaign token,
  style-learning domains); `HAS_LINK` rules see bare domains.
- `messaging/SpamHeuristics.kt`: `ALGORITHM_VERSION = 2`, expanded markers,
  percentage hit, `BULK_OPT_OUT`, existing reasons/scoring retained.
- `messaging/MessageClassifier.kt`: a weak transaction reading (`خرید` + `قسط`,
  no money-movement verb) no longer swallows an auto-`SPAM` verdict; OTP,
  known-contact, strong money-movement and phishing rules keep their priority.
- `classification/SpamHeuristicRescan.kt` + `MessagesApp.kt`: once per algorithm
  version, off the main thread on `Dispatchers.IO`, clear only the derived
  `message_classification` + `conversation_classification` tables and enqueue
  `ClassificationBackfillWorker.reindex`. Version is written only after both
  succeed; a failure retries on the next start. Provider messages,
  `conversation_preferences` (manual spam, category overrides, mutes), blocks,
  AI grants and outbox rows are untouched.
- `app/build.gradle.kts`: versionName 3.11.30, versionCode 188.

## 5. Conversation-list hiding path (existing, verified)

`SpamHeuristics.assess` → `MessageClassifier` returns `MessageCategory.SPAM`
only for an INBOX message → `ClassificationRepository` persists the message
classification and the conversation projection (`projectionFor` uses the newest
message) → `HomeViewModel.observeSmartCategories` resolves effective categories
via `ConversationCategoryResolver` (manual override → user spam report → auto
category) → `withSpamVisibility()` removes SPAM threads from Inbox and Archived;
`spamConversations()` feeds only the Spam filter; `NotificationHelper`
suppresses auto-SPAM notifications. A contract test pins that an automatic SPAM
classification resolves to SPAM without a user report.

## 6. Verification

- `./gradlew.bat testDebugUnitTest` → BUILD SUCCESSFUL in 8m 6s; aggregate
  **311 test classes, 3257 tests, 0 failures, 0 errors, 0 skipped**.
- Changed classes: `SpamHeuristicsTest` 35, `SpamRulesTest` 12,
  `MessageClassifierTest` 36, `SpamHeuristicRescanTest` 14,
  `SmartCategoriesContractTest` 24.
- Signed release APK: `Messages-3.11.30-release.apk` (versionCode 188,
  versionName 3.11.30, release cert SHA-256
  `fe0b6a00e119e3e57b3042c7f244cfde0414ffb2f15ed288c62e4b1115b9fe1b`).
- Local `assembleRelease` needed `-Dorg.gradle.jvmargs=-Xmx4096m` because the
  machine-level Gradle config caps the daemon at 2 GiB; the release lint/R8
  build then passed. CI runs `testDebugUnitTest`, `lintDebug`, `assembleRelease`
  and APK metadata/signature verification on the tag.

## 7. Residuals / notes

- After the first launch on v3.11.30, the one-time rescan clears derived
  categories; ads can be visible until the checkpointed backfill completes
  (30 s initial delay, battery-not-low constraint inherited from the existing
  worker). The operation is idempotent and retried on failure.
- Reindex re-derives OTP cleanup eligibility from message dates (OTP retention
  is OFF by default); no messages or user flags are deleted.
- A service message combining `رمز پویا` + `استفاده کنید` scores 0.80 and can be
  quarantined. Shared with GOD AI; a bank-specific exemption can be a follow-up
  if real traffic shows false positives.
- Bare domains outside the curated TLD list are treated as links only when
  they carry a scheme or `www.`.
