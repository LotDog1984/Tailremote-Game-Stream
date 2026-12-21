# USB device passthrough (USB/IP)

TailRemote's controller forwarding (see [GAMING.md](GAMING.md)) turns any
controller into a virtual Xbox 360 pad on the host. That covers most games.
For devices that emulation cannot represent (racing wheels with force
feedback, flight sticks and HOTAS, DualSense adaptive triggers and gyro, USB
audio headsets, licence dongles), you can pass the real USB device through to
the gaming PC with **USB/IP**. Windows then loads the device's own driver, as
if it were plugged into the PC.

USB/IP runs next to TailRemote, not inside it: it opens its own TCP
connection on port 3240.

## Which machines can share a device

| Viewer machine (where the device is plugged in) | Works | Server software |
| :--- | :---: | :--- |
| Linux | Yes | `usbip` / `usbipd` (in the kernel tools) |
| Windows | Yes | [usbipd-win](https://github.com/dorssel/usbipd-win) |
| macOS | No good option | none maintained |
| Google TV / Android TV | No | none (use controller forwarding) |

The gaming PC (host) runs the client,
[usbip-win2](https://github.com/vadimgrn/usbip-win2).

## Setup

1. **Gaming PC:** install the latest usbip-win2 release (`USBip-*-x64.exe`).
   All USB 3 hubs restart briefly during install.
2. **Viewer machine:** plug in the device and share it.
   - Linux: `sudo scripts/usb/share-linux.sh` lists devices, then
     `sudo scripts/usb/share-linux.sh <busid>` shares one.
   - Windows (as Administrator): `scripts\usb\share-windows.ps1` lists
     devices, then `scripts\usb\share-windows.ps1 -BusId <busid>` shares one.
     Add `-AllowTailscale` when the PC will reach it over Tailscale.
3. **Gaming PC:** attach it.
   - `scripts\usb\attach-host.ps1 -Remote <viewer IP>` lists what is shared.
   - `scripts\usb\attach-host.ps1 -Remote <viewer IP> -BusId <busid>`
     attaches it. It appears in Device Manager like a local device.
   - `scripts\usb\attach-host.ps1 -Detach` detaches everything.

Use the viewer's LAN IP at home, or its Tailscale `100.x.y.z` IP remotely.

## Things to know

- **Security:** USB/IP has no authentication or encryption. Only allow TCP
  3240 from your LAN or tailnet (Tailscale encrypts it end to end), never from
  the internet.
- **Latency:** every USB transfer makes a network round trip. On a LAN it is
  hard to notice. Over the internet, wheels and sticks can feel sluggish, and
  controller forwarding is the better choice.
- **One owner at a time:** while a device is shared it is unavailable on the
  viewer machine. Stop sharing to get it back.
- Do not pass through the keyboard or mouse you are using to control the
  stream; the viewer would lose them.
