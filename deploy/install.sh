#!/usr/bin/env bash
# Installs (or updates) MTG Portal on a cloud server running Ubuntu 22.04 or 24.04 (Intel/AMD or ARM).
#
#   tar xzf mtg-portal.tar.gz && sudo mtg-portal/deploy/install.sh
#
# What it does: adds swap on small machines, installs Java 21 + Maven + git, builds Forge and the portal
# as a dedicated "mtg" user under /opt/mtg, asks for a password (and optionally an Anthropic API key for the
# coach), runs the portal as a systemd service that starts on boot, and puts Caddy in front of it for HTTPS.
# Running it again later updates the code and keeps your decks, games and settings.
#
# Options:
#   --domain NAME      use your own domain (its DNS A record must point at this server). Default: <ip>.sslip.io
#   --password PW      portal password (otherwise you are asked; a random one is generated if there is no terminal)
#   --no-https         skip Caddy and serve plain http on port 7070 (only behind a VPN such as Tailscale)
#   --update-forge     also pull the latest Forge (new sets, card fixes) and rebuild it
#   --no-service       build and configure only; don't install/start systemd services (used for testing)
set -euo pipefail

DOMAIN=""; PASSWORD="${PORTAL_PASSWORD:-}"; HTTPS=1; SERVICE=1; UPDATE_FORGE=0
while [ $# -gt 0 ]; do
  case "$1" in
    --domain) DOMAIN="$2"; shift 2 ;;
    --password) PASSWORD="$2"; shift 2 ;;
    --no-https) HTTPS=0; shift ;;
    --update-forge) UPDATE_FORGE=1; shift ;;
    --no-service) SERVICE=0; shift ;;
    -h|--help) sed -n '2,20p' "$0"; exit 0 ;;
    *) echo "Unknown option: $1 (see --help)"; exit 1 ;;
  esac
done

say() { printf '\n\033[1;33m==> %s\033[0m\n' "$*"; }
die() { printf '\n\033[1;31mError: %s\033[0m\n' "$*" >&2; exit 1; }

[ "$(id -u)" = 0 ] || die "run this as root: sudo $0 $*"
. /etc/os-release
[ "${ID:-}" = ubuntu ] || echo "Warning: this script is tested on Ubuntu 22.04/24.04; you are on ${PRETTY_NAME:-unknown}."

SRC=$(cd "$(dirname "$0")/.." && pwd)
BASE=/opt/mtg
APP=$BASE/mtg-portal
FORGE=$BASE/forge
ENVF=/etc/mtg-portal.env
MAVEN_VERSION=3.9.9
export DEBIAN_FRONTEND=noninteractive

# ---------------------------------------------------------------- 1. swap (building Forge needs ~2.5 GB)
mem_mb=$(awk '/MemTotal/ {print int($2/1024)}' /proc/meminfo)
if [ "$mem_mb" -lt 3500 ] && ! swapon --show 2>/dev/null | grep -q .; then
  say "Only ${mem_mb} MB of memory: adding a 2 GB swap file"
  if [ ! -f /swapfile ]; then fallocate -l 2G /swapfile && chmod 600 /swapfile && mkswap /swapfile >/dev/null; fi
  if swapon /swapfile 2>/dev/null; then
    grep -q '^/swapfile' /etc/fstab || echo '/swapfile none swap sw 0 0' >> /etc/fstab
  else echo "  (could not enable swap here; continuing)"; fi
fi

# ---------------------------------------------------------------- 2. packages
say "Installing Java 21, git and tools"
if [ "${MTG_SKIP_APT:-0}" != 1 ]; then   # MTG_SKIP_APT=1: packages already installed (testing)
  apt-get update -qq
  apt-get install -y -qq openjdk-21-jdk-headless git curl ca-certificates tar gnupg >/dev/null
fi

if ! mvn -v 2>/dev/null | grep -q "Apache Maven 3\.\(9\|[1-9][0-9]\)"; then
  say "Installing Maven $MAVEN_VERSION"
  curl -fsSL "https://repo.maven.apache.org/maven2/org/apache/maven/apache-maven/$MAVEN_VERSION/apache-maven-$MAVEN_VERSION-bin.tar.gz" | tar xz -C /opt
  ln -sf "/opt/apache-maven-$MAVEN_VERSION/bin/mvn" /usr/local/bin/mvn
fi

# ---------------------------------------------------------------- 3. user and files
id mtg >/dev/null 2>&1 || useradd --system --home-dir "$BASE" --create-home --shell /usr/sbin/nologin mtg
mkdir -p "$BASE"
if [ "$SRC" != "$APP" ]; then
  say "Copying the portal to $APP (your data folder is kept)"
  mkdir -p "$APP"
  # replace code, keep data/ and the previous build output
  find "$APP" -mindepth 1 -maxdepth 1 ! -name data ! -name server -exec rm -rf {} +
  [ -d "$APP/server" ] && find "$APP/server" -mindepth 1 -maxdepth 1 ! -name target -exec rm -rf {} +
  tar -C "$SRC" --exclude=./data --exclude=./server/target -cf - . | tar -C "$APP" -xf -
fi
mkdir -p "$APP/data"
chown -R mtg:mtg "$BASE"

# ---------------------------------------------------------------- 4. build
say "Building Forge and the portal (first time: 5-15 minutes, mostly downloading and compiling Forge)"
as_mtg() { runuser -u mtg -- env HOME="$BASE" PATH="/usr/local/bin:$PATH" \
  ${HTTPS_PROXY:+HTTPS_PROXY="$HTTPS_PROXY"} ${MAVEN_OPTS:+MAVEN_OPTS="$MAVEN_OPTS"} ${JAVA_TOOL_OPTIONS:+JAVA_TOOL_OPTIONS="$JAVA_TOOL_OPTIONS"} "$@"; }
as_mtg env FORGE_DIR="$FORGE" FORGE_UPDATE="$UPDATE_FORGE" "$APP/setup.sh"

# ---------------------------------------------------------------- 5. settings (/etc/mtg-portal.env, readable by root only)
getval() { [ -f "$ENVF" ] && sed -n "s/^$1=\"\(.*\)\"$/\1/p" "$ENVF" | sed 's/\\"/"/g; s/\\\\/\\/g' || true; }
quote() { printf '"%s"' "$(printf '%s' "$1" | sed 's/\\/\\\\/g; s/"/\\"/g')"; }

[ -z "$PASSWORD" ] && PASSWORD=$(getval PORTAL_PASSWORD)
if [ -z "$PASSWORD" ]; then
  if [ -t 0 ]; then
    while :; do
      read -rsp "Choose a password for the portal: " p1; echo
      read -rsp "Type it again: " p2; echo
      [ -n "$p1" ] && [ "$p1" = "$p2" ] && { PASSWORD=$p1; break; }
      echo "They didn't match (or were empty). Try again."
    done
  else
    PASSWORD=$(tr -dc 'a-zA-Z0-9' < /dev/urandom | head -c 16); GENERATED=1
  fi
fi

APIKEY="${ANTHROPIC_API_KEY:-$(getval ANTHROPIC_API_KEY)}"
if [ -z "$APIKEY" ] && [ -t 0 ]; then
  echo
  echo "Optional: the coach and AI learning are free and built in. An Anthropic API key adds the deeper Claude engine (console.anthropic.com > API keys)."
  read -rsp "Paste it here, or just press Enter to skip: " APIKEY; echo
fi

