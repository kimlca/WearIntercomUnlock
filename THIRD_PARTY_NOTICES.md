# Third-party notices

Intercom Unlock is licensed under the GNU General Public License v3.0 with an additional
permission for Google Play services (see [LICENSE](LICENSE) and [README.md](README.md)).
It contains or is based on the following third-party work.

## Code derived from third-party sources

### BoringSSL – SPAKE2 (`crypto/curve25519/spake25519.cc`)

- Copyright 2016 The BoringSSL Authors
- License: Apache License 2.0 ([LICENSES/Apache-2.0.txt](LICENSES/Apache-2.0.txt))
- Used in: `mobile/src/main/java/.../mobile/adb/Spake2.kt` and `Ed25519.kt`
- Changes: re-implemented in Kotlin (same points M and N, password scalar and transcript hash;
  BigInteger-based edwards25519 arithmetic) for pairing with Android's Wireless debugging.

### Android Open Source Project – adb (`packages/modules/adb`)

- Copyright The Android Open Source Project
- License: Apache License 2.0 ([LICENSES/Apache-2.0.txt](LICENSES/Apache-2.0.txt))
- Used as the protocol reference for `mobile/src/main/java/.../mobile/adb/` (`protocol.txt`,
  `adb_mdns.h`, `pairing_connection`, `pairing_auth`). The Kotlin code is an independent
  implementation of the protocol; no AOSP source code is included.

### GalaxyTimerSync

The ADB package (`mobile/src/main/java/.../mobile/adb/`) and its tests were taken from
GalaxyTimerSync (`phone/src/main/java/de/timersync/phone/adb/`, release 1.0.0) by the same
author and adapted.

## References only (no code included)

- **ring-client-api** (dgreif/ring), MIT License, Copyright (c) 2022 Dusty Greif – request
  format of Ring's unofficial API.
- **python-ring-doorbell**, LGPL-3.0-or-later – request format of Ring's unofficial API.

## Libraries bundled in the apps

| Library | License | Copyright |
|---|---|---|
| Kotlin standard library, kotlinx.coroutines, kotlinx.serialization | Apache License 2.0 | JetBrains s.r.o. and contributors |
| OkHttp, Okio | Apache License 2.0 | Square, Inc. |
| AndroidX (Jetpack Compose, Activity, Lifecycle, DataStore, WorkManager, Core and their AndroidX dependencies) | Apache License 2.0 | The Android Open Source Project |
| Guava (ListenableFuture, transitive) | Apache License 2.0 | The Guava Authors |
| JSpecify annotations (transitive) | Apache License 2.0 | The JSpecify Authors |
| Google Play services Wearable (`play-services-wearable`) and its Play services dependencies | Android Software Development Kit License Agreement (proprietary) | Google LLC |

The full text of the Apache License 2.0 is in [LICENSES/Apache-2.0.txt](LICENSES/Apache-2.0.txt).
Google Play services is not covered by the GPL; combining with it is allowed by the additional
permission in [README.md](README.md).

Ring is a trademark of Ring LLC. This project is not affiliated with Ring LLC or Amazon.
