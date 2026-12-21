# Testing the game streaming build on a Windows PC

This walks through installing the game streaming build of TailRemote on a
Windows gaming PC (the host) and playing from another PC, a Mac, a Linux
machine or a Google TV, over your home network or over Tailscale.

What this build adds is described in [GAMING.md](GAMING.md) (controllers,
game mouse, Game mode, high refresh rates) and
[USB-PASSTHROUGH.md](USB-PASSTHROUGH.md) (real USB devices).

## 1. Get the Windows build

**Option A: GitHub Actions (no tools needed).**
1. In your fork on GitHub, open **Actions** and enable workflows if GitHub
   asks (forks start with Actions turned off).
2. Open **Build Windows (Unsigned)**, click **Run workflow**, pick the
   game streaming branch, and wait for it to finish (about 10-15 minutes).
3. Download the `windows-x64-unsigned-packages` artifact. It contains
   `TailRemote-<version>-windows-x64-setup.exe` and a portable `.zip`.

**Option B: build on the PC.**
1. Install Git, CMake 3.24+, Python 3, Node.js, and Visual Studio 2022 Build
   Tools with the "Desktop development with C++" workload and a Windows 11 SDK.
2. In PowerShell:
   ```powershell
   git clone https://github.com/<you>/tailremote
   cd tailremote
   git checkout <game streaming branch>
   .\windows\build.ps1 -Architecture x64 -UnitTests
   ctest --test-dir "$env:LOCALAPPDATA\TailRemoteBuild\build-x64" -C Release --output-on-failure
   ```
3. The binaries are in `%LOCALAPPDATA%\TailRemoteBuild\build-x64\Release`;
   run `TailRemote.Setup.exe` from there, or `TailRemote.exe` directly.

The build is unsigned, so Windows SmartScreen will warn: choose **More info →
Run anyway**. If the official TailRemote is installed, this build replaces it.
Decline TailRemote update prompts while testing, or the official release will
replace this build.

## 2. Install the host pieces

1. Run the installer and allow it through the Windows firewall when asked.
2. Install **ViGEmBus** for controllers:
   <https://github.com/nefarius/ViGEmBus/releases> (the `*_x64_x86_arm64.exe`).
3. Optional, for wheels and sticks: **usbip-win2**, see
   [USB-PASSTHROUGH.md](USB-PASSTHROUGH.md).
4. Optional: in TailRemote's panel, enable the **virtual display** if you want
   the stream to match each viewer's resolution and refresh rate.

## 3. Choose how viewers connect

**At home (LAN / VPN mode).** In the TailRemote panel on the PC, switch to
LAN / VPN mode. It shows an address like `http://192.168.1.20:7444/t/CODE`
and a QR code. Open that on the viewer.

LAN mode is plain HTTP, and browsers only expose controllers on HTTPS pages.
Over LAN in a desktop browser, keyboard, mouse and the game mouse work but
controllers do not. Use Tailscale mode for controllers in a browser, or use
the Google TV app, which reads controllers natively.

**Anywhere (Tailscale mode).**
1. Install Tailscale on the PC and on every viewer, signed in to the same
   tailnet.
