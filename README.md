# Relay Help — same-network prototype

This Android prototype has separate **Share this phone** and **Control another phone** screens. The sharing phone requests Android screen-capture consent, starts a visible foreground service, then streams video to one controller over a direct WebRTC peer connection. The controller can tap and swipe; the sharing phone replays those gestures through an AccessibilityService that the owner must enable in Android Settings.

Pairing uses a one-time six-digit code and the sharing phone’s IPv4 address. Both devices must be on the same Wi-Fi network or hotspot. This version has no public signaling server or TURN relay, so it does not connect phones on separate networks. Use it only on a trusted local network.

## Requirements

- JDK 17 or newer
- Android SDK Platform 37 and Build Tools 37.0.0
- Android Gradle Plugin 9.5.0 / Gradle 9.6.0

## Run

```powershell
$env:JAVA_HOME = 'C:\Program Files\Eclipse Adoptium\jdk-17.0.21.10002-hotspot'
$env:Path = "$env:JAVA_HOME\bin;$env:Path"
.\gradlew.bat testDebugUnitTest
.\gradlew.bat assembleDebug
```

Install `app/build/outputs/apk/debug/app-debug.apk` on both phones. On the sharing phone, open **Share this phone**, enable Relay Help touch control in Accessibility settings, then start sharing and accept Android’s screen-capture prompt. On the controller phone, open **Control another phone**, enter the displayed IP address and code, and connect. Tap and drag on the received screen to send touch gestures. Stop sharing from the sharing phone when finished.

## Next spike

Next: add secure remote signaling and TURN fallback for separate networks, then validate latency and OEM-specific touch behavior on a real device pair. This debug build is a local-network prototype; its signaling socket is not hardened for untrusted networks.
