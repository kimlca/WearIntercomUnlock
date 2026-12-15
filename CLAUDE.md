# Intercom Unlock – project context

Private Android app that opens a **Ring Intercom** from a **Galaxy Watch (Wear OS)**: one tap, the door is open. It is a convenience feature for personal use. If it breaks, that is no drama, but it should be easy to fix.

## Goals

- **Watch:** open the app → the door unlocks immediately → haptic feedback → the app closes. Plus a **tile** and a **complication** with the same action.
- **The watch works on its own:** without the paired phone, over Wi-Fi or LTE.
- **Phone:** setup and management only. The phone does **not** unlock by itself (that is what the Ring app is for) and stores **no** Ring token. The only exception is the unlock test in the diagnostic screen "Ring test": it keeps tokens in memory only and exists for troubleshooting.
- No server, no Home Assistant, no cloud except Ring itself.

## Non-goals

- Unlocking from the phone via the Ring API
- Live video, doorbell notifications, intercom audio
- Multiple Ring accounts

## Architecture

Gradle project with three modules:

| Module    | Contents |
|-----------|----------|
| `:shared` | Pure Kotlin/JVM module: `RingClient` (stateless), `TokenManager` (mutex, refresh rules, tested on the JVM), `WearProtocol` (Data Layer paths and payloads), diagnostics (`DiagnosticLog`, `DiagnosticReport`) |
| `:mobile` | Phone app: start screen "Watch" (pairing incl. 2FA, intercom choice, watch status, unlock test via the watch, phone + watch report), sub-screens "Set up watch over Wi-Fi" (ADB), "Ring test" and "Open source licenses" |
| `:wear`   | Watch app without Compose (small APK): `UnlockActivity`, `PhoneListenerService`, `EncryptedCredentialStore`, `WatchGraph` (process singletons, exactly one `TokenManager`), later tile and complication |

`RingClient` lives in `:shared` because the phone needs login and the device list, and the watch needs refresh and unlock. It does not store or refresh tokens itself.

- Kotlin; Jetpack Compose on the phone, plain Android views on the watch (keeps the APK small for the ADB install)
- Tiles: `androidx.wear.tiles` + `androidx.wear.protolayout`
- Complication: `androidx.wear.watchface.complications.datasource`
- HTTP: OkHttp, JSON with kotlinx.serialization
- **Both apps have the same `applicationId` and the same signature**, otherwise the Data Layer does not work.
- Watch manifest: `com.google.android.wearable.standalone = true`

## Token concept (important)

Ring **rotates the refresh token on every renewal**: the old one becomes invalid, the new one must be stored immediately. Therefore **exactly one device** holds the token: the watch.

### Pairing (once, on the phone)

1. The phone creates a random `hardware_id` (UUID) for the watch.
2. Login with e-mail, password and, if needed, a 2FA code under this `hardware_id` → access token + refresh token + `expires_in`.
3. Fetch the device list with the **access token** (no refresh!) and let the user choose the intercom.
4. Send the payload to the watch: `refreshToken`, `accessToken`, `accessTokenExpiresAt`, `hardwareId`, `deviceId`, `deviceName`.
   - Transfer via **MessageClient** (not DataClient, because DataItems are synced and persisted).
   - The watch confirms receipt with an ack. Without the ack the pairing counts as failed and the user has to try again.
5. After the ack the phone deletes **all** token data from memory. It persists none of it.

### On the watch

- Storage: DataStore, values encrypted with an AES-GCM key from the Android Keystore (EncryptedSharedPreferences is deprecated).
- **All token refreshes run through a single `Mutex`** (activity, tile, complication and worker can trigger in parallel). A second refresh with the same refresh token locks the app out.
- A new refresh token is **persisted before** the new access token is used.
- Renew the access token proactively when it expires in less than 5 minutes. Always read the lifetime from `expires_in`, never assume it (partner docs: about 4 h access, about 30 days refresh; the unofficial client may differ).
- `PeriodicWorkRequest` (WorkManager), **weekly**, constraint: network connected → renew the tokens so the refresh token does not expire with rare use. Implemented as `TokenRefreshWorker` (scheduled on every app start, unique work, policy UPDATE): it skips the refresh if the refresh token was renewed within the last 3 days (`TokenManager.refreshIfOlderThan`), because every refresh invalidates the previous token; on network/server errors it retries with exponential backoff.

### Data Layer protocol

All paths and payloads are in `WearProtocol` (`:shared`), including a table. In addition to `/status` and `/unlock-test`: `/pairing` + `/pairing/ack`, `/unpair`, `/unlock-test/result`, `/diagnostics/request` + `/diagnostics/report` (the watch sends its finished, redacted report), `/update/request` + `/update/progress` (self-update of the watch, see Release). The watch announces itself with the capability `intercom_unlock_watch`.

### Status watch → phone

DataClient DataItem under `/status` (contains no secrets): `paired`, `deviceName`, `lastUnlockAt`, `lastUnlockResult`, `lastError`, `refreshTokenRenewedAt`, `needsRepairing`. `lastUnlockResult` is a code (`OK`, `NOT_PAIRED`, `NEEDS_REPAIRING`, `ERROR <class>`) that the phone shows in its own language.
Optionally the phone sends the message `/unlock-test` to the watch, and the watch then unlocks by itself.

## Ring API (unofficial)

> Derived from `ring-client-api` (dgreif/ring, TypeScript) and `python-ring-doorbell`. **Verify against the current source of both projects before implementing**, because Ring changes details without notice. Take headers, client ID and body format 1:1 from there.
>
> **Verified in December 2026** (ring-client-api `356655a`, python-ring-doorbell `e71ae39`), implemented in `RingClient`:
> - OAuth body as **JSON** like ring-client-api (python sends form-urlencoded, both work). Always send `2fa-support` and `2fa-code` (empty without a code), also when refreshing. `User-Agent: android:com.ringapp`.
> - All API calls send `Authorization`, `hardware_id` and the same `User-Agent`.
> - Wrong 2FA code: HTTP 400 with an `error` starting with `Verification Code`. Too many 2FA codes (max. 10 in 10 minutes): HTTP 400 with `error_description = "too many requests from dependency service"`.
> - Session: ring-client-api only creates one when an API call returns 404 with the `hardware_id` in the body; python always creates one before fetching devices. `RingClient` does it like ring-client-api (create once, then retry).
> - Unlock: ring-client-api sends `user_id: 0` without a request `id`, python sends `user_id: -1` (default) with a random `id`. We send `user_id: 0` with an `id`; no profile request is needed. Python treats `result.code == 0` as success, ring-client-api ignores the response. We accept 2xx as long as no `result.code` other than 0 comes back.
> - No automatic request retries (OkHttp `retryOnConnectionFailure = false`), so a refresh token is never used twice.
>
> **Confirmed on real hardware** (Ring test 0.1.0, 2026-12-11, `intercom_handset_audio`, Direct Unlock):
> - 2FA by SMS: 412 with `tsv_state=sms`, then 200 with the code.
> - `expires_in` = 14400 s (4 h) on login and refresh.
> - Refresh rotates the refresh token; unlocking with the new tokens works.
> - No session needed: `ring_devices` returns 200 directly.
> - Unlock with `user_id: 0` opens the door, response HTTP 200 with `result.code = 0`, 1.2 to 2.2 s.

### Auth – `POST https://oauth.ring.com/oauth/token`

- Password login: `grant_type=password`, `username`, `password`, `client_id=ring_official_android`, `scope=client`
- Refresh: `grant_type=refresh_token`, `refresh_token`, `client_id=ring_official_android`, `scope=client`
- Headers (per ring-client-api): `hardware_id: <uuid>`, `2fa-support: true`, `2fa-code: <code or empty>`, an Android-like `User-Agent`
- 2FA: the first request returns **HTTP 412** with delivery info (`tsv_state`: sms/email/totp, possibly a masked phone number). Then repeat the same request with the `2fa-code` header.
- Errors: 400 (e.g. wrong 2FA code), 401 (wrong credentials or invalid refresh token), 429 (rate limit)
- Note: newer versions of ring-client-api wrap the refresh token as Base64 JSON `{ "rt": <token>, "hid": <hardware_id> }`. That is a wrapper of the library, not part of the Ring API. We store token and `hardware_id` separately.

### Session (check whether needed)

ring-client-api creates a session after login: `POST https://api.ring.com/clients_api/session` with `device.hardware_id`, `device.os = "android"` and metadata. Only implement it if the calls below fail without a session. (Confirmed not needed, see above; `RingClient` creates one only on the 404 described above.)

### Devices – `GET https://api.ring.com/clients_api/ring_devices`

Header `Authorization: Bearer <access_token>`. Intercoms are in the `other` array, `kind` is e.g. `intercom_handset_audio` or `intercom_handset_video`. Relevant are `id` and `description` (name).

### Unlock – `PUT https://api.ring.com/commands/v1/devices/{id}/device_rpc`

```json
{
  "command_name": "device_rpc",
  "request": {
    "id": "<uuid>",
    "jsonrpc": "2.0",
    "method": "unlock_door",
    "params": { "door_id": 0, "user_id": 0 }
  }
}
```

`user_id`: compare ring-client-api and python-ring-doorbell. If needed, fetch the Ring user ID from `GET https://api.ring.com/clients_api/profile` and send it along when pairing. (Not needed: `0` works, see above.)

Success: HTTP 2xx, and check the response (field `result`) if present.

## Unlock flow on the watch

1. The activity starts (transparent theme, at most a small progress indicator).
2. Access token valid? Otherwise refresh under the mutex.
3. PUT `device_rpc` with a 10 s timeout.
4. On 401: refresh once and repeat the request. A second 401, or a refresh failing with 400/401 → `needsRepairing = true`.
5. Haptics: short-short = success, long = error. Write the status to `/status`, then `finish()`.
6. No network → error haptics immediately, no waiting.

Tile and complication only start this activity (LaunchAction or PendingIntent) and contain no network logic of their own.

With `needsRepairing` the watch shows a short hint "Set up again on the phone" instead of the haptics.

## Rules

- **Never log tokens, passwords or 2FA codes**, not even in debug builds. Sanitize error messages before storing them.
- Keep password and 2FA code in memory only, never persist them.
- No analytics, no crash reporting to third parties.
- The Ring API is unofficial: keep the network code in one class, `RingClient`, so API changes can be handled in one place.
- Minimal dependencies, minSdk suitable for Wear OS 4+ on the watch.

## Language and localization

- **Documentation, README and code comments: English.** New `CHANGELOG.md` entries and release notes: English. Older changelog entries stay in German.
- **App UI: English by default, German if the device language is German.** All user-visible texts are string resources: `values/` = English, `values-de/` = German. Phone: `mobile/src/main/res/values*/strings_ui.xml`; watch: `wear/src/main/res/values*/strings.xml`. Every new text needs both languages (lint `MissingTranslation` fails otherwise).
- **Diagnostic logs and reports: always English**, not translated. They are technical and must read the same regardless of the device language. The same applies to `RingException` messages and the status codes in `/status`.
- In Compose use `stringResource`, not `LocalContext.current.getString` (lint `LocalContextGetResourceValueCall`); view models use `application.getString`.

## License

- Project: **GPL-3.0** (`LICENSE`) with an **additional permission under GPL section 7** for Google Play services (text in `README.md`, section "License"). The permission is needed because `play-services-wearable` is proprietary.
- Third-party parts and bundled libraries are listed in `THIRD_PARTY_NOTICES.md`; the Apache-2.0 text is in `LICENSES/Apache-2.0.txt`. `Spake2.kt` and `Ed25519.kt` are derived from BoringSSL and therefore carry its copyright header.
- New dependency → add it to `THIRD_PARTY_NOTICES.md`. Only GPL-3.0-compatible licenses (Apache-2.0, MIT, BSD, LGPL …); deliberately no `libadb-android` or similar.
- The phone app shows everything under "Diagnostics → Open source licenses"; the Gradle task `copyLicenses` copies the files to `assets/licenses/` at build time.

## Known limitation

If the intercom is set to **Ring-to-Open** in the Ring app, it only opens during an active call from the building entrance. Direct unlocking only works in **Direct Unlock** mode.

## Development, testing and release (important)

The user has **no PC**. They test only with phone and watch. Therefore:

- **No console tools** as a way of testing. Anything that has to be tested against real hardware or the real Ring API gets a diagnostic screen in the app.
- **Reports show the build commit** next to the version, e.g. `App: 0.2.1 (3, d10a5dc)` (`BuildConfig.GIT_COMMIT`, set in the root `build.gradle.kts`; `-dirty` = built with uncommitted changes). Each release has its own version; the commit is an extra check of which build is installed.
- **Every app has a diagnostic report** (`DiagnosticReport` in `:shared`) that the user copies to the clipboard via "Copy report" and sends back. It is the basis for debugging. The report never contains tokens, passwords or 2FA codes; known secrets are redacted in addition. Events are state changes and HTTP calls (method, path, status, duration, Ring `error`), no headers or bodies.
- **Installation via GitHub releases.** The repo is public. The first install is `phone-x.y.z.apk` from the release page, the watch app then via ADB (below).
- **In-app updater** (section "Updates" on the phone's start screen; `update/` in `:shared`: `ReleaseCatalog` reads `api.github.com/repos/kimlca/WearIntercomUnlock/releases`, newest asset by prefix, drafts skipped, pre-releases included; `AppVersion` compares versions):
  - Phone: `UpdateViewModel` downloads `phone-*.apk`, checks package name and `versionCode`, installs with `PackageInstaller` (Android shows the confirmation; result in `PhoneUpdateReceiver`).
  - Watch: the phone sends `/update/request`; `WatchUpdater` on the watch downloads `watch-*.apk` and installs it with `USER_ACTION_NOT_REQUIRED`. If Android still asks (`STATUS_PENDING_USER_ACTION`; a background app may not open the dialog), the watch posts a notification that opens the confirmation. Progress goes back as `/update/progress` (`UpdateStage`); the final `DONE` is sent by the new version on start (`reportPendingResult`).
  - The watch needs "install unknown apps" (`appops set … REQUEST_INSTALL_PACKAGES allow`) and `POST_NOTIFICATIONS` (`pm grant`). The ADB installer grants both after every install (`WatchInstallCommands.Grant`). Without them the watch reports `INSTALLS_NOT_ALLOWED` / `NOTIFICATIONS_NOT_ALLOWED` and the phone points to the ADB setup.
- **The phone app installs the watch app over ADB** (the watch's "Wireless debugging", no computer): package `mobile/.../adb/`, taken from GalaxyTimerSync (`phone/.../adb/`, release `v1.0.0`; screen layout follows its `WatchSetupActivity`; described there in `docs/ARCHITEKTUR.md` section 3.7). mDNS discovery, pairing with the 6-digit code (TLS 1.3 + SPAKE2), then `cmd package install`. The watch APK of the same build type ships inside the phone app as `assets/watch.apk` (Gradle task `embedWatchApk*` in `mobile/build.gradle.kts`), so the first install works offline and always matches the phone build. Pairing needs Android 12+ on the phone (`SSLSockets.exportKeyingMaterial`). `watch-x.y.z.apk` in the release stays for ADB from a computer.
- Watch app: `android_wear_capabilities` is only read by Play services, so `wear/src/main/res/raw/keep.xml` protects the resource from the resource shrinker (otherwise the phone cannot find the watch; `verify.yml` checks it). The phone also falls back to the directly connected watch.
- Phone app: `targetSdk` deliberately 36, not 37 (Android 17 may gate local network access for apps targeting 37 behind a new permission; that would hit mDNS and the ADB connection).
- In the container you can build and run JVM tests; there is no emulator (no KVM).

### Release

**Every APK the user tests comes from a GitHub release.** Never send locally built APKs (not in chat, not anywhere). The chat may additionally carry exactly the APKs of a published release, nothing else.

- **Test builds = pre-releases** (`"prerelease": true`). When a change is ready to test, publish it as a pre-release and tell the user. **Full releases** (`"prerelease": false`) only when the user explicitly asks.
- **Every (pre-)release has its own version.** Development continues on that version number until it is released; right after a release, the next change goes to the next version (e.g. 0.2.1 → 0.2.2, `versionCode` +1). So no two different builds ever share a version.
- Without a release step: no version bump, no change to `.release-request.json`, no push and no merge to `main`. Work happens on the feature branch.

1. Increase `intercom.versionCode` (+1) and `intercom.versionName` in `gradle.properties`.
2. `CHANGELOG.md`: rename `## [Unreleased]` to `## [x.y.z]` and add a new empty `## [Unreleased]` section. That section becomes the release notes.
3. Set `.release-request.json` (`enabled`, `version`, `prerelease`, unique `request_id`).
4. Merge to `main` → `.github/workflows/release.yml` builds, signs, verifies with `apksigner` and publishes `phone-x.y.z.apk` and `watch-x.y.z.apk` as release `vx.y.z`. Both apps always share one version (the protocol is not versioned).

`verify.yml` runs on every push without secrets (tests + unsigned release build).

### Signing

- EC key (P-256) in `signing/release.jks`, alias `release`, store and key password identical. `signing/` is in `.gitignore` and must never be committed.
- Repository secrets: `SIGNING_KEY_BASE64` (keystore as Base64) and `SIGNING_PASSWORD`. The user has a copy of both values.
- **The key must never change.** Android only installs updates with the same signature, and the Data Layer only connects apps signed the same way. If it is lost: uninstall both apps, install again, pair again.

## Suggested order

1. ✅ `RingClient` + debug screen in the phone app (Ring test): login incl. 2FA, device list, refresh, unlock, diagnostic report
2. ✅ `:wear`: token storage (Keystore + DataStore), mutex refresh, unlock activity
3. ✅ `:mobile`: login UI, intercom choice, pairing via MessageClient incl. ack
   - ✅ Installing the watch APK from the phone over ADB (taken from GalaxyTimerSync)
   - Confirmed on hardware (2026-12-11, phone 0.2.1, watch 0.2.0, Galaxy Watch Ultra 2 SM-L715F, Android 17): ADB pairing and install, pairing with ack in 0.8 s, unlocking from the watch over Wi-Fi (Ring response 1.8 s, `result.code=0`), watch report to the phone.
   - Confirmed in daily use (2026-12-13/14, watch 0.2.0): automatic refresh before unlocking after the access token expired (refresh 1.1 s, new refresh token persisted and used again the next day), unlocking via the phone's Bluetooth connection (about 3.3 s incl. refresh). 2026-12-15: unlocking over LTE without the phone (refresh 0.6 s, unlock 1.2 s); the `/status` written while disconnected reached the phone after reconnecting. All three network paths (Wi-Fi, Bluetooth via phone, LTE) work. Updating the watch app over ADB (0.2.0 → 0.2.1) kept the pairing and tokens, and the phone then found the watch by its capability.
4. Tile + complication
5. WorkManager refresh (✅ weekly `TokenRefreshWorker`; first run on the watch 2026-12-15 right after the install, correctly `SKIPPED` because the token was 1 h old; a real background refresh is still open), status sync, re-pairing flow
6. In-app updater: confirmed on hardware (2026-12-15, 0.2.3): ADB install 0.2.1 → 0.2.3 with both grants ok, the watch answers `/update/request` (CHECKING → UP_TO_DATE in 1.3 s). Download and install of a newer release still open.
