<#
  Removes the MTG Portal scheduled task and firewall rules. Run from an administrator PowerShell:
      powershell -ExecutionPolicy Bypass -File C:\MTGPortal\mtg-portal\deploy\windows\uninstall.ps1
  Your files in C:\MTGPortal (including your decks and game history in mtg-portal\data) are left alone
  unless you add -DeleteEverything. The sleep setting and Tailscale are not changed back.
#>
param([switch]$DeleteEverything)
if (-not ((whoami /groups) -match 'S-1-16-12288')) { Write-Host "Please run this from an administrator PowerShell (right-click > Run as administrator)." -ForegroundColor Red; exit 1 }

Stop-ScheduledTask -TaskName 'MTG Portal' -ErrorAction SilentlyContinue
Unregister-ScheduledTask -TaskName 'MTG Portal' -Confirm:$false -ErrorAction SilentlyContinue
Get-CimInstance Win32_Process -Filter "Name='java.exe'" | Where-Object { $_.CommandLine -match 'portal\.PortalServer' } |
  ForEach-Object { Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue }
Get-CimInstance Win32_Process -Filter "Name='powershell.exe'" | Where-Object { $_.CommandLine -match 'start-portal\.ps1' -and $_.ProcessId -ne $PID } |
  ForEach-Object { Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue }
Get-NetFirewallRule -DisplayName 'MTG Portal*' -ErrorAction SilentlyContinue | Remove-NetFirewallRule
Write-Host "Scheduled task and firewall rules removed."

if ($DeleteEverything) {
  Set-Location $env:SystemDrive\
  Remove-Item -Recurse -Force 'C:\MTGPortal'
  Write-Host "Deleted C:\MTGPortal."
} else {
  Write-Host "Files kept in C:\MTGPortal (add -DeleteEverything to remove them, including your data)."
}
