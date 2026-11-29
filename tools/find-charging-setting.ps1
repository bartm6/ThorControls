# Finds which hidden setting the Thor's "Charging separation" switch changes.
# Uses wireless debugging: the PC and the Thor must be on the same Wi-Fi.
# Run in PowerShell from the ThorControls folder:  .\tools\find-charging-setting.ps1
# It only reads settings; nothing on the Thor is changed.

$ErrorActionPreference = 'Stop'
$adb = Join-Path $env:LOCALAPPDATA 'Android\Sdk\platform-tools\adb.exe'
if (-not (Test-Path $adb)) { $adb = 'adb' }

Write-Host ""
Write-Host "On the Thor: Settings > System > Developer options > Wireless debugging > turn it on."
Write-Host ""

# --- pairing (only needed the first time this PC talks to the Thor)
$pair = Read-Host "First time? Tap 'Pair device with pairing code' and type the IP address and port it shows (e.g. 192.168.1.20:37123). Already paired? Just press Enter"
if ($pair.Trim()) {
    $code = Read-Host "Type the 6-digit Wi-Fi pairing code"
    & $adb pair $pair.Trim() $code.Trim()
    if ($LASTEXITCODE -ne 0) { throw "Pairing failed. Check the address and code and try again." }
}

# --- connect (the address on the main Wireless debugging screen, not the pairing one)
$target = (Read-Host "Type the 'IP address & Port' shown at the top of the Wireless debugging screen").Trim()
$out = & $adb connect $target
Write-Host $out
if ($out -notmatch 'connected') { throw "Could not connect to $target. Is Wireless debugging still on?" }
Write-Host "Connected to: $(& $adb -s $target shell getprop ro.product.model)"

function Snapshot {
    $s = @{}
    foreach ($table in 'system', 'global', 'secure') { $s[$table] = & $adb -s $target shell settings list $table }
    $s['props'] = & $adb -s $target shell getprop
    $s['battery'] = & $adb -s $target shell dumpsys battery
    return $s
}

Read-Host "1) Leave Charging separation as it is now, then press Enter"
$before = Snapshot
Read-Host "2) Now switch Charging separation ONCE on the Thor (on->off or off->on), then press Enter"
$after = Snapshot

$report = @()
foreach ($part in 'system', 'global', 'secure', 'props') {
    Compare-Object $before[$part] $after[$part] | ForEach-Object {
        $side = if ($_.SideIndicator -eq '<=') { 'before' } else { 'after ' }
        $report += "$part  $side  $($_.InputObject)"
    }
}
if ($report.Count -eq 0) { $report += 'No settings or properties changed.' }
$report += ''
$report += '--- battery before ---'
$report += $before['battery']
$report += '--- battery after ---'
$report += $after['battery']

$file = Join-Path (Get-Location) 'charging-report.txt'
$report | Set-Content -Encoding UTF8 $file
$report | Select-Object -First 20 | ForEach-Object { Write-Host $_ }
Write-Host ""
Write-Host "Saved to $file - send this file."
& $adb disconnect $target | Out-Null
