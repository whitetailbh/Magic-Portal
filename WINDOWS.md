# Running MTG Portal on a Windows PC at home

This turns a Windows 10/11 PC into an always-on MTG Portal server. A small mini PC works well: for example an Intel N95/N100 with 8–16 GB of memory.
You play from your iPhone, at home over Wi-Fi or anywhere through Tailscale. Nothing to rent, nothing to pay.

**What the PC needs:**
- Windows 10 or 11, 64-bit.
- At least 4 GB of memory (8 GB or more is comfortable).
- About 4 GB of free disk space.
- An administrator account.

The portal uses about 0.6–1 GB of memory while you play. The AI thinks on one core at a time, so Hard and Expert take a few seconds per decision on a low-power chip.

## 1. Unpack

1. Copy `mtg-portal.tar.gz` to the PC, for example into **Downloads**.
2. Right-click it, choose **Extract All…**, and extract it into **Downloads**. Windows 11 can open `.tar.gz` files.
   - On older Windows, open PowerShell in Downloads and run `tar -xzf mtg-portal.tar.gz` instead.
3. You should now have a folder `Downloads\mtg-portal` with `deploy`, `server`, `web` and other folders inside.
   If Windows extracted it one level deeper (`mtg-portal\mtg-portal`), use the inner folder in the next step.

## 2. Run the installer

1. Click Start, type **PowerShell**, right-click **Windows PowerShell** and choose **Run as administrator**. The tab should say "Administrator: Windows PowerShell". If you forget, the installer asks Windows for permission itself.
2. Paste this as **one line**, adjusting the path if you extracted somewhere else:
   ```powershell
   cd $HOME\Downloads\mtg-portal; powershell -ExecutionPolicy Bypass -File .\deploy\windows\install.ps1
   ```
3. The installer:
   - Downloads its own copy of Java 21 and Maven, plus the Forge source code. All of it goes in `C:\MTGPortal`; nothing else is installed system-wide.
   - Builds Forge and the portal. On a mini PC this takes about **15–30 minutes** the first time. Updates later take under a minute.
   - Asks you to **choose a password** for the portal.
   - Asks for an **Anthropic API key** (optional). The coach and AI deck learning are free and built in without it;
     a key adds the deeper Claude engine. Press Enter to skip, or create one at [console.anthropic.com](https://console.anthropic.com).
   - Creates a scheduled task, **MTG Portal**, that starts the portal whenever Windows starts. Nobody needs to be logged in.
   - Opens port 7070 in Windows Firewall, for your **home network and Tailscale only**.
   - Turns off **sleep while plugged in**, so the portal stays reachable. Add `-KeepSleep` to the command to skip this.
   - Offers to install **Tailscale**, so you can play away from home.

At the end it prints your addresses, for example:
```
iPhone on home Wi-Fi:  http://192.168.1.50:7070
iPhone anywhere:       http://100.101.102.103:7070
```

## 3. Connect your iPhone

**At home (same Wi-Fi):**
1. Open the "home Wi-Fi" address in Safari and log in.
2. Tap **Share**, then **Add to Home Screen**.

**Away from home (recommended: Tailscale, free):**
1. On the PC, click the Tailscale icon in the system tray and sign in (Google, Microsoft or Apple account).
2. On the iPhone, install **Tailscale** from the App Store and sign in with the **same account**.
3. Use the `http://100.x.y.z:7070` address. Running the installer again prints it once Tailscale is signed in.
   It works at home and away. Traffic between your devices is encrypted by Tailscale.
4. Add it to your Home Screen as above. Logging in once inside the Home Screen app keeps you logged in for a year.

Don't forward port 7070 on your router. Tailscale is safer and needs no router changes.

## Everyday things

| To… | Do this (administrator PowerShell) |
|---|---|
| Update to a new version of the portal | Unpack the new `mtg-portal.tar.gz` and run its `deploy\windows\install.ps1` as in step 2. Your decks, games, records and AI learning are kept. |
| Get new card sets / Forge rules fixes | `powershell -ExecutionPolicy Bypass -File C:\MTGPortal\mtg-portal\deploy\windows\install.ps1 -UpdateForge` |
| Change the password | Run the installer with `-Password "new password"` |
| Add or change the Anthropic key | Run the installer with `-ApiKey "sk-ant-..."` |
| Restart the portal | `Stop-ScheduledTask "MTG Portal"; Start-ScheduledTask "MTG Portal"`, or just reboot. If it doesn't come back, run the installer again. |
| See what it's doing / errors | Open `C:\MTGPortal\logs\portal.log` and `portal-errors.log` |
| Back up your data | Copy the folder `C:\MTGPortal\mtg-portal\data` somewhere safe |
| Remove it | `powershell -ExecutionPolicy Bypass -File C:\MTGPortal\mtg-portal\deploy\windows\uninstall.ps1`. Add `-DeleteEverything` to also delete `C:\MTGPortal` and your data. |

Where things live:
- Code: `C:\MTGPortal\mtg-portal`
- Your data: `C:\MTGPortal\mtg-portal\data`
- Forge: `C:\MTGPortal\forge`
- Java and Maven: `C:\MTGPortal\tools`
- Settings, including the password and API key (readable by administrators only): `C:\MTGPortal\settings.txt`
  - You can also set `JAVA_MEM=4g` there to give it more memory (default 3g), then restart the portal.

## Troubleshooting

- **The iPhone can't connect at home.**
  - Windows may be treating your home network as *Public*. Go to Settings → Network & internet → your Wi-Fi or Ethernet → **Network profile type: Private**. The installer warns about this.
  - Also check the PC is awake and that `http://localhost:7070` works on the PC itself.
- **Windows blocks the script** (for example "Smart App Control blocked…" or "running scripts is disabled").
  - Make sure you used the full `powershell -ExecutionPolicy Bypass -File …` command from an administrator window.
  - Your PC reports that an App Control policy is enforced. If Smart App Control blocks the installer, check Windows Security → App & browser control → Smart App Control.
  - Be aware that turning Smart App Control **off can't be undone** without reinstalling Windows. Ask me first and we'll look for another way.
- **"the portal didn't start".** Look at `C:\MTGPortal\logs\portal-errors.log`.
- **It's slow on Hard/Expert.** Those levels simulate many lines of play. Medium is quick even on a mini PC.
