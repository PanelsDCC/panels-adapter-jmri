# DccIoDaemon monolith deprecated

Default JAR main class is **`JmriAdapterMain`**. **`DccIoDaemon`** remains in source for emergency rollback only.

Production layout:

- Node **`panelsdcc-connect`** — broker + Pi admin :9000
- **`panelsdcc-adapter-jmri`** — JMRI USB command stations
- **`panelsdcc-adapter-hm7000`** — Hornby mesh
- **`panelsdcc-adapter-serial`** — USB Mega/ESP32 nodes

Do not package or enable `DccIoDaemon` on new benches.