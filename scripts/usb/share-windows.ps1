# Share a USB device from a Windows viewer PC to the gaming PC over USB/IP.
#
#   .\share-windows.ps1              # list devices
#   .\share-windows.ps1 -BusId 2-3   # share it (run as Administrator)
#   .\share-windows.ps1 -BusId 2-3 -AllowTailscale  # also reachable over Tailscale
#   .\share-windows.ps1 -BusId 2-3 -Stop
#
# Uses usbipd-win (https://github.com/dorssel/usbipd-win), which serves shared
# devices on TCP 3240. USB/IP has no authentication: only allow that port from
# your LAN or tailnet.
param(
    [string]$BusId,
    [switch]$Stop,
    # usbipd's own firewall rule only admits local subnets; this also admits Tailscale peers.
    [switch]$AllowTailscale
)
$ErrorActionPreference = 'Stop'

if (-not (Get-Command usbipd -ErrorAction SilentlyContinue)) {
    Write-Host 'Installing usbipd-win with winget...'
    winget install usbipd --accept-source-agreements --accept-package-agreements
    Write-Host 'Open a new terminal so usbipd is on PATH, then run this script again.'
    exit 0
}

if (-not $BusId) {
    usbipd list
    Write-Host "`nShare one with: .\share-windows.ps1 -BusId <BUSID>  (as Administrator)"
    exit 0
}

if ($Stop) {
    usbipd unbind --busid $BusId
    Write-Host "Device $BusId is back on this PC."
    exit 0
}

usbipd bind --busid $BusId
if ($AllowTailscale -and -not (Get-NetFirewallRule -DisplayName 'usbipd (Tailscale)' -ErrorAction SilentlyContinue)) {
    New-NetFirewallRule -DisplayName 'usbipd (Tailscale)' -Direction Inbound -Protocol TCP -LocalPort 3240 `
        -RemoteAddress 100.64.0.0/10 -Action Allow | Out-Null
    Write-Host 'Allowed TCP 3240 from Tailscale addresses (100.64.0.0/10).'
}
Write-Host "Sharing $BusId on TCP 3240. On the gaming PC run:"
Write-Host "  .\attach-host.ps1 -Remote <this PC's LAN or Tailscale IP> -BusId $BusId"
