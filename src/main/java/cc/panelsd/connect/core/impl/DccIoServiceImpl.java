package cc.panelsd.connect.core.impl;

import cc.panelsd.connect.core.CommandStationConnection;
import cc.panelsd.connect.core.ConnectionSettingsStore;
import cc.panelsd.connect.core.ControllerRole;
import cc.panelsd.connect.core.DccIoService;
import cc.panelsd.connect.core.DeviceDiscoveryService;
import cc.panelsd.connect.core.SystemConfig;
import cc.panelsd.connect.core.ThrottleSession;
import cc.panelsd.connect.core.UsbSerialProbe;
import cc.panelsd.connect.core.UsbSerialProbe.DeviceType;
import cc.panelsd.connect.core.UsbSerialProbe.ProbeResult;
import cc.panelsd.connect.core.events.DccEventBus;
import cc.panelsd.connect.core.impl.common.BaseCommandStationConnection;
import cc.panelsd.connect.core.impl.dccpp.DccppConnection;
import cc.panelsd.connect.core.impl.nce.NceSerialConnection;
import cc.panelsd.connect.core.impl.nce.NceUsbConnection;
import cc.panelsd.connect.core.impl.xnet.elite.XNetEliteConnection;

import java.io.IOException;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * JMRI command-station service: Elite, DCC-EX, and NCE. Nodes and HM7000 live in their own adapters.
 */
public final class DccIoServiceImpl implements DccIoService {

    private static final long UNKNOWN_PROBE_COOLDOWN_MS = 12_000L;

    private final Map<String, CommandStationConnection> connections = new ConcurrentHashMap<>();
    private final Map<String, ThrottleSession> throttles = new ConcurrentHashMap<>();
    private final DccEventBus eventBus = new DccEventBus();
    private final DeviceDiscoveryService discoveryService = new DeviceDiscoveryService();
    private final UsbSerialProbe usbProbe = new UsbSerialProbe();
    private final Object usbProbeLock = new Object();
    private final ConnectionSettingsStore connectionSettings = new ConnectionSettingsStore();
    private final Map<String, Long> probeCooldownUntil = new ConcurrentHashMap<>();
    private volatile String throttleControllerId = null;
    private volatile String accessoryControllerId = null;
    private final Set<String> connectedPorts = ConcurrentHashMap.newKeySet();
    private final Map<String, String> portToConnectionId = new ConcurrentHashMap<>();
    private final ScheduledExecutorService deviceMonitor = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "DeviceMonitor");
        t.setDaemon(true);
        return t;
    });

    public void startDeviceMonitoring() {
        deviceMonitor.scheduleWithFixedDelay(() -> {
            try {
                reconnectManualConnections();
                autoConnectDevices();
            } catch (Exception e) {
                System.err.println("Error in device monitoring: " + e.getMessage());
            }
        }, 3, 5, TimeUnit.SECONDS);
    }

    public void restoreConnectionSettings() {
        connectionSettings.dropSystemType("hm7000-ble");
        applyPinnedRolesFromStore();
        reconnectManualConnections();
    }

    private void applyPinnedRolesFromStore() {
        ConnectionSettingsStore.PinnedRoles pins = connectionSettings.snapshotPinnedRoles();
        synchronized (this) {
            if (pins.throttlePinned) {
                throttleControllerId = pins.throttleConnectionId;
            }
            if (pins.accessoryPinned) {
                accessoryControllerId = pins.accessoryConnectionId;
            }
        }
    }

    private void reconnectManualConnections() {
        for (ConnectionSettingsStore.ManualConnectionRecord rec : connectionSettings.getManualConnections()) {
            if ("hm7000-ble".equals(rec.systemType)) {
                continue;
            }
            String id = rec.id;
            CommandStationConnection existing = connections.get(id);
            if (existing != null) {
                if (!existing.isConnected()) {
                    try {
                        existing.connect();
                        afterConnectionUp(existing);
                        System.out.println("Reconnected persisted connection " + id);
                    } catch (Exception e) {
                        // Retry on the next monitor tick.
                    }
                }
                continue;
            }
            try {
                SystemConfig config = rec.toConfig();
                CommandStationConnection conn = createConnection(config);
                conn.connect();
                afterConnectionUp(conn);
                System.out.println("Restored persisted connection " + id);
            } catch (Exception e) {
                // Layout may not be up yet.
            }
        }
    }

    private void afterConnectionUp(CommandStationConnection conn) {
        if (conn instanceof BaseCommandStationConnection) {
            BaseCommandStationConnection base = (BaseCommandStationConnection) conn;
            connectionSettings.reconcileConnection(base.getConfig());
            applyPinnedRolesFromStore();
        }
    }

    public CommandStationConnection createManualConnection(SystemConfig config) {
        if (config != null && "hm7000-ble".equals(config.getSystemType())) {
            throw new IllegalArgumentException("HM7000 is not a JMRI command station");
        }
        connectionSettings.upsertManualConnection(config);
        return createConnection(config);
    }

    public void onConnectionEstablished(CommandStationConnection conn) {
        afterConnectionUp(conn);
    }

    private void autoConnectDevices() {
        checkForDisconnectedPorts();
        List<DeviceDiscoveryService.DetectedDevice> devices = discoveryService.discoverDevices();
        for (DeviceDiscoveryService.DetectedDevice device : devices) {
            if (DeviceDiscoveryService.SYSTEM_TYPE_NODE.equals(device.systemType)) {
                continue;
            }
            if (connectedPorts.contains(device.port)) {
                continue;
            }
            Long cooldown = probeCooldownUntil.get(device.port);
            if (cooldown != null && System.currentTimeMillis() < cooldown) {
                continue;
            }
            if (device.needsProbe
                    || DeviceDiscoveryService.SYSTEM_TYPE_USB_SERIAL_CANDIDATE.equals(device.systemType)) {
                if (!classifyCommandStation(device)) {
                    continue;
                }
            }
            if (!isSupportedCommandStation(device.systemType)) {
                continue;
            }
            String connectionId = device.systemType.replace("-", "") + "_"
                    + device.port.replace("/", "_").replace("\\", "_");
            if (connections.containsKey(connectionId)) {
                connectedPorts.add(device.port);
                portToConnectionId.put(device.port, connectionId);
                continue;
            }
            try {
                SystemConfig.Builder builder = SystemConfig.builder(connectionId, device.systemType)
                        .userName(device.name)
                        .systemPrefix(connectionId);
                builder.option("portName", device.port);
                if (device.byPath != null && !device.byPath.isEmpty()) {
                    builder.option("byPath", device.byPath);
                }
                for (Map.Entry<String, String> entry : device.config.entrySet()) {
                    builder.option(entry.getKey(), entry.getValue());
                }
                CommandStationConnection conn = createConnection(builder.build());
                conn.connect();
                connectedPorts.add(device.port);
                portToConnectionId.put(device.port, connectionId);
                afterConnectionUp(conn);
                System.out.println("Auto-connected to " + device.name + " on " + device.port);
                assignControllerRoles(connectionId);
            } catch (Exception e) {
                System.err.println("Failed to auto-connect to " + device.name + " on " + device.port
                        + ": " + e.getMessage());
                CommandStationConnection failed = connections.remove(connectionId);
                if (failed != null) {
                    try {
                        failed.close();
                    } catch (Exception ignore) {
                    }
                }
                connectedPorts.remove(device.port);
                portToConnectionId.remove(device.port);
            }
        }
    }

    /** Probe an ambiguous USB serial port. Nodes are left for the serial adapter. */
    private boolean classifyCommandStation(DeviceDiscoveryService.DetectedDevice device) {
        synchronized (usbProbeLock) {
            ProbeResult result = usbProbe.classify(device.port);
                    if (result.type != DeviceType.DCCPP) {
                probeCooldownUntil.put(device.port, System.currentTimeMillis() + UNKNOWN_PROBE_COOLDOWN_MS);
                return false;
            }
        probeCooldownUntil.remove(device.port);
            device.systemType = DeviceDiscoveryService.SYSTEM_TYPE_DCCPP;
            device.name = "DCC++ (CH340)";
            device.needsProbe = false;
            device.config.put("baudRate", String.valueOf(UsbSerialProbe.DCCPP_BAUD));
            return true;
        }
    }

    private static boolean isSupportedCommandStation(String systemType) {
        if (systemType == null) {
            return false;
        }
        switch (systemType) {
            case "xnet-elite":
            case "dccpp":
            case "dccpp-ethernet":
            case "nce-serial":
            case "nce-usb":
                return true;
            default:
                return false;
        }
    }

    public List<DeviceDiscoveryService.DetectedDevice> discoverDevicesEnriched() {
        List<DeviceDiscoveryService.DetectedDevice> devices = discoveryService.discoverDevices();
        devices.removeIf(device -> DeviceDiscoveryService.SYSTEM_TYPE_NODE.equals(device.systemType));
        return devices;
    }

    private void checkForDisconnectedPorts() {
        Set<String> portsToCheck = new HashSet<>(connectedPorts);
        for (String port : portsToCheck) {
            if (!discoveryService.isPortPresent(port)) {
                String connectionId = portToConnectionId.get(port);
                if (connectionId != null) {
                    System.out.println("Port " + port + " no longer available, removing " + connectionId);
                        removeConnection(connectionId);
                } else {
                    connectedPorts.remove(port);
                }
            }
        }
    }

    private void assignControllerRoles(String connectionId) {
        synchronized (this) {
            boolean assignedThrottle = false;
            boolean assignedAccessory = false;
            if (!connectionSettings.isThrottlePinned() && throttleControllerId == null) {
                throttleControllerId = connectionId;
                assignedThrottle = true;
            }
            if (!connectionSettings.isAccessoryPinned() && accessoryControllerId == null) {
                accessoryControllerId = connectionId;
                assignedAccessory = true;
            }
            if (assignedThrottle && assignedAccessory) {
                System.out.println("Assigned " + connectionId + " to throttles and accessories (auto)");
            } else if (assignedThrottle) {
                System.out.println("Assigned " + connectionId + " to throttles (auto)");
            } else if (assignedAccessory) {
                System.out.println("Assigned " + connectionId + " to accessories (auto)");
            }
        }
    }

    public void setControllerRole(String connectionId, ControllerRole role, boolean enabled) {
        String byPath = null;
        String systemType = null;
        CommandStationConnection conn = connections.get(connectionId);
        if (conn instanceof BaseCommandStationConnection) {
            BaseCommandStationConnection base = (BaseCommandStationConnection) conn;
            byPath = base.getConfig().getOption("byPath");
            systemType = base.getSystemType();
        }
        synchronized (this) {
            if (enabled) {
                if (role == ControllerRole.THROTTLES && throttleControllerId != null && !throttleControllerId.equals(connectionId)) {
                    throw new IllegalArgumentException("Another controller (" + throttleControllerId + ") is already assigned to throttles");
                }
                if (role == ControllerRole.ACCESSORIES && accessoryControllerId != null && !accessoryControllerId.equals(connectionId)) {
                    throw new IllegalArgumentException("Another controller (" + accessoryControllerId + ") is already assigned to accessories");
                }
                if (role == ControllerRole.THROTTLES) {
                    throttleControllerId = connectionId;
                } else {
                    accessoryControllerId = connectionId;
                }
            } else {
                if (role == ControllerRole.THROTTLES && throttleControllerId != null && throttleControllerId.equals(connectionId)) {
                    throttleControllerId = null;
                }
                if (role == ControllerRole.ACCESSORIES && accessoryControllerId != null && accessoryControllerId.equals(connectionId)) {
                    accessoryControllerId = null;
                }
            }
        }
        connectionSettings.applyUserRole(role, enabled, connectionId, byPath, systemType);
    }

    public String getThrottleControllerId() {
        return throttleControllerId;
    }

    public String getAccessoryControllerId() {
        return accessoryControllerId;
    }

    public CommandStationConnection getThrottleController() {
        if (throttleControllerId != null) {
            CommandStationConnection conn = connections.get(throttleControllerId);
            if (conn != null && conn.isConnected()) {
                return conn;
            }
        }
        for (CommandStationConnection conn : connections.values()) {
            if (conn.isConnected()) {
                return conn;
            }
        }
        return null;
    }

    public CommandStationConnection getAccessoryController() {
        if (accessoryControllerId != null) {
            CommandStationConnection conn = connections.get(accessoryControllerId);
            if (conn != null && conn.isConnected()) {
                return conn;
            }
        }
        for (CommandStationConnection conn : connections.values()) {
            if (conn.isConnected()) {
                return conn;
            }
        }
        return null;
    }

    public DeviceDiscoveryService getDiscoveryService() {
        return discoveryService;
    }

    @Override
    public CommandStationConnection createConnection(SystemConfig config) {
        if ("hm7000-ble".equals(config.getSystemType())) {
            throw new IllegalArgumentException("HM7000 is provided by panelsdcc-adapter-hm7000");
        }
        CommandStationConnection existing = connections.get(config.getId());
        if (existing != null) {
            return existing;
        }
        CommandStationConnection conn;
        switch (config.getSystemType()) {
            case "xnet-elite":
                conn = new XNetEliteConnection(config, eventBus);
                break;
            case "dccpp":
            case "dccpp-ethernet":
                conn = new DccppConnection(config, eventBus);
                break;
            case "nce-serial":
                conn = new NceSerialConnection(config, eventBus);
                break;
            case "nce-usb":
                conn = new NceUsbConnection(config, eventBus);
                break;
            default:
                throw new IllegalArgumentException("Unsupported systemType: " + config.getSystemType());
        }
        connections.put(config.getId(), conn);
        String portName = config.getOption("portName");
        if (portName != null && !portName.isEmpty()) {
            connectedPorts.add(portName);
            portToConnectionId.put(portName, config.getId());
        }
        return conn;
    }

    @Override
    public CommandStationConnection getConnection(String id) {
        return connections.get(id);
    }

    @Override
    public Collection<CommandStationConnection> getConnections() {
        return Collections.unmodifiableCollection(connections.values());
    }

    @Override
    public void removeConnection(String id) {
        CommandStationConnection conn = connections.remove(id);
        if (conn == null) {
            return;
        }
            throttles.entrySet().removeIf(entry -> {
                ThrottleSession throttle = entry.getValue();
                if (id.equals(throttle.getConnectionId())) {
                    try {
                        throttle.close();
                } catch (Exception ignore) {
                    }
                    return true;
                }
                return false;
            });
            try {
                conn.close();
            } catch (Exception ignore) {
            }
            synchronized (this) {
                if (id.equals(throttleControllerId)) {
                    throttleControllerId = null;
                }
                if (id.equals(accessoryControllerId)) {
                    accessoryControllerId = null;
                }
            }
            String portToRemove = null;
            for (Map.Entry<String, String> entry : portToConnectionId.entrySet()) {
                if (entry.getValue().equals(id)) {
                    portToRemove = entry.getKey();
                    break;
                }
            }
            if (portToRemove != null) {
                connectedPorts.remove(portToRemove);
                portToConnectionId.remove(portToRemove);
        }
    }

    public DccEventBus getEventBus() {
        return eventBus;
    }

    public String openThrottle(String connectionId, int address, boolean longAddress) throws IOException {
        CommandStationConnection conn;
        if (connectionId == null || connectionId.isEmpty()) {
            conn = getThrottleController();
            if (conn == null) {
                throw new IOException("No throttle controller available");
            }
            connectionId = conn.getId();
        } else {
            conn = connections.get(connectionId);
            if (conn == null) {
                throw new IOException("Connection not found: " + connectionId);
            }
        }
        if (!conn.isConnected()) {
            throw new IOException("Connection not connected: " + connectionId);
        }
        String throttleId = connectionId + ":" + address + ":" + longAddress;
        ThrottleSession existing = throttles.get(throttleId);
        if (existing != null) {
            return throttleId;
        }
        ThrottleSession throttle = conn.openThrottle(address, longAddress);
        throttles.put(throttleId, throttle);
        return throttleId;
    }

    public ThrottleSession getThrottle(String throttleId) {
        return throttles.get(throttleId);
    }

    public Collection<ThrottleSession> getThrottles() {
        throttles.entrySet().removeIf(entry -> {
            ThrottleSession throttle = entry.getValue();
            CommandStationConnection conn = connections.get(throttle.getConnectionId());
            if (conn == null || !conn.isConnected()) {
                try {
                    throttle.close();
                } catch (Exception ignore) {
                }
                return true;
            }
            return false;
        });
        return Collections.unmodifiableCollection(throttles.values());
    }

    public void closeThrottle(String throttleId) {
        ThrottleSession throttle = throttles.remove(throttleId);
        if (throttle != null) {
            try {
                throttle.close();
            } catch (Exception ignore) {
            }
        }
    }

    @Override
    public void close() {
        deviceMonitor.shutdown();
        try {
            if (!deviceMonitor.awaitTermination(2, TimeUnit.SECONDS)) {
                deviceMonitor.shutdownNow();
            }
        } catch (InterruptedException e) {
            deviceMonitor.shutdownNow();
            Thread.currentThread().interrupt();
        }
        for (ThrottleSession throttle : throttles.values()) {
            try {
                throttle.close();
            } catch (Exception ignore) {
            }
        }
        throttles.clear();
        for (CommandStationConnection conn : connections.values()) {
            conn.close();
        }
        connections.clear();
        connectedPorts.clear();
        portToConnectionId.clear();
        probeCooldownUntil.clear();
    }
}
