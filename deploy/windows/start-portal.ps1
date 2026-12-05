# Runs the MTG Portal server and restarts it if it stops unexpectedly.
# Started by the "MTG Portal" scheduled task; you can also run it by hand from an administrator PowerShell:
#     powershell -ExecutionPolicy Bypass -File C:\MTGPortal\mtg-portal\deploy\windows\start-portal.ps1
$ErrorActionPreference = 'Continue'
$Base = 'C:\MTGPortal'
$App  = "$Base\mtg-portal"
$Logs = "$Base\logs"
New-Item -ItemType Directory -Force -Path $Logs | Out-Null

# settings.txt: KEY=value lines (password, API key, port, memory)
foreach ($line in Get-Content "$Base\settings.txt") {
  $i = $line.IndexOf('=')
  if ($i -gt 0 -and -not $line.StartsWith('#')) {
    $k = $line.Substring(0, $i); $v = $line.Substring($i + 1)
    if ($v) { Set-Item -Path "Env:$k" -Value $v }
  }
}
$env:FORGE_GUI_DIR   = "$Base\forge\forge-gui"
$env:PORTAL_WEB_DIR  = "$App\web"
$env:PORTAL_DATA_DIR = "$App\data"
$env:JAVA_HOME       = "$Base\tools\jdk"
$mem = if ($env:JAVA_MEM) { $env:JAVA_MEM } else { '3g' }

Set-Location $App
while ($true) {
  foreach ($f in 'portal.log', 'portal-errors.log') {
    if (Test-Path "$Logs\$f") { Move-Item -Force "$Logs\$f" "$Logs\previous-$f" }
  }
  $p = Start-Process -FilePath "$Base\tools\jdk\bin\java.exe" -WorkingDirectory $App -NoNewWindow -Wait -PassThru `
         -ArgumentList "-Xmx$mem", '-cp', 'server\target\classes;server\target\lib\*', 'portal.PortalServer' `
         -RedirectStandardOutput "$Logs\portal.log" -RedirectStandardError "$Logs\portal-errors.log"
  Add-Content "$Logs\restarts.log" "$(Get-Date -Format s) portal exited with code $($p.ExitCode); restarting in 10 s"
  Start-Sleep -Seconds 10
}
