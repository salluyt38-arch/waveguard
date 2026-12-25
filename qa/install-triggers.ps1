$ErrorActionPreference = "Stop"
$RepoRoot = Resolve-Path (Join-Path $PSScriptRoot "..")

# 1. Configure Git commit hook
git -C $RepoRoot config core.hooksPath .githooks
Write-Host "[WaveGuard QA] Git hooksPath set to .githooks"

# 2. Register daily Windows Scheduled Task (02:00 AM)
$TaskName = "WaveGuard-Daily-QA"
$NodeExe = (Get-Command node).Source
$Runner = Join-Path $RepoRoot "qa\runner.mjs"
$Action = New-ScheduledTaskAction -Execute $NodeExe -Argument "`"$Runner`"" -WorkingDirectory $RepoRoot
$Trigger = New-ScheduledTaskTrigger -Daily -At 2:00AM
try {
    Register-ScheduledTask -TaskName $TaskName -Action $Action -Trigger $Trigger -Description "WaveGuard Continuous Daily QA Runner" -Force | Out-Null
    Write-Host "[WaveGuard QA] Windows Scheduled Task '$TaskName' registered (daily 02:00 AM)."
} catch {
    Write-Warning "Could not register Windows Scheduled Task (may require elevated permissions): $_"
}
