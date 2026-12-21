# Attach a USB device shared by a viewer machine to this gaming PC (USB/IP client).
#
#   .\attach-host.ps1 -Remote 100.101.102.103            # list what it shares
#   .\attach-host.ps1 -Remote 100.101.102.103 -BusId 1-4 # attach it
#   .\attach-host.ps1 -Detach                            # detach everything
#
# Needs usbip-win2 (https://github.com/vadimgrn/usbip-win2): install its release
# once, then the device shows up in Device Manager as if plugged in here.
param(
    [string]$Remote,
    [string]$BusId,
    [switch]$Detach
)
$ErrorActionPreference = 'Stop'

$usbip = Get-Command usbip -ErrorAction SilentlyContinue
if (-not $usbip) {
    $candidate = Join-Path $env:ProgramFiles 'USBip\usbip.exe'
    if (Test-Path $candidate) { $usbip = $candidate } else {
        Write-Error 'usbip.exe not found. Install usbip-win2 from https://github.com/vadimgrn/usbip-win2/releases first.'
    }
}

if ($Detach) {
    & $usbip detach -a
    exit $LASTEXITCODE
}
if (-not $Remote) {
    Write-Host 'Attached devices:'
    & $usbip port
    exit 0
}
if (-not $BusId) {
    & $usbip list -r $Remote
    exit $LASTEXITCODE
}
& $usbip attach -r $Remote -b $BusId
if ($LASTEXITCODE -eq 0) { Write-Host "Attached $BusId from $Remote. Detach with: .\attach-host.ps1 -Detach" }
exit $LASTEXITCODE
