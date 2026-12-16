package cc.panelsd.connect.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConnectionSettingsStoreTest {

    @TempDir
    Path tempDir;

    @Test
    void persistsManualConnectionAndRolePins() {
        Path file = tempDir.resolve("connections.json");
        ConnectionSettingsStore store = new ConnectionSettingsStore(file);
        SystemConfig config =
                SystemConfig.builder("hm7000", "hm7000-ble")
                        .userName("Layout")
                        .option("gatewayHost", "127.0.0.1")
                        .option("gatewayPort", "9101")
                        .build();
        store.upsertManualConnection(config);
        store.applyUserRole(ControllerRole.THROTTLES, true, "hm7000", null, "hm7000-ble");

        ConnectionSettingsStore reloaded = new ConnectionSettingsStore(file);
        assertEquals(1, reloaded.getManualConnections().size());
        assertEquals("hm7000", reloaded.getManualConnections().get(0).id);
        assertEquals("9101", reloaded.getManualConnections().get(0).options.get("gatewayPort"));
        assertTrue(reloaded.isThrottlePinned());
        assertEquals("hm7000", reloaded.getPinnedThrottleConnectionId());
        assertFalse(reloaded.isAccessoryPinned());
    }

    @Test
    void reconcilesRoleByUsbPath() {
        Path file = tempDir.resolve("connections.json");
        ConnectionSettingsStore store = new ConnectionSettingsStore(file);
        store.applyUserRole(
                ControllerRole.ACCESSORIES,
                true,
                "xnetelite_dev_ttyUSB0",
                "pci-usb-path-1",
                "xnet-elite");

        SystemConfig afterReboot =
                SystemConfig.builder("xnetelite_dev_ttyACM0", "xnet-elite")
                        .option("portName", "/dev/ttyACM0")
                        .option("byPath", "pci-usb-path-1")
                        .build();
        store.reconcileConnection(afterReboot);

        assertEquals("xnetelite_dev_ttyACM0", store.getPinnedAccessoryConnectionId());
    }
}