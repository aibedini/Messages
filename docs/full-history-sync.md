# Full SMS history sync to GOD AI (v0.50)

> Contract: `god-ai/docs/delivery/v050-live-history-security.md` section B.
> This document is the Messages-app half: what is uploaded, what is never
> uploaded, how resume works, and the exact wire contract.

## What it does

Settings → GOD AI has a **«همگام‌سازی کامل تاریخچه»** button that uploads the
phone's complete SMS history (received + sent) to GOD AI once, so the console can
show the full conversation instead of only the latest live messages. A one-time
automatic attempt also runs after the live webhook is auto-provisioned (v0.49) so
the owner does not have to press anything on the happy path.

The upload is a **foreground-only coroutine** running in the settings screen's
scope. There is no worker, no alarm and no background polling: leaving Settings
cancels the pass and the durable cursor resumes next time. Battery cost is one
provider scan plus one signed POST per 100 messages.

## Privacy: what NEVER leaves the phone

The uploader filters before batching, and the GOD AI receiver re-checks:

- **LOCAL_ONLY** messages (OTP/bank, Messages ADR-006) via
  `ThreadLocalOnlyPolicy` — the same classifier/policy the message firewall and
  the live webhook use;
- conversations/addresses **hidden from web** (`MessagingPreferences`);
- **archived** conversations (`ArchiveRepository`);
- drafts/queued/failed rows (only `TYPE=1/2` are uploaded);
- blank bodies and blank senders.

No message body, phone number or webhook secret is ever logged or persisted by
this feature. The progress store holds a cursor and counts only.

## Wire contract

`POST <derived history URL>` — the live webhook URL with its trailing `/sms`
replaced by `/history` (e.g.
`https://host/api/v1/webhooks/messages/history`), signed with the SAME gateway
webhook secret and headers as the live receiver:

- `X-Timestamp: <epoch milliseconds>`
- `X-Signature: hex(HMAC-SHA256(secret, "<timestamp>.<rawBody>"))`
- `Content-Type: application/json; charset=utf-8`

Body (batches ≤100 messages and ≤200 KiB; the server caps 500 / 256 KiB):

```json
{
  "event": "sms_history",
  "messages": [
    {
      "sender": "+98 912 123 4567",
      "direction": "inbound",
      "message": "متن پیام",
      "timestamp": 1700000000123,
      "threadId": 42
    }
  ]
}
```

The response is the counts object
`{received, stored, duplicates, skipped_local_only, hidden_ignored, invalid}`.
Any 2xx is success; the app never retries a batch that the server acknowledged.

## Bounded retry and durable resume

- Each batch is retried at most 3 times with 1 s / 2 s backoff on transport
  errors, HTTP 429 and 5xx. Other 4xx answers are permanent (no retry).
- After every PAGE is fully acknowledged, the highest processed SMS provider
  `_ID` is persisted in `ai_history_sync_prefs`. A cancelled or failed pass
  resumes at that cursor; a completed pass restarts from the head (the server
  fingerprint dedupe makes the replay a duplicate count).
- The cursor, processed/stored/duplicate/skipped/batch counters and the
  one-time-attempt flag live in SharedPreferences; no content does.

## Server-side behaviour (GOD AI)

- `POST /api/v1/webhooks/messages/history` (HMAC, no bearer) verifies the
  signature over the raw bytes, enforces the body cap, rate limits per batch,
  normalises the sender, classifies LOCAL_ONLY (never stored/indexed), skips
  hidden-from-web phones, dedupes by
  `sha256(sender|direction|timestamp_ms|body_hash)` in
  `sms_history_fingerprints` (tenant-RLS), inserts through the conversations
  store with channel `sms_import`, `external_id = hist:<fingerprint>`,
  `time_source = device`, links the subject like the live receiver and returns
  counts only.
- The one-time fingerprint backfill for the already-imported history must run
  BEFORE the first full upload:
  `POST /api/v1/history/backfill-fingerprints` (admin) until
  `complete=true`; see the GOD AI delivery report for the operator loop.

## Files

- `messaging/HistorySyncProtocol.kt` — pure URL/readiness/filter/batch/wire and
  digest helpers (JVM-tested).
- `messaging/HistorySyncPreferences.kt` — durable non-secret cursor/counters.
- `messaging/HistoryUploader.kt` — the foreground paginate → filter → batch →
  sign → POST loop with bounded retry.
- `ui/screens/SettingsScreen.kt` — GOD AI section card, progress/result UI and
  the one-time post-provisioning attempt.
