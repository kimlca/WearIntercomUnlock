# Intercom Unlock

Öffnet ein **Ring Intercom** per **Galaxy Watch (Wear OS)** mit einem Tipp: App öffnen, die Tür
wird entriegelt, die Uhr vibriert, die App schließt sich. Eine private Komfort-App für den
Eigengebrauch, nicht verbunden mit Ring oder Amazon. Sie nutzt die inoffizielle Ring-API, die sich
jederzeit ändern kann.

- **Uhr-App:** öffnet direkt über WLAN oder LTE, auch ohne Handy. Die Ring-Anmeldung liegt nur auf
  der Uhr, verschlüsselt mit einem Schlüssel im Android Keystore.
- **Handy-App:** nur Einrichtung. Ring-Anmeldung (inkl. 2FA), Übergabe an die Uhr, Uhr-Status,
  Diagnosebericht und Installation der Uhr-App über „Debugging über WLAN“ (ohne Computer).

Details zu Architektur, Token-Regeln, Ring-API und Release: [CLAUDE.md](CLAUDE.md).

## License

Licensed under the **GNU General Public License v3.0 (GPL-3.0)**. See [LICENSE](LICENSE) for full
details.

**Additional permission under GNU GPL version 3 section 7:** If you modify this program, or any
covered work, by linking or combining it with the Google Play services client libraries (or a
modified version of those libraries), containing parts covered by the terms of the Android
Software Development Kit License Agreement, the licensors of this program grant you additional
permission to convey the resulting work.

Parts of this program are derived from or based on third-party work under other licenses; see
[THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
