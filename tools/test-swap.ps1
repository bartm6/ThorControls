# Tests moving an app between the Thor's screens with "am display move-stack"
# over wireless debugging (the same rights Shizuku uses). Nothing else changes.
# Run from the ThorControls folder:
#   powershell -ExecutionPolicy Bypass -File .\tools\test-swap.ps1

$ErrorActionPreference = 'Stop'
$adb = Join-Path $env:LOCALAPPDATA 'Android\Sdk\platform-tools\adb.exe'
if (-not (Test-Path $adb)) { $adb = 'adb' }

Write-Host ""
Write-Host "On the Thor: Wireless debugging on. Open one app on the TOP screen and one on the BOTTOM screen."
$target = (Read-Host "Type the 'IP address & Port' shown at the top of the Wireless debugging screen").Trim()
$out = & $adb connect $target
Write-Host $out
if ($out -notmatch 'connected') { throw "Could not connect to $target. (Not paired yet? Run find-charging-setting.ps1 once to pair.)" }

$list = & $adb -s $target shell am stack list
$displays = & $adb -s $target shell dumpsys display | Select-String -Pattern 'mDisplayId=|mBaseDisplayInfo'
$list | Set-Content -Encoding UTF8 'swap-report.txt'
Add-Content -Encoding UTF8 'swap-report.txt' "`n--- displays ---"
$displays | ForEach-Object { Add-Content -Encoding UTF8 'swap-report.txt' $_.Line.Trim() }

# Root tasks with the first app in each, per screen.
$tasks = @()
$current = $null
foreach ($line in $list) {
    if ($line -match '^\s*(?:RootTask|Stack) id=(\d+).*?displayId=(\d+)') {
        $current = [pscustomobject]@{ Id = [int]$Matches[1]; Display = [int]$Matches[2]; App = '' }
        $tasks += $current
    } elseif ($current -and -not $current.App -and $line -match 'taskId=\d+: ([A-Za-z0-9_.]+)/') {
        $current.App = $Matches[1]
    }
}
if ($tasks.Count -eq 0) { throw "Couldn't read the app list. Send me swap-report.txt." }

Write-Host ""
for ($i = 0; $i -lt $tasks.Count; $i++) {
    $screen = if ($tasks[$i].Display -eq 0) { 'top' } else { "display $($tasks[$i].Display)" }
    Write-Host ("[{0}] {1,-45} on {2}  (root task {3})" -f $i, $tasks[$i].App, $screen, $tasks[$i].Id)
}
$pick = Read-Host "Type the number of the app to move to the other screen"
$task = $tasks[[int]$pick]
$bottomId = ($tasks | Where-Object { $_.Display -ne 0 } | Select-Object -First 1).Display
if (-not $bottomId) { $bottomId = 4 }
$to = if ($task.Display -eq 0) { $bottomId } else { 0 }

Write-Host "Moving $($task.App) (root task $($task.Id)) to display $to ..."
$result = & $adb -s $target shell am display move-stack $task.Id $to 2>&1
Write-Host "Result: $result"
Add-Content -Encoding UTF8 'swap-report.txt' "`n--- move-stack $($task.Id) $to ---`n$result"
Write-Host ""
Write-Host "Did it move? Tell me, and send swap-report.txt (saved in this folder)."
& $adb disconnect $target | Out-Null
