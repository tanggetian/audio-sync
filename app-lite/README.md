# Audio Sync L

**English** | [简体中文](README.zh-CN.md)

[![Version](https://img.shields.io/badge/version-1.2.0-blue)](../../releases/latest)
![Platform](https://img.shields.io/badge/Android-5.1%2B-3DDC84?logo=android&logoColor=white)
![APK](https://img.shields.io/badge/APK-%E7%BA%A6%20122%20KB-brightgreen)
![Kotlin](https://img.shields.io/badge/Kotlin-1.9.24-7F52FF?logo=kotlin&logoColor=white)
[![License: GPLNC-1.0](https://img.shields.io/badge/license-GPLNC--1.0-blue.svg)](../LICENSE)

The **lightweight receiver** of LAN Wi-Fi audio sync: designed for low-end older phones running Android 5.1 and above; it only receives and plays audio from the source in sync.

> Requires "Audio Sync" 1.1.x / 1.2.x as the source; this app is receive-only and cannot capture local audio as a source.
> This app lives in the same repository (`:app-lite` module) and shares the same protocol and sync core (`:core` module) with the main app.

## Contents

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
- [Credits and license](#credits-and-license)

## Features

- **Receiver-only, ultra-light**: pure native Android UI and Kotlin, no Compose / AndroidX; release APK ~122 KB.
- **Chinese / English UI**: the language button at the top cycles Follow system / 中文 / English, effective immediately.
- **Android 5.1 and above**: minimum API 22, tested up to Android 14 (API 34); low memory and CPU usage for low-end older phones.
- **Compatible with "Audio Sync" 1.1.x / 1.2.x (protocol v2) sources**:
  - Auto discovery (UDP 57430 broadcast) or manual `IP` / `IP:port` (default 57421);
  - Follows the source's current unicast / multicast transport automatically;
  - Decodes lossless PCM (48kHz/16bit, 5 ms frames), Opus (20 ms frames) and ADPCM fallback (384 kbps, 20 ms frames);
  - Clock sync, jitter buffer, packet-loss concealment, playback drift correction and session-level adaptive delay reporting (150–3000 ms);
  - Measures and compensates system audio output latency (including high-latency paths on older Android 5.1 devices) so old phones stay in sync with other receivers.
- **Background receiving**: foreground service + notification "Stop" action; holds wake / Wi-Fi / multicast locks; keeps receiving with the screen off or after leaving the UI.
- **LAN only, no account**: no root; no storage, location, Bluetooth or microphone permissions; no cloud upload.

## Download and installation

- **Download**: APK on [Releases](../../releases) (current `audio-sync-L-v1.2.0.apk`, release-signed, ~122 KB; file name and size subject to the Release page).
- **Install**: send the APK to the phone, allow "Install unknown apps" and install; or run on a computer:

```bash
adb install -r audio-sync-L-v1.2.0.apk
```

- **Requirements**: Android 5.1 or later (API 22+).
- **Version compatibility**: the source must be "Audio Sync" 1.1.x or 1.2.x (protocol v2); 1.0 and earlier are incompatible and cannot connect.
- **Differences from "Audio Sync"**: receiver-only role, leaner UI and dependencies, designed for old/low-end devices; different package name (`com.audiostream.syncl`), can coexist with "Audio Sync" on the same phone.
- **Upgrade**: package name and signature are unchanged from 0.1.x / 1.0 to 1.2.0, so direct upgrade works; if a debug build was installed, its signature differs — uninstall it before installing the release.
- To build from source, see [docs/DEVELOPMENT.md](../docs/DEVELOPMENT.md).

## Usage

1. Make sure the source phone and this phone are on the **same Wi-Fi / hotspot**, with VPN off.
2. On the source, run "Audio Sync 1.1.x / 1.2.x" as "Source" and start a session; note the "Local IP" shown (default port 57421), or simply use auto discovery in this app.
3. Open "Audio Sync L":
   - **Auto discovery**: wait for the source to appear in the "Auto Discovery" list and tap it to fill the address;
   - **Manual connection**: enter the source IP in "Source address" (e.g. `192.168.1.10`) or `IP:port` (default 57421; the port may be omitted).
4. Tap "Start Receiving". Playback starts when the status becomes "Connected · Syncing"; quality and transport are decided by the source, and this app shows the actual codec, bitrate and transport.
5. To stop, tap "Stop Receiving" or the "Stop" action in the notification. Leaving the UI does not stop receiving (kept by the foreground service); reopen from the notification or stop it there.
6. Switch the UI language with the language button at the top of the app (Follow system / 中文 / English); takes effect immediately.

**Tips**:

- On low-end older phones, choose "Standard 256kbps" or "Data Saver 128kbps" on the source; Lossless is ~1.54 Mbps and may stutter on old phones.
- If audio stutters when the receiver screen turns off, choose "Unicast" on the source (some phones stop receiving multicast when locked; the source falls back to unicast after about 2–3 s).
- This app is receive-only and cannot capture local audio; use "Audio Sync" to act as a source.

## Network requirements and tips

- All devices on the same Wi-Fi / hotspot; VPN off.
- Disable **AP isolation** on the router, otherwise devices cannot reach each other and auto discovery fails.
- Ports: audio/control UDP 57421 (shared by unicast and multicast), auto discovery UDP 57430; allow in firewalls/enterprise networks.
- **Bandwidth**: Lossless ~1.54 Mbps; High 384 kbps, Standard 256 kbps, Data Saver 128 kbps. With multicast the source sends one stream; forwarding depends on the router/AP.
- **Multicast requirements**: the group address is derived randomly by the source session (`239.255.x.y`, port 57421) and requires router/AP support for LAN multicast (IGMP). If unsupported, the source's Auto mode falls back to unicast and this app follows automatically with no settings needed.
- **Screen off and multicast**: on some phones multicast reception pauses when the screen turns off/locks; choose "Unicast" on the source for uninterrupted screen-off playback.
- 5 GHz Wi-Fi is recommended, especially for Lossless or many receivers.
- Traffic is plaintext on the LAN with no encryption or authentication; use on a trusted network.

## Permissions

| Permission | Purpose |
|---|---|
| Network and Wi-Fi (INTERNET, ACCESS_NETWORK_STATE, ACCESS_WIFI_STATE, CHANGE_WIFI_MULTICAST_STATE) | LAN UDP unicast/multicast, auto discovery, Wi-Fi multicast lock |
| Wake lock (WAKE_LOCK) | Keep receiving and playing with the screen off |
| Foreground service (FOREGROUND_SERVICE, FOREGROUND_SERVICE_MEDIA_PLAYBACK) | Keep the session running in background with an ongoing notification |
| Notifications (POST_NOTIFICATIONS, Android 13+) | Show the foreground notification and Stop action; receiving still works if denied, only the notification stays hidden |

No microphone, storage, location or Bluetooth permissions; no account or cloud upload.

## UI metrics

- **Status**: Not started / Starting… / Connecting / Connected · Waiting for clock sync / Connected · Syncing / Reconnecting / Failed to start.
- **Auto Discovery**: searches for LAN sources while the UI is in the foreground and not receiving; tap an item to fill the address.
- **Source address**: supports `IP` or `IP:port`, default port 57421; remembers the last input.
- **Session delay**: the unified sync delay D (ms) sent by the source. Playback is scheduled at D; on late frames / underruns / batch loss the source raises D and lowers it gradually after the network stabilizes (150–3000 ms). Old phones (e.g. Android 5.1) measure and report audio output latency in their suggested delay, so D may be slightly higher when older phones participate — this keeps them from lagging behind other receivers.
- **Codec**: actual decoding format, negotiated bitrate and frame duration, e.g. `Opus · 256 kbps · 20 ms`, `PCM · 1536 kbps · 5 ms`, `ADPCM · 384 kbps · 20 ms`.
- **Transport**: currently active transport (unicast/multicast) and the source policy (Auto/Multicast/Unicast); when multicast is active the group address and port are shown.
- **Jitter buffer (frames)**: audio frames currently buffered for playback.
- **RTT**: round-trip delay to the source (ms).
- **Sync error**: average absolute playback scheduling error (ms).
- **Received / Played**: frames received in this session / frames submitted for playback.
- **Loss / Late / Underrun**: protocol-level lost frames, late/overflow-dropped frames, and playback underrun count.
- **Suggested delay**: the latest delay suggestion (ms) reported by this app to the source.

## FAQ

- **Auto discovery cannot find the source**: confirm same Wi-Fi, VPN and AP isolation off; some routers block UDP broadcast — enter the source IP manually.
- **Stuck on "Connecting"**: check IP / port, that the source session has started, and that firewall allows UDP 57421; if the source IP changed, select or enter it again.
- **Connected but no sound**: check local media volume and that the source is playing audio; check the codec line and any error message (e.g. `Failed to initialize Opus decoder`).
- **Stutter, dropouts or crackle**: on old phones choose "Standard" or "Data Saver" on the source; move closer to the router or use 5 GHz; "Unicast" on the source is more stable; connect fewer devices.
- **Old phone is slower / higher latency than other receivers**: use v0.1.1 or later; old phones measure and compensate audio output latency, and the source raises session delay D so they stay aligned with other receivers.
- **Playback stops when the screen locks**: choose "Unicast" on the source; also allow background running for this app in system settings (some old phones have battery restrictions).
- **Signature conflict on install**: a debug build or a build with a different signature was installed before — uninstall the old app first, then install the release.
- **Can it be used as a source?**: no. This app is receiver-only; use "Audio Sync" 1.1.x / 1.2.x as the source.

## Known limitations

- **Receiver-only**: no system audio capture, local playback takeover, volume takeover or source role.
- **Old-system audio path**: Android 5.1 has no low-latency audio path; actual latency and sound depend on the device audio hardware and system implementation; very low-end devices may stutter with Lossless.
- **Opus system decoder dependency**: Opus is decoded by the system MediaCodec (Android 5.0+ CDD requires an Opus decoder). Rare stripped-down systems without it show "Failed to initialize Opus decoder" and stay silent; the codec cannot be forced on the receiver — change device or report the model.
- **Multicast and auto discovery**: depend on router/AP multicast and broadcast forwarding; on failure enter the IP manually and choose "Unicast" on the source.
- **Device verification**: output-latency measurement and compensation were added for old Android 5.1 phones (verified by unit tests and emulator); audio hardware and ROM latency vary across models, and full alignment with other receivers should still be re-verified on real devices.

## How it works

This app is a receive-only implementation of Audio Sync protocol v2: the foreground UI or background service listens for source BEACON on UDP 57430 (or uses a manually entered IP), completes `HELLO / HELLO_ACK` and `PING / PONG` clock sync on UDP 57421, buffers received audio in a jitter buffer, decodes ahead of time based on capture timestamps and unified delay D (PCM passthrough / Opus / ADPCM), outputs via AudioTrack, and conceals loss by fading the previous frame; it reports `STATS` to the source every second for its adaptive delay decisions; in multicast mode it responds to `MCAST_PROBE` and joins/leaves the multicast group on `SET_TRANSPORT` from the source.

The protocol and algorithms share the same source with the main app (`:core` module); see [docs/ARCHITECTURE.md](../docs/ARCHITECTURE.md) for protocol fields, threading model and Android 5.1 adaptation.

## Docs and changelog

- Changelog: [CHANGELOG.md](../CHANGELOG.md) (this app's entries are under "音频同步 L")
- Architecture and protocol: [docs/ARCHITECTURE.md](../docs/ARCHITECTURE.md)
- Development and build: [docs/DEVELOPMENT.md](../docs/DEVELOPMENT.md)
- Release process: [docs/RELEASE.md](../docs/RELEASE.md)
- Main app docs: [README.md](../README.md) / [README.zh-CN.md](../README.zh-CN.md)

## Credits and license

- Protocol and receiver sync/buffer/decode algorithms come from this repository's shared core module (`com.audiostream.minisync.core`), with Android 5.1 compatibility added for low-end devices and released as a receive-only lightweight client.
- This repository is licensed under GPLNC-1.0 (GPL-3.0-only plus the No-Claude Clause); English text in [LICENSE](../LICENSE), Chinese translation in [LICENSE.zh-CN](../LICENSE.zh-CN); distribution and modification must follow that license.
