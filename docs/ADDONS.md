# Optional add-ons (panelsDCC-connect)

## HM7000 BLE gateway (`panelsdcc-hm7000-ble`)

Debian package from [PanelsDCC/hm7000-ble](https://github.com/PanelsDCC/hm7000-ble) releases.

- **Service:** `panelsdcc-hm7000-ble.service` → HTTP `127.0.0.1:9101`
- **Connect UI:** Updates → **Hornby HM7000** — check / install / upload `.deb`, and **Add layout to Connect** (no manual host/port)
- **CLI:** `sudo panelsdcc-hm7000-ble-updater check|install` (script ships with `panelsdcc-connect`)
- **Status file:** `/var/lib/panelsdcc-connect/addons/hm7000-ble.json`

After install, Connect persists a default `hm7000-ble` connection in `/var/lib/panelsdcc-connect/connections.json` (if not already present) and reconnects it on reboot.

### Site install script

```bash
INSTALL_HM7000_BLE=1 curl -fsSL https://panelsd.cc/install.sh | sudo bash
```