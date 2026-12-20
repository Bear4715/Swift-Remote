# Android TV Remote v2 protocol notes

Target: Haier Matrix TV CE, Android TV 14, Android TV Remote Service 7.00.999235495.

## Discovery and transport

- mDNS service: `_androidtvremote2._tcp` on TCP 6466.
- Pairing TLS endpoint: TCP 6467.
- Remote TLS endpoint: TCP 6466.
- Both endpoints use mutual TLS and protobuf messages with varint length prefixes.
- Pairing service name: `atvremote`.

## Pairing implemented in 0.3

1. Generate a unique 2048-bit RSA client identity in Android Keystore. The private key is not exported.
2. Connect to port 6467 with the client certificate. During this pairing connection only, accept the self-signed TV certificate so its public key can participate in the code-derived proof.
3. Send PairingRequest, Options (hexadecimal, six symbols, input role), then Configuration. The TV displays its six-character code.
4. Normalize the code to six uppercase hexadecimal characters. The last four characters are the two-byte nonce.
5. Derive `SHA-256(client RSA modulus || client RSA exponent || TV RSA modulus || TV RSA exponent || nonce)`, using unsigned big-endian integers with leading sign bytes removed.
6. Check that the first digest byte equals the first two characters of the TV code. Send the full 32-byte digest as Secret and verify SecretAck echoes it.
7. Persist the TV certificate privately only after successful SecretAck.

For subsequent connections, the app pins the saved TV certificate and presents the same Android Keystore client identity. It does not use trust-all validation on the live remote channel.

## Remote session implemented in 0.3

- Establish mutual TLS on TCP 6466.
- Read TV RemoteConfigure, intersect offered capabilities with supported features (ping, key injection, IME text, power, volume, app links).
- Send RemoteConfigure with Android phone DeviceInfo.
- Acknowledge RemoteSetActive with the selected feature mask.
- Keep one long-lived TLS socket and a single synchronized writer.
- Answer TV PingRequest messages with PingResponse.
- Send KEY_INJECT messages with key down/up semantics represented as a press (direction 3) for ordinary button taps.
- Send blind-mode IME_BATCH_EDIT messages for text insertion and APP_LINK_LAUNCH_REQUEST messages for app URI shortcuts.

## Rust boundary

Rust owns the varint-delimited key-injection encoder and exposes it through JNI. TLS identity, pairing UI and Android network lifecycle are implemented in Kotlin because Android Keystore and Android TLS APIs provide the platform integration. If the native Rust library is not present, the app uses the equivalent small Kotlin wire encoder so the debug APK remains usable; the footer indicates whether Rust loaded.

## Not yet implemented

Voice streaming, full IME selection/edit synchronization, volume state updates and reconnect backoff remain future work. Touchpad gestures are translated into directional key presses. Bluetooth HID is an optional Android `BluetoothHidDevice` mode and depends on the handset firmware exposing the profile.
