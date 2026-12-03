#!/usr/bin/env bash
# Starts the MTG Portal server. FORGE_GUI_DIR must point at forge/forge-gui (card scripts, AI profiles, formats).
set -e
cd "$(dirname "$0")"
export FORGE_GUI_DIR="${FORGE_GUI_DIR:-$(pwd)/../forge/forge-gui}"
export PORTAL_WEB_DIR="${PORTAL_WEB_DIR:-$(pwd)/web}"
export PORTAL_DATA_DIR="${PORTAL_DATA_DIR:-$(pwd)/data}"
# Java heap: JAVA_MEM if set (e.g. 3g), otherwise 60% of the machine's memory, capped at 4 GB.
if [ -z "${JAVA_MEM:-}" ]; then
  total_mb=$(awk '/MemTotal/ {print int($2/1024)}' /proc/meminfo 2>/dev/null || echo 0)
  if [ "$total_mb" -gt 0 ]; then mem=$(( total_mb * 60 / 100 )); [ "$mem" -gt 4096 ] && mem=4096; JAVA_MEM="${mem}m"; else JAVA_MEM=4g; fi
fi
exec java -Xmx"$JAVA_MEM" -cp "server/target/classes:server/target/lib/*" portal.PortalServer
