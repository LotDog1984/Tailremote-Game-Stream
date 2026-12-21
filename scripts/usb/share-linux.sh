#!/usr/bin/env bash
# Share a USB device from a Linux viewer machine to the gaming PC over USB/IP.
#
#   sudo ./share-linux.sh            # list devices
#   sudo ./share-linux.sh 1-4        # share bus id 1-4 and start the USB/IP server
#   sudo ./share-linux.sh --stop 1-4 # give the device back to this machine
#
# Needs the usbip tools (Debian/Ubuntu: linux-tools-generic or usbip; Arch: usbip).
# USB/IP has no authentication: only allow TCP 3240 from your LAN or tailnet.
set -euo pipefail

if [[ $EUID -ne 0 ]]; then
  echo "Run with sudo." >&2
  exit 1
fi
command -v usbip >/dev/null || { echo "usbip not found: install the usbip / linux-tools package." >&2; exit 1; }

modprobe usbip-host

if [[ $# -eq 0 ]]; then
  usbip list -l
  echo
  echo "Share one with: sudo $0 <busid>"
  exit 0
fi

if [[ $1 == --stop ]]; then
  usbip unbind -b "${2:?bus id}"
  echo "Device ${2} is back on this machine."
  exit 0
fi

busid=$1
usbip bind -b "$busid"
if ! pgrep -x usbipd >/dev/null; then
  usbipd -D
fi
echo "Sharing $busid on TCP 3240. On the gaming PC run:"
echo "  .\\attach-host.ps1 -Remote <this machine's LAN or Tailscale IP> -BusId $busid"
