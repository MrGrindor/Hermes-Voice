#!/usr/bin/env bash
# Install the songid helper + Hermes plugin (host side of "what song is this?").
# Idempotent. Never touches <hermes-install>, /opt/data/config.yaml, or any service.
set -euo pipefail

HERE=$(cd "$(dirname "$0")" && pwd)
DEST=${SONGID_HOME:-/opt/data/tools/songid}
PLUGINS=${HERMES_PLUGINS_DIR:-/opt/data/plugins}

# Helper CLI + its own venv (host Python deps: shazamio==0.9.0 + transitive deps,
# hash-pinned in requirements.txt; install verifies every artifact's sha256).
mkdir -p "$DEST"
if [ ! -d "$DEST/venv" ]; then
  python3 -m venv "$DEST/venv"
fi
cp "$HERE/requirements.txt" "$DEST/requirements.txt"
"$DEST/venv/bin/pip" install --quiet --require-hashes -r "$DEST/requirements.txt"

cp "$HERE/songid.py" "$DEST/songid.py"
chmod 0755 "$DEST/songid.py"
cp "$HERE/install.sh" "$DEST/install.sh"
chmod 0755 "$DEST/install.sh"

# Hermes plugin (user plugin dir; mounted under /api/plugins/songid/ once enabled).
rm -rf "$PLUGINS/songid"
mkdir -p "$PLUGINS/songid"
cp -a "$HERE/plugin/." "$PLUGINS/songid/"

echo "songid installed: helper in $DEST, plugin in $PLUGINS/songid"
echo "Not applied (needs your OK): add \"- songid\" to plugins.enabled in /opt/data/config.yaml (default profile); the listener then hot-mounts /api/plugins/songid/ on the first request."
