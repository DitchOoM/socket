# Stops the processes the gate started on the Windows host: those whose command line names our folder
# (<Root> = %USERPROFILE%\ditchoom-gate: the Gradle client, its daemon, test workers, the jfr-ring watcher). Nothing else.
param([string]$Root = (Join-Path $env:USERPROFILE 'ditchoom-gate'))
$pattern = '*' + ($Root -replace '\\', '\\') + '*'
Get-CimInstance Win32_Process |
  Where-Object { $_.CommandLine -and ($_.CommandLine -like "*ditchoom-gate*") -and $_.ProcessId -ne $PID -and $_.Name -notmatch '^(sshd|ssh|wsl|wslhost|conhost)' -and $_.CommandLine -notlike '*win-cleanup.ps1*' } |
  ForEach-Object { Write-Host "stopping $($_.Name) $($_.ProcessId)"; Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue }
