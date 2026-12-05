# Running MTG Portal on a cloud server

This puts the whole portal on a small rented Linux machine that's always on. Your iPhone (or any browser) opens it at an `https://` address from anywhere. Your home computer isn't involved at all.

You'll need:
- About 20 minutes. Most of it is waiting for the first build.
- The `mtg-portal.tar.gz` file.
- Something to upload the file with and type a few commands. Either works:
  - **Your computer**, even a slow one, using its built-in `ssh` and `scp` commands (Terminal on a Mac, PowerShell on Windows).
  - **Your iPhone alone**, using the free **Termius** app, which handles both the upload (SFTP) and the commands (SSH).

## 1. Rent a server

Any provider works if it gives you **Ubuntu 24.04 or 22.04** with **at least 2 GB of memory (4 GB recommended)**. Two good choices:

### Option A: Hetzner Cloud (about €4–5 a month, easiest)
1. Sign up at [hetzner.com/cloud](https://www.hetzner.com/cloud) and create a project.
2. **Add Server:**
   - **Location:** the closest to you.
   - **Image:** Ubuntu 24.04.
   - **Type:** Shared vCPU **CX22** (2 vCPU, 4 GB) or **CAX11** (ARM, 2 vCPU, 4 GB). Either is plenty.
   - **SSH key:** add one if you have one. Otherwise leave it empty and Hetzner emails you a root password.
   - **Firewall:** none needed, or one that allows TCP 22, 80 and 443.
3. Create it and note its **IPv4 address**.

### Option B: Oracle Cloud "Always Free" (no cost, fiddlier)
1. Sign up at [oracle.com/cloud/free](https://www.oracle.com/cloud/free/). It needs a card for verification, but Always Free resources aren't charged.
2. **Create a compute instance:**
   - **Image:** Canonical Ubuntu 24.04.
   - **Shape:** Ampere **VM.Standard.A1.Flex** with 2 OCPU and 8–12 GB.
     If it says "out of capacity", try another availability domain or try again later.
   - Download the SSH private key it offers.
3. **Open the web ports.** Oracle blocks them by default. Go to the instance → its subnet → **Security List** → **Add Ingress Rules**:
   - Source `0.0.0.0/0`, TCP, destination port **80**.
   - The same again for port **443**.
   - The installer opens the ports inside the server for you.
4. The username is `ubuntu`, not `root`, so put `sudo` in front of commands below.

## 2. Copy the portal to the server

**From a Mac or Windows computer** (in the folder holding the file):
```bash
scp mtg-portal.tar.gz root@YOUR.SERVER.IP:
ssh root@YOUR.SERVER.IP
```
For Oracle, use `ubuntu@` and add `-i path/to/the-key.key` to both commands.

**From an iPhone with Termius:**
1. Add a host with the server IP and user `root` (or `ubuntu`), plus the password or key.
2. Open **SFTP**, go to the home folder, and upload `mtg-portal.tar.gz` from the Files app.
3. Open a terminal to the same host.

## 3. Run the installer

On the server:
```bash
tar xzf mtg-portal.tar.gz
sudo mtg-portal/deploy/install.sh
```

It asks for two things:
- **A password for the portal.** Pick a real one, because the portal is on the internet.
- **An Anthropic API key (optional).** The coach and AI deck learning are free and built in; a key adds the deeper Claude engine.
  - Create one at [console.anthropic.com](https://console.anthropic.com) → API Keys.
  - Press Enter to skip. You can add it later by running the installer again.

Then it builds everything. The first time takes 5–15 minutes, depending on the server.
At the end it prints your address, something like:
```
Open on your iPhone:  https://203-0-113-7.sslip.io
```
That `sslip.io` name is a free service that maps the name to your server's IP, so the HTTPS certificate works without buying a domain.
To use a domain you own, point its A record at the server and run:
```bash
sudo mtg-portal/deploy/install.sh --domain mtg.yourdomain.com
```

## 4. Put it on your iPhone

1. Open the address in **Safari** and log in.
2. Tap **Share**, then **Add to Home Screen**.
3. Open it from the new icon and log in once more, because the Home Screen app keeps its own login. It stays logged in for a year.

## Everyday things

| To… | Run on the server |
|---|---|
| Restart the portal | `sudo systemctl restart mtg-portal` |
| See what it's doing / errors | `sudo journalctl -u mtg-portal -f` |
| Install a new version of the portal | Upload the new `mtg-portal.tar.gz`, then `rm -rf mtg-portal && tar xzf mtg-portal.tar.gz && sudo mtg-portal/deploy/install.sh`. Your decks, games, records and AI learning are kept. |
| Get new card sets / Forge rules fixes | `sudo /opt/mtg/mtg-portal/deploy/install.sh --update-forge` |
| Change the password | `sudo /opt/mtg/mtg-portal/deploy/install.sh --password 'new one'` |
| Add or change the Anthropic key | Edit `/etc/mtg-portal.env` (`sudo nano /etc/mtg-portal.env`), then restart the portal |
| Back up your data | `sudo tar czf ~/mtg-backup.tgz -C /opt/mtg/mtg-portal data`, then download it with scp/Termius |

Where things live:
- Code: `/opt/mtg/mtg-portal`
- Forge: `/opt/mtg/forge`
- Your data (decks, game records, AI learning, card image cache): `/opt/mtg/mtg-portal/data`
- Settings and secrets (readable by root only): `/etc/mtg-portal.env`

## Troubleshooting

- **The `https://` address doesn't load.** Ports 80/443 are probably closed in the provider's firewall: Oracle's Security List, or a Hetzner firewall if you attached one.
  - Open them, then run `sudo systemctl restart caddy`.
  - If Caddy can't get a certificate, `sudo journalctl -u caddy -n 50` shows why.
  - `sslip.io` certificates are occasionally rate-limited; using your own domain avoids that.
- **"The portal didn't start".** Run `sudo journalctl -u mtg-portal -n 50`.
  - On a 1 GB server it may simply be out of memory. Use 2 GB or more.
- **Slow AI on Hard/Expert.** Those levels simulate many lines of play and use all the CPU they get. A 4-core server makes them noticeably quicker.
- **Costs.** The server is a flat monthly price, or free on Oracle.
  - Only if you choose the Claude engine (or click "Deeper review with Claude"): those requests are billed by Anthropic per use. The built-in engine is free.
  - Leave "AI learns from each game" off on the Play tab if you don't want a call after every game.

## How it's set up (for the curious)

- The portal runs as a dedicated `mtg` user, as the systemd service `mtg-portal`. It starts on boot and restarts if it crashes.
- It only listens on `127.0.0.1:7070`. **Caddy** sits in front on ports 80/443, gets and renews the HTTPS certificate automatically, and compresses traffic.
- On machines with under 3.5 GB of memory the installer adds a 2 GB swap file, because building Forge needs it.
- To skip HTTPS and reach it only over a VPN such as Tailscale, run `install.sh --no-https`. It then serves plain `http://IP:7070`.
