<!--
SPDX-FileCopyrightText: 2026 The Teleset authors
SPDX-License-Identifier: Apache-2.0
-->

# Teleset roadmap

Updated 28 Nov 2026. Replaces the order of the 8 Oct master plan (Phases 0–6) after the
remote-access decisions below. Phases not mentioned here keep their 8 Oct content.

## Decisions (24 and 27 Nov 2026)

| Topic | Decision | Replaces |
|---|---|---|
| Who it is for | Both: your own phones and helping others; first version = phones on the same account | — |
| Remote path | Tailscale's engine embedded in Teleset (userspace, no Tailscale app, no VPN slot) | "Tailscale app only" |
| Front desk and sign-in | Tailscale's coordination servers; users sign in once with Google (or another login Tailscale offers). Phones on the same account list each other | Headscale on the laptop (kept only as a test tool) |
| Relays | Tailscale's public relays (users are Tailscale customers, so allowed) | — |
| Trust between own phones | One tap "Trust" on the controlled phone the first time, offered only when both phones are on the same account | 6-digit code for own phones |
| Other people's phones | Not in the first version: no invite links. Only phones on the same account appear | Remote pairing by code (deferred) |
| Capture and input | Assisted mode only (MediaProjection + accessibility): someone taps "Start now" on the controlled phone each session | Privileged helper, deploy #7 auto-start |
| Controlled phone | Always ready in the background (foreground service with a notification) | — |
| Money | Subscription for both same-Wi-Fi and remote use, 10-minute free trial, monthly plan; built only after thorough testing | — |
| Order | Remote first; milestone 1 below | Latency first |

Consequences: a phone nobody is holding can't be controlled; no screen-off; gestures instead of real
multi-touch. The LGPL dependency used for ADB pairing goes away with the helper. Charging for an
open-source app needs a plan (anyone can build it without the paywall): decide with the payment work.

## Where the 8 Oct phases stand

| Phase | State | Open items |
|---|---|---|
| 0 Foundation | ~80% | In-app licences screen, reproducible-build script, test pattern + stats overlay, `docs/latency/baseline.md`, first confirmed passing CI run |
| 1 Latency and sharpness | ~60% | True display timing, decoder buffering patch, trendline bandwidth estimate, fuzzing, HEVC, controller auto-reconnect; target 35–60 ms not met (50–80 ms measured) |
| 2 Landscape | not started | |
| 3 Audio | not started | With assisted mode: MediaProjection playback capture |
| 4 Remote, always-on, self-start | ~25% | Self-start replaced by assisted mode; remote follows milestone 1 below |
| 5 Settings and diagnostics | not started | |
| 6 Docs and release | not started | |

## Order from now

### Milestone 1 — my two phones, anywhere
The CE 2 Lite on mobile data controls the CE4 on home Wi-Fi; both signed in with the same Google
account; assisted mode on the CE4.

1. **Tailnet library** (`tailnet/`, Go, built with `tools/tailnet/build-aar.sh`): starts the
   engine, gives the sign-in page, joins, lists the account's devices with their login, answers
   "which account is this address", forwards UDP between the tailnet and loopback ports so the
   Rust core keeps its own sockets. **Done; works on all three phones.**
2. **Sign-in screen**: "Sign in" opens Tailscale's page in a browser tab (Google etc.); the phone
   is named `teleset-<device name>`; the sign-in is remembered. **Done.**
3. **Device list**: the controller shows the other Teleset phones on the same account, online or
   offline, and whether the path is direct or relayed. **Done.**
4. **Pairing on the same account**: pick the phone from your account's list, type the 6-digit code,
   tap Trust; refused at network level for other accounts. **Done (deploy #11).**
5. **Always ready**: the controlled phone keeps the tailnet and the receiver up in a background
   service; a connection shows "Allow control? Start now". **Done; start at boot still missing.**
6. **Assisted mode** (works on the CE4 since deploy #12; one finger only): screen capture through Android's recording permission feeding our existing
   video pipeline in the app; touches and back/home/recents through an accessibility service;
   the helper is removed. (Auto-start, `AdbBootstrap`, libadb-android and Conscrypt were already
   removed on 27 Nov: no developer settings for customers, ever.)
7. **Reconnect**: when the path dies or the phone switches Wi-Fi/4G, the controller reconnects by
   itself (worked over mobile data in deploy #12: ~4 s, no new "Start now"). **Open: in deploy
   #13 the CE4 on mobile data could not be reached at all; cause unknown, test with bigger logs
   pending on deploy #14.**
7b. **Stay ready** (built 27 Nov): one "Start now" before leaving, sharing kept ready with no time
   limit for unattended access; the phone stays on, unlocked and plugged in.
7c. **Slow links** (built 27 Nov): pacing follows a low target instead of the 40 Mbit/s floor;
   softer picture, 30 fps and no sharp-refresh keyframe below 6 Mbit/s; capture threads raised.
8. **Test** on 4G: latency direct vs relayed, battery of the always-ready service, APK size.

### Later
- Helping phones on other accounts (pairing by code; probably needs a server of ours).
- Subscription with a 10-minute trial (payment provider, licence check).
- Rest of Phase 1 (latency), Phase 2 (landscape), Phase 3 (audio via playback capture), Phases 5, 6.

## Risks

| Risk | Plan |
|---|---|
| Tailscale's Go code fails on Android (interface listing, network monitor) | Step 1 of milestone 1 tests it first; tailscale-android solves the same problems, so its approach is the fallback |
| Tailscale changes its free plan or terms | The engine can point at our own server (Headscale) instead; kept as a test tool |
| APK grows ~20 MB per ABI | Measured in milestone 1; ship per-ABI APKs |
| Assisted mode is slower than the helper | Measure after A; latency targets re-set for assisted mode |
| The "Start now" screen cannot pop up from the background | Accessibility services may open screens; otherwise a tap on the notification opens it |
| Same-account trust is only as safe as the Google account | Trust tap on first use; every session still needs "Start now" |
