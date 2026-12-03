#!/usr/bin/env bash
# Starts the MTG Portal server. FORGE_GUI_DIR must point at forge/forge-gui (card scripts, AI profiles, formats).
set -e
cd "$(dirname "$0")"
export FORGE_GUI_DIR="${FORGE_GUI_DIR:-$(pwd)/../forge/forge-gui}"
export PORTAL_WEB_DIR="${PORTAL_WEB_DIR:-$(pwd)/web}"
export PORTAL_DATA_DIR="${PORTAL_DATA_DIR:-$(pwd)/data}"
exec java -Xmx4g -cp "server/target/classes:server/target/lib/*" portal.PortalServer
