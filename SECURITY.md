<!--
SPDX-FileCopyrightText: 2026 The Teleset authors
SPDX-License-Identifier: Apache-2.0
-->

# Security policy

## Reporting a vulnerability

Please report security issues privately through GitHub's *Report a vulnerability* (security advisories) on this repository, not in public issues. Include steps to reproduce and the affected version.

## Threat model (summary)

The full threat model is written in milestone M8. The design goals:

| Attacker | Goal | Defence |
|---|---|---|
| Someone on the same Wi‑Fi or network path | Watch or inject into a session | Noise IK with mutual static-key authentication; AEAD on every packet; replay window |
| Someone recording the pairing | Recover the pairing code offline | SPAKE2: the transcript reveals nothing that lets anyone test guesses offline |
| Someone guessing codes live | Pair their own phone | One guess per attempt, 3 failures → new code + 30 s pause, 6 digits, plus a Trust prompt on the controlled phone |
| A thief with a locked controller phone | Control the other phone | The controller's identity key is Keystore-bound to device unlock |
| Another app on the controlled phone | Use the privileged helper | The helper only serves the app's Linux UID; it has no network socket |
| A stranger scanning the network | Find or fingerprint devices | Handshakes from untrusted keys get no response |

Out of scope: an attacker who has your **unlocked** controller phone (by your choice, trusted controllers connect without a fingerprint), and an attacker with root or physical debugging access to the controlled phone.
