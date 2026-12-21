# Game streaming (controllers and game mouse)

TailRemote can forward game controllers and raw mouse movement from the viewer
to a Windows host, so games see them as if they were plugged into the host.

## Host setup (Windows)

Controllers appear on the host as virtual Xbox 360 controllers through the
**ViGEmBus** driver. Install it once on the host PC: open **Games &
settings** (Start menu, or the tray icon) → Controllers → **Install controller
driver**. It downloads ViGEmBus 1.22.0 from the official release, checks its
SHA-256 and starts its installer. No reboot is usually needed. Reconnect the
viewer afterwards.

Without the driver the viewer shows a notice the first time a controller sends
input, and everything else keeps working.

## Controllers

- Plug in or pair a controller on the viewing device (USB or Bluetooth) and
  press any button so the browser exposes it.
- Up to four controllers are forwarded. Each becomes its own XInput pad on the
  host, in the order they were first used.
- Rumble from the game is played back on the viewer's controller where the
  browser supports it (Chromium-based browsers).
- Controllers that the browser does not report with the standard layout are
  skipped for now.

Controller state goes over an unordered, no-retransmit data channel and every
packet carries the whole state, so a lost packet is fixed by the next one
instead of stalling input. Idle controllers are resent every 100 ms.

## Game mouse (pointer lock)

Press **Ctrl+Alt+Shift+M** in the viewer to capture the mouse. While captured,
the viewer sends raw relative movement (without OS acceleration where the
browser supports it), which is what first-person games read. Press the same
shortcut or **Esc** to release it.

## Game mode

Turn on **Game mode** in the stream panel. The Windows host then limits the
encoder's rate-control buffer to about one frame, so a scene cut or explosion
cannot produce a frame that takes several frame times to send. Text may look
slightly softer for a moment after big changes; leave it off for desktop work.

## High refresh rates

Windows hosts accept 144, 165 and 240 fps. The viewer offers them when both
the host display (or virtual display) and the viewer's screen run that fast.
The stream panel's **Frame rate** setting picks Auto (the highest common rate)
or a fixed rate such as 60 fps.

## App list

The **Games & settings** window (Start menu, tray icon, or `TailRemote.exe
--manage`) edits the list of games the viewer shows after Desktop and finds
installed Steam, Epic, GOG and Start menu games. It is stored in
`apps.json` in the user's AppData (name, `cmd`, optional `workingDir`,
`image`, `waitFor`, `installDir`, `detached`); `installDir` lets the host
follow a launcher-started game by its install folder. An app runs as the signed-in user inside a
job object, so a launcher's child processes are followed too; the stream ends
and the viewer returns to the list when the last of them (or the `waitFor`
process) exits. A command that hands off to an already running program within
5 seconds (a `steam://` link without `waitFor`) is treated as detached. HTTP:
`GET /api/apps`, `GET /api/apps/{id}/icon`, `POST /api/apps/{id}/launch`,
`POST /api/apps/quit`; an offer with `app` is refused with `app-not-running`
once the app is gone.

## Bitrate

The stream panel's Bitrate slider is Auto (bandwidth estimation up to
50 Mbps) or a ceiling from 2 to 150 Mbps, applied live through
`/api/sessions/{id}/stream`.

## Resolution

The stream panel's **Stream resolution** is Auto (fit the viewer's screen),
Match this screen (device pixels, the default on touch devices; it reconnects
when rotation or fullscreen changes the size), 720p, 1080p, 1440p, 4K or Native. Presets are sent as `maxWidth`/`maxHeight`
in the offer, so the host scales down before encoding; Native sends no cap.
Data Saver still caps at 1080p. Changing it reconnects. The PC's own display
mode is set separately in the Display panel (Host resolution, Match my
screen, Restore, or a virtual display); the TV menu opens it as **Display**.

## Codecs and HDR

With the codec on Automatic the viewer asks for AV1, then HEVC, then H.264:
the first one the host's GPU encodes and the viewer's device decodes in
hardware. AV1 encoding needs an RTX 40, RX 7000 or Intel Arc / Core Ultra GPU
on the host. HDR10 (Windows hosts) uses 10-bit AV1 when the host's encoder
accepts P010 (probed at startup, advertised as `av1Hdr` in /api/status) and
the viewer reports hardware AV1 HDR decoding; otherwise HEVC Main10. A failed
AV1 HDR stream falls back to HEVC Main10. If a stream never decodes, the viewer drops one codec
and reconnects. The full support table is in
[WINDOWS-GAMING-TEST-GUIDE.md](WINDOWS-GAMING-TEST-GUIDE.md).

## Google TV / Android TV

The TailRemote TV app ([android-tv/](../android-tv/README.md)) finds PCs on
the network, works entirely with the remote's D-pad (Back opens a menu during
a stream; Select + Start on a controller does too), and reads controllers natively and passes them to the viewer, so controllers work there
in LAN mode too. Desktop browsers only expose controllers on HTTPS pages, which
means Tailscale mode.

## Wire format

| Opcode | Direction | Layout (little endian) |
| :--- | :--- | :--- |
| `0x09` | viewer → host | `type, mods, dx:i16, dy:i16` relative mouse move |
| `0x0a` | viewer → host | `type, index, flags(bit0=connected), seq:u16, buttons:u16, lt:u8, rt:u8, lx:i16, ly:i16, rx:i16, ry:i16` |
| `0x17` | host → viewer | `type, index, largeMotor:u8, smallMotor:u8` rumble |
| `0x18` | host → viewer | `type, available:u8` virtual controller driver status |

Buttons use the XInput (`XINPUT_GAMEPAD_*`) bitmask; stick Y axes are positive
up, as in XInput.

## Not yet supported

- Controllers on macOS and Linux hosts (Linux will use `uinput`).
- DualShock 4 / DualSense emulation, gyro, touchpad and adaptive triggers.