if [ "$HTTPS" = 1 ]; then
  if [ -z "$DOMAIN" ]; then
    DOMAIN=$(getval PORTAL_DOMAIN)
    if [ -z "$DOMAIN" ]; then
      ip=$(curl -4 -fsS --max-time 10 https://api.ipify.org || curl -4 -fsS --max-time 10 https://ifconfig.me || true)
      [ -n "$ip" ] || die "could not work out this server's public IP; rerun with --domain your.domain"
      DOMAIN="$(echo "$ip" | tr . -).sslip.io"
    fi
  fi
  URL="https://$DOMAIN"; BIND=127.0.0.1
else
  ip=$(curl -4 -fsS --max-time 10 https://api.ipify.org || hostname -I | awk '{print $1}')
  URL="http://$ip:7070"; BIND=0.0.0.0
fi

umask 077
{
  echo "PORTAL_PASSWORD=$(quote "$PASSWORD")"
  if [ -n "$APIKEY" ]; then echo "ANTHROPIC_API_KEY=$(quote "$APIKEY")"; fi
  echo "PORTAL_HOST=$BIND"
  echo "PORT=7070"
  echo "PORTAL_DOMAIN=$(quote "${DOMAIN:-}")"
  echo "PORTAL_PUBLIC_URL=$(quote "$URL")"
  echo "FORGE_GUI_DIR=$FORGE/forge-gui"
  echo "# extra settings you add below this line are kept, e.g. JAVA_MEM=\"3g\""
  if [ -f "$ENVF" ]; then sed -n '/^# extra settings/,$p' "$ENVF" | tail -n +2; fi
} > "$ENVF.new"
mv "$ENVF.new" "$ENVF"; chmod 600 "$ENVF"; umask 022

if [ "$SERVICE" = 0 ]; then
  say "Built and configured. --no-service given, so nothing was started."
  echo "Start by hand: set -a; . $ENVF; set +a; runuser -u mtg -- $APP/run.sh"
  exit 0
fi

# ---------------------------------------------------------------- 6. systemd service
say "Installing the mtg-portal service (starts on boot, restarts if it crashes)"
cat > /etc/systemd/system/mtg-portal.service <<EOF
[Unit]
Description=MTG Portal (Forge rules engine + web UI)
After=network-online.target
Wants=network-online.target

[Service]
User=mtg
Group=mtg
WorkingDirectory=$APP
EnvironmentFile=$ENVF
ExecStart=$APP/run.sh
Restart=on-failure
RestartSec=5
NoNewPrivileges=true
PrivateTmp=true
ProtectSystem=full
ProtectHome=true
ReadWritePaths=$BASE

[Install]
WantedBy=multi-user.target
EOF
systemctl daemon-reload
systemctl enable mtg-portal >/dev/null 2>&1
systemctl restart mtg-portal

# ---------------------------------------------------------------- 7. HTTPS with Caddy
open_port() {  # cloud images sometimes ship with a host firewall that only allows ssh
  if command -v ufw >/dev/null && ufw status | grep -q "Status: active"; then ufw allow "$1/tcp" >/dev/null; fi
  if command -v iptables >/dev/null && iptables -S INPUT 2>/dev/null | grep -q -- "-j REJECT"; then
    iptables -C INPUT -p tcp --dport "$1" -j ACCEPT 2>/dev/null || iptables -I INPUT 1 -p tcp --dport "$1" -m state --state NEW -j ACCEPT
    command -v netfilter-persistent >/dev/null && netfilter-persistent save >/dev/null 2>&1 || true
  fi
}

if [ "$HTTPS" = 1 ]; then
  say "Setting up HTTPS for $DOMAIN with Caddy"
  if ! command -v caddy >/dev/null; then
    # Caddy's official package repository; if that can't be reached, Ubuntu's own (older) caddy package.
    if curl -fsSL https://dl.cloudsmith.io/public/caddy/stable/gpg.key | gpg --dearmor --yes -o /usr/share/keyrings/caddy-stable-archive-keyring.gpg \
       && curl -fsSL https://dl.cloudsmith.io/public/caddy/stable/debian.deb.txt -o /etc/apt/sources.list.d/caddy-stable.list; then
      apt-get update -qq
    else
      rm -f /usr/share/keyrings/caddy-stable-archive-keyring.gpg /etc/apt/sources.list.d/caddy-stable.list
    fi
    apt-get install -y -qq caddy >/dev/null || die "could not install Caddy (try --no-https and Tailscale instead)"
  fi
  cat > /etc/caddy/Caddyfile <<EOF
# MTG Portal. Caddy gets and renews the HTTPS certificate automatically.
$DOMAIN {
	encode zstd gzip
	reverse_proxy 127.0.0.1:7070
}
EOF
  open_port 80; open_port 443
  systemctl enable caddy >/dev/null 2>&1; systemctl restart caddy
else
  open_port 7070
fi

# ---------------------------------------------------------------- 8. wait until it's up
say "Starting (loading ~34,000 cards takes 20-60 seconds)"
for _ in $(seq 1 90); do
  curl -fs -o /dev/null http://127.0.0.1:7070/login.html && break
  sleep 2
done
curl -fs -o /dev/null http://127.0.0.1:7070/login.html || die "the portal didn't start; see: journalctl -u mtg-portal -n 50"

if [ "$HTTPS" = 1 ]; then
  for _ in $(seq 1 30); do curl -fs -o /dev/null "$URL/login.html" && break; sleep 2; done
  curl -fs -o /dev/null "$URL/login.html" || echo "HTTPS isn't answering yet. Usually that means ports 80/443 are closed in your cloud provider's firewall (see DEPLOY.md). Check: journalctl -u caddy -n 30"
fi

cat <<EOF

  MTG Portal is running.

    Open on your iPhone:  $URL
    Password:             $( [ "${GENERATED:-0}" = 1 ] && echo "$PASSWORD   (generated, change it with: sudo $APP/deploy/install.sh --password NEW)" || echo "the one you chose" )
    Coach / AI learning:  $( [ -n "$APIKEY" ] && echo on || echo "off (rerun this script to add an Anthropic API key)" )

  Then in Safari: Share > Add to Home Screen.

  Useful commands:  sudo systemctl restart mtg-portal   |   sudo journalctl -u mtg-portal -f
  Your data lives in $APP/data (decks, games, learning).
EOF
