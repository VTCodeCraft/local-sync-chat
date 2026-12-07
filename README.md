# Local Sync Chat

A Flutter app for one-to-one nearby chat. Two devices running the app can pair, exchange text, images, and videos, and automatically deliver queued messages when they reconnect. The app uses TCP over a shared local network and Bluetooth Low Energy (BLE) when a local network connection is unavailable. Each device stores its own conversations and trust settings.

## Run the Android app

Use the Flutter version pinned in `.fvmrc` and an Android device or emulator.

```powershell
fvm install
fvm flutter pub get
fvm flutter run
```

Open **Pair devices** to connect two phones. The Android implementation supports Wi-Fi and BLE. The iOS folder contains the Flutter scaffold.

## Source overview

- [Flutter screens](lib/) handle discovery, pairing, chat, and file-transfer controls. Method channels connect the UI to the Android implementation.
- [Android Kotlin code](android/app/src/main/kotlin/com/example/local_sync_chat/) handles local discovery, TLS identity verification, SQLite history, the outbox, and resumable attachments.
- [Flutter tests](test/) cover the TCP probe, preview flow, and queued-message UI. The [two-phone checklist](#step-8-release-and-demo-checklist) covers transport and transfer behavior on Android hardware.

## Run the Step 1 prototype

From this folder, use the Flutter version pinned in `.fvmrc`.

```powershell
fvm flutter pub get
fvm flutter run
```

Select a sample device, approve the sample pairing code, then type and send a message in the preview chat. Preview messages live in memory for the current chat screen.

## Run the Step 2 connection test

1. Build the debug APK with `fvm flutter build apk --debug`. Install it on two Android phones and open **Connection test** on both.
2. Join the same Wi-Fi network. Select **Wi-Fi TCP**, tap **Host test** on one phone, then tap **Find devices** on the other and choose the host. The receiving phone should show a matched reply and the host should count one reply sent.
3. Stop hosting. Turn Wi-Fi off on both phones, enable Bluetooth, and select **Bluetooth** in the app. Allow Nearby devices when prompted. Host on one phone, find it on the other, and select it to repeat the round trip. Both apps need to stay open during the test.
4. Swap phone roles and repeat. Record the device models and the reply time shown in the app. The time includes resolving or connecting to the peer.

Wi-Fi uses Android NSD to advertise a TCP port. Bluetooth uses Android's BLE scanner, advertiser, and GATT APIs. The test exchanges fixed `SYNC_PING` and `SYNC_PONG` markers. Older Android versions can request location access for BLE discovery. [Android NSD](https://developer.android.com/develop/connectivity/wifi/use-nsd) · [BLE data transfer](https://developer.android.com/develop/connectivity/bluetooth/ble/transfer-ble-data)

## Test Step 3 Wi-Fi pairing

1. Install the latest APK over the existing app on both Android phones. Join the same Wi-Fi and open **Pair devices**.
2. Tap **Receive** on one phone. On the other, tap **Find phones** and select the device.
3. Compare the eight digits on both screens. Tap **Codes match** on both phones only when all eight digits match. Both should show a connection and list the other phone under **Trusted devices**.
4. Repeat **Receive → Find phones → select the device**. Both phones should connect using the saved keys without asking for a new code.
5. Tap **Forget** on both phones, then repeat the pairing flow. This time tap **Decline** on one phone. Check that neither phone adds a trusted device.

Android Keystore holds each installation's signing key. Direct Wi-Fi connections use TLS with a certificate from each phone. For first pairing, each phone commits to a fresh nonce before seeing its peer's nonce, and the comparison code binds both nonces and both public keys. Approval on both phones saves the verified public-key fingerprint. Each side checks its saved fingerprint on reconnection. [Android Keystore](https://developer.android.com/privacy-and-security/keystore) · [Hash commitment and short authentication strings](https://www.rfc-editor.org/rfc/rfc6189#section-4.4.1.1)

## Test Step 4 text chat

1. Update both Android phones to the latest APK. Keep them on the same Wi-Fi. Open **Pair devices**, tap **Receive** on one phone, and use **Find phones** on the other to connect. Saved pairings work after both phones update.
2. Once connected, tap **Open chat** on both phones. Send a short message from each side. Check that each appears on the other phone and shows **Delivered** on the sender after the other phone saves it.
3. Close and reopen the apps. Tap the other phone under **Trusted devices** to read its saved conversation.

Chat uses the same authenticated Wi-Fi connection as pairing. Each phone stores messages in app-private SQLite, displays them in the order they were saved, and acknowledges text after the insert commits. Text is limited to 4 KB per message. [Android SQLite](https://developer.android.com/reference/android/database/sqlite/SQLiteOpenHelper)

## Test Step 5 automatic sync

1. Update both phones. Disconnect the current session, then open the other phone's conversation from **Trusted devices** and send a message. It should show **Queued**.
2. Close and reopen the sending app. Open the same conversation and check that the message is still queued.
3. Reconnect with **Receive** on one phone and **Find phones** on the other. Open the chat on both. The queue starts sending on its own. The sender should show **Delivered**, and the receiving phone should show one copy.
4. Repeat with outbox messages on both phones. They should each send in the order they were queued.

The app retries unacknowledged messages using their original IDs, with delays that grow from one to sixteen seconds. If the peer still hasn't acknowledged the message, it remains saved as **Failed** for that session. Tap **Retry** or reconnect to resume delivery. The receiver acknowledges duplicate IDs without creating duplicate messages. Existing chats and pending messages remain in place when the app adds the outbox index.

## Test Step 6 photo and video sharing

1. Install the same APK on both phones. Existing trusted devices and text history stay in place when you update over the installed build.
2. Connect over the same Wi-Fi and open the chat. Tap the paperclip, choose a photo or video, and check that the other phone sees a new offer. Tap **Accept** on the receiving phone and watch the progress.
3. Wait for **Complete** and use **Open**, **Save**, or **Share**. Android opens the completed file in a compatible app. The limit is 256 MiB per file.
4. Repeat with a larger file. Disconnect during transfer, reconnect, and tap **Resume** on the receiving phone. It continues from the bytes already saved. Use **Decline** on a new offer or **Cancel** during a transfer to stop it.

## Test Step 7 Bluetooth and reconnection

1. On both phones, keep the app open, turn Wi-Fi off, and turn Bluetooth on. Bluetooth chat needs Android 10 or newer. Allow **Nearby devices** when prompted. On Android 10 or 11, allow location and turn device location on for Bluetooth discovery.
2. Open **Pair devices**, choose **Bluetooth** on both phones, then tap **Receive** on one and **Find phones** on the other. Select the Bluetooth result. Previously trusted phones reuse the same pairing. On a first connection, compare all eight digits before approving.
3. Open chat on both phones. Check **Connected over Bluetooth**. Send text both ways, then send one photo and a short video using the paperclip. Check the other phone can open both files.
4. Switch both phones to **Automatic**, enable both radios, and start over Wi-Fi by choosing the **Wi-Fi** result. Begin a video transfer. Disable Wi-Fi from Quick Settings without closing either app. The connection should recover over Bluetooth after the Wi-Fi loss is detected. Check the chat label, then tap **Resume** on the receiving phone to finish from its saved offset. Send a message during the outage and check that it arrives once.
5. In **Automatic**, a dropped connection triggers a bounded reconnect attempt with the same trusted peer. If it expires, reopen **Pair devices** and repeat **Receive → Find phones**. In either mode, leaving the app ends the active session. Saved messages and accepted file bytes stay on the phone.

Wi-Fi and Bluetooth share one pairing identity, TLS session protocol, SQLite outbox, and attachment store. Bluetooth uses an LE L2CAP channel with 16 KiB file chunks. TLS runs over both transports, and Bluetooth discovery advertises only a fingerprint prefix. The app checks the full saved fingerprint when reconnecting. [Android Bluetooth channels](https://developer.android.com/reference/android/bluetooth/BluetoothDevice#createInsecureL2capChannel(int))

## Step 8 release and demo checklist

Build and verify from the project folder.

```powershell
fvm flutter analyze --no-pub
fvm flutter test --no-pub
fvm flutter build apk --release --no-pub
```

Install `build/app/outputs/flutter-apk/app-release.apk` over the existing app on both test phones. The release build uses the development signing key for updates to the earlier test APKs.

| Check | Expected result |
| --- | --- |
| Wi-Fi and Bluetooth only | Both transports discover, pair, and send text and media on their own. |
| Permission denied or Bluetooth off | Bluetooth mode shows a specific error. Automatic still offers Wi-Fi when available. |
| Isolated Wi-Fi, weak signal, or radio disabled | Chat shows offline when the connection drops. Queued text delivers after reconnect, and an accepted file can resume from saved bytes. |
| App restarted | Trusted devices, chat history, outbox, and partial files are still present. |
| Declined, canceled, or oversized file | Decline and cancel stop the transfer. Files above 256 MiB are rejected. |
| Corrupted content or low storage | A failed file stays unavailable to open or share. Check available space, then retry an accepted transfer. |

Record Android versions, transport, filename, file size, and time from **Accept** to **Complete** for one photo and one short video on each transport. For the demo, show the two screens together. Start with paired Wi-Fi chat, send and open a photo, turn off Wi-Fi and show the Bluetooth connection label, then send a short video or resume an interrupted transfer.

## What using it should feel like

1. Open **Nearby devices** and see the names of devices running the app.
2. Tap a device, compare the pairing code on both screens, and approve the connection.
3. Open the chat and send a message or choose an image or video. The receiver can accept or decline an attachment.
4. If the devices disconnect, queued messages show as pending. When the apps are active and the paired devices reconnect, delivery resumes automatically.

LocalSend is the reference for named device discovery and receiver approval. Its protocol documents local-network discovery, HTTPS fingerprints, and an optional transfer PIN. Our app adds persistent chats, remembered pairing, a delivery queue, and Bluetooth. [LocalSend protocol](https://github.com/localsend/protocol)

## Technology and scope

- **Flutter and Dart** for the chat UI, message model, and sync logic. Start with Android builds on the current Windows setup. Keep the transport interface suitable for an iOS implementation and validate iPhone behavior on macOS with Xcode if iOS is included in the release.
- **Local network discovery** using DNS-SD through Android NSD and iOS Bonjour. Discovery finds a device and its TCP port. The app authenticates the device during pairing. Plan for denied access and Wi-Fi networks that isolate devices. [Android NSD](https://developer.android.com/develop/connectivity/wifi/use-nsd) · [Android local-network permissions](https://developer.android.com/privacy-and-security/local-network-permission) · [Apple local-network privacy](https://developer.apple.com/documentation/technotes/tn3179-understanding-local-network-privacy)
- **Bluetooth** using BLE with scanning and advertising support. Validate both roles on two physical Android phones before choosing a Flutter plugin or adding native platform code. [Android Bluetooth permissions](https://developer.android.com/develop/connectivity/bluetooth/bt-permissions) · [Apple Core Bluetooth](https://developer.apple.com/documentation/corebluetooth)
- **SQLite and app-private files** for messages, pending deliveries, attachment progress, and media. Keep private device keys in platform-backed secure storage. Messages travel directly between paired devices, so this version needs a local database on each device and no hosted service or account signup.

## Build plan

| Step | Build | Check before moving on |
| --- | --- | --- |
| 1. Set up the Flutter project | Pin the Flutter version with FVM. Create the app, run it on Android, and sketch Nearby Devices, Pair Device, and Chat using sample data. | A clean checkout can run the app and navigate through the three screens. |
| 2. Prove both connections early | On two phones, discover a peer over the same Wi-Fi and exchange a test payload over TCP. On the same phones, test BLE advertising, scanning, and a two-way payload with Wi-Fi off. Keep this proof to test data while pairing is being built. | Both transport paths work independently on real hardware. Record which BLE plugin or native APIs provide both roles and how fast a small transfer runs. |
| 3. Add device pairing and encrypted sessions | Give each installation an identity key. Use TLS over Wi-Fi and compare a short code on both phones at first connection. Save the approved peer key, require proof of that identity on reconnect, and add **Forget device**. | First connection requires both approvals. Reconnection verifies the saved peer key, and forgetting a device requires fresh pairing. |
| 4. Build the local chat history | Store conversations, messages, and an outbox in SQLite. Send text to the active paired device over LAN. Give each message a stable ID and acknowledge it after it is saved on the receiving phone. | Text goes both ways, chat history survives reopening the app, and retries leave one copy of each message. |
| 5. Add auto-sync | Queue messages while the peer is offline. On reconnection, retry with backoff and reconcile missing messages. Show **Queued**, **Sending**, **Delivered**, and **Failed** in the chat. | Send while disconnected, reopen the app, reconnect, and see the queued message delivered once. |
| 6. Send images and videos | Use the system file picker. Offer filename, type, and size before sending bytes. Stream to a temporary file, show progress, validate size and checksum, then enable preview, save, or share. Support cancel and resume from a confirmed offset after an interruption. | Send and open a photo and a video. Interrupt and resume a transfer, cancel one, and check the receiver can reject an offer. |
| 7. Connect Bluetooth to the chat | Reuse the pairing identity, chat history, and sync queue over BLE with an authenticated encryption implementation. Send bounded chunks with backpressure. Prefer LAN when available, show the active connection, and resume via the supported transport after a drop. Show progress and a slower-transfer hint for media over Bluetooth. | With Wi-Fi off, pair and exchange text, a photo, and a short video. With both links available, disconnect one during a transfer and confirm the chat recovers without duplicate messages or files. |
| 8. Test and ship the demo | Cover denied permissions, Bluetooth off, Wi-Fi isolation, weak signal, restart, low storage, oversized and malformed files, and reconnect. Measure transfer times for representative media. Keep initial sync scoped to apps that are active and test background behavior separately on each OS before promising it. | Two real phones reproduce discovery, pairing, text, photo, video, and automatic retry on both transports. Build the Android release APK and record the two-phone demo. |

## First milestone

Get two Android phones to open the app, find one another on the same Wi-Fi, and exchange a small test message. Prove BLE in the same milestone so we know the device and plugin constraints before building the full chat flow.
