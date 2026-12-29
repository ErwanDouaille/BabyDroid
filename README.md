# BabyDroid

A baby monitor made of two (or more) Android phones on the same Wi-Fi.
No account, no cloud, no internet: sound and video go directly from one phone to the others.

- **Baby station** — the phone left near the baby. It shares its microphone and, optionally, its camera.
- **Parent station** — finds the baby phone on the network, plays the sound, shows the video, and
  **rings and vibrates** when the noise stays above a threshold you choose. Several parent phones
  can watch the same baby at once.

## Features

- Automatic discovery of the baby phone on the local network (manual IP entry as a fallback)
- Live sound and video; video can be switched off from either side (sound-only mode releases the camera)
- Noise alarm with adjustable threshold, using the alarm volume so it rings even on silent
- Alarm when the connection to the baby phone is lost for more than 15 seconds
- Automatic reconnection: no need to go back into the baby's room
- Runs with the screen off on both phones (foreground service, wake and Wi-Fi locks,
  battery-optimisation exemption)
- Password-protected and encrypted link
- Refuses to pair phones running incompatible versions, and says so

## Requirements

- Android 8.0 (API 26) or newer on every phone
- All phones on the same Wi-Fi network (some guest networks isolate devices from each other
  and will not work)

## Usage

1. On the phone that stays with the baby, open **Baby station**, choose a password
   (6 characters minimum), choose whether to send video and which camera, and tap **Start**.
2. On each parent phone, open **Parent station**, type the same password and tap the baby phone
   in the list. If it does not appear, type the IP address shown on the baby phone.
3. Adjust the alarm threshold on the parent phone while watching the noise level bar.

When Android asks to let BabyDroid ignore battery optimisation, allow it. Some manufacturers add
their own battery manager on top, which the app cannot override:

- **Xiaomi / Redmi / POCO**: Settings → Apps → BabyDroid → Battery saver → *No restrictions*, and enable *Autostart*
- **Samsung**: Settings → Apps → BabyDroid → Battery → *Unrestricted*

Keep the baby phone plugged in.

## Security and privacy

- Nothing is sent outside the local network. The app has no server and no analytics.
- A parent phone must prove it knows the password before the baby phone sends anything.
  The password itself never travels over the network.
- Sound, video and commands are encrypted with AES-256-GCM using a key derived from the password
  (PBKDF2-HMAC-SHA256, 120,000 iterations, with fresh per-connection session keys).
- The remembered password is stored encrypted with a non-exportable Android Keystore key.

Known limits:

- The baby phone's name, IP address and protocol version are visible to anyone on the same network.
- This is a pre-shared-password scheme, not a PAKE: someone who records the traffic can try
  passwords offline. Use a long, non-obvious password.
- A device on your network can pretend to be a baby phone. It cannot show a parent any sound or
  video, but it does receive material that lets it try passwords offline, same as above.
- The baby phone accepts at most 8 simultaneous connections and delays each wrong password by a
  second, which limits online guessing; a device on your network can still occupy those slots
  and keep parents out (they will get the connection-lost alarm).
- The handshake and encryption are covered by automated tests, and the code was reviewed by its
  author, but it has **not** been audited by an independent security professional.

**BabyDroid is a convenience tool, not a medical or safety device.** Do not rely on it as the only
way of supervising a child.

## Building

You need a JDK (17 or newer) and the Android SDK with platform 36.

```
./gradlew assembleDebug        # app/build/outputs/apk/debug/app-debug.apk
./gradlew assembleRelease      # app/build/outputs/apk/release/
```

Point Gradle at your SDK with `ANDROID_HOME` or a `local.properties` file containing `sdk.dir=...`.

To sign release builds, create a keystore and a `keystore.properties` file at the project root
(both are git-ignored):

```
storeFile=keystore/your-release.jks
storePassword=...
keyAlias=...
keyPassword=...
```

Without it, `assembleRelease` produces an unsigned APK.

## Tests

```
./gradlew testDebugUnitTest
```

Unit tests run on the build machine (no phone needed) and cover the wire format and noise-level
computation, the encryption (wrong password, tampering, replay, reordering), and the full
connection handshake with the baby side and the parent side talking over a local socket
(right and wrong password, incompatible versions, skipped or replayed authentication).

Camera, microphone, playback, discovery and the user interface are not covered by automated
tests and need checking on real phones.

## How it works

| File | Role |
| --- | --- |
| `BabyService.kt` | Foreground service hosting the monitor: TCP server, camera (CameraX) and microphone capture, one sender per connected parent |
| `ParentService.kt` | Foreground service connecting to the baby phone: playback, noise detection, alarm, reconnection |
| `Discovery.kt` | Network discovery of baby phones (Android NSD / mDNS, service type `_babydroid._tcp`) |
| `Protocol.kt` | Wire format and protocol version |
| `Crypto.kt` | Key derivation and message encryption |
| `Handshake.kt` | Connection set-up shared by both modes: version check, key agreement, password proof |
| `PasswordStore.kt` | Keystore-encrypted storage of the remembered password |
| `MainActivity.kt` | Jetpack Compose user interface |

The baby phone listens on TCP port 47123. Each message is `[type: 1 byte][length: 4 bytes][payload]`.
Both sides first exchange a clear-text hello carrying the protocol version and random key material;
everything after that is encrypted. Audio is 16 kHz mono 16-bit PCM; video is a stream of JPEG frames
(640×480, about 10 per second) — simple and robust on a local network, at the cost of more bandwidth
than a real video codec.

`Protocol.VERSION` must be increased whenever a change breaks compatibility between phones.

## Limitations

- Video is not usable in a dark room (no infrared; the torch is not used)
- A parent phone reconnects to the IP address it first connected to; if the router gives the baby
  phone a new address, pick it again in the list
- Phones in the same room produce audio feedback: turn off "Play live sound" when testing side by side

## Licence

Copyright (C) 2026 Erwan Douaille

This program is free software: you can redistribute it and/or modify it under the terms of the
GNU General Public License as published by the Free Software Foundation, either version 3 of the
License, or (at your option) any later version.

This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without
even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
[GNU General Public License](LICENSE) for more details.
