# Android verification after US infrastructure migration — 18 December 2026

Owner requested Android/iOS checks through the ANTINTWRK main thread after removal
of the Russian proxy. Verification only: no production edits, builds, installs,
release uploads, history/key resets or calls to real users were performed.

## Environment and boundaries

- Existing `Antintwrk_16KB_API36` emulator, API 36, arm64, 16 KB pages,
  1080 × 2424. No physical Android attached.
- Existing diagnostic `com.antintwrk.app.debug` 1.0.23 / 202609042, installed in
  the November sign-out investigation (client changes in `b1e5bcfbfc`). This is
  not acceptance of the Google Play release or an update of that installation.
- Ordinary existing reviewer 1 on Android and reviewer 2 on iOS; the iOS branch
  verified the existing DM has exactly these two joined accounts. Credentials
  remained in the existing protected fixture and were not included in this report.
- iOS counterpart: iPhone 17 Simulator / iOS 26.5, app 1.0.0 (1), controlled
  by the iOS branch. Android used `-no-audio` and its emulated rear camera;
  iOS used synthetic test media. No host camera/microphone was used.

## Actual checks

1. First cold start exposed a local emulator DNS failure: `10.0.2.3` could not
   resolve either social or messenger hosts, while ICMP to LA worked. The native
   sign-in returned its generic error after waiting. Restarting only this AVD with
   `-no-snapshot -no-audio -no-boot-anim -dns-server 8.8.8.8` restored DNS; no data
   was wiped. Use this verified launch option for the next test on this host.
2. Normal email/password sign-in then loaded the actual feed, Messenger and old
   decrypted messages. No new ordinary messages were sent. Test calls naturally
   left call events in the existing test DM.
3. Google Play automatically updated System WebView to 159.0.8154.107 at
   13:08:03 PST. Android stopped the debug process with exit reason 16,
   `PACKAGE UPDATED`, description `stop com.google.android.webview due to
   installPackageLI`. Reopening restored both social and SDK sessions without
   another password. This was not attributed to an application crash.
4. iOS → Android audio: while Social was foreground, a full-screen incoming call
   and heads-up notification appeared with phone icon and Answer/Decline controls.
   Answer opened the call and the first microphone permission dialog. This short
   call ended before media acceptance; media is established by the next test.
5. Android → iOS audio: both clients joined. Android WebRTC reported connected
   ICE/DTLS and stable signaling. Audio received grew from 30,270 bytes / 249
   packets to 53,887 / 445; sent grew from 8,461 / 106 to 28,664 / 328. Selected
   candidate pair was succeeded/nominated, RTT 54 → 16 ms. These are real RTP
   counters, not a mock or an inference from the call screen.
6. iOS → Android video while Android was on Home: heads-up incoming video
   notification appeared, and its Video action opened the call. Received video
   grew from 2,562,119 bytes / 181 decoded frames to 5,823,531 / 451. Selected
   remote peer was LA `104.128.72.153:7882`, UDP host candidate. The first camera
   permission was granted through Android's normal dialog; this leg alone did
   not establish outgoing Android video.
7. Android → iOS video after permissions: Android displayed the moving iOS test
   pattern (time/frame counter) and its own emulated camera preview. Received
   video grew 2,452,145 → 5,406,839 bytes, decoded frames 30 → 111; sent video
   grew 119,967 → 254,791 bytes, encoded frames 53 → 117. Audio counters grew
   in both directions as well. ICE/DTLS connected, selected remote candidate
   LA `104.128.72.153:7883` UDP host. The iOS branch separately observed incoming
   decoded frame callbacks 60 → 120 → 300 and WebKit display delivery.
8. Notification shade showed `Call in progress` with phone icon; tapping it
   returned to the active video call. End returned to the DM; after teardown,
   `CallForegroundService` was absent. iOS reported `hasRoomCall=false`.
9. Final Social return loaded the current feed. Embedded pages were actually
   observed on `antintwrk.com` earlier and on `antimsg.com` at the end, with the
   same reviewer account. Final feed document was complete, 7,996 visible-text
   characters, and visually rendered. Final routing preference was social
   `antimsg.com`, messenger `LA`; preferences were inspected, not modified.

## Route evidence and remaining limits

- Mac DNS: both connect.ru/connect.la and rtc.ru/matrix names resolved to
  `104.128.72.153`; public antintwrk.com resolved to `92.38.145.145`. The public
  address is not evidence of the backend location. Read-only unauthenticated
  native session probes returned HTTP 200 / LOGIN on both social domains.
- Current Android regional transport resolves edge hostnames and keeps canonical
  TLS hosts; no old `91.221.70.222` literal was found in the inspected appnav,
  network and Matrix implementation source trees. Actual call media reached LA.
- All successful observed media pairs used direct UDP host candidates. TURN
  relay, restrictive NAT, cellular networks, RU-origin access, locked-screen
  delivery, Doze and killed-process delivery remain untested. Background Home
  delivery does not by itself identify whether FCM or live SDK sync delivered it.
- Acoustic quality/ringtone audibility and physical camera quality are not
  accepted by emulator/synthetic media. This is not a production-release sign-off.
- The separately preserved release package 1.0.46 / 460 again failed during its
  boot-time FCM service with `No matching key found for the ciphertext in the
  stream`. This is the previously documented encrypted push-file anomaly, not
  established as a migration regression. Its data/keys were left intact; see
  [the original investigation](antintwrk-signout-audit-2026-11-29.md).

## Evidence and cleanup

RTC counters were read from existing peer connections through the debug WebView
CDP interface without changing ICE/media configuration or extracting tokens.
No full traffic logs, credentials or media recordings were retained.

Removed the two task-owned temporary screenshot/RTC probe files after checking
ownership and open handles: 143,360 allocated bytes freed. Removed only this
task's ADB forwarding on port 19246 and stopped its emulator. Kept installed
packages, AVD data, test histories, credentials and shared caches for continued
testing and investigation of the existing release anomaly. No configuration
files or other tasks' artifacts were removed.
