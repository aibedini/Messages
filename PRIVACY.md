# Messages Privacy Policy

Effective date: August 23, 2026

Messages (`com.autonomousone.messages`) is an open-source SMS and MMS client. This policy explains how the Android application handles personal and sensitive data.

## Core messaging

When you choose Messages as the default SMS application, it requests access to read, receive, write and send SMS/MMS messages. This access is required to display conversations and to send and receive messages at your direction. Message content remains on the device unless you separately enable SMS Gateway.

Contacts access is optional and is used on the device to display contact names and photos. Notifications are optional and alert you about incoming messages. Location is requested only when you explicitly use location sharing in a conversation.

## SMS Gateway — optional data transmission

SMS Gateway is disabled by default and requires separate, versioned consent. When enabled, it may transmit the sender phone number, full SMS text, message timestamp and event identifier, device model, Android and app versions, a per-installation identifier, gateway status and heartbeat time.

This information is sent over HTTPS to the server **you** configure in the app (your own GMweb deployment) and, if configured by you, to your HTTPS webhook. The app ships with **no** server address built in and transmits nothing at all until you enter one. The receiving service controls retention after receipt. Tokens and secrets are protected with Android Keystore encryption when available.

The connection is HTTPS-only, with certificate and hostname validation enabled and no way to disable them. All server addresses are validated when you enter them.

Authenticated gateway clients can request that the phone send SMS messages. Carrier charges may apply. The local API requires its generated API key; cloud access uses an encrypted bearer token.

The application does not use message or contact data for advertising and does not sell it. Gateway data is transmitted only to provide the functionality explicitly enabled by the user.

## Linked tablet — optional copy on a second device

You can link a tablet running Messages to your phone. Nothing is linked until you scan the tablet's code on the phone and confirm with the phone's screen lock or biometrics. It works through the server **you** run, over HTTPS, and needs SMS Gateway running on the phone.

The tablet keeps a copy of the phone's conversations and messages, including messages you send from the tablet. Depending on your choice when linking, this is the full history or only new messages. Conversations carry the contact name the phone shows for them; if you allow Contacts, the tablet also gets the phone's contact names and numbers. Access to login codes, bank security codes, password reset codes, authentication codes and bank transaction notifications is separate and off unless you turn it on. One exception: when the phone publishes a conversation again on its own, for example after you change its SIM, the preview of its last message is included even if that message is in one of these categories.

The copy is in the app's private storage on the tablet. The app does **not** encrypt the message and contact database itself; it relies on Android's storage encryption and app sandbox. The link token and keys are sealed with Android Keystore. Neither is included in Android backup or device transfer.

Messages, contacts and SIM settings are encrypted on the phone before upload and decrypted on the tablet, and what you send from the tablet is encrypted for the phone. Your server cannot read that content. It does see what it needs to deliver it, such as device and conversation identifiers, event types, times and sizes, and the phone's status reports, including SIM slot and carrier names, which are not encrypted end to end.

The tablet notifies you about new phone messages, showing the sender and the text and marked as from your phone. The notification is private on a locked screen: when Android is set to hide sensitive content there, it shows only "New message". App lock does not hide notification content in the notification shade. Messages the app classifies as spam are not notified. A separate quiet notification, without message content, shows that the tablet is linked.

Unlinking on the tablet deletes the copied messages and contacts, unsent messages, link keys and these notifications from the tablet. The tablet's own SMS stay. If you unlink on the phone, or the link expires, the tablet deletes the same data the next time it reaches the server. Clearing application data or uninstalling also deletes it. Data already on your server is kept or deleted by that server.

## Control and deletion

You can stop SMS Gateway or select **Revoke consent and stop Gateway** at any time. Revocation stops registration, heartbeat and forwarding and removes stored cloud credentials. Clearing application data or uninstalling deletes local preferences and credentials. Contact the operator of a configured backend or webhook to delete data it already received.

## Security and contact

Gateway credentials, registration and webhook events require HTTPS. Optional webhook payload signing uses HMAC-SHA256. Source and releases are at <https://github.com/aibedini/Messages>. For privacy or security questions, open an issue at <https://github.com/aibedini/Messages/issues>.
