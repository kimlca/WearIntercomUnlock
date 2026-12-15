# Changelog

## [Unreleased]

- Phone: if the watch does not answer an update request within 20 s, the phone says so and
  points to the Wi-Fi setup (a watch app older than 0.2.3 cannot update itself).

## [0.2.3]

- In-app updates from the GitHub releases (pre-releases included), in the new "Updates" section
  on the phone's start screen:
  - "Update phone app" downloads the newest `phone-x.y.z.apk` and hands it to the Android installer.
  - "Update watch app" tells the watch to download the newest `watch-x.y.z.apk` and install it
    itself. If Android wants a confirmation, the watch shows a notification to tap. The phone
    shows the progress.
  - The watch needs two permissions for this ("install unknown apps" and notifications). The phone
    grants them over ADB when installing the watch app via "Set up watch over Wi-Fi", so this has
    to be done once with this version.
- Fixed: release builds showed "unknown" instead of the build commit in diagnostic reports.

## [0.2.2]

- Watch: weekly token refresh in the background (WorkManager, only with a network connection),
  so the Ring login does not expire when the door is rarely opened. Skipped if the token was
  renewed within the last 3 days anyway (e.g. by an unlock). The watch report shows the last run.
- Diagnostic reports show the commit of the build next to the version, e.g. "0.2.2 (4, 1a2b3c4)",
  as an extra check of which build is installed.

## [0.2.1]

- App languages: English by default, German if the device language is German (phone and watch).
- Diagnostic logs and reports are always in English now.
- Documentation and README in English; new changelog entries in English.

- Lizenz: GPL-3.0 mit Zusatzerlaubnis für Google Play-Dienste. Hinweise zu BoringSSL, AOSP
  und den gebündelten Bibliotheken in `THIRD_PARTY_NOTICES.md`; in der Handy-App unter
  „Diagnose → Open-Source-Lizenzen“.

- Behoben: Bitwarden und andere Passwortmanager boten an, den 2FA-Code und den
  Kopplungscode der Uhr als Passwort zu speichern. Die Codefelder sind jetzt normale
  Zahlenfelder; das 2FA-Feld ist als SMS-Einmalcode gekennzeichnet (Code-Vorschlag aus der
  SMS), E-Mail und Passwort als Ring-Login.

- Behoben: Das Handy fand die Uhr nicht („Keine Uhr erreichbar“). Beim Verkleinern der
  Uhr-APK ging die Kennung verloren, über die das Handy die Uhr-App findet. Sie bleibt jetzt
  erhalten, und die CI prüft das.
- Handy: Findet es die Kennung nicht, nimmt es die direkt verbundene Uhr. Der Bericht zeigt,
  auf welchem Weg die Uhr gefunden wurde.
- Seite „Uhr per WLAN einrichten“ im Layout von GalaxyTimerSync 1.0.0.

## [0.2.0]

Erste Version mit Uhr-App. Handy und Uhr brauchen beide 0.2.0.

- Uhr: Öffnen der App öffnet sofort die Tür, mit Haptik (kurz-kurz = Erfolg, lang = Fehler).
  Ohne Kopplung oder bei abgelaufener Anmeldung erscheint ein kurzer Hinweis.
- Uhr: Tokens verschlüsselt (Android Keystore, AES-GCM), Token-Erneuerung nach den Ring-Regeln
  (ein Mutex, neues Refresh-Token zuerst speichern, 5 Minuten vor Ablauf erneuern, bei 401
  einmal erneuern und wiederholen).
- Handy: neuer Startbildschirm „Uhr“ mit Kopplung (Ring-Anmeldung inkl. 2FA, Intercom wählen,
  Tokens an die Uhr, Bestätigung der Uhr), Uhr-Status, Öffnen-Test über die Uhr und
  Kopplung löschen.
- Diagnose: „Bericht kopieren“ holt den Bericht der Uhr dazu. Die Uhr merkt sich die letzten
  150 Ereignisse auch über Neustarts.
- Ring-Test ist weiter unter „Diagnose“ erreichbar.
- Handy: „Uhr-App installieren (per WLAN)“ installiert die Uhr-App ohne Computer über
  „Debugging über WLAN“ der Uhr (übernommen aus GalaxyTimerSync). Die Uhr-APK steckt in der
  Handy-App, beide haben immer dieselbe Version. Braucht Android 12 oder neuer auf dem Handy.

## [0.1.0]

Erste Testversion, nur Handy-App.

- Ring-Test: Anmeldung mit E-Mail, Passwort und 2FA-Code, Intercom-Liste, Token-Refresh-Test
  und Öffnen-Test direkt gegen die Ring-API.
- Diagnosebericht zum Kopieren, ohne Passwörter, Codes und Tokens.
- Tokens bleiben nur im Speicher und werden beim Schließen verworfen.
