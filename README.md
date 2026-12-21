<img src="web/icon.svg" alt="" width="96" align="right">

# Tailremote Game Stream

**Low-latency game streaming from your Windows gaming PC to a PC, Mac, Linux machine or Google TV, at home or anywhere over Tailscale.**

This project does what an Apollo + Artemis setup does. The Windows PC runs the host. You play from another device, in a browser or in the Google TV app. Your controllers, mouse and keyboard work as if they were plugged into the gaming PC.

It is built on [TailRemote](https://github.com/LewisOrton/tailremote) by Lewis Orton, a small native remote desktop with its own WebRTC engine. This repository adds game streaming features on top of it. It is an independent project, not affiliated with TailRemote or Tailscale Inc.

> **Status:** early test build. Each feature has unit and browser tests, but none has been tested yet on real gaming hardware. Start with the [Windows test guide](WINDOWS-GAMING-TEST-GUIDE.md).

## Features

### Streaming
- **Hardware encoding** on NVIDIA (NVENC), AMD (AMF) and Intel (Quick Sync).
- **AV1, HEVC (H.265) and H.264.** The Automatic setting picks AV1, then HEVC, then H.264: the first codec that both the PC and the viewer handle in hardware. If a stream never shows a picture, the viewer drops to the next codec on its own.
- **HDR10.** It uses 10-bit AV1 where both ends support it, and HEVC Main10 otherwise.
- **Frame rate:** 30, 60, 90, 120, 144, 165 or 240 fps. Auto matches both screens, or you can pin a rate such as 60 fps.
- **Bitrate slider:** Auto, or a fixed ceiling from 2 to 150 Mbps. It changes the running stream without reconnecting.
- **Game mode:** sets the encoder buffer to about one frame, so scene changes don't cause latency spikes.
- **Any resolution,** with an optional virtual display that matches the viewer's resolution and refresh rate.

### Input
- **Controllers:** up to 4 controllers on the viewer, Bluetooth or USB, show up on the PC as Xbox 360 controllers (through ViGEmBus), with rumble.
- **Game mouse:** pointer lock with raw relative movement for first-person games. Toggle it with Ctrl+Alt+Shift+M.
- **Keyboard and mouse,** as on the original TailRemote.
- **USB passthrough** (optional): wheels, flight sticks and other devices over USB/IP. See [docs/USB-PASSTHROUGH.md](docs/USB-PASSTHROUGH.md).

### App launcher
- **App list, like Apollo.** Desktop is always first, followed by your games. Pick a game and it starts on the PC and streams. When the game closes, you are back on the list.
- **Games & settings window:** on the PC, open **Tailremote Game Stream - Games & settings** from the Start menu (or the tray icon). **Add a game** lists your installed Steam, Epic, GOG and Start menu games with their covers; pick one and it is added. Rename, reorder or remove with one click. Steam and Epic games are followed through their install folder, so the stream ends when the game closes, with nothing to configure.
- The same window installs the controller driver (ViGEmBus) in one click, shows the connection addresses with Copy buttons, sets the default stream quality for every viewer, turns start-with-Windows on or off, and installs updates.

### Clients
- **Mac and Linux app** ([desktop-client/](desktop-client/README.md)): finds PCs on your network, remembers recent ones, and plays full screen with controllers, game mouse and keyboard capture. It updates itself from the releases.
- **Any Chromium browser** on Windows, macOS or Linux. Nothing to install.
- **Android app for Google TV, Android TV, phones and tablets** ([android-tv/](android-tv/README.md)):
  - It finds PCs on your network.
  - On a phone it uses the touch layout and the phone's own screen resolution.
  - Everything works with the remote's D-pad.
  - Back opens a menu during a stream, and so does Select + Start on a controller.
  - It reads controllers natively.

### Networking
- **Tailscale:** encrypted HTTPS, peer to peer, from anywhere.
- **LAN / VPN mode:** a direct connection on your home network, opened with a passcode link or QR code.
- No cloud relay and no account.

It is a standalone app: it installs and runs next to the original TailRemote without sharing its folder, service, settings, ports or updates.

## Quick start

1. **Download the Windows host** from the [latest release](https://github.com/LotDog1984/Tailremote-Game-Stream/releases/latest): `TailremoteGameStream-windows-x64-setup.exe` (installer) or the portable `.zip`. GitHub Actions builds a new release on every push to `main`. To build it yourself, see the [test guide](WINDOWS-GAMING-TEST-GUIDE.md#1-get-the-windows-build).
2. **Install it on the gaming PC.** When it finishes, the **Games & settings** window opens.
3. **In Games & settings:** Controllers → **Install controller driver**, then Games → **Add a game** (optional).
4. **Connect.** The Connect tab shows the addresses. At home, use the LAN / VPN link. Anywhere else, use the Tailscale HTTPS address (`https://<pc>.<tailnet>.ts.net:7453`). Open it in a browser, the Mac/Linux app, or the Android app.

For Google TV, Android TV and Android phones, install `TailremoteGameStream-android.apk` from the same release (see [android-tv/README.md](android-tv/README.md)). iPhone and iPad use Safari or Chrome with the address (no app).

### Updates

Both the Windows host and the TV app check this repository's latest release.
The host shows an update notice and installs only when you click it; the TV
app asks on launch and Android asks you to confirm the install. Downloads are
HTTPS only and are checked against the SHA-256 in `latest.json` before they
are used. Nothing updates silently.

Limits: the Windows build is unsigned, so SmartScreen warns on first run. The
TV APK is signed with a public test key in `android-tv/keystore/`; for your
own private key, add the repository secrets `TV_KEYSTORE_BASE64`,
`TV_KEYSTORE_PASSWORD`, `TV_KEY_ALIAS` and `TV_KEY_PASSWORD` (switching keys
means uninstalling the TV app once). The Mac app is not notarized, so macOS
asks once before opening it (see [desktop-client/README.md](desktop-client/README.md)).
The host (the PC you play from) is Windows only, because capture, the
hardware encoders and virtual controllers are Windows features.

The full walkthrough and test checklist are in [WINDOWS-GAMING-TEST-GUIDE.md](WINDOWS-GAMING-TEST-GUIDE.md).

## Documentation

| | |
| :--- | :--- |
| [WINDOWS-GAMING-TEST-GUIDE.md](WINDOWS-GAMING-TEST-GUIDE.md) | Install, connect, test checklist, troubleshooting |
| [docs/GAMING.md](docs/GAMING.md) | How the game features work (controllers, game mouse, codecs, app list, wire format) |
| [docs/USB-PASSTHROUGH.md](docs/USB-PASSTHROUGH.md) | Passing real USB devices through to the PC |
| [android-tv/README.md](android-tv/README.md) | Google TV app: install and use |
| [windows/README.md](windows/README.md) | Windows host build details (from TailRemote) |

## Under the hood

The host is TailRemote's native stack:
- Win32 throughout.
- DXGI / Windows Graphics Capture for screen capture.
- Media Foundation hardware encoders.
- TailRTC, a small WebRTC implementation written in C.

The viewer is plain JavaScript in the browser. The game additions are:
- controller and relative-mouse data channel messages;
- the ViGEmBus virtual pad driver client;
- AV1 RTP packetization;
- the app launcher, which runs apps as the signed-in user inside a Windows job object;
- the Android TV app.

## Credits and license

- Based on **[TailRemote](https://github.com/LewisOrton/tailremote)** by Lewis Orton. Thank you for the excellent foundation. The original project's README, benchmarks and apps are in that repository.
- Controller emulation uses **[ViGEmBus](https://github.com/nefarius/ViGEmBus)** by Nefarius Software Solutions. USB passthrough uses **[usbipd-win](https://github.com/dorssel/usbipd-win)** and **[usbip-win2](https://github.com/vadimgrn/usbip-win2)**.
- Licensed under the **[GNU AGPL-3.0](LICENSE)**, the same as TailRemote. Third-party notices are in [THIRD_PARTY_LICENSES.md](THIRD_PARTY_LICENSES.md).
- Not affiliated with TailRemote, Tailscale Inc., Valve, NVIDIA, AMD, Intel or Google.
