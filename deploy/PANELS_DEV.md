# panels-dev: `.deb` only

The Pi (`~905Mi` RAM) cannot reliably run `mvn package`. Build on the dev machine (WSL) and install the **packaged** Connect — not the legacy `panelsdcc-connect-dev` fat-JAR service.

## Install / upgrade (only supported path)

```bash
cd ~/railway-bits/connect
export JMRI_HOME=~/railway-bits/JMRI   # must contain jmri.jar
./deploy/install-panels-dev-deb.sh
```

(`install-panels-dev.sh` is an alias that runs the same deb script.)

Builds `../panelsdcc-connect_*_all.deb`, copies it to **panels-dev**, runs `sudo dpkg -i`, and:

- Enables **`panelsdcc-connect.service`**
- Stops, disables, and **masks** **`panelsdcc-connect-dev.service`** if it was ever installed

Skip rebuild when the `.deb` is already fresh:

```bash
SKIP_BUILD=1 ./deploy/install-panels-dev-deb.sh
```

SSH key: `~/.ssh/id_ed25519_panels_dev` (`PI_SSH_KEY` / `PI_USER_HOST` to override).

## What runs on the Pi

| Item | Location |
|------|----------|
| Package | `panelsdcc-connect` (`dpkg -l panelsdcc-connect`) |
| JAR + web UI | `/usr/lib/panelsdcc-connect/` |
| HM6010 BLE helper | `/usr/lib/panelsdcc-connect/panels-ble-node.py` |
| Service | **`panelsdcc-connect.service`** on port **9000** |

Do **not** install or enable `panelsdcc-connect-dev.service` on panels-dev.

## Verify

```bash
ssh -i ~/.ssh/id_ed25519_panels_dev davetaz@panels-dev \
  'systemctl is-active panelsdcc-connect; systemctl is-enabled panelsdcc-connect-dev 2>&1; curl -s -o /dev/null -w "%{http_code}\n" http://127.0.0.1:9000/'
```

Expect `active`, dev unit **masked** or **disabled**, HTTP `200`.

## GitHub clone on Pi

Do **not** use `~/connect` for day-to-day runs. Source on the Pi is optional reference only (`~/connect-github-archive`).

## HM7000 Python gateway (same Pi)

```bash
cd ~/railway-bits/hm7000
./deploy/install-gateway-panels-dev.sh
```

Connect **`hm7000-ble`** expects `http://127.0.0.1:9101`. See [`hm7000/deploy/DEPLOY_PI.md`](../../hm7000/deploy/DEPLOY_PI.md).

## Legacy dev runtime

`panelsdcc-connect-dev.service` and `~/panelsdcc-connect-runtime/` were a previous workflow. They are **retired** on panels-dev; see [`panelsdcc-connect-dev.service.deprecated`](panelsdcc-connect-dev.service.deprecated) if you need the old unit file for reference.