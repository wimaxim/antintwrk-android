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

### Follow-up: exact encrypted store and logout ordering

The existing release mapping file has exactly the map ID from the crash:
`1085993ece74f22065acc80ee7f044cf99e3271c88db9f97c10a20c68f83a3c6`.
Its relevant frames resolve as follows:

- Obfuscated `DefaultAudioFocus$MetroFactory.invoke:67` resolves to
  `PushHistoryBindingContainer.providesPushDatabase:44` (mapping range 58–70).
- Obfuscated `CreateKCallableVisitor.getSecret:54` resolves to
  `RandomDatabaseSecretProvider.getSecret:35` (mapping range 50–57), the existing
  encrypted-file read branch, not secret generation.
- This selects `context.getDatabasePath("push_database.key")`, read before
  opening `push_database.db`. The failure is in decrypting the wrapper containing
  the SQLCipher key, not proven corruption of the SQLCipher database itself and
  not a Matrix history key file.

Read-only Package Manager observations on the preserved installation: app UID
**10213**, package `com.antintwrk.app`, version **1.0.46 / 460**, data directory
`/data/user/0/com.antintwrk.app`, first installation 14 October and last update
28 October. The owner of the Android app sandbox is that UID. Individual file
inode ownership, sizes and timestamps were **not** observable: ordinary ADB `stat`
returned Permission denied and `run-as` returned package not debuggable. No root,
data extraction, signing change or protective-setting bypass was attempted.

Resolved store locations and key sources (paths derived from the matched release
frame and Android's reported data directory; private file contents not read):

| Object | Location / source |
| --- | --- |
| Encrypted database key file | `/data/user/0/com.antintwrk.app/databases/push_database.key` |
| Push notification history database | `/data/user/0/com.antintwrk.app/databases/push_database.db` |
| Tink keyset preferences | `/data/user/0/com.antintwrk.app/shared_prefs/__androidx_security_crypto_encrypted_file_pref__.xml` |
| Keyset preference entry | `__androidx_security_crypto_encrypted_file_keyset__` |
| Android Keystore master alias | `_androidx_security_master_key_`, app UID namespace |

`EncryptedFile` uses AES256_GCM_HKDF_4KB StreamingAead and the file's basename as
associated data. The keyset is shared by these encrypted-file wrappers within the
app, distinct from the Matrix custody vault. The cached Tink 1.23.0 implementation
also has a global lock around keyset read/generation; an ordinary same-process
initialization race is not established by this crash.

Checked the logout order and cleanup namespaces:

1. `RustMatrixClient.logout` first revokes remotely, then calls `destroy`, then
   deletes only session `files/sessions/<uuid>` and `cache/<uuid>` directories,
   then removes its session-store entry. These paths do not contain the global
   push database or keyset preferences.
2. The push session listener removes that actor's entry in
   `push_client_secret_store` and its per-session push store. That client secret
   is not the encrypted-database keyset. The separate explicit reset-history
   action deletes table rows/preferences, not the shared encryption keyset.
3. Last-session lockscreen cleanup deletes only
   `elementx.SECRET_KEY_ALIAS_PIN_CODE` and `elementx.SECRET_KEY_ALIAS_BIOMETRIC`,
   not `_androidx_security_master_key_`.
4. Social logout clears its own cookies/account hints/push routes and Credential
   Manager sign-in state. No source path found deletes the Tink preferences or
   its master alias during managed logout.
5. Database migration can replace a database secret, but this exception occurs
   while reading the existing key **before** opening the database and invoking
   its migration callback. It is not evidence that logout ran that migration.

Observed order remains: old release login and readable chat list → SDK revoke
200 → unexpected emulator guest reboot → Welcome → ordinary relogin → this
encrypted-file read exception. A later cold boot did not repair it. There are
no pre-incident keyset/file metadata to prove which object changed, whether
associated data differed, or whether a ciphertext was damaged. No product defect
that deletes the live keyset during logout was demonstrated; no speculative
cryptographic repair was applied.

Safe remaining path: preserve this AVD and app sandbox. If further investigation
is authorized to update that installation, use an update signed compatibly with
the existing app to collect only file existence/size/timestamps, keyset-entry
presence and Keystore-alias presence **before** invoking any create-or-load
helper. Keep key bytes, keyset contents and database data private, and fail without
reset/rekey on an unreadable existing file. This step was not performed because
the current follow-up explicitly forbids changing the existing installation.
No new build, server action, logout repetition or debug acceptance campaign was
needed for this diagnosis. The emulator was started only for package/permission
metadata and stopped afterward; no task temporary files were created.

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
