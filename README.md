# SwiftRemote 0.4.0

A native Android remote for Android TV / Google TV using the local Android TV Remote Protocol v2. The first target is the Haier Matrix TV CE running Android TV 14 and Android TV Remote Service `7.00.999235495`.

## What this source release contains

- Jetpack Compose remote interface.
- Android NSD/mDNS discovery for `_androidtvremote2._tcp` plus manual IP fallback.
- Secure pairing flow on TCP 6467 using the six-character hexadecimal TV code.
- Per-install RSA client identity generated and held by Android Keystore.
- TV certificate pinning for the live remote channel on TCP 6466.
- Protobuf varint framing and Android TV Remote v2 session negotiation.
- Ping responses to keep the long-lived remote session alive.
- D-pad, OK, Back, Home, Menu, volume, mute, media and power key injection.
- Touchpad swipe-to-D-pad navigation and tap-to-select.
- Phone keyboard text injection through the TV IME bridge when the TV advertises IME support.
- YouTube app launch shortcut through Android TV app-link requests when supported by the TV.
- Rust JNI key-packet encoder with Kotlin fallback when the native library has not yet been built.
- Optional Bluetooth Classic HID keyboard mode, if the handset firmware exposes the HID Device profile. The TV must pair with the phone from its Bluetooth settings. Bluetooth HID support is device/firmware dependent; Wi-Fi is the primary supported route.
- GitHub Actions workflow to compile the Rust library and Android debug APK in the cloud.
- Native TV voice search: hold-to-talk microphone capture streams 16-bit mono 8 kHz PCM over Android TV Remote v2 voice sessions when the TV advertises voice support.
- Automatic Wi-Fi reconnection with exponential backoff (1, 2, 4, 8, 15 seconds, capped at eight attempts); can be disabled in the connection panel.

## Security model

Pairing uses the TV-displayed code to prove possession of the TV's self-signed RSA certificate. The TV certificate is saved privately and pinned for future TLS connections. The phone's client private key is generated in Android Keystore and is not exported. The app does not use a trust-all verifier for the live remote channel. Pairing temporarily accepts the self-signed server certificate because the code-derived SHA-256 proof authenticates it; the certificate is persisted only after the TV acknowledges the matching secret.

The app communicates on the local network only. It does not require ADB, developer mode, a cloud account, or internet access after installation.

## Build an APK without a PC (GitHub Actions)

This repository includes `.github/workflows/android-build.yml`.

1. On the phone, create a new empty GitHub repository.
2. Upload the contents of this project ZIP to the repository (GitHub's mobile website can upload files; the browser's desktop-site mode is often easier for a whole project).
3. Open the repository's **Actions** tab and enable Actions if GitHub asks.
4. Run **Build SwiftRemote APK** using **Run workflow**, or push to the `main` branch.
5. Open the completed workflow run and download the `SwiftRemote-debug-apk` artifact.
6. Extract the artifact ZIP on Android and install `app-debug.apk`. Android may ask you to allow installation from the browser or file manager.

The workflow runs Rust and Android unit tests, builds the Rust `arm64-v8a` library, and assembles the debug APK using JDK 17, Android SDK/NDK and Gradle 8.9.

## Local build prerequisites

- JDK 17
- Android SDK platform 35 and build tools
- Android NDK 27.2.12479018
- Gradle 8.9
- Rust stable and `cargo-ndk`

Build the Rust native library:

```bash
rustup target add aarch64-linux-android
cargo install cargo-ndk --locked
cd rust-core
cargo ndk -t arm64-v8a -o ../android/app/src/main/jniLibs build --release
```

Build the Android APK from the `android` directory:

```bash
gradle :app:assembleDebug
```

APK output: `android/app/build/outputs/apk/debug/app-debug.apk`.

## Pairing and first connection

1. Connect the phone and TV to the same non-guest Wi-Fi network.
2. Open SwiftRemote and tap **Find TV**. If mDNS discovery is blocked, enter the TV's IP address manually.
3. Select the Haier TV and tap **Pair TV**.
4. A six-character hexadecimal pairing code should appear on the TV. Enter it in the app.
5. After pairing succeeds, tap **Connect**.
6. Use the D-pad and other controls. Keep the TV awake during first pairing.

The app remembers the TV certificate and the client identity across app updates. Clearing app data or uninstalling the app removes the pairing identity, so pair again after reinstalling.

## Bluetooth HID mode

Tap **Enable BT HID**, grant Nearby devices permissions, then open Bluetooth settings on the TV and pair with `SwiftRemote` if it appears. Once the TV connects, switch the remote mode to BT. The Bluetooth profile is optional and depends on whether the Android phone firmware exposes the HID Device role to third-party apps. If it is unavailable, use Wi-Fi.

## Voice input

The HOLD TO TALK control requests a TV voice session by sending KEYCODE_SEARCH, waits for the TV-issued session ID, acknowledges it, and streams microphone audio as 16-bit mono 8 kHz PCM chunks over the negotiated Remote v2 voice channel. Release ends the voice session. The feature is available only when the TV advertises the voice capability and Android microphone permission is granted. The phone captures audio locally; the TV handles its own assistant/search experience.

## Important limitations in this release

- This is a source build, not a prebuilt or TV-verified APK. The Android and Rust toolchains are not available in the authoring environment, so compilation and live testing on the Haier have not been performed here.
- Bluetooth HID depends on OnePlus/OxygenOS exposing the standard HID Device profile to third-party apps. It is best-effort; Wi-Fi is the reliable route.
- Automatic reconnection is a bounded foreground-session retry. It does not run as a background service after the app is closed or force-stopped.
- Full IME text synchronization and volume-level telemetry are not implemented.
- The app currently stores one paired TV certificate at a time. Pairing another TV replaces the stored TV certificate.
- The remote's Power key behavior depends on the TV service and its standby state.

## Protocol references

The protocol implementation follows the documented Android TV Remote v2 message flow and the analysis for Android TV Remote Service `7.00.999235495`:

- https://github.com/sonalder-darlene/libremote-android-tv/blob/main/PROTOCOL.md
- https://github.com/tronikos/androidtvremote2
- https://github.com/theharisshah/androidremote

The source uses the public protocol description for interoperability; it does not include Google's proprietary app code.
