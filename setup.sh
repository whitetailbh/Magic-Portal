#!/usr/bin/env bash
# One-time setup: fetches and builds the Forge engine next to this folder, then builds the portal server.
# Needs: git, Java 21+ (JDK), Maven 3.9+.
set -euo pipefail
cd "$(dirname "$0")"
FORGE_DIR="${FORGE_DIR:-$(pwd)/../forge}"

if [ ! -d "$FORGE_DIR" ]; then
  echo "Cloning Forge into $FORGE_DIR (about 850 MB)..."
  git clone --depth 1 https://github.com/Card-Forge/forge.git "$FORGE_DIR"
fi

# FORGE_UPDATE=1 pulls the latest Forge (new sets and card fixes) before building.
if [ "${FORGE_UPDATE:-0}" = 1 ]; then
  echo "Updating Forge..."
  (cd "$FORGE_DIR" && git pull --ff-only)
  FORGE_REBUILD=1
fi

# The engine build takes several minutes, so skip it when it's already installed (FORGE_REBUILD=1 forces it).
if [ "${FORGE_REBUILD:-0}" = 1 ] || ! ls "$HOME/.m2/repository/forge/forge-gui" 2>/dev/null | grep -qv maven-metadata; then
  echo "Building the Forge engine modules (takes a few minutes)..."
  (cd "$FORGE_DIR" && mvn -q -B -DskipTests -Dcheckstyle.skip -pl forge-core,forge-game,forge-ai,forge-gui -am install)
else
  echo "Forge engine already built (set FORGE_REBUILD=1 to rebuild)."
fi

# Forge's poms use a CI-friendly ${revision} version that Maven can't resolve from outside its own build;
# rewrite the installed copies with the concrete version so the portal can depend on them.
VERSION=$(ls "$HOME/.m2/repository/forge/forge-gui" | grep -v maven-metadata | grep -v '\$' | sort -V | tail -1)
for f in "$HOME"/.m2/repository/forge/*/"$VERSION"/*.pom; do
  sed -i.bak "s/\${revision}/$VERSION/g" "$f" && rm -f "$f.bak"
done
rm -rf "$HOME/.m2/repository/forge/forge/\${revision}"
sed -i.bak "s|<forge.version>.*</forge.version>|<forge.version>$VERSION</forge.version>|" server/pom.xml && rm -f server/pom.xml.bak

echo "Building the portal server..."
(cd server && mvn -q -B -DskipTests package)
echo "Done. Start it with ./run.sh and open http://localhost:7070"
