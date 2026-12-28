<!--
SPDX-FileCopyrightText: 2026 The Teleset authors
SPDX-License-Identifier: Apache-2.0
-->

# Teleset

Teleset is an early-development Android app for viewing and controlling one paired Android phone from another. It combines Android screen capture and touch gestures with an encrypted Rust session transport and an embedded Tailscale network engine.

**Status:** prototype, not a release. Remote sign-in and paired-device discovery are implemented, but the project still needs broader device testing, latency work, and release preparation. See the [roadmap](docs/roadmap.md).

## What works today

- Run the app in **Controller** or **Controlled** mode.
- Pair phones signed in with the same Tailscale account. A six-digit code is checked through SPAKE2, and the controlled phone must confirm trust.
- Carry a session across local or remote networks through the embedded Tailscale engine. The session itself uses the project's Noise-based encrypted transport.
- On the controlled phone, approve Android's screen-sharing prompt. Teleset encodes the display as H.264 and sends it to the controller.
- Send one-finger taps and drags, plus supported system keys, through Teleset's AccessibilityService.
- Keep the receiver visible through an ongoing notification with a Stop action.

Screen capture and remote input are separate user-enabled capabilities. Android asks for screen-sharing consent, and the user enables Teleset touch control in Accessibility settings. The accessibility service is configured not to read window contents. Screen capture can stop when Android or the user ends it, including when the device locks. See [Architecture and security](docs/architecture.md) and [SECURITY.md](SECURITY.md).

Current constraints: no audio, one active touch pointer, and the embedded tailnet AAR is built for `arm64-v8a` while the project is being tested. `minSdk` is 30, but other ABIs do not currently have the Go tailnet library. Protected Android surfaces may not appear in a capture.

## Build

### Requirements

- JDK 17 or newer
- Android SDK Platform 37 and NDK `30.0.16248370`
- Rust `1.97.1` with the Android targets listed in `rust-toolchain.toml`
- `cargo-ndk`
- Go on `PATH`

The first build needs network access to install Go mobile tools and resolve Go modules for the embedded Tailscale engine.

```bash
rustup toolchain install 1.97.1
rustup target add --toolchain 1.97.1 \
  aarch64-linux-android armv7-linux-androideabi x86_64-linux-android x86_64-unknown-linux-gnu
cargo install cargo-ndk

# Set these to your Android SDK location if it is not the default.
export ANDROID_HOME="$HOME/Android/Sdk"
export ANDROID_NDK_HOME="$ANDROID_HOME/ndk/30.0.16248370"

./gradlew :app:assembleDebug
```

Gradle builds the Rust core for three Android ABIs and `tools/tailnet/build-aar.sh` builds the embedded tailnet library for arm64. The debug APK is written to `app/build/outputs/apk/debug/app-debug.apk`.

### Run on two phones

Use two Android 11 or newer arm64 phones. Install the debug APK on both and sign in to the same Tailscale account from **Line from anywhere**.

1. On the controller, select **Controller → Pair a new receiver**, choose the other phone, and leave its six-digit code visible.
2. On the controlled phone, select **Controlled → Pair with an operator**, select the controller, enter the code, and confirm **Trust**.
3. On the controlled phone, enable Teleset touch control in Android Accessibility settings, then start the receiver.
4. On the controller, select the paired phone and choose **Operate**. Approve Android's screen-sharing prompt on the controlled phone.
5. Stop the receiver from the app or its ongoing notification when finished.

**Stay ready** asks for screen-sharing consent before a controller connects. Android may stop that projection later; the user must start it again when that happens.

### Tests

```bash
cargo test --manifest-path core/Cargo.toml
./gradlew :protocol:test
```

## Project layout

| Path | Responsibility |
|---|---|
| `app/` | Android UI, pairing flows, foreground receiver service, screen-sharing consent, and app integration |
| `helper/` | Reusable H.264 encoder and OpenGL capture pipeline used by the Android app |
| `protocol/` | Kotlin session and helper message framing |
| `core/` | Rust pairing, encrypted sessions, UDP transport, video repair, pacing, and bitrate control |
| `tailnet/` | Go wrapper around Tailscale's embedded `tsnet` engine |
| `tools/` | Tailnet build, device development, latency measurement, and license utilities |
| `docs/` | Architecture notes, project roadmap, and launch material |

See [docs/architecture.md](docs/architecture.md) for the component flow and the external API references behind the Android and network integrations.

## License

Teleset is licensed under the [Apache License 2.0](LICENSE). Third-party components and their licenses are listed in [NOTICE](NOTICE) and [LICENSES/](LICENSES/).
