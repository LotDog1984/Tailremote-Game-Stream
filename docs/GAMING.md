# Game streaming (controllers and game mouse)

TailRemote can forward game controllers and raw mouse movement from the viewer
to a Windows host, so games see them as if they were plugged into the host.

## Host setup (Windows)

Controllers appear on the host as virtual Xbox 360 controllers through the
**ViGEmBus** driver. Install it once on the host PC:

- Download the latest `ViGEmBus_*_x64_x86_arm64.exe` from
  <https://github.com/nefarius/ViGEmBus/releases> and run it.
- No reboot is usually needed. Reconnect the viewer afterwards.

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

## Codecs and HDR

With the codec on Automatic the viewer asks for AV1, then HEVC, then H.264:
the first one the host's GPU encodes and the viewer's device decodes in
hardware. AV1 encoding needs an RTX 40, RX 7000 or Intel Arc / Core Ultra GPU
on the host. HDR10 uses HEVC Main10 and is available on Windows hosts; AV1
streams are 8-bit SDR. If a stream never decodes, the viewer drops one codec
and reconnects. The full support table is in
[WINDOWS-GAMING-TEST-GUIDE.md](WINDOWS-GAMING-TEST-GUIDE.md).

## Google TV / Android TV

The TailRemote TV app ([android-tv/](../android-tv/README.md)) reads
controllers natively and passes them to the viewer, so controllers work there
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
- 10-bit AV1 and HDR over AV1.
