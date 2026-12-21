# Testing the game streaming build on a Windows PC

This walks through installing the game streaming build of TailRemote on a
Windows gaming PC (the host) and playing from another PC, a Mac, a Linux
machine or a Google TV, over your home network or over Tailscale.

What this build adds is described in [GAMING.md](GAMING.md) (controllers,
game mouse, Game mode, high refresh rates) and
[USB-PASSTHROUGH.md](USB-PASSTHROUGH.md) (real USB devices).

## 1. Get the Windows build

**Option A: download the release (no tools needed).**
Open the [latest release](https://github.com/LotDog1984/Tailremote-Game-Stream/releases/latest) and download
`TailremoteGameStream-windows-x64-setup.exe` (or the portable `.zip`). Every
push to `main` builds a new release with GitHub Actions.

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
Run anyway**. Tailremote Game Stream is a separate app: it installs next to the
original TailRemote (its own folder, service, settings, firewall rules and
ports: Tailscale `7453`, LAN `7454`), and both can run at the same time.
If you installed a Game Stream test build from before 3.0.8, uninstall it
first (Settings → Apps; it used the original TailRemote's names), then install
the new one and add your games again in Games & settings.
Update prompts in this build come from this repository's releases, not from
the official TailRemote: when a newer build is out, an update notice appears
and the update installs only when you click it (the download is checked
against its SHA-256 first).

## 2. Install the host pieces

1. Run the installer and allow it through the Windows firewall when asked.
   When it finishes, click **Open**: the **Games & settings** window opens.
   Later you find it in the Start menu (**Tailremote Game Stream - Games &
   settings**) or by right-clicking the tray icon → **Games & settings…**.
2. In Games & settings → **Controllers**, click **Install controller driver**
   (ViGEmBus). It downloads the official installer, checks it, and starts it;
   click through it. The tab turns green when the driver is ready.
3. Optional, for wheels and sticks: **usbip-win2**, see
   [USB-PASSTHROUGH.md](USB-PASSTHROUGH.md). Normal controllers do not need it.
4. Optional: in TailRemote's panel, enable the **virtual display** if you want
   the stream to match each viewer's resolution and refresh rate.

## 3. Set up your games (app list)

Like Apollo, the viewer can open on a list of apps instead of the desktop.
Everything is in the **Games & settings** window:

- **Games → Add a game** lists the games installed on this PC (Steam, Epic,
  GOG and Start menu), with covers. Search, click one, done. **Another
  program** lets you browse to any `.exe`, shortcut or link.
- Each game can be renamed (click its name), moved up or down, or removed.
  Untick **End the stream when it closes** for launchers and stores.
- Changes save on their own; viewers see the new list the next time it opens.
- Steam and Epic games are followed through their install folder, so the
  stream ends when the game closes even though the launcher started it.
- **Stream quality** sets the default codec, resolution, frame rate, bitrate,
  HDR and Game mode for viewers that have not picked their own.
- **Connect** shows the Tailscale and LAN addresses with Copy buttons, and can
  turn LAN mode on and make a new passcode.
- **General** turns start-with-Windows on or off and checks for updates.

Desktop is always the first tile and streams the desktop as before; you close
whatever you open yourself. Any other tile starts that app as you (the signed-in
Windows user) and streams it; when it closes, the stream ends and the viewer
returns to the list. The **Apps** button in the toolbar (or Back → Apps on the
TV) goes back to the list while the app keeps running; its tile shows
**Running** and picking it resumes. **Quit <app>** under the list closes it
(windows are asked to close first, so games can save). With no apps set up,
the viewer goes straight to the desktop, as before.

## 4. Choose how viewers connect

**At home (LAN / VPN mode).** In the TailRemote panel on the PC, switch to
LAN / VPN mode. It shows an address like `http://192.168.1.20:7454/t/CODE`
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
   `https://my-pc.tail1234.ts.net:7453`.

If the page loads but video stays on "Connecting", allow UDP between the
devices: the video uses peer-to-peer UDP, and restrictive Tailscale ACLs or
firewalls can block it.

## 5. Connect from each kind of viewer

| Viewer | How |
| :--- | :--- |
| Windows PC | Chrome or Edge, open the address. Install it as an app (address bar → Install) for a full-screen window. |
| Mac | The **Tailremote Game Stream** Mac app (`TailremoteGameStream-mac-arm64.dmg` or `-mac-x64.dmg` from the release; first start: System Settings → Privacy & Security → Open Anyway, see [desktop-client/README.md](../desktop-client/README.md)). Chrome or Edge also work. |
| Linux | The Linux app (`.AppImage` or `.deb` from the release), or Chrome / Chromium. Firefox works without rumble. |
| Google TV / Android TV / Android phone | Install `TailremoteGameStream-android.apk`, see [android-tv/README.md](../android-tv/README.md). |

Then in the viewer:
- Open the stream panel and turn on **Game mode**.
- Under **Frame rate**, keep **Auto** (the highest rate both screens support)
  or pin a rate such as **60 fps**. 90, 120, 144, 165 and 240 fps appear when
  both the PC display and the viewer screen run that fast. On 60 Hz screens
  the stream simply runs at 60 fps.
- **Bitrate** (stream panel): Auto lets the stream use up to 50 Mbps as the
  network allows. Drag the slider (or use the remote's left/right) to set a
  ceiling from 2 to 150 Mbps: higher is sharper, lower keeps latency down on
  Wi-Fi. It applies to the running stream without reconnecting. The stream
  still drops below it if the network is congested.
- **Stream resolution** (stream panel): **Auto** fits the stream to the
  viewer's screen. **Match this screen** (the default on phones and tablets)
  streams at the device's own pixel resolution and follows it when you rotate
  the phone or go fullscreen; the PC's picture keeps its shape inside that, so
  for a picture that fills a phone, also use **Match my screen** or a virtual
  display below. **720p**, **1080p**, **1440p** and **4K** cap it (the PC
  scales the picture down before encoding, so lower is lighter on bitrate and
  faster to encode). **Native** always sends the PC's full resolution. The
  stream reconnects for a second when you change it. This doesn't change the
  PC's own screen.
- **Host resolution** (Display panel, or **Display** in the TV menu): changes
  the PC's actual display mode. **Match my screen** sets it to the viewer's
  resolution, and **Restore** puts it back. A virtual display (Display panel)
  gives the stream its own screen at the viewer's size.
- Leave the codec on **Automatic**. It picks AV1, then HEVC (H.265), then
  H.264, using the first one that both the PC encodes and the viewer decodes
  in hardware. To force one, pick it under **Advanced > Codec**.
- For HDR, turn Windows HDR on for that display and set **HDR** to On in the
  stream panel (the switch shows only on HDR displays).

### Codec and HDR support

| | H.264 | HEVC (H.265) | AV1 | HDR10 |
|---|---|---|---|---|
| NVIDIA (NVENC) | All | GTX 900 (2nd-gen Maxwell) and newer | RTX 40 and newer | AV1 10-bit or HEVC Main10 |
| AMD (AMF) | All | RX 400 and newer | RX 7000 and newer | AV1 10-bit or HEVC Main10 |
| Intel (QSV) | All | 6th gen Core and newer | Arc and Core Ultra | AV1 10-bit or HEVC Main10 |
| No GPU encoder | Software | No | No | No |

The viewer must also decode the codec in hardware: AV1 needs, for example,
an RTX 30 / RX 6000 / Intel 11th gen or newer PC, an M3 or newer Mac, or a
TV whose chip decodes AV1 (Google TV Streamer does; check older TVs' specs). HDR needs a Chromium browser or the TV app on an HDR screen. With HDR on, the
viewer asks for 10-bit AV1 first, when the PC's driver encodes it (checked at
startup) and the viewer reports hardware 10-bit AV1 HDR decoding. Otherwise it
uses HEVC Main10. If an AV1 HDR stream never shows a picture, the viewer
switches to HEVC Main10 by itself. If the PC's encoder refuses 10-bit, that
stream continues in SDR. If a stream never shows a picture, the viewer steps
down one codec by itself and shows a notice.

## 6. Test checklist

- [ ] **Video:** picture appears within a few seconds. The HUD (stream panel)
      shows the expected resolution and fps.
- [ ] **Game mode latency:** move a window quickly or play a fast game. With
      Game mode on there should be no half-second freezes on scene changes.
- [ ] **Codec:** with Automatic, the HUD shows AV1 on an RTX 40 / RX 7000 /
      Arc PC with an AV1-capable viewer, otherwise HEVC or H.264. Force each
      codec under Advanced and check that the picture is clean at the same
      bitrate.
- [ ] **HDR:** with Windows HDR on and HDR set to On, bright highlights look
      brighter than in SDR. On an RTX 40 / RX 7000 / Arc PC with an AV1-capable
      viewer the HUD shows AV1 and HDR; otherwise HEVC and HDR. Note which one
      you got, and whether colours look right (washed-out or too dark means
      the colour info is wrong).
- [ ] **App list:** with `apps.json` set up, the viewer opens on the list with
      Desktop first. Start a game: it launches on the PC and streams. Quit the
      game in-game: the viewer returns to the list within a few seconds.
- [ ] **Launcher games:** a `steam://` entry with `waitFor` streams until the
      game (not Steam) closes. **Quit** on the list closes the game.
- [ ] **Bitrate:** set 10 Mbps, then 80 Mbps, while streaming. The HUD's
      bitrate follows within a few seconds without a reconnect.
- [ ] **Phone:** open the viewer on a phone. Stream resolution shows
      **Match this screen**; rotate the phone and the stream reconnects at
      the new size within about a second.
- [ ] **Resolution:** set Stream resolution to 720p, then 4K/Native. The
      HUD's resolution follows after a short reconnect. In the Display panel,
      **Match my screen** changes the PC's display mode and **Restore** puts it
      back.
- [ ] **Keyboard and mouse:** type in Notepad and click around.
- [ ] **Game mouse:** in a first-person game, press **Ctrl+Alt+Shift+M**. The
      mouse should turn the camera smoothly without hitting a screen edge.
      **Esc** or the same shortcut releases it.
- [ ] **Controller:** connect a controller to the viewer and press a button.
      On the PC, run `joy.cpl` (Win+R): an "Xbox 360 Controller for Windows"
      should appear and react. If the viewer shows "Controllers need ViGEmBus",
      install it from Games & settings → Controllers and reconnect.
- [ ] **Two controllers:** a second controller becomes a second Xbox pad.
- [ ] **Rumble:** in a game with vibration, rumble plays on the viewer's
      controller (Chromium browsers and the TV app).
- [ ] **Unplug:** disconnecting the controller removes the Xbox pad on the PC
      within a moment. Closing the viewer removes all of them.
- [ ] **Google TV:** the PC shows up under "PCs on this network"; pick it with
      the D-pad and OK. The app list, the Back menu (Resume, Apps, Stream
      settings, Disconnect, Change PC) and the stream settings all work with
      the remote alone. Select + Start on a controller opens the menu, and a
      paired controller plays.
- [ ] **USB passthrough (optional):** a wheel or stick attached with
      `attach-host.ps1` shows up in Device Manager and in the game.

## 7. If something goes wrong

- Controller not detected in the browser: press a button after the page has
  focus (browsers only reveal controllers after input), and check that the
  page is HTTPS (Tailscale mode).
- Controller detected but no pad on the PC: open Games & settings →
  Controllers and install the driver, or another app already uses all its
  slots; reboot after installing ViGEmBus if needed.
- Stutter over Tailscale: check that Tailscale shows a **direct** connection
  (`tailscale status`), not a DERP relay; relays add latency.
- An app does not start: in Games & settings → Games, remove it and add it again from **Add a game**.
  Games that need administrator rights show a UAC prompt on the PC; approve it
  there (or from the Desktop stream).
- The stream ends right after a Steam/Epic game starts, or never ends: add
  `"waitFor": "<game>.exe"` (find the name in Task Manager → Details).
- Note what you see (and the HUD numbers) and report it in the project thread.