2. In the [Tailscale admin console](https://login.tailscale.com/admin/dns),
   enable **MagicDNS** and **HTTPS Certificates**.
3. Open the HTTPS address shown in TailRemote, like
   `https://my-pc.tail1234.ts.net:7443`.

If the page loads but video stays on "Connecting", allow UDP between the
devices: the video uses peer-to-peer UDP, and restrictive Tailscale ACLs or
firewalls can block it.

## 4. Connect from each kind of viewer

| Viewer | How |
| :--- | :--- |
| Windows PC | Chrome or Edge, open the address. Install it as an app (address bar → Install) for a full-screen window. |
| Mac | Chrome or Edge recommended (Safari works for video but has weaker controller support). |
| Linux | Chrome or Chromium. Firefox works without rumble. |
| Google TV / Android TV | Install the TailRemote TV app, see [android-tv/README.md](../android-tv/README.md). |

Then in the viewer:
- Open the stream panel and turn on **Game mode**.
- Under **Frame rate**, keep **Auto** (the highest rate both screens support)
  or pin a rate such as **60 fps**. 90, 120, 144, 165 and 240 fps appear when
  both the PC display and the viewer screen run that fast. On 60 Hz screens
  the stream simply runs at 60 fps.
- Leave the codec on **Automatic**. It picks AV1, then HEVC (H.265), then
  H.264, using the first one that both the PC encodes and the viewer decodes
  in hardware. To force one, pick it under **Advanced > Codec**.
- For HDR, turn Windows HDR on for that display and set **HDR** to On in the
  stream panel (the switch shows only on HDR displays).

### Codec and HDR support

| | H.264 | HEVC (H.265) | AV1 | HDR10 |
|---|---|---|---|---|
| NVIDIA (NVENC) | All | GTX 900 (2nd-gen Maxwell) and newer | RTX 40 and newer | HEVC Main10 |
| AMD (AMF) | All | RX 400 and newer | RX 7000 and newer | HEVC Main10 |
| Intel (QSV) | All | 6th gen Core and newer | Arc and Core Ultra | HEVC Main10 |
| No GPU encoder | Software | No | No | No |

The viewer must also decode the codec in hardware: AV1 needs, for example,
an RTX 30 / RX 6000 / Intel 11th gen or newer PC, an M3 or newer Mac, or a
TV whose chip decodes AV1 (Google TV Streamer does; check older TVs' specs). HDR needs a Chromium browser or the TV app on an HDR screen. AV1 streams
are SDR; when HDR is on, HEVC Main10 is used instead. If a stream never shows
a picture, the viewer steps down one codec by itself and shows a notice.

## 5. Test checklist

- [ ] **Video:** picture appears within a few seconds. The HUD (stream panel)
      shows the expected resolution and fps.
- [ ] **Game mode latency:** move a window quickly or play a fast game. With
      Game mode on there should be no half-second freezes on scene changes.
- [ ] **Codec:** with Automatic, the HUD shows AV1 on an RTX 40 / RX 7000 /
      Arc PC with an AV1-capable viewer, otherwise HEVC or H.264. Force each
      codec under Advanced and check that the picture is clean at the same
      bitrate.
- [ ] **HDR:** with Windows HDR on and HDR set to On, the HUD shows HEVC and
      bright highlights look brighter than in SDR.
- [ ] **Keyboard and mouse:** type in Notepad and click around.
- [ ] **Game mouse:** in a first-person game, press **Ctrl+Alt+Shift+M**. The
      mouse should turn the camera smoothly without hitting a screen edge.
      **Esc** or the same shortcut releases it.
- [ ] **Controller:** connect a controller to the viewer and press a button.
      On the PC, run `joy.cpl` (Win+R): an "Xbox 360 Controller for Windows"
      should appear and react. If the viewer shows "Controllers need ViGEmBus",
      install ViGEmBus and reconnect.
- [ ] **Two controllers:** a second controller becomes a second Xbox pad.
- [ ] **Rumble:** in a game with vibration, rumble plays on the viewer's
      controller (Chromium browsers and the TV app).
- [ ] **Unplug:** disconnecting the controller removes the Xbox pad on the PC
      within a moment. Closing the viewer removes all of them.
- [ ] **Google TV:** the app connects, the remote's Back button (twice)
      returns to the address screen, and a paired controller plays.
- [ ] **USB passthrough (optional):** a wheel or stick attached with
      `attach-host.ps1` shows up in Device Manager and in the game.

## 6. If something goes wrong

- Controller not detected in the browser: press a button after the page has
  focus (browsers only reveal controllers after input), and check that the
  page is HTTPS (Tailscale mode).
- Controller detected but no pad on the PC: ViGEmBus is missing, or another
  app already uses all its slots; reboot after installing ViGEmBus if needed.
- Stutter over Tailscale: check that Tailscale shows a **direct** connection
  (`tailscale status`), not a DERP relay; relays add latency.
- Note what you see (and the HUD numbers) and report it in the project thread.
