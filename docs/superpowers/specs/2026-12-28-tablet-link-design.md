# Tablet link: read and answer the phone's messages on a tablet

Approved by the owner on 2026-12-28. Persian original: the project design doc.

**Intent.** The Messages app runs on a phone and on a tablet. The tablet shows the phone's messages
next to, and never mixed with, its own SMS. The user can answer from a phone line or a tablet line.

**Shape.** The tablet is a *linked device*, like a linked browser, with the new device type
`ANDROID_TABLET`. It is not a second gateway. The phone stays the primary trust agent and the only
source of truth. GMweb relays ciphertext only.

## Rules
1. A linked tablet never enrolls as Primary, never uploads its own SMS or contacts, never pulls or
   executes the server's send queue or commands. The phone's device key (`X-API-Key`) is never entered on it.
2. Phone messages live in their own database file. They never enter Android's SMS provider or `MessagesDatabase`.
3. A phone conversation is identified by the phone's opaque `conversationId`, never by a phone
   number or thread id. The same contact therefore appears separately in both tabs.
4. Two tabs on the tablet: "This tablet" / "Phone" («این تبلت» / «گوشی»). Each has its own list, search
   and unread count. An app that is not linked as a tablet looks exactly as before.
5. The line (SIM) is an attribute of a message, not a separate conversation.
6. Default reply line in the Phone tab is the phone line. The user can choose the phone's SIM, or a tablet SIM.
7. Replying with a tablet line: warn first that the contact sees another number and that replies go
   to the tablet; then hand off to the "This tablet" conversation with the text as a draft. The
   message is recorded only on the tablet side.
8. Sending through the phone: durable before HTTP, idempotent, one `clientMessageId` per message for all
   retries. Never shown as "sent" before the phone reports it.
9. Phone offline: old messages stay readable, new sends wait and say so.
10. Unlinking (from the phone or the tablet) cuts server access and wipes the phone database, keys and
    token on the tablet. The tablet's own SMS are untouched. A network error or a 5xx is not an unlink.
11. OTP/bank messages appear only if the phone granted that category to this device.
12. MMS attachments are out of scope for linked devices (the event payload has none).
13. New phone messages notify on the tablet when the app is closed. The server signal has no content;
    the tablet fetches and decrypts, then notifies.
