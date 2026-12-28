# Linked tablet

A tablet running this app can be linked to your phone. It then shows the phone's
conversations in a **Phone** tab, sends SMS from the phone's SIM lines and notifies
about new phone messages. The tablet's own SMS stay in the **This tablet** tab; the
two are never mixed.

## What you need

| Part | Version |
|---|---|
| GMweb server | 0.22.0 or newer |
| Messages on the phone | 3.12.0 or newer |
| Messages on the tablet | 3.12.0 or newer |

- The phone is set up as the **primary** on that server, with the SMS gateway running.
  The tablet's messages come from the phone's uploads, and the phone's gateway carries
  out the tablet's sends.
- The server address must use `https`.
- The tablet is neither a gateway nor a primary. The app offers to turn the gateway
  off first; a device that is set up as primary has to be unlinked as primary first.
- A tablet without SMS works too. It only has the **Phone** tab's lines to send from.

## How to link

1. On the tablet, open **Settings** → **Link to phone** (a tablet without SMS also has
   the button on its home screen).
2. Enter the server address and choose **Show pairing code**.
3. On the phone, open **Settings** → **Linked devices** → **+ Link new device** and scan
   the code.
4. On the phone, choose the history (**Full history** or **From now on**) and, if wanted,
   the extra permissions. All of them are off until you turn them on: Contacts, OTP and
   login codes, bank security codes, password reset codes, authentication codes, bank
   transaction notifications.
5. Confirm with the phone's lock or biometrics.

A message whose category you did not allow is normally not uploaded at all, so the tablet
does not show it. When the phone uploads it anyway (another linked device may read it, or
the phone's settings let bank notifications sync), the tablet shows it as not readable. A
**From now on** link does not list the older history it can never open.

Conversations carry the contact name the phone shows for them, so those names reach the
tablet even without the Contacts permission. The permission adds the phone's contact list.

## How it works

- The phone encrypts messages, contacts and SIM settings before uploading them. The
  tablet downloads them from the server and decrypts them itself. The server relays
  them without the keys to read them.
- While it can, the tablet keeps one connection to the server from a foreground service
  (a quiet "This tablet is linked to your phone" notification). A background job also
  runs about every 15 minutes, and after a reboot or an app update the link starts
  again. Android may refuse to start the service from the background; the 15-minute job
  then does the work. The link screen offers to exempt the app from battery
  optimisation, which makes delivery more reliable.
- A message sent from the tablet is saved on the tablet first, then encrypted and handed
  to the server as a command. The phone sends it from the chosen SIM and reports the
  status. If the tablet or the phone is offline it waits, for at most 24 hours.
- Opening a phone conversation on the tablet marks it read on the phone.
- Notifications for phone messages say they are from your phone. On a locked screen
  they show "New message" without sender or text. They are silent in the app's quiet
  hours, skip messages the app classifies as spam and have no reply button. They are
  removed when the message is read on the phone, opened or deleted. As with the
  tablet's own SMS, app lock does not hide notification content in the shade.
- **Reply from this tablet** (the "This tablet" line in the picker) does not send
  anything by itself: it puts the text into a draft in the tablet's own conversation,
  which goes from the tablet's own number.

## Changing what the tablet may read

On the phone, open **Settings** → **Linked devices** and choose **Manage** on the tablet.
The tablet looks for the change when it syncs, at most once every 5 minutes: at the next
new message, or with the background check that runs about every 15 minutes, so a removal
with no new message can take 15 minutes, and longer while the tablet sleeps deeply. It
looks at once when the app is opened again, when the server refuses something, and when a
new key arrives for an added category. It follows only what the phone signed.

| Change | On the tablet |
|---|---|
| Contacts added | The phone book is loaded. |
| Contacts removed | The stored contacts are deleted. Names the phone itself puts on conversations still show. |
| Sending removed | The composer says that sending is not allowed. |
| A code or bank category added | The phone goes through its history again and uploads what it had held back. |
| A code or bank category removed | **Nothing is wiped.** Messages the tablet could already read stay readable, and it keeps the keys it was given. New ones are not uploaded, or show as not readable. To remove what is there, unlink and link again. |

The history choice (**Full history** or **From now on**) cannot be changed with Manage.

## Unlinking

- **From the tablet:** Settings → Link to phone → **Unlink this tablet…**. The phone's
  messages, contacts, unsent messages and link keys are deleted from the tablet. The
  tablet's own SMS stay. This does **not** remove the tablet from the phone's list: the
  phone alone holds that list, so also remove the tablet there (Settings → Linked
  devices).
- **From the phone:** Settings → Linked devices → unlink the tablet. The tablet deletes
  the same data the next time it reaches the server.

## What each side stores

| Where | What |
|---|---|
| Tablet | Phone conversations, messages, contacts and unsent messages, in an app-private database. The text in it is **not** encrypted by the app; it relies on Android's storage encryption and the app sandbox. The link token, device keys and content keys are sealed with the Android Keystore. None of these is part of Android backup or device transfer. |
| Phone | Its own messages as before, plus the tablet's entry in Linked devices with the permissions you gave it. |
| Server | Encrypted message, contact and command data, plus what it needs to route it: device and conversation identifiers, event types, times and sizes. It also holds the phone's telemetry, including SIM slot and carrier names, in readable form. |

## Known limits

- No Firebase push is used for the link. In deep Doze, or when the system restricts the
  app's battery use, messages and notifications can arrive late.
- The link lasts while the tablet uses it at least once every 30 days, and at most 180
  days. After that the tablet deletes the phone's data and has to be linked again.
- Text only: no pictures or other attachments.
- One phone per tablet.
- The tablet answers existing conversations. It cannot start a new conversation through
  the phone, and it cannot delete, archive or block phone conversations.
- No phone groups beyond what the copied conversations show.
- A long SMS sent during a call can show "Not sent" for a moment while the phone is
  still resending it. Check the phone before sending it again from the tablet.
- Text typed on the tablet can be lost if the system closes the app just after you press
  send, before the message is saved. It then appears nowhere; type it again.
- Messages that arrive as part of a fresh full copy (the first sync, or one the server
  asks for again) do not raise a notification.

## Phone-side changes that come with this feature

These apply to the phone whether or not a tablet is linked.

- A send that names a SIM is never moved to the default line. If the SIM cannot be
  found, or the phone cannot read its SIM list, the message is not sent.
- A conversation's chosen SIM now reaches linked devices (it was uploaded unencrypted
  and dropped). Choices made earlier are published once.
- Large contact books upload in parts small enough for the server to accept.
- A message refused because of a call, and queued to be sent again after it, is no
  longer marked as failed in the meantime.

## Real-device test list

Phone with two SIMs, one tablet with its own SIM, one tablet without (or with the SIM
removed). Run each with both tablets unless it says otherwise.

### Linking and first sync

- [ ] Link with **Full history** and Contacts on. The history arrives, contact names
      show, and unread counts match the phone.
- [ ] Link with **From now on**. Only newer messages appear.
- [ ] Turn the tablet off during the first sync, then on again. It continues and no
      message appears twice.
- [ ] A tablet with the gateway on: linking asks to turn it off first.
- [ ] A tablet without SMS shows the link button on its home screen.

### Messages and notifications

- [ ] A live incoming SMS on each SIM appears on the tablet with the app open.
- [ ] Notification with the app closed (swiped away), with the screen locked (no sender
      or text shown) and after a tablet reboot without opening the app.
- [ ] Leave the tablet idle for an hour or more (Doze), once with and once without the
      battery exemption. Note how late the message arrives.
- [ ] Tap the notification: the right phone conversation opens. Read the message on the
      phone instead: the tablet's notification goes away.
- [ ] A message during quiet hours is silent. A spam message is not notified.

### Sending

- [ ] Send from SIM 1 and from SIM 2; the recipient sees the matching number.
- [ ] In a conversation pinned to a SIM, the phone's other SIM cannot be chosen.
- [ ] Remove or disable a SIM, then send with it: the message is refused, not sent from
      the other SIM.
- [ ] Phone offline (airplane mode), send from the tablet, bring the phone back: sent
      once, status updates.
- [ ] Tablet offline, send, reconnect: sent once.
- [ ] Start a call on the phone and send a long (multipart) message from the tablet,
      during a call on the same SIM and on the other SIM. It arrives once; note what
      status the tablet shows meanwhile.
- [ ] On the tablet with a SIM, choose **This tablet**: a draft opens in the This
      tablet tab, nothing is sent until you press send, and it arrives from the
      tablet's number.
- [ ] The tablet without a SIM cannot choose **This tablet**.

### Permissions and privacy

- [ ] With bank and OTP permissions off, send the phone an OTP and a bank code. The
      tablet does not show their text, and no notification shows a code. With no other
      linked device that may read them, they do not appear at all.
- [ ] The tablet's own SMS never appear in the Phone tab, and phone messages never
      appear in This tablet, including a contact who writes to both numbers.
- [ ] With no link, both devices behave as before.

### Changing access, outages, another phone

- [ ] While linked, use **Manage** on the phone to remove Contacts: the tablet's stored
      contacts go. Add Contacts again: they come back.
- [ ] Use **Manage** to add the code permissions, then send the phone a code: the tablet
      can read it. Remove them, send another: it does not arrive; the earlier one stays.
- [ ] Use **Manage** to remove sending: the tablet's composer says so and sends nothing.
- [ ] Stop the server for a few minutes while the tablet is connected, then start it: the
      tablet catches up by itself.
- [ ] Unlink, then link the tablet to another phone: nothing of the first phone shows.

### Unlinking

- [ ] Unlink on the tablet: the dialog says to remove the tablet on the phone too. The
      Phone tab and its notifications go away and the tablet's own SMS stay. Remove the
      tablet on the phone.
- [ ] Unlink on the phone while the tablet is closed: within about 15 minutes (or on
      next open) the tablet has deleted the phone's data.
- [ ] Unlink on the tablet while offline, then unlink it on the phone.
- [ ] Link again after unlinking: a clean first sync, nothing left over.
