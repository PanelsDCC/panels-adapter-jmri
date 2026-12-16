#!/usr/bin/env bash
# Build panelsdcc-connect .deb on the dev machine and install on panels-dev (production unit).
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
CONNECT_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
REPO_ROOT="$(cd "$CONNECT_ROOT/.." && pwd)"
PI_KEY="${PI_SSH_KEY:-$HOME/.ssh/id_ed25519_panels_dev}"
PI_HOST="${PI_USER_HOST:-davetaz@panels-dev}"

ssh_pi() {
  ssh -i "$PI_KEY" -o BatchMode=yes "$PI_HOST" "$@"
}

rsync_pi() {
  rsync -avz -e "ssh -i $PI_KEY -o BatchMode=yes" "$@"
}

if [[ "${SKIP_BUILD:-0}" != "1" ]]; then
  echo "Building .deb (skip tests) …"
  (
    cd "$CONNECT_ROOT"
    export JMRI_HOME="${JMRI_HOME:-$REPO_ROOT/JMRI}"
    if [[ ! -f "$JMRI_HOME/jmri.jar" ]]; then
      echo "Missing $JMRI_HOME/jmri.jar — set JMRI_HOME" >&2
      exit 1
    fi
    mvn -q package -DskipTests
    chmod +x debian/rules scripts/* 2>/dev/null || true
    dpkg-buildpackage -us -uc -b
  )
fi

DEB="$(ls -t "$REPO_ROOT"/panelsdcc-connect_*_all.deb 2>/dev/null | head -1)"
if [[ -z "$DEB" || ! -f "$DEB" ]]; then
  echo "No panelsdcc-connect_*_all.deb under $REPO_ROOT" >&2
  exit 1
fi
echo "Installing $DEB on $PI_HOST …"

REMOTE_DEB="/tmp/$(basename "$DEB")"
rsync_pi "$DEB" "$PI_HOST:$REMOTE_DEB"

ssh_pi "bash -s" <<REMOTE
set -euo pipefail
sudo systemctl stop panelsdcc-connect-dev.service 2>/dev/null || true
sudo systemctl disable panelsdcc-connect-dev.service 2>/dev/null || true
DEV_UNIT=/etc/systemd/system/panelsdcc-connect-dev.service
if [[ -f "\$DEV_UNIT" && ! -L "\$DEV_UNIT" ]]; then
  sudo rm -f "\$DEV_UNIT"
fi
sudo systemctl mask panelsdcc-connect-dev.service 2>/dev/null || true
sudo systemctl daemon-reload
sudo dpkg -i "$REMOTE_DEB" || sudo apt-get install -f -y
rm -f "$REMOTE_DEB"
sudo systemctl daemon-reload
sudo systemctl enable panelsdcc-connect.service
sudo systemctl restart panelsdcc-connect.service
sleep 2
systemctl is-active panelsdcc-connect.service
curl -sf http://127.0.0.1:9000/health >/dev/null && echo "HTTP /health OK" || echo "WARN: /health not ready yet"
dpkg-query -W -f='Connect package \${Version}\n' panelsdcc-connect 2>/dev/null || true
REMOTE

echo "Done. Logs: ssh -i $PI_KEY $PI_HOST 'journalctl -u panelsdcc-connect -f'"