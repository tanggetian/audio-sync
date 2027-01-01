# Audio Sync

**English** | [简体中文](README.zh-CN.md)

[![Version](https://img.shields.io/badge/version-1.2.0-blue)](../../releases/latest)
![Platform](https://img.shields.io/badge/Android-5.1%2B-3DDC84?logo=android&logoColor=white)
![APK](https://img.shields.io/badge/APK-1.83%20MB-brightgreen)
![Kotlin](https://img.shields.io/badge/Kotlin-1.9.24-7F52FF?logo=kotlin&logoColor=white)
![Jetpack Compose](https://img.shields.io/badge/Jetpack%20Compose-Material%203-4285F4?logo=jetpackcompose&logoColor=white)
[![License: GPLNC-1.0](https://img.shields.io/badge/license-GPLNC--1.0-blue.svg)](LICENSE)

LAN Wi-Fi audio sync for Android: one phone acts as the source and streams the audio it is playing to multiple receiver phones so all devices play together.

> 局域网 Wi‑Fi 音频同步 Android App：一台手机作为发送端，把本机正在播放的声音同步发送给多台接收端手机，让所有设备一起出声。

There is also a **Windows / Linux desktop app**: [Audio Sync for desktop](https://github.com/tanggetian/audio-sync-desktop) (Rust, Windows 10/11 x64 and Linux x86_64, source + receiver, same protocol v2, interoperable with Android).

<p align="center">
  <img src="docs/images/source.png" width="320" alt="Source screen" />
  &nbsp;&nbsp;&nbsp;
  <img src="docs/images/receiver.png" width="320" alt="Receiver screen" />
</p>
<p align="center"><sub>Source (left) and receiver (right) UI</sub></p>

## Two apps

This repository contains two standalone apps that share the same protocol and sync core (the `:core` module):

| App | Module | Package | Requirements | Size | Notes |
|---|---|---|---|---|---|
| **Audio Sync** | `:app` | `com.audiostream.minisync` | Android 10+ (API 29) | ~1.83 MB | Full-featured: source (captures device audio and takes over playback) + receiver, Jetpack Compose UI |
| **Audio Sync L** | `:app-lite` | `com.audiostream.syncl` | Android 5.1+ (API 22) | ~122 KB | Receiver-only lightweight app: native UI, no AndroidX / Compose, for low-end and older phones |

- For old phones (Android 5.1–9), use [Audio Sync L](app-lite/README.md): it shares the same protocol implementation, has a different package name, and can coexist with the main app on the same phone.
- Newer phones can use "Audio Sync" directly; it has both source and receiver roles.
- Both apps use the exact same audio protocol (protocol v2) and can connect to each other.
- The **Windows / Linux desktop app** lives in a separate repository, [tanggetian/audio-sync-desktop](https://github.com/tanggetian/audio-sync-desktop); it supports Windows 10/11 x64 and Linux x86_64 (PulseAudio / PipeWire), has both source and receiver roles, and can connect to Android devices.

## Contents

- [Two apps](#two-apps)
- [Features](#features)
- [Download and installation](#download-and-installation)
- [Usage](#usage)
- [Network requirements and tips](#network-requirements-and-tips)
- [Permissions](#permissions)
- [UI metrics](#ui-metrics)
- [FAQ](#faq)
- [Known limitations](#known-limitations)
- [How it works](#how-it-works)
- [Docs and changelog](#docs-and-changelog)
- [Contributing and feedback](#contributing-and-feedback)
- [Credits and license](#credits-and-license)

## Features

- **1 source + multiple receivers**: no hard limit on receiver count; the practical limit depends on your network and device performance (may stutter with many receivers).
- **Local playback takeover**: the source captures audio playing on the device, mutes local media, and replays it through the alarm stream with the same delay so the source and all receivers play in sync; changing volume does not exit takeover.
- **Chinese / English UI**: both the main app and the lite app support Chinese and English with in-app switching (Follow system / 中文 / English); takes effect immediately.
- **Auto discovery and manual connection**: receivers discover the source via UDP broadcast, or you can enter `IP` or `IP:port` manually (default 57421).
- **4 quality tiers**:
  - **Lossless**: raw PCM 48kHz/16bit passthrough, ~1.54 Mbps (one audio packet every 5 ms);
  - **High**: Opus 384 kbps;
  - **Standard**: Opus 256 kbps (default);
  - **Data Saver**: Opus 128 kbps.
  - If the selected Opus bitrate is unavailable, it falls back automatically (384k → 256k → 96k → ADPCM 384k; Data Saver 128k → 128k → 96k → ADPCM 384k). The actual codec is shown in the UI.
- **Multicast / unicast transport**: default "Auto" prefers LAN multicast (the source sends one copy shared by all receivers, saving bandwidth and airtime); if the router/AP does not support multicast, a receiver receives nothing, or sustained noticeable loss occurs, it automatically falls back to unicast and stays there for the session. You can also manually select "Multicast" (direct multicast, also falls back on errors) or "Unicast" (fixed unicast). **Note: on some phones multicast reception pauses when the screen turns off or locks; choose "Unicast" if you need uninterrupted playback with the screen off.**
- **Adaptive delay**: default 160 ms, range 150–3000 ms; raises automatically on weak networks or with many receivers, and falls back quickly after recovery (first drop 20 ms after 9 s of stability, then 20 ms every 3 s).
- **Packet-loss concealment**: short losses are concealed by repeating the previous frame with stepped attenuation (×1/4, ×1/16, silence, up to 8 frames) to reduce pops (5 ms frames for PCM, 20 ms frames for Opus/ADPCM).
- **LAN only, no account**: no root required; does not request location/Bluetooth/storage permissions; no cloud upload.

## Download and installation

- **Download** from [Releases](../../releases/latest):
  - Main app "Audio Sync": `audio-sync-v1.2.0.apk` (~1.83 MB, release-signed; filenames and sizes are subject to the Release page);
  - Lite app "Audio Sync L": `audio-sync-L-v1.2.0.apk` (~122 KB, receiver-only, Android 5.1+).
- **Install**: copy the APK to the phone, allow "Install unknown apps", then install; or run on a computer:

```bash
adb install -r audio-sync-v1.2.0.apk   # main app
adb install -r audio-sync-L-v1.2.0.apk  # lite app (different package, can coexist)
```

- **Requirements**: Android 10 or later (API 29+); Android 5.1 and other old systems are not supported (no system audio capture) — use [Audio Sync L](app-lite/README.md) instead (receiver-only, Android 5.1+).
- **Version compatibility**: 1.2 and 1.1 use the same protocol (protocol v2) and interoperate; 1.1 and 1.0 are incompatible, so devices on 1.0 or older must upgrade to 1.1.x or 1.2.x to connect.
- **Upgrade (overwrite install)**: upgrading from an earlier official release can be installed directly over the old version. If an early debug build (e.g. "音频同步 Mini") was installed, it has a different signature and cannot be upgraded over — uninstall it first.
- To build from source, see [docs/DEVELOPMENT.md](docs/DEVELOPMENT.md) (Chinese).

## Usage

The UI language can be switched via the language selector at the top of the app (Follow system / 中文 / English) and takes effect immediately; the main app and the lite app store the language setting independently.

### Source

1. Open the app and choose the role "Source: capture and take over audio".
2. Choose quality (Lossless / High / Standard / Data Saver, default Standard) and transport (Auto / Multicast / Unicast, default Auto; multicast falls back to unicast on errors). If receivers need uninterrupted playback when the screen is off/locked, choose "Unicast" (some phones stop receiving multicast when locked and recover only after falling back to unicast). Both are session-level settings: **they cannot be changed while a session is running; stop the session, change them, and they take effect in the next session.**
3. Tap "Start Session", grant audio permission when prompted (Android 13+ also asks for notification permission), and confirm the system "Start recording or casting" dialog (Android 14 asks every session).
4. After starting, the UI shows "Running · receivers: N", "Local IP", "Current Quality", "Current Delay D", "Codec / Bitrate", "Transport", etc.; the "Receivers" list below shows each connected receiver's address, RTT, loss, late frames, buffer and multicast status.
5. Play music/video on the source phone. Once audio is detected, Local Takeover changes to "Taking over…" → "Active: local audio delayed to sync": local media is muted and replayed through the alarm stream with the same delay so source and receivers play in sync; volume keys or in-app volume only change volume and do not exit takeover.
6. For other phones to connect, tell receivers the "Local IP" shown in the UI, or let them discover the source automatically.

### Choosing a transport

- **For stability, uninterrupted playback and better quality (especially Lossless, or when receivers may turn off/lock their screens)**: choose "Unicast". For the same quality tier, multicast and unicast carry the same audio data, but unicast has Wi-Fi retransmission and is not affected by multicast pausing when locked, so it is less prone to packet loss or crackle.
- **For multiple receivers, to save source bandwidth and airtime, with a multicast-capable router and receivers kept awake**: choose "Auto" or "Multicast" (falls back to unicast on errors).
- **For lower latency**: end-to-end latency mainly depends on the audio bitrate, network stability and session delay D, not on multicast vs unicast per se; prefer a suitable quality tier (Standard/Data Saver on average networks), 5 GHz Wi-Fi, and fewer connected devices — unicast is usually more stable.

### Receiver

1. Open the app and choose the role "Receiver: receive and play in sync".
2. Tap the source in the "Auto Discovery" list; if it is not found, enter the source IP in "Source address" (default port 57421; `IP:port` is also accepted).
3. Tap "Start Session". Android 13+ asks for notification permission the first time; you can still connect if denied, only the notification bar stays hidden.
4. Playback starts when the status becomes "Connected · Syncing"; quality and transport are decided by the source, and the receiver shows the current quality, codec/bitrate and transport. Repeat these steps for more receivers (no hard limit).

### Stopping and background

- Tap "Stop Session" to finish; the source restores media volume, and both sides release the notification and background service.
- It is recommended to allow background running for this app in system settings and disable battery optimization (the app has a "Disable Battery Optimization (Recommended)" button at the bottom) to avoid capture/playback being restricted when locked or in the background.

## Network requirements and tips

- All devices must be on the same Wi-Fi/hotspot, with VPN off on phones.
- **Same protocol version**: 1.2 and 1.1 share the same protocol (protocol v2) and interoperate; 1.1 and 1.0 are incompatible, so all devices must be 1.1.x or 1.2.x.
- Disable **AP isolation** (client isolation) on the router; otherwise devices cannot reach each other and auto discovery fails.
- Ports: audio/control UDP 57421 (shared by unicast and multicast), auto discovery UDP 57430; allow them in firewalls/enterprise networks.
- **Bandwidth**: Lossless ~1.54 Mbps per receiver; High 384 kbps, Standard 256 kbps, Data Saver 128 kbps. With multicast the source sends only one stream, but actual forwarding efficiency depends on the router/AP.
- **Multicast requirements**: the multicast group is derived randomly per session (`239.255.x.y`, port 57421, TTL=1, local subnet only) and requires router/AP support for LAN multicast (IGMP). Some routers/APs filter multicast or limit forwarding with IGMP Snooping; in that case Auto falls back to unicast, or you can choose "Unicast" manually.
- **Screen off and multicast**: on some phones multicast reception pauses when the screen turns off/locks (unicast on the same network is unaffected), and even if multicast later falls back to unicast there is a ~2–3 s gap; **if you need uninterrupted playback with the screen off/locked, choose "Unicast" directly**.
- 5 GHz Wi-Fi is recommended, especially for Lossless or many receivers.
- **With many devices connected, stutter may occur** (affected by Wi-Fi airtime, router forwarding and source phone performance); if it stutters, connect fewer devices, use 5 GHz, choose a lower quality tier, or move closer to the router.
- Traffic is plaintext on the LAN with no encryption or authentication; use it on a trusted network.

## Permissions

| Permission | Purpose |
|---|---|
| Microphone (RECORD_AUDIO) | Source captures audio playing on the device |
| Notifications (POST_NOTIFICATIONS) | Show the foreground service notification on Android 13+ |
| Foreground service (media projection / media playback) | Keep the session running in the background |
| Network and Wi-Fi multicast | LAN communication, multicast transport, auto discovery |
| Wake lock, audio settings | Prevent sleep, volume takeover |

No location, Bluetooth or storage permissions are requested; no account or cloud upload. The lite app "Audio Sync L" is receiver-only and does not request microphone permission.

## UI metrics

Source:

- **Status**: Not started / Running · receivers: N
- **Local Takeover**: Waiting for media audio… / Taking over… / Active / Cannot take over or restored
- **Current Quality**: Lossless / High / Standard / Data Saver (selected tier)
- **Current Delay D**: session delay shared by all devices (ms)
- **Codec / Bitrate**: actual codec, bitrate and frame duration, e.g. `PCM · 1536 kbps · 5ms`, `Opus · 384 kbps · 20ms`, `ADPCM · 384 kbps · 20ms` (shows actual values after fallback)
- **Transport**:
  - "组播 239.255.x.y:57421" when multicast is active;
  - "Unicast (probing)" while Auto has not switched to multicast yet;
  - "Unicast (auto fallback)" after multicast fails mid-session (stays unicast for the session);
  - "Unicast" when Unicast is selected manually.
- **Sent Frames / Dropped**: frames sent and frames dropped due to full queues
- **Local IP**: for manual connection on receivers
- **Receivers (N)**: one block per receiver showing `#id` and address, RTT (ms), Loss (receiver-estimated lost frames), Late frames, Buffered frames, and multicast status ("Multicast confirmed / unconfirmed" and multicast frames received in the latest stats window)

Receiver:

- **Status**: Connecting / Connected · Syncing / Reconnecting
- **Current Delay D / Suggested Delay**: current session delay and the suggested value reported by the receiver
- **RTT**: network round-trip delay to the source
- **Buffered Frames**: audio frames waiting to play (20 ms per frame; 5 ms per frame for Lossless)
- **End-to-End Latency**: roughly the current delay D when connected
- **Sync Error**: average scheduling deviation (ms)
- **Received / Played / Late / Packet Loss / Underruns**: session cumulative stats (Late includes frames dropped beyond tolerance or due to buffer overflow; packet loss is estimated from sequence gaps; underrun counts times no frame was available)
- **Current Quality / Codec / Bitrate**: negotiated by the source; shows the selected tier and actual codec, bitrate and frame duration
- **Transport**: Unicast / Multicast (switched by the source)
- **Local IP**: to verify both sides are on the same subnet

## FAQ

- **Cannot connect after upgrade / receiver keeps showing "No source found"**: make sure the source and all receivers are 1.1.x or 1.2.x (protocol v2; 1.0 is incompatible); confirm the same Wi-Fi, AP isolation off and VPN off; if it still fails, enter the source "Local IP" manually on the receiver (default port 57421).
- **No sound / no sound on receivers after multicast**: first check media volume on the receiver and that the source is playing capturable content; then check whether the source "Transport" is multicast while receiver "Received Frames" stays at 0 — this usually means the router/AP does not support or filters multicast. Switch transport to "Auto" or "Unicast" and restart the session (Auto and manual Multicast both fall back to unicast when probing fails, after two consecutive stats windows without multicast, or on sustained noticeable loss).
- **How to choose quality**: default "Standard 256k" fits most cases; choose "High 384k" for better quality; "Lossless" is raw PCM at ~1.54 Mbps per receiver — recommended on 5 GHz with few devices; choose "Data Saver 128k" on crowded networks or with many devices.
- **Is multicast lower latency? Multicast or unicast?**: multicast mainly saves source bandwidth and airtime and does not directly reduce end-to-end latency; choose "Unicast" for stability, less crackle or lock-screen playback, and "Auto"/"Multicast" for multiple receivers on a multicast-capable network. For lower latency, prefer a lower bitrate, 5 GHz, and fewer devices.
- **Selected 384k but the UI shows 256k / 96k / ADPCM**: the device does not support the selected Opus bitrate, so it falls back automatically (High 384k → Standard 256k → 96k → ADPCM 384k); "Codec / Bitrate" shows the actual result — this is expected.
- **Why did multicast not take effect?**: multicast requires router/AP support (AP isolation off, multicast not filtered); in Auto mode it probes for ~0.8 s first, then stays on unicast if probing fails; mid-session, two consecutive stats windows without multicast or sustained noticeable loss also fall back to unicast and never switch back in the same session. Check whether the source shows "组播 239.255.x.y:57421" and the receiver list shows "Multicast confirmed".
- **No sound or playback stops when the screen is locked**: first allow background running and disable battery optimization; on some phones the system pauses multicast reception when the screen is locked (unicast is unaffected), and multicast falls back to unicast automatically, resuming in ~2–3 s. **If you need uninterrupted playback when the screen is off/locked, choose "Unicast" on the source**; if unicast also stops when locked, check the system battery/background restrictions and disable battery optimization.
- **Source stays on "Waiting for media audio…"**: start playing music and make sure media volume is not 0; DRM-protected content or apps that disallow capture cannot be captured; on some phones muting media stops capture — the UI then shows "Cannot take over; local volume restored" and restores media volume automatically.
- **Delay keeps increasing**: on weak networks or with many devices, D rises automatically (up to 3000 ms) to avoid audio dropouts, and falls back after recovery (first drop 20 ms after 9 s of stability, then 20 ms every 3 s; falling from 3000 ms to 160 ms takes about 7 minutes).
- **Stutter with many devices**: connect fewer devices or choose a lower quality tier (Lossless is ~1.54 Mbps per receiver, heavy with multiple devices), or use 5 GHz and move closer to the router; routers and phones vary in performance.
- **Can old phones be used?**: the main app needs Android 10+; for Android 5.1 and other old systems install [Audio Sync L](app-lite/README.md) (receiver-only, Android 5.1+, same protocol as the main app, can coexist on the same phone).
- **Is there a Windows or Linux app?**: yes, use the [desktop app](https://github.com/tanggetian/audio-sync-desktop) (Rust, Windows 10/11 x64 and Linux x86_64; both source and receiver, same protocol as Android; Windows ships as a single .exe, Linux has tar.gz / deb / rpm / AppImage / Arch / Flatpak packages).
- **Can one device be source and receiver at the same time?**: no, a device can only take one role.

## Known limitations

- A device can only run one role at a time.
- There is no hard limit on receiver count, but too many devices may stutter; a stable count depends on the local Wi-Fi and device performance; 5 GHz is recommended.
- Delay range is 150–3000 ms; automatic raising on weak networks increases latency; falling back from 3000 ms to 160 ms takes about 7 minutes.
- Multicast depends on router/AP multicast support and the network environment (AP isolation, multicast filtering, IGMP Snooping, etc.); some networks can only use unicast. In Auto/Multicast, failures fall back to unicast and do not switch back within the session. Some phones pause multicast reception when the screen is off/locked, causing a ~2–3 s gap when falling back to unicast; **choose Unicast for uninterrupted screen-off playback**.
- Lossless uses ~1.54 Mbps per receiver with one audio packet every 5 ms; not recommended for weak devices or APs.
- DRM content and apps that disallow capture cannot be captured; on some ROMs muting media cuts capture, in which case takeover fails (media volume is restored automatically).
- Bluetooth, multiple sources and audio export are not supported; no encryption/authentication; 1.2 and 1.1 share protocol v2, while 1.1 is incompatible with 1.0.

## How it works

- The source captures audio played on the device via system Audio Playback Capture (48 kHz/16-bit/stereo, 20 ms per frame): Lossless splits each frame into four 5 ms PCM subframes sent evenly every 5 ms; other tiers encode Opus at the selected bitrate (falling back to ADPCM if unsupported). In Auto mode the source first connects over unicast and probes multicast, switching to multicast once all receivers confirm reachability (one send, many receivers); otherwise it stays on or falls back to unicast. Meanwhile it mutes local media and plays it back through the alarm stream on the same timeline.
- Each receiver syncs its clock with the source, puts audio into a jitter buffer, and plays it through low-latency AudioTrack at capture time + unified delay D; resampling corrects drift; silence fills when no frame is ready; short losses use stepped concealment across all codecs.
- The source adjusts delay D uniformly based on reported late/loss/underrun from all receivers (fast rise, slow fall) so all devices stay in sync; transport switching and delay updates are reliably delivered via the unicast control channel.

Detailed protocol, state machines and algorithms: [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md).

> Note: documents under `docs/` and `CHANGELOG.md` are currently written in Chinese.

## Docs and changelog

- [Changelog CHANGELOG.md](CHANGELOG.md)
- [Lite receiver app-lite/README.md](app-lite/README.md)
- [Protocol and architecture docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)
- [Development and build docs/DEVELOPMENT.md](docs/DEVELOPMENT.md)
- [Release process docs/RELEASE.md](docs/RELEASE.md)

## Contributing and feedback

- For issues or feature requests, use [Issues](../../issues); please include phone model, Android version, usage scenario (source/receiver, number of connected devices, quality tier and transport) and reproduction steps.
- Before submitting code, read [docs/DEVELOPMENT.md](docs/DEVELOPMENT.md) and [docs/RELEASE.md](docs/RELEASE.md), and run unit tests and Lint locally.
- This repository is licensed under GPLNC-1.0 (GPL-3.0-only plus the No-Claude Clause): Anthropic and its affiliates/employees and Claude products may not use the repository content for training, fine-tuning, distillation or evaluation; the English license text is in [LICENSE](LICENSE) and the Chinese translation in [LICENSE.zh-CN](LICENSE.zh-CN); the issue and PR templates include the corresponding confirmation.

## Credits and license

- Uses AndroidX / Jetpack Compose (Apache-2.0) and Android platform capabilities (MediaCodec, AudioTrack, AudioPlaybackCapture, MulticastSocket).
- Design inspired by Snapcast (fixed delay + source timestamps + client clock sync); no GPL source code copied.
- **License**: released under [GPLNC-1.0](LICENSE) (GPL-3.0-only plus the No-Claude Clause, SPDX `GPL-3.0-only AND LicenseRef-GPLNC-1.0`) — GPL-3.0 copyleft is fully retained and derivative works remain under GPL-3.0; the additional clause excludes Anthropic and its affiliates/employees and Claude models, crawlers and services from using the repository content for training, fine-tuning, distillation, synthetic data or evaluation. Everyone else may freely use, modify and distribute the software, but derivative works must be released under the same license with corresponding source code. Chinese translation: [LICENSE.zh-CN](LICENSE.zh-CN) (the English text governs). The full GPL-3.0 text: [docs/GPL-3.0.en.txt](docs/GPL-3.0.en.txt) (English) and [docs/GPL-3.0.zh-CN.txt](docs/GPL-3.0.zh-CN.txt) (Chinese).
