package cc.panelsd.connect.daemon;

import cc.panelsd.connect.core.CommandStationConnection;
import cc.panelsd.connect.core.impl.DccIoServiceImpl;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.net.URI;

/**
 * JMRI-only adapter process: WebSocket client to Panels Connect (no embedded broker).
 *
 * <pre>
 *   CONNECT_WS_URL=ws://127.0.0.1:9001/json java -cp ... cc.panelsd.connect.daemon.JmriAdapterMain
 * </pre>
 */
public final class JmriAdapterMain {

    private JmriAdapterMain() {}

    public static void main(String[] args) throws Exception {
        String wsUrl = System.getenv().getOrDefault("CONNECT_WS_URL", "ws://127.0.0.1:9001/json");
        DccIoServiceImpl service = new DccIoServiceImpl();
        DccAccessoryService accessoryService = new DccAccessoryService(service);
        JsonAccessoriesHandler accessoriesHandler = new JsonAccessoriesHandler(accessoryService);
        DccThrottleService throttleService = new DccThrottleService(service);
        JsonThrottleHandler throttleHandler = new JsonThrottleHandler(throttleService);
        JsonMessageHandler legacyHandler = new JsonMessageHandler();
        legacyHandler.registerTypeHandler("throttles", throttleHandler);
        legacyHandler.registerTypeHandler("throttle", throttleHandler);
        legacyHandler.registerTypeHandler("accessories", accessoriesHandler);
        JsonStatusHandler statusHandler =
                new JsonStatusHandler(
                        new JsonStatusHandler.StatusProvider() {
                            @Override
                            public java.util.Collection<cc.panelsd.connect.core.CommandStationConnection>
                                    getConnections() {
                                return service.getConnections();
                            }

                            @Override
                            public String getThrottleControllerId() {
                                return service.getThrottleControllerId();
                            }

                            @Override
                            public String getAccessoryControllerId() {
                                return service.getAccessoryControllerId();
                            }
                        });
        legacyHandler.registerTypeHandler("status", statusHandler);

        System.out.println("Restoring saved controller connections (if any) …");
        System.setProperty("panels.adapter.jmri.only", "true");
        service.restoreConnectionSettings();
        service.startDeviceMonitoring();
        JsonObject capabilityReport = buildCapabilityReport(service);

        int httpPort = Integer.parseInt(System.getenv().getOrDefault("ADAPTER_HTTP_PORT", "9102"));
        DccIoHttpServer httpServer = new DccIoHttpServer(service, httpPort);
        httpServer.start();
        System.out.println("JMRI adapter HTTP on port " + httpPort);

        ConnectAdapterClient client =
                new ConnectAdapterClient(
                        new URI(wsUrl),
                        accessoriesHandler,
                        throttleHandler,
                        throttleService,
                        legacyHandler,
                        capabilityReport,
                        service);

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                throttleHandler.shutdown();
                client.close();
                httpServer.stop(2);
                service.close();
            } catch (Exception e) {
                System.err.println(e.getMessage());
            }
        }));

        JsonBroadcaster connectBroadcaster = (message) -> {
            if (client.isOpen()) {
                client.send(message.toString());
            }
        };
        throttleHandler.setBroadcaster(connectBroadcaster);
        accessoriesHandler.setBroadcaster(connectBroadcaster);
        statusHandler.setBroadcaster(connectBroadcaster);
        service.getEventBus().addListener(
                new ThrottleEventBroadcaster(connectBroadcaster, throttleService));

        client.connectBlocking();
        ConnectAdapterEventBridge.wire(service, client);
        String lastReport = "";
        String lastCaps = capabilityReport.toString();
        while (client.isOpen()) {
            try {
                JsonObject caps = buildCapabilityReport(service);
                String capsText = caps.toString();
                if (!capsText.equals(lastCaps)) {
                    client.replaceCapabilities(caps);
                    lastCaps = capsText;
                }
                JsonObject report = buildAdapterReport(service, httpPort);
                String next = report.toString();
                if (!next.equals(lastReport)) {
                    client.publishStatus(report);
                    lastReport = next;
                }
            } catch (Exception e) {
                System.err.println("adapter status: " + e.getMessage());
            }
            Thread.sleep(1000);
        }
        System.out.println("Connect adapter disconnected; exiting");
    }

    private static JsonObject buildCapabilityReport(DccIoServiceImpl service) {
        JsonObject caps = new JsonObject();
        JsonArray ops = new JsonArray();
        ops.add("locomotive.drive");
        ops.add("locomotive.function");
        ops.add("accessory.write");
        ops.add("emergency.stop");
        ops.add("layout.power");
        caps.add("ops", ops);
        JsonObject controllers = new JsonObject();
        String throttleId = service.getThrottleControllerId();
        String accessoryId = service.getAccessoryControllerId();
        if (throttleId != null && !throttleId.isBlank()) {
            controllers.addProperty("locomotive", throttleId);
        }
        if (accessoryId != null && !accessoryId.isBlank()) {
            controllers.addProperty("accessory", accessoryId);
        }
        caps.add("controllers", controllers);
        caps.addProperty("note", "Roles are assigned inside the adapter, not by Connect.");
        caps.add("cvProgramming", cvProgramming(service));
        return caps;
    }

    /**
     * Software support is always advertised. Read and write flags follow the live programmers,
     * so a station without a global programmer does not claim service-mode reads.
     */
    private static JsonObject cvProgramming(DccIoServiceImpl service) {
        boolean serviceMode = false;
        boolean serviceRead = false;
        boolean serviceWrite = false;
        boolean pom = false;
        boolean pomRead = false;
        boolean pomWrite = false;
        for (CommandStationConnection connection : service.getConnections()) {
            if (!connection.isConnected()) {
                continue;
            }
            cc.panelsd.connect.core.CvProgrammer serviceProgrammer = connection.openServiceProgrammer();
            if (serviceProgrammer != null) {
                serviceMode = true;
                serviceRead = serviceRead || serviceProgrammer.canRead();
                serviceWrite = serviceWrite || serviceProgrammer.canWrite();
                serviceProgrammer.close();
            }
            if (connection.opsModeAvailable()) {
                cc.panelsd.connect.core.CvProgrammer ops = connection.openOpsProgrammer(3, false);
                if (ops != null) {
                    pom = true;
                    pomRead = pomRead || ops.canRead();
                    pomWrite = pomWrite || ops.canWrite();
                    ops.close();
                }
            }
        }
        JsonObject root = new JsonObject();
        JsonArray methods = new JsonArray();
        methods.add(method("service-mode", "Programming track", "track", true, serviceMode, serviceRead, serviceWrite || !serviceMode));
        methods.add(method("pom", "Programming on main", "dcc-address", false, pom, pomRead, pomWrite || !pom));
        root.add("methods", methods);
        return root;
    }

    private static JsonObject method(
            String id,
            String label,
            String targetType,
            boolean exclusive,
            boolean available,
            boolean read,
            boolean write) {
        JsonObject method = new JsonObject();
        method.addProperty("id", id);
        method.addProperty("label", label);
        method.addProperty("targetType", targetType);
        method.addProperty("exclusive", exclusive);
        method.addProperty("available", available);
        JsonObject operations = new JsonObject();
        operations.addProperty("read", available && read);
        operations.addProperty("write", available ? write : true);
        method.add("operations", operations);
        return method;
    }

    private static JsonObject buildAdapterReport(DccIoServiceImpl service, int httpPort) {
        JsonObject report = new JsonObject();
        report.addProperty("name", "JMRI command station");
        report.addProperty("configurePort", httpPort);
        JsonArray stations = new JsonArray();
        String throttleId = service.getThrottleControllerId();
        String accessoryId = service.getAccessoryControllerId();
        for (CommandStationConnection connection : service.getConnections()) {
            JsonObject station = new JsonObject();
            station.addProperty("id", connection.getId());
            java.util.Map<String, String> info = connection.getCommandStationInfo();
            String title = connection.getId();
            if (info != null && info.get("model") != null && !info.get("model").isBlank()) {
                title = info.get("model");
            }
            station.addProperty("title", title);
            station.addProperty("connected", connection.isConnected());
            JsonArray lines = new JsonArray();
            if (connection.getSystemType() != null) {
                lines.add(connection.getSystemType());
            }
            if (info != null) {
                String software = info.get("softwareVersion");
                if (software != null && !software.isBlank() && !"-1".equals(software) && !"-1.0".equals(software)) {
                    lines.add("software " + software);
                }
            }
            String power = connection.getPowerStatus();
            if (power != null && !power.isBlank()) {
                lines.add("Power " + power);
            }
            java.util.List<String> roles = new java.util.ArrayList<>();
            if (connection.getId().equals(throttleId)) {
                roles.add("throttles");
            }
            if (connection.getId().equals(accessoryId)) {
                roles.add("accessories");
            }
            if (!roles.isEmpty()) {
                lines.add("Roles: " + String.join(", ", roles));
            }
            station.add("lines", lines);
            JsonArray actions = new JsonArray();
            if (connection.isConnected()) {
                if (power != null) {
                    boolean on = "ON".equals(power);
                    JsonObject powerAction = new JsonObject();
                    powerAction.addProperty("id", "power");
                    powerAction.addProperty("label", on ? "Power OFF" : "Power ON");
                    powerAction.addProperty("style", on ? "danger" : "primary");
                    actions.add(powerAction);
                }
                JsonObject versionAction = new JsonObject();
                versionAction.addProperty("id", "version");
                versionAction.addProperty("label", "Get version");
                versionAction.addProperty("style", "secondary");
                actions.add(versionAction);
            }
            station.add("actions", actions);
            stations.add(station);
        }
        report.add("stations", stations);
        return report;
    }
}