# Intercom Unlock – Projektkontext

Private Android-App, mit der sich ein **Ring Intercom** per **Galaxy Watch (Wear OS)** öffnen lässt: ein Tipp, die Tür ist offen. Es ist ein Komfort-Feature für den Eigengebrauch. Wenn es ausfällt, ist das kein Drama, es soll dann aber leicht zu reparieren sein.

## Ziele

- **Uhr:** App öffnen → Tür wird sofort entriegelt → Haptik-Feedback → App schließt sich. Dazu eine **Tile** und eine **Komplikation** mit derselben Aktion.
- **Uhr funktioniert autark:** ohne gekoppeltes Handy, über WLAN oder LTE.
- **Handy:** nur Einrichtung und Verwaltung. Das Handy entriegelt **nicht** selbst (dafür gibt es die Ring-App) und speichert **kein** Ring-Token. Einzige Ausnahme ist der Öffnen-Test im Diagnose-Bildschirm „Ring-Test“: Er hält Tokens nur im Speicher und dient nur zur Fehlersuche.
- Kein Server, kein Home Assistant, keine Cloud außer Ring selbst.

## Nicht-Ziele

- Unlock vom Handy aus über die Ring-API
- Live-Video, Klingel-Benachrichtigungen, Gegensprechen
- Mehrere Ring-Accounts

## Architektur

Gradle-Projekt mit drei Modulen:

| Modul     | Inhalt |
|-----------|--------|
| `:shared` | Reines Kotlin/JVM-Modul: `RingClient` (zustandslos), `TokenManager` (Mutex, Refresh-Regeln, auf der JVM getestet), `WearProtocol` (Data-Layer-Pfade und Payloads), Diagnose (`DiagnosticLog`, `DiagnosticReport`) |
| `:mobile` | Handy-App: Startbildschirm „Uhr“ (Kopplung inkl. 2FA, Intercom-Auswahl, Uhr-Status, Öffnen-Test über die Uhr, Bericht Handy + Uhr), Unterseiten „Uhr-App installieren“ (ADB über WLAN) und „Ring-Test“ |
| `:wear`   | Uhr-App ohne Compose (kleine APK): `UnlockActivity`, `PhoneListenerService`, `EncryptedCredentialStore`, `WatchGraph` (Prozess-Singletons, genau ein `TokenManager`), später Tile und Komplikation |

`RingClient` liegt in `:shared`, weil das Handy Login und Geräteliste braucht und die Uhr Refresh und Unlock. Er speichert und erneuert selbst keine Tokens.

- Kotlin, Jetpack Compose (Handy), Compose for Wear OS (Uhr)
- Tiles: `androidx.wear.tiles` + `androidx.wear.protolayout`
- Komplikation: `androidx.wear.watchface.complications.datasource`
- HTTP: OkHttp (oder Ktor), JSON mit kotlinx.serialization
- **Beide Apps haben dieselbe `applicationId` und dieselbe Signatur**, sonst funktioniert der Data Layer nicht.
- Uhr-Manifest: `com.google.android.wearable.standalone = true`

## Token-Konzept (wichtig)

Ring **rotiert das Refresh-Token bei jeder Erneuerung**: Das alte wird ungültig, das neue muss sofort gespeichert werden. Deshalb hat **genau ein Gerät** das Token, und zwar die Uhr.

### Kopplung (einmalig, auf dem Handy)

1. Handy erzeugt eine zufällige `hardware_id` (UUID) für die Uhr.
2. Login mit E-Mail, Passwort und ggf. 2FA-Code unter dieser `hardware_id` → Access-Token + Refresh-Token + `expires_in`.
3. Mit dem **Access-Token** (ohne Refresh!) die Geräteliste abrufen, Intercom auswählen lassen.
4. Payload an die Uhr senden: `refreshToken`, `accessToken`, `accessTokenExpiresAt`, `hardwareId`, `deviceId`, `deviceName`.
   - Übertragung per **MessageClient** (nicht DataClient, weil DataItems synchronisiert und persistiert werden).
   - Die Uhr bestätigt den Empfang mit einem Ack. Bleibt das Ack aus, gilt die Kopplung als fehlgeschlagen, und der Nutzer muss es erneut versuchen.
5. Nach dem Ack löscht das Handy **alle** Token-Daten aus dem Speicher. Es persistiert nichts davon.

### Auf der Uhr

- Speicherung: DataStore, Werte mit einem AES-GCM-Schlüssel aus dem Android Keystore verschlüsseln (EncryptedSharedPreferences ist deprecated).
- **Alle Token-Refreshes laufen über einen einzigen `Mutex`** (Activity, Tile, Komplikation und Worker können parallel auslösen). Ein doppelter Refresh mit demselben Refresh-Token sperrt die App aus.
- Ein neues Refresh-Token wird **persistiert, bevor** das neue Access-Token benutzt wird.
- Access-Token proaktiv erneuern, wenn es in weniger als 5 Minuten abläuft. Laufzeit immer aus `expires_in` lesen und nicht fest annehmen (Partner-Doku: ca. 4 h Access, ca. 30 Tage Refresh; beim inoffiziellen Client kann das abweichen).
- `PeriodicWorkRequest` (WorkManager), **wöchentlich**, Constraint: Netzwerk verbunden → Token erneuern, damit das Refresh-Token auch bei seltener Nutzung nicht abläuft.

### Data-Layer-Protokoll

Alle Pfade und Payloads stehen in `WearProtocol` (`:shared`), inklusive Tabelle. Zusätzlich zu `/status` und `/unlock-test`: `/pairing` + `/pairing/ack`, `/unpair`, `/unlock-test/result`, `/diagnostics/request` + `/diagnostics/report` (die Uhr schickt ihren fertigen, geschwärzten Bericht). Die Uhr meldet sich über die Capability `intercom_unlock_watch`.

### Status Uhr → Handy

DataClient-DataItem unter `/status` (enthält keine Geheimnisse): `paired`, `deviceName`, `lastUnlockAt`, `lastUnlockResult`, `lastError`, `refreshTokenRenewedAt`, `needsRepairing`.
Optional sendet das Handy die Nachricht `/unlock-test` an die Uhr, und die Uhr öffnet dann selbst.

## Ring-API (inoffiziell)

> Abgeleitet aus `ring-client-api` (dgreif/ring, TypeScript) und `python-ring-doorbell`. **Vor der Implementierung im aktuellen Quellcode beider Projekte verifizieren**, denn Ring ändert Details ohne Ankündigung. Header, Client-ID und Body-Format 1:1 von dort übernehmen.
>
> **Verifiziert im Dezember 2026** (ring-client-api `356655a`, python-ring-doorbell `e71ae39`), umgesetzt in `RingClient`:
> - OAuth-Body als **JSON** wie ring-client-api (python sendet form-urlencoded, beides geht). `2fa-support` und `2fa-code` (leer, wenn kein Code) immer mitsenden, auch beim Refresh. `User-Agent: android:com.ringapp`.
> - Alle API-Aufrufe senden `Authorization`, `hardware_id` und denselben `User-Agent`.
> - Falscher 2FA-Code: HTTP 400 mit `error`, das mit `Verification Code` beginnt. Zu viele 2FA-Codes (max. 10 in 10 Minuten): HTTP 400 mit `error_description = "too many requests from dependency service"`.
> - Session: ring-client-api legt sie nur an, wenn ein API-Aufruf 404 mit der `hardware_id` im Body liefert; python legt sie immer vor dem Abruf der Geräte an. `RingClient` macht es wie ring-client-api (einmal anlegen, dann wiederholen).
> - Unlock: ring-client-api sendet `user_id: 0` ohne Request-`id`, python sendet `user_id: -1` (Default) mit zufälliger `id`. Wir senden `user_id: 0` mit `id`; ein Profil-Abruf ist nicht nötig. Python wertet `result.code == 0` als Erfolg, ring-client-api ignoriert die Antwort. Wir akzeptieren 2xx, solange kein `result.code` ungleich 0 kommt.
> - Kein automatisches Wiederholen von Requests (OkHttp `retryOnConnectionFailure = false`), damit ein Refresh-Token nie doppelt benutzt wird.
>
> **Auf echter Hardware bestätigt** (Ring-Test 0.1.0, 2026-12-11, `intercom_handset_audio`, Direct Unlock):
> - 2FA per SMS: 412 mit `tsv_state=sms`, danach 200 mit Code.
> - `expires_in` = 14400 s (4 h) bei Login und Refresh.
> - Refresh rotiert das Refresh-Token; Öffnen mit den neuen Tokens funktioniert.
> - Keine Session nötig: `ring_devices` liefert direkt 200.
> - Unlock mit `user_id: 0` öffnet die Tür, Antwort HTTP 200 mit `result.code = 0`, Dauer 1,2 bis 2,2 s.

### Auth – `POST https://oauth.ring.com/oauth/token`

- Passwort-Login: `grant_type=password`, `username`, `password`, `client_id=ring_official_android`, `scope=client`
- Refresh: `grant_type=refresh_token`, `refresh_token`, `client_id=ring_official_android`, `scope=client`
- Header (laut ring-client-api): `hardware_id: <uuid>`, `2fa-support: true`, `2fa-code: <code oder leer>`, ein Android-artiger `User-Agent`
- 2FA: Die erste Anfrage liefert **HTTP 412** mit Infos zur Zustellung (`tsv_state`: sms/email/totp, ggf. maskierte Telefonnummer). Danach dieselbe Anfrage mit dem Header `2fa-code` wiederholen.
- Fehler: 400 (z. B. falscher 2FA-Code), 401 (falsche Zugangsdaten bzw. ungültiges Refresh-Token), 429 (Rate-Limit)
- Hinweis: Neuere Versionen von ring-client-api verpacken das Refresh-Token als Base64-JSON `{ "rt": <token>, "hid": <hardware_id> }`. Das ist ein Wrapper der Bibliothek und nicht Teil der Ring-API. Wir speichern Token und `hardware_id` getrennt.

### Session (prüfen, ob nötig)

ring-client-api legt nach dem Login eine Session an: `POST https://api.ring.com/clients_api/session` mit `device.hardware_id`, `device.os = "android"` und Metadaten. Nur implementieren, wenn die folgenden Aufrufe ohne Session fehlschlagen.

### Geräte – `GET https://api.ring.com/clients_api/ring_devices`

Header `Authorization: Bearer <access_token>`. Intercoms stehen im Array `other`, `kind` ist z. B. `intercom_handset_audio` oder `intercom_handset_video`. Relevant sind `id` und `description` (Name).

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

`user_id`: ring-client-api und python-ring-doorbell vergleichen. Falls nötig die Ring-User-ID aus `GET https://api.ring.com/clients_api/profile` holen und bei der Kopplung mitschicken.

Erfolg: HTTP 2xx und ggf. die Antwort prüfen (Feld `result`), Format verifizieren.

## Unlock-Ablauf auf der Uhr

1. Activity startet (transparentes Theme, höchstens ein kleiner Fortschrittsindikator).
2. Access-Token gültig? Sonst Refresh unter dem Mutex.
3. PUT `device_rpc` mit 10 s Timeout.
4. Bei 401: einmal refreshen und den Request wiederholen. Ein zweites 401 oder ein Refresh-Fehler mit 400/401 → `needsRepairing = true`.
5. Haptik: kurz-kurz = Erfolg, lang = Fehler. Status in `/status` schreiben, dann `finish()`.
6. Kein Netz → sofort Fehler-Haptik, kein Warten.

Tile und Komplikation starten nur diese Activity (LaunchAction bzw. PendingIntent) und enthalten keine eigene Netzwerklogik.

Bei `needsRepairing` zeigt die Uhr beim Öffnen statt der Haptik einen kurzen Hinweis „Am Handy neu einrichten“.

## Regeln

- **Tokens, Passwörter und 2FA-Codes niemals loggen**, auch nicht in Debug-Builds. Fehlermeldungen vor dem Speichern bereinigen.
- Passwort und 2FA-Code nur im Speicher halten, niemals persistieren.
- Keine Analytics, kein Crash-Reporting an Dritte.
- Die Ring-API ist inoffiziell: Netzwerk-Code in einer Klasse `RingClient` kapseln, damit sich API-Änderungen an einer Stelle anpassen lassen.
- Minimale Abhängigkeiten, minSdk passend zu Wear OS 4+ auf der Uhr.

## Lizenz

- Projekt: **GPL-3.0** (`LICENSE`) mit **Zusatzerlaubnis nach GPL §7** für Google Play-Dienste (Text in `README.md`, Abschnitt „License“). Die Zusatzerlaubnis ist nötig, weil `play-services-wearable` proprietär ist.
- Fremde Teile und gebündelte Bibliotheken stehen in `THIRD_PARTY_NOTICES.md`; der Apache-2.0-Text liegt in `LICENSES/Apache-2.0.txt`. `Spake2.kt` und `Ed25519.kt` sind aus BoringSSL abgeleitet und tragen deshalb dessen Copyright-Kopf.
- Neue Abhängigkeit → in `THIRD_PARTY_NOTICES.md` eintragen. Nur GPL-3.0-kompatible Lizenzen (Apache-2.0, MIT, BSD, LGPL …); `libadb-android` und Ähnliches bewusst nicht.
- Die Handy-App zeigt alles unter „Diagnose → Open-Source-Lizenzen“; der Gradle-Task `copyLicenses` kopiert die Dateien beim Build nach `assets/licenses/`.

## Bekannte Einschränkung

Ist das Intercom in Ring auf **Ring-to-Open** eingestellt, öffnet es nur während eines aktiven Anrufs vom Hauseingang. Direktes Entriegeln funktioniert nur im Modus **Direct Unlock**.

## Entwicklung, Test und Release (wichtig)

Der Nutzer hat **keinen PC**. Er testet ausschließlich mit Handy und Uhr. Daraus folgt:

- **Keine Konsolen-Werkzeuge** als Testweg. Was gegen echte Hardware oder die echte Ring-API getestet werden muss, bekommt einen Diagnose-Bildschirm in der App.
- **Jede App hat einen Diagnosebericht** (`DiagnosticReport` in `:shared`), den der Nutzer per „Bericht kopieren“ in die Zwischenablage legt und zurückschickt. Er ist die Debug-Grundlage. Der Bericht enthält nie Tokens, Passwörter oder 2FA-Codes; bekannte Geheimnisse werden zusätzlich geschwärzt. Ereignisse sind Zustandsänderungen und HTTP-Aufrufe (Methode, Pfad, Status, Dauer, Ring-`error`), keine Header oder Bodies.
- **Installation über GitHub-Releases.** Das Repo ist privat und hat keinen In-App-Updater. Der Nutzer lädt `phone-x.y.z.apk` am Handy aus dem Release herunter (GitHub-App bzw. Browser, angemeldet).
- **Uhr-App installiert die Handy-App per ADB** („Debugging über WLAN“ der Uhr, ohne Computer): Paket `mobile/.../adb/`, übernommen aus GalaxyTimerSync (`phone/.../adb/`, Stand `v1.0.0`, Layout der Seite nach dessen `WatchSetupActivity`; dort in `docs/ARCHITEKTUR.md` Abschnitt 3.7 beschrieben). mDNS-Suche, Kopplung per 6-stelligem Code (TLS 1.3 + SPAKE2), dann `cmd package install`. Die Uhr-APK desselben Build-Typs steckt als `assets/watch.apk` in der Handy-App (Gradle-Task `embedWatchApk*` in `mobile/build.gradle.kts`), weil das private Repo keinen anonymen Download erlaubt. Kopplung braucht Android 12+ auf dem Handy (`SSLSockets.exportKeyingMaterial`). `watch-x.y.z.apk` im Release bleibt für ADB vom Computer.
- Uhr-App: `android_wear_capabilities` wird nur von den Play-Diensten gelesen, deshalb hält `wear/src/main/res/raw/keep.xml` die Ressource gegen den Resource-Shrinker fest (sonst findet das Handy die Uhr nicht; `verify.yml` prüft es). Das Handy fällt zusätzlich auf die direkt verbundene Uhr zurück.
- Handy-App: `targetSdk` bewusst 36, nicht 37 (Android 17 kann den Zugriff aufs lokale Netz für Apps mit Ziel 37 an eine neue Berechtigung knüpfen; das würde mDNS und die ADB-Verbindung treffen).
- Lokal im Container kann gebaut und auf der JVM getestet werden; ein Emulator steht nicht zur Verfügung (kein KVM).

### Release

**Releases nur auf ausdrückliche Ansage des Nutzers.** Ohne Ansage: kein Versionssprung, keine Änderung an `.release-request.json`, kein Push und kein Merge nach `main`. Gearbeitet wird auf dem Feature-Branch.

1. `intercom.versionCode` (+1) und `intercom.versionName` in `gradle.properties` erhöhen.
2. `CHANGELOG.md`: `## [Unveröffentlicht]` in `## [x.y.z]` umbenennen, neuen leeren Abschnitt anlegen. Der Abschnitt wird zur Release-Notiz.
3. `.release-request.json` setzen (`enabled`, `version`, `prerelease`, eindeutige `request_id`).
4. Merge nach `main` → `.github/workflows/release.yml` baut, signiert, prüft mit `apksigner` und veröffentlicht `phone-x.y.z.apk` und `watch-x.y.z.apk` als Release `vx.y.z`. Beide Apps haben immer dieselbe Version (das Protokoll ist nicht versioniert).

`verify.yml` läuft bei jedem Push ohne Secrets (Tests + unsignierter Release-Build).

### Signatur

- EC-Schlüssel (P-256) in `signing/release.jks`, Alias `release`, Store- und Key-Passwort identisch. `signing/` ist in `.gitignore` und darf nie eingecheckt werden.
- Repository-Secrets: `SIGNING_KEY_BASE64` (Keystore als Base64) und `SIGNING_PASSWORD`. Eine Kopie beider Werte hat der Nutzer.
- **Der Schlüssel darf sich nie ändern.** Android installiert Updates nur mit derselben Signatur, und der Data Layer verbindet nur gleich signierte Apps. Bei Verlust: beide Apps deinstallieren, neu installieren, neu koppeln.

## Vorgeschlagene Reihenfolge

1. ✅ `RingClient` + Debug-Screen in der Handy-App (Ring-Test): Login inkl. 2FA, Geräteliste, Refresh, Unlock, Diagnosebericht
2. ✅ `:wear`: Token-Speicher (Keystore + DataStore), Mutex-Refresh, Unlock-Activity
3. ✅ `:mobile`: Login-UI, Intercom-Auswahl, Kopplung per MessageClient inkl. Ack
   - ✅ Installation der Uhr-APK vom Handy per ADB (aus GalaxyTimerSync übernommen)
   - Auf Hardware bestätigt (2026-12-11, Handy 0.2.1, Uhr 0.2.0, Galaxy Watch Ultra 2 SM-L715F, Android 17): ADB-Kopplung und -Installation, Kopplung mit Ack in 0,8 s, Öffnen von der Uhr über WLAN (Ring-Antwort 1,8 s, `result.code=0`), Uhr-Bericht ans Handy. Offen: Refresh auf der Uhr nach Ablauf des Access-Tokens im Alltag, Öffnen über LTE und über das Handy (Bluetooth).
4. Tile + Komplikation
5. WorkManager-Refresh, Status-Sync, Re-Pairing-Flow
