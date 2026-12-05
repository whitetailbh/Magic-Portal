<#
  Installs (or updates) MTG Portal on this Windows 10/11 PC as an always-on home server.

  Run from an *administrator* PowerShell window, in the unpacked mtg-portal folder:
      powershell -ExecutionPolicy Bypass -File .\deploy\windows\install.ps1

  What it does (everything lives in C:\MTGPortal, nothing else on the PC is changed except where noted):
    - downloads a private copy of Java 21 and Maven, and the Forge source code
    - builds Forge and the portal (first time: roughly 10-20 minutes)
    - asks for a portal password and, optionally, an Anthropic API key (coach + AI learning)
    - creates a scheduled task "MTG Portal" that starts the portal when Windows starts, even before anyone logs in
    - allows port 7070 through Windows Firewall, for your home network and Tailscale only
    - stops the PC from going to sleep while plugged in (skip with -KeepSleep)
    - optionally installs Tailscale so your iPhone can reach it away from home
  Run it again later to update; your decks, games, records and AI learning are kept.

  Options:
    -Password "..."     set/change the portal password without being asked
    -ApiKey "..."       set/change the Anthropic API key without being asked
    -UpdateForge        download the latest Forge (new sets, card fixes) and rebuild it
    -KeepSleep          don't change the sleep setting
    -NoAutoStart        don't create the scheduled task (start it yourself with start-portal.ps1)
    -Port 7070          port to listen on
#>
param(
  [string]$Password,
  [string]$ApiKey,
  [switch]$UpdateForge,
  [switch]$KeepSleep,
  [switch]$NoAutoStart,
  [int]$Port = 7070
)
$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'   # Invoke-WebRequest is many times faster without the progress bar

function Say($msg) { Write-Host ""; Write-Host "==> $msg" -ForegroundColor Yellow }
function Fail($msg) { Write-Host ""; Write-Host "Error: $msg" -ForegroundColor Red; exit 1 }
function Download($url, $file) {
  Write-Host "    downloading $url"
  Invoke-WebRequest -Uri $url -OutFile $file -UseBasicParsing
}
function Run($exe, $argList) {   # run a program and stop if it fails
  & $exe @argList
  if ($LASTEXITCODE -ne 0) { Fail "$exe $($argList -join ' ') failed (exit code $LASTEXITCODE)" }
}

# Needs administrator rights (scheduled task, firewall). If this window doesn't have them, ask Windows for them
# (a "Do you want to allow…" prompt) and continue in a new administrator window.
if (-not ((whoami /groups) -match 'S-1-16-12288')) {
  Write-Host "This needs administrator rights - Windows will ask you to allow it. The install continues in a new window." -ForegroundColor Yellow
  $argStr = "-NoProfile -NoExit -ExecutionPolicy Bypass -File `"$PSCommandPath`""
  foreach ($kv in $PSBoundParameters.GetEnumerator()) {
    if ($kv.Value -is [switch]) { if ($kv.Value) { $argStr += " -$($kv.Key)" } }
    else { $argStr += " -$($kv.Key) `"$($kv.Value)`"" }
  }
  try { Start-Process powershell.exe -Verb RunAs -ArgumentList $argStr }
  catch { Fail "administrator rights weren't granted. Open PowerShell with right-click > Run as administrator and try again." }
  exit
}

$Src      = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$Base     = 'C:\MTGPortal'
$App      = "$Base\mtg-portal"
$Forge    = "$Base\forge"
$Tools    = "$Base\tools"
$M2       = "$Base\m2"
$Settings = "$Base\settings.txt"
$MavenVer = '3.9.9'
New-Item -ItemType Directory -Force -Path $Base, $Tools, "$Base\logs", "$Base\downloads" | Out-Null

