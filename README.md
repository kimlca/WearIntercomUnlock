# Intercom Unlock

Opens a **Ring Intercom** from a **Galaxy Watch (Wear OS)** with one tap: open the app, the door
unlocks, the watch vibrates, the app closes. A private convenience app for personal use, not
affiliated with Ring or Amazon. It uses Ring's unofficial API, which can change at any time.

- **Watch app:** unlocks directly over Wi-Fi or LTE, also without the phone. The Ring login lives
  only on the watch, encrypted with a key in the Android Keystore.
- **Phone app:** setup only. Ring login (incl. 2FA), handing the login to the watch, watch status,
  diagnostic report and installing the watch app over "Wireless debugging" (no computer needed).
- **Updates:** both apps update themselves from the GitHub releases (pre-releases included).
  The phone app downloads its own APK; a button on the phone tells the watch to download and
  install its APK.
- **Languages:** English, and German if the device language is German.

Architecture, token rules, Ring API and release process: [CLAUDE.md](CLAUDE.md).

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
