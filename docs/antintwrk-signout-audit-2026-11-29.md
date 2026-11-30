# Android Sign out investigation — 29 November 2026

Requested by the owner through the Rust integration chat. Android owns client
changes; the Rust chat coordinates the server repair and the iOS chat tests iOS.
No user history, identities, recovery keys or existing user sessions may be reset
to make the test pass.

## Observed installation

Existing Android emulator `Antintwrk_16KB_API36`, API 36, installed release
`com.antintwrk.app` 1.0.46 / 460. Started without loading a new APK or wiping data.
No physical Android was attached. Used one existing ordinary reviewer account,
with credentials read from its established private fixture without printing them.

- Social login succeeded.
- Social-only Settings → Sign out returned to sign-in with an empty password.
- Process restart showed Welcome, without resurrecting social authentication.
- A second social login succeeded, but Messenger bootstrap did not complete.
- Sign out after that failed bootstrap again returned to sign-in.

The unsuccessful Messenger bootstrap was traced to LA MAS, not inferred from an
HTTP 200 check: `/authorize` → upstream authorization → social-identity authorize
→ upstream callback succeeded, then `/upstream/link/<id>` returned HTTP 500.
`docker logs antimsg-mas-1` reported at 01:23:46, 01:24:46 and 01:26:02 UTC on
30 November: `plpgsql.so: undefined symbol: heap_datum_update_type`.

Read-only LA inspection: running PostgreSQL PID 1769 was 16.15
(`16.15-1.pgdg26.04+2`), started 16 November. `/proc/1769/exe` pointed at deleted
`/usr/lib/postgresql/16/bin/postgres`. The on-disk executable and
`/usr/lib/postgresql/16/lib/plpgsql.so` belonged to installed package
`postgresql-16 16.16-1.pgdg26.04+1`. Server repair is coordinated by the Rust chat;
this Android investigation performed no server restart, failover or configuration
change. This bootstrap defect alone does not prove the owner's logout cause.

## Client correction

Previously the social shell attempted custody/recovery/verification and SDK
logout itself, then delegated to the session owner on failure, which repeated
the entire attempt. Its own timeout was treated like lifecycle cancellation and
could finish without exposing retry/cancel.

The social shell now delegates to the existing session owner once. That owner
keeps its busy guard and progress UI, runs custody + SDK verification + SDK logout,
and exposes the existing localized retry/cancel dialog for failures including
guard deadlines. Lifecycle cancellation still propagates. No safety check was
removed. Diagnostic logs contain only a fixed recovery stage and exception type.

## Verification and limits

- Original focused JVM baseline: 39 passed, 1 skipped (default non-native flags).
- Controlled expired social admission test: no escrow access or crypto
  initialization before valid same-actor admission; explicit retry with renewed
  CSRF succeeds using two reads, without creating a new secret.
- Added tests cover one successful attempt, guard refusal, failure/explicit retry,
  internal timeout, SDK failure/retry, cancellation and enclosing timeout.
- Managed configuration (`antintwrkNativeAuth`, `antintwrkOnboarding`,
  `antintwrkWebFeed` enabled): 48 tests passed, one optional external-fixture test
  skipped. Includes the actual `RustMatrixClient` wrapper with fake FFI verifying
  that remote logout failure retains its session/store/delegate and permits retry.
- Post server-repair old release: Messenger loaded, then SDK sign-out reached
  Welcome; nginx recorded upstream link 303, custody reads 200 and OAuth revoke
  200. A subsequent unexpected emulator guest reboot was followed by an encrypted
  local-file failure on relogin (see limitation below).
- Built and installed the current source in the separate debug package, using
  existing development signing/Firebase configuration. Its diagnostic default
  version is **1.0.23 / 202609042**, not a store release or downgrade of the
  installed 1.0.46 package. That release package and its data were left intact.
- Actual debug UI: normal login → Messenger → old test messages readable; recovery
  logged Ready. Airplane mode only on the emulator caused Sign out to show the
  existing recovery failure dialog. Cancel retained the chat. A second offline
  attempt followed by restoring the network and pressing Retry reached Welcome.
- Force-stop/start after logout remained at Welcome. Normal relogin restored the
  same readable old conversation, with Ready logged again. Another process restart
  while logged in retained the account. Final Sign out from **Social** Settings
  reached Welcome. No messages were sent, and no keys/history were reset.
- Internal guard timeout and enclosing cancellation are covered by JVM tests;
  device failure/retry/cancel above used a real network outage, not an injected
  SDK response. Expired-social-admission retry remains a controlled JVM check,
  not a live forced cookie expiry. Raw old cookies were not extracted; the Rust
  chat separately verified native revocation and rejected old social sessions.
- Physical devices, updating the existing release package, and iOS are not
  accepted by this report. iOS is handled by its parallel chat.

## Existing-installation limitation

After the emulator guest rebooted during the old release scenario, reopening its
Matrix session crashed with `java.io.IOException: No matching key found for the
ciphertext in the stream`, through `EncryptedFileInputStream` and
`SqlCipherDriverFactory`. A cold boot with `-no-snapshot` did not repair it. We
did not delete/reset that file, keys, database, app data or account session to
hide the failure. Cause is not established: do not claim either snapshot damage
or a product logout defect as proven. The separate debug package did **not**
reproduce the crash across the complete restart/relogin cycle. This remains a
specific release-upgrade acceptance limitation, not permission to erase data.

After final UI sign-out, airplane mode was confirmed disabled and the owned
emulator stopped. Checked file ownership, open-file handles and absence of an
Android build before deleting the task screenshot, five diagnostic APK variants
and their generated output metadata: seven files, 1,002,819,584 allocated bytes
(about 956 MiB). The installed debug package, original release installation and
AVD data remain for reproduction; particularly the release ciphertext anomaly
must not be hidden by wiping its data. Existing private reviewer credentials and
shared build caches remain unchanged. Diagnostic ARM64 APK SHA-256 before cleanup:
`ba3a4092014638044452b5f705bc48534731be2149fb262c66580bbb90230291`.
No new store release or GitHub push is part of this diagnostic stage.