# ------------------------------------------------------------------ 1. Java 21, Maven, Forge source
$Java = "$Tools\jdk\bin\java.exe"
if (-not (Test-Path $Java)) {
  Say "Downloading Java 21 (Eclipse Temurin)"
  $zip = "$Base\downloads\jdk21.zip"
  Download 'https://api.adoptium.net/v3/binary/latest/21/ga/windows/x64/jdk/hotspot/normal/eclipse?project=jdk' $zip
  $tmp = "$Tools\jdk-unpack"; Remove-Item -Recurse -Force $tmp -ErrorAction SilentlyContinue; New-Item -ItemType Directory $tmp | Out-Null
  Run tar.exe @('-xf', $zip, '-C', $tmp)
  $inner = Get-ChildItem $tmp -Directory | Select-Object -First 1
  Move-Item $inner.FullName "$Tools\jdk"; Remove-Item -Recurse -Force $tmp; Remove-Item $zip
}
$Mvn = "$Tools\maven\bin\mvn.cmd"
if (-not (Test-Path $Mvn)) {
  Say "Downloading Maven $MavenVer"
  $zip = "$Base\downloads\maven.zip"
  Download "https://repo.maven.apache.org/maven2/org/apache/maven/apache-maven/$MavenVer/apache-maven-$MavenVer-bin.zip" $zip
  Run tar.exe @('-xf', $zip, '-C', $Tools)
  Move-Item "$Tools\apache-maven-$MavenVer" "$Tools\maven"; Remove-Item $zip
}
$env:JAVA_HOME = "$Tools\jdk"
$env:Path = "$Tools\jdk\bin;$Tools\maven\bin;$env:Path"
$env:MAVEN_OPTS = "-Dmaven.repo.local=$M2"   # keep downloaded libraries in C:\MTGPortal\m2

$forgeBuilt = (Test-Path "$M2\forge\forge-gui") -and (Get-ChildItem "$M2\forge\forge-gui" -Directory -ErrorAction SilentlyContinue | Where-Object { $_.Name -notmatch '\$' })
if ($UpdateForge -or -not (Test-Path "$Forge\forge-gui\res")) {
  Say "Downloading the Forge source code (about 400 MB)"
  $zip = "$Base\downloads\forge.zip"
  Download 'https://codeload.github.com/Card-Forge/forge/zip/refs/heads/master' $zip
  Write-Host "    unpacking (a few minutes: it holds ~34,000 card scripts)"
  Remove-Item -Recurse -Force "$Base\forge-master" -ErrorAction SilentlyContinue
  Run tar.exe @('-xf', $zip, '-C', $Base)
  if (Test-Path $Forge) { Remove-Item -Recurse -Force $Forge }
  Move-Item "$Base\forge-master" $Forge; Remove-Item $zip
  $forgeBuilt = $false
}

# ------------------------------------------------------------------ 2. copy the portal code (data folder is kept)
if ((Resolve-Path $Src).Path -ne $App) {
  Say "Copying the portal to $App"
  # /MIR mirrors the code; /XD keeps data\ and build output; robocopy exit codes below 8 mean success
  robocopy $Src $App /MIR /XD data target .git /NFL /NDL /NJH /NJS /NP | Out-Null
  if ($LASTEXITCODE -ge 8) { Fail "copying files failed (robocopy exit code $LASTEXITCODE)" }
  $global:LASTEXITCODE = 0
}
New-Item -ItemType Directory -Force -Path "$App\data" | Out-Null
# files from a downloaded archive carry Windows' "came from the internet" mark; clear it so the task can run them
Get-ChildItem -Recurse -File "$App\deploy", "$App\web" | Unblock-File

# ------------------------------------------------------------------ 3. build
# A running portal keeps its jar files locked on Windows, so stop it first.
function Stop-Portal {
  Stop-ScheduledTask -TaskName 'MTG Portal' -ErrorAction SilentlyContinue
  Get-CimInstance Win32_Process -Filter "Name='java.exe'" |
    Where-Object { $_.CommandLine -match 'portal\.PortalServer' } |
    ForEach-Object { Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue }
  Get-CimInstance Win32_Process -Filter "Name='powershell.exe'" |
    Where-Object { $_.CommandLine -match 'start-portal\.ps1' -and $_.ProcessId -ne $PID } |
    ForEach-Object { Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue }
}
Stop-Portal
if (-not $forgeBuilt) {
  Say "Building the Forge engine (the slow part: 10-20 minutes the first time)"
  Push-Location $Forge
  try { Run $Mvn @('-q', '-B', '-DskipTests', '-Dcheckstyle.skip', '-pl', 'forge-core,forge-game,forge-ai,forge-gui', '-am', 'install') }
  finally { Pop-Location }
} else { Write-Host "Forge engine already built (use -UpdateForge to get the latest cards)." }

# Forge's poms use a CI-friendly ${revision} version that can't be resolved from outside its own build:
# write the concrete version into the installed copies so the portal can depend on them.
$ver = (Get-ChildItem "$M2\forge\forge-gui" -Directory | Where-Object { $_.Name -notmatch '\$' } | Sort-Object Name | Select-Object -Last 1).Name
if (-not $ver) { Fail "the Forge build didn't produce forge-gui" }
Get-ChildItem "$M2\forge\*\$ver\*.pom" | ForEach-Object {
  $text = Get-Content -Raw -Encoding UTF8 $_.FullName
  if ($text -match '\$\{revision\}') { Set-Content -Path $_.FullName -Value ($text -replace '\$\{revision\}', $ver) -NoNewline -Encoding UTF8 }
}
Remove-Item -Recurse -Force "$M2\forge\forge\`${revision}" -ErrorAction SilentlyContinue
$pom = "$App\server\pom.xml"
Set-Content -Path $pom -Value ((Get-Content -Raw $pom) -replace '<forge.version>.*</forge.version>', "<forge.version>$ver</forge.version>") -NoNewline -Encoding ASCII

Say "Building the portal server"
Push-Location "$App\server"
try { Run $Mvn @('-q', '-B', '-DskipTests', 'package') }
finally { Pop-Location }

# ------------------------------------------------------------------ 4. settings (C:\MTGPortal\settings.txt, admins only)
$cfg = [ordered]@{}
if (Test-Path $Settings) {
  foreach ($line in Get-Content $Settings) {
    $i = $line.IndexOf('=')
    if ($i -gt 0 -and -not $line.StartsWith('#')) { $cfg[$line.Substring(0, $i)] = $line.Substring($i + 1) }
  }
}
function ReadSecret($prompt) {
  $sec = Read-Host -AsSecureString $prompt
  try { return (New-Object System.Management.Automation.PSCredential 'x', $sec).GetNetworkCredential().Password }
  catch { return (Read-Host "$prompt (shown as you type)") }
}
if ($Password) { $cfg['PORTAL_PASSWORD'] = $Password }
while (-not $cfg['PORTAL_PASSWORD']) {
  $p1 = ReadSecret "Choose a password for the portal"
  $p2 = ReadSecret "Type it again"
  if ($p1 -and $p1 -eq $p2) { $cfg['PORTAL_PASSWORD'] = $p1 } else { Write-Host "They didn't match (or were empty). Try again." }
}
if ($ApiKey) { $cfg['ANTHROPIC_API_KEY'] = $ApiKey }
elseif (-not $cfg.Contains('ANTHROPIC_API_KEY')) {
  Write-Host ""
  Write-Host "Optional: the coach and AI learning are free and built in. An Anthropic API key adds the deeper Claude engine (console.anthropic.com > API keys)."
  $k = ReadSecret "Paste it here, or just press Enter to skip"
  $cfg['ANTHROPIC_API_KEY'] = $k
}
$cfg['PORT'] = "$Port"
if (-not $cfg['JAVA_MEM']) { $cfg['JAVA_MEM'] = '3g' }

$lines = @('# MTG Portal settings. Edit, then restart the "MTG Portal" task (or reboot).')
foreach ($k in $cfg.Keys) { $lines += "$k=$($cfg[$k])" }
Set-Content -Path $Settings -Value $lines -Encoding UTF8
# only Administrators and SYSTEM may read it (it holds the password and API key)
icacls $Settings /inheritance:r /grant:r '*S-1-5-32-544:F' '*S-1-5-18:F' | Out-Null

# ------------------------------------------------------------------ 5. start via a scheduled task

$launcher = "$App\deploy\windows\start-portal.ps1"
if (-not $NoAutoStart) {
  Say "Creating the 'MTG Portal' scheduled task (starts with Windows, restarts if it crashes)"
  $action    = New-ScheduledTaskAction -Execute 'powershell.exe' -Argument "-NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -File `"$launcher`""
  $trigger   = New-ScheduledTaskTrigger -AtStartup
  $principal = New-ScheduledTaskPrincipal -UserId 'SYSTEM' -LogonType ServiceAccount -RunLevel Highest
  $settingsT = New-ScheduledTaskSettingsSet -AllowStartIfOnBatteries -DontStopIfGoingOnBatteries -StartWhenAvailable `
                 -ExecutionTimeLimit (New-TimeSpan -Seconds 0) -RestartCount 999 -RestartInterval (New-TimeSpan -Minutes 1)
  Register-ScheduledTask -TaskName 'MTG Portal' -Action $action -Trigger $trigger -Principal $principal -Settings $settingsT `
    -Description 'MTG Portal game server (http://localhost:7070)' -Force | Out-Null
  Start-ScheduledTask -TaskName 'MTG Portal'
}

# ------------------------------------------------------------------ 6. firewall: home network + Tailscale only
Say "Allowing port $Port through Windows Firewall (home network and Tailscale only)"
Get-NetFirewallRule -DisplayName 'MTG Portal*' -ErrorAction SilentlyContinue | Remove-NetFirewallRule
New-NetFirewallRule -DisplayName 'MTG Portal (home network)' -Direction Inbound -Protocol TCP -LocalPort $Port -Action Allow -Profile Private | Out-Null
New-NetFirewallRule -DisplayName 'MTG Portal (Tailscale)' -Direction Inbound -Protocol TCP -LocalPort $Port -Action Allow -RemoteAddress '100.64.0.0/10' | Out-Null
$publicNets = Get-NetConnectionProfile | Where-Object { $_.NetworkCategory -eq 'Public' -and $_.InterfaceAlias -notmatch 'Tailscale' }
foreach ($n in $publicNets) {
  Write-Host "    Note: Windows treats '$($n.Name)' ($($n.InterfaceAlias)) as a PUBLIC network, so phones on it can't connect." -ForegroundColor Cyan
  Write-Host "    If that's your home Wi-Fi/Ethernet: Settings > Network & internet > (your connection) > Network profile type > Private." -ForegroundColor Cyan
}

# ------------------------------------------------------------------ 7. stay awake
if (-not $KeepSleep) {
  Say "Turning off sleep while plugged in (so the portal stays reachable). Use -KeepSleep to skip."
  powercfg /change standby-timeout-ac 0
  powercfg /change hibernate-timeout-ac 0
}

# ------------------------------------------------------------------ 8. Tailscale (play away from home)
$ts = 'C:\Program Files\Tailscale\tailscale.exe'
if (-not (Test-Path $ts)) {
  Write-Host ""
  $ans = Read-Host "Install Tailscale so your iPhone can reach the portal away from home? [Y/n]"
  if ($ans -notmatch '^[nN]') {
    if (Get-Command winget -ErrorAction SilentlyContinue) {
      winget install --id Tailscale.Tailscale -e --accept-source-agreements --accept-package-agreements
    } else {
      Write-Host "    winget isn't available: download Tailscale from https://tailscale.com/download/windows" -ForegroundColor Cyan
    }
  }
}

# ------------------------------------------------------------------ 9. wait for it and print the addresses
if (-not $NoAutoStart) {
  Say "Starting (loading ~34,000 cards takes 20-60 seconds)"
  $up = $false
  for ($i = 0; $i -lt 90 -and -not $up; $i++) {
    Start-Sleep -Seconds 2
    try { Invoke-WebRequest -Uri "http://127.0.0.1:$Port/login.html" -UseBasicParsing -TimeoutSec 3 | Out-Null; $up = $true } catch { }
  }
  if (-not $up) { Fail "the portal didn't start; look at $Base\logs\portal.log and portal-errors.log" }
}

$lan = Get-NetIPAddress -AddressFamily IPv4 |
  Where-Object { $_.IPAddress -notmatch '^(127\.|169\.254\.|100\.)' -and $_.PrefixOrigin -ne 'WellKnown' } |
  Select-Object -ExpandProperty IPAddress
$tsip = $null
if (Test-Path $ts) { try { $tsip = (& $ts ip -4 2>$null | Select-Object -First 1) } catch { } }

Write-Host ""
Write-Host "  MTG Portal is running." -ForegroundColor Green
Write-Host ""
Write-Host "    On this PC:            http://localhost:$Port"
foreach ($ip in $lan) { Write-Host "    iPhone on home Wi-Fi:  http://${ip}:$Port" }
if ($tsip) { Write-Host "    iPhone anywhere:       http://${tsip}:$Port   (Tailscale app on the iPhone, same account)" }
elseif (Test-Path $ts) { Write-Host "    iPhone anywhere:       sign in to Tailscale (system tray icon), then run this script again to see the address" }
Write-Host "    Coach / AI learning:   built in (free)$(if ($cfg['ANTHROPIC_API_KEY']) { '; Claude engine available' } else { '' })"
Write-Host ""
Write-Host "  In Safari on the iPhone: log in, then Share > Add to Home Screen."
Write-Host "  Logs: $Base\logs    Settings: $Settings    Your data: $App\data"
