# panels-adapter-jmri

Public command-station adapter for Panels Connect. It links JMRI and speaks to a Hornby Elite, DCC-EX, or NCE. Locomotive, accessory, and layout-power behaviour is configured here. Connect only shows the capabilities this adapter reports.

Version 1.0.0. Licensed under the GNU General Public License version 2. See [LICENSE.txt](LICENSE.txt).

The previous Connect monolith, including the history this adapter was cut from, is [connect-legacy](https://github.com/PanelsDCC/connect-legacy). The Node broker is [connect](https://github.com/PanelsDCC/connect).

## Run

Connect listens on `ws://127.0.0.1:9001/json`. This process registers as `panels-adapter-jmri` and serves its own configuration page on port `9102`.

```bash
export CONNECT_WS_URL=ws://127.0.0.1:9001/json
export JMRI_HOME=/path/to/JMRI
java -cp "target/panelsDCC-connect-1.0.0-jar-with-dependencies.jar:$JMRI_HOME/jmri.jar:$JMRI_HOME/lib/*" \
  cc.panelsd.connect.daemon.JmriAdapterMain
```

The systemd unit is [debian/panelsdcc-adapter-jmri.service](debian/panelsdcc-adapter-jmri.service).

## Build

JMRI is not on Maven Central. Point `jmri.home` in [pom.xml](pom.xml) at a JMRI directory that contains `jmri.jar`.

```bash
mvn package
./build-adapter-deb.sh
```

`version.sh` reads the project version from `pom.xml` (the element after `artifactId`), and the adapter package uses that version.
