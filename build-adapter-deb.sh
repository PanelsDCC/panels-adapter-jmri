#!/usr/bin/env bash
# Build panelsdcc-adapter-jmri Debian package (JMRI adapter only).
set -euo pipefail
ROOT="$(cd "$(dirname "$0")" && pwd)"
VERSION="$(bash "$ROOT/version.sh" debian 2>/dev/null || echo "2.2.0")"
PKG=panelsdcc-adapter-jmri
DEB_NAME="${PKG}_${VERSION}_all"
STAGING="$ROOT/debian/dist-adapter/$DEB_NAME"

mvn -q -f "$ROOT/pom.xml" package -DskipTests || {
  echo "Maven build failed" >&2
  exit 1
}

JAR="$(ls "$ROOT"/target/*-jar-with-dependencies.jar | head -1)"
rm -rf "$STAGING"
mkdir -p "$STAGING/usr/lib/$PKG" "$STAGING/usr/share/panelsdcc/packages" \
  "$STAGING/DEBIAN" "$STAGING/lib/systemd/system"
install -m 644 "$ROOT/panels-package.json" "$STAGING/usr/share/panelsdcc/packages/${PKG}.json"
cp "$JAR" "$STAGING/usr/lib/$PKG/"
cp "$ROOT/debian/panelsdcc-adapter-jmri.service" "$STAGING/lib/systemd/system/"

cat > "$STAGING/DEBIAN/control" <<EOF
Package: $PKG
Version: $VERSION
Architecture: all
Depends: default-jre-headless (>= 11), panelsdcc-connect (>= 1.0)
Conflicts: panelsdcc-connect (<< 1.0)
Description: Panels JMRI command-station adapter (WebSocket client)
EOF

cat > "$STAGING/DEBIAN/postinst" <<'POSTINST'
#!/bin/sh
set -e
mkdir -p /var/lib/panelsdcc-adapter-jmri
chown dcc-io:dcc-io /var/lib/panelsdcc-adapter-jmri 2>/dev/null || true
if [ -f /var/lib/panelsdcc-connect/connections.json ] && [ ! -f /var/lib/panelsdcc-adapter-jmri/connections.json ]; then
  cp /var/lib/panelsdcc-connect/connections.json /var/lib/panelsdcc-adapter-jmri/connections.json
fi
systemctl daemon-reload
systemctl enable panelsdcc-adapter-jmri.service || true
POSTINST
chmod 755 "$STAGING/DEBIAN/postinst"

mkdir -p "$ROOT/debian/dist-adapter"
dpkg-deb --root-owner-group --build "$STAGING" "$ROOT/debian/dist-adapter/${DEB_NAME}.deb"
echo "Built $ROOT/debian/dist-adapter/${DEB_NAME}.deb"