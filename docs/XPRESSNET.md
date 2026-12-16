# XpressNet in panelsDCC-connect

Hornby Elite and Select command stations speak **Lenz XpressNet** over a serial link. Connect implements that path as **`xnet-elite`** (USB or serial), using JMRI’s `XNetTrafficController`, `DirectXNetThrottleSession`, and `DirectXNetAccessoryController`.

Public XpressNet documentation applies; panelsDCC does not publish Hornby-specific wire extensions beyond what JMRI already supports on USB.

## HM7000 Bluetooth layouts

HM7000 mesh layouts are **not** XpressNet over USB. Use the optional **`hm7000-ble`** connection type, which talks to a **local gateway** on this Pi (`127.0.0.1:9101` by default). Install and link it from **Updates → Hornby HM7000** — see [ADDONS.md](ADDONS.md).

No BLE or mesh protocol details live in this repository; the gateway package is distributed separately.