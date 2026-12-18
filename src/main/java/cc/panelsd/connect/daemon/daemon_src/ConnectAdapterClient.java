package cc.panelsd.connect.daemon;

import cc.panelsd.connect.core.CommandStationConnection;
import cc.panelsd.connect.core.ThrottleSession;
import cc.panelsd.connect.core.impl.DccIoServiceImpl;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.java_websocket.client.WebSocketClient;
import org.java_websocket.handshake.ServerHandshake;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * WebSocket client to Panels Connect (Node broker). Consumes operational frames only.
 */
public final class ConnectAdapterClient extends WebSocketClient {

    private final JsonAccessoriesHandler accessoriesHandler;
    private final JsonThrottleHandler throttleHandler;
    private final DccThrottleService throttleService;
    private final JsonMessageHandler legacyHandler;
    private final JsonObject capabilityReport;
    private final DccIoServiceImpl service;
    private final ProgrammingCoordinator programming;

    public ConnectAdapterClient(
            URI serverUri,
            JsonAccessoriesHandler accessoriesHandler,
            JsonThrottleHandler throttleHandler,
            DccThrottleService throttleService,
            JsonMessageHandler legacyHandler,
            JsonObject capabilityReport,
            DccIoServiceImpl service) {
        super(serverUri);
        this.accessoriesHandler = accessoriesHandler;
        this.throttleHandler = throttleHandler;
        this.throttleService = throttleService;
        this.legacyHandler = legacyHandler;
        this.capabilityReport = capabilityReport != null ? capabilityReport : new JsonObject();
        this.service = service;
        this.programming = new ProgrammingCoordinator(() -> {
            List<ProgrammingCoordinator.Station> rows = new ArrayList<>();
            if (service == null) {
                return rows;
            }
            for (CommandStationConnection connection : service.getConnections()) {
                rows.add(ProgrammingCoordinator.station(connection));
            }
            return rows;
        });
    }

    /** Replace the registration payload and re-register so Connect broadcasts the new capabilities. */
    public void replaceCapabilities(JsonObject next) {
        synchronized (capabilityReport) {
            capabilityReport.entrySet().clear();
            if (next != null) {
                for (String key : next.keySet()) {
                    capabilityReport.add(key, next.get(key));
                }
            }
        }
        if (isOpen()) {
            sendRegister();
        }
    }

    public void publishStatus(JsonObject report) {
        if (report == null || !isOpen()) {
            return;
        }
        JsonObject envelope = new JsonObject();
        envelope.addProperty("protocol", 1);
        envelope.addProperty("category", "session");
        envelope.addProperty("type", "adapter.status");
        envelope.add("data", report);
        send(envelope.toString());
    }

    @Override
    public void onOpen(ServerHandshake handshakedata) {
        sendRegister();
        System.out.println("Connect adapter registered on " + getURI());
    }

    private void sendRegister() {
        JsonObject envelope = new JsonObject();
        envelope.addProperty("type", "session.register");
        JsonObject data = new JsonObject();
        data.addProperty("role", "adapter");
        data.addProperty("participantId", "panels-adapter-jmri");
        String token = System.getenv("CONNECT_ADAPTER_TOKEN");
        if (token != null && !token.isBlank()) {
            data.addProperty("token", token.trim());
        }
        synchronized (capabilityReport) {
            if (capabilityReport.size() > 0) {
                data.add("capabilities", capabilityReport.deepCopy());
            }
        }
        envelope.add("data", data);
        send(envelope.toString());
    }

    @Override
    public void onMessage(String message) {
        JsonObject msg;
        try {
            msg = JsonParser.parseString(message).getAsJsonObject();
        } catch (Exception e) {
            return;
        }
        if (!msg.has("category")) {
            return;
        }
        String category = msg.get("category").getAsString();
        if ("session".equals(category)) {
            handleSession(msg);
            return;
        }
        if ("request".equals(category)) {
            handleRequest(msg);
            return;
        }
        if (!"operational".equals(category)) {
            return;
        }
        if (!msg.has("type") || !msg.has("data") || !msg.get("data").isJsonObject()) {
            return;
        }
        String type = msg.get("type").getAsString();
        JsonObject data = msg.getAsJsonObject("data");
        try {
            if ("accessory.write".equals(type)) {
                handleAccessory(data);
            } else if ("locomotive.drive".equals(type)) {
                handleDrive(data);
            } else if ("locomotive.function".equals(type)) {
                handleFunction(data);
            } else if ("emergency.stop".equals(type)) {
                handleEstop();
            }
        } catch (Exception e) {
            System.err.println("Connect operational " + type + " failed: " + e.getMessage());
        }
    }

    private void handleAccessory(JsonObject data) throws Exception {
        if (!data.has("address") || !data.has("state")) {
            return;
        }
        int address = data.get("address").getAsInt();
        String state = data.get("state").getAsString();
        boolean closed = !state.toUpperCase(Locale.ROOT).equals("OPEN");
        JsonObject post = new JsonObject();
        com.google.gson.JsonArray commands = new com.google.gson.JsonArray();
        JsonObject cmd = new JsonObject();
        cmd.addProperty("address", address);
        cmd.addProperty("state", closed ? "CLOSED" : "OPEN");
        commands.add(cmd);
        post.add("commands", commands);
        accessoriesHandler.handle("post", post);
    }

    private void handleFunction(JsonObject data) throws Exception {
        if (!data.has("address") || !data.has("function")) {
            return;
        }
        JsonObject post = new JsonObject();
        post.addProperty("address", data.get("address").getAsInt());
        JsonObject functions = new JsonObject();
        functions.addProperty(
                String.valueOf(data.get("function").getAsInt()),
                data.has("on") && data.get("on").getAsBoolean());
        post.add("functions", functions);
        if (data.has("longAddress")) {
            post.addProperty("longAddress", data.get("longAddress").getAsBoolean());
        }
        post.addProperty("authority", "control");
        throttleHandler.handle("post", post, "connect-adapter");
    }

    private void handleDrive(JsonObject data) throws Exception {
        if (!data.has("address")) {
            return;
        }
        JsonObject post = new JsonObject();
        post.addProperty("address", data.get("address").getAsInt());
        if (data.has("speed")) {
            double speed = data.get("speed").getAsDouble();
            if (speed > 1.0) {
                speed = speed / 100.0;
            }
            post.addProperty("speed", speed);
        }
        if (data.has("forward")) {
            post.addProperty("forward", data.get("forward").getAsBoolean());
        }
        if (data.has("longAddress")) {
            post.addProperty("longAddress", data.get("longAddress").getAsBoolean());
        }
        post.addProperty("authority", "control");
        throttleHandler.handle("post", post, "connect-adapter");
    }

    private void handleSession(JsonObject msg) {
        String type = msg.has("type") ? msg.get("type").getAsString() : "";
        if (!"participant.down".equals(type) || !msg.has("data") || !msg.get("data").isJsonObject()) {
            return;
        }
        JsonObject data = msg.getAsJsonObject("data");
        if (data.has("participantId")) {
            programming.clientLeft(data.get("participantId").getAsString());
        }
    }

    private void reply(JsonObject msg, String type, JsonObject body) {
        JsonObject response = new JsonObject();
        response.addProperty("protocol", 1);
        response.addProperty("category", "response");
        response.addProperty("type", type);
        if (msg.has("id") && !msg.get("id").isJsonNull()) {
            response.add("id", msg.get("id"));
        }
        response.add("data", body);
        send(response.toString());
    }

    private void handleRequest(JsonObject msg) {
        if (!msg.has("id")) {
            return;
        }
        JsonObject data = msg.has("data") && msg.get("data").isJsonObject()
                ? msg.getAsJsonObject("data")
                : new JsonObject();
        String reqType = msg.has("type") ? msg.get("type").getAsString() : "";
        try {
            if (reqType.startsWith("programming.")) {
                String source = msg.has("source") ? msg.get("source").getAsString() : "";
                programming.handle(reqType, msg.get("id").getAsString(), source, data, body -> reply(msg, reqType, body));
                return;
            }
            if ("station.action".equals(reqType)) {
                handleStationAction(msg, data);
                return;
            }
            if ("legacy.invoke".equals(reqType) && legacyHandler != null) {
                JsonObject frame = data.has("frame") && data.get("frame").isJsonObject()
                        ? data.getAsJsonObject("frame")
                        : null;
                if (frame == null) {
                    return;
                }
                JsonObject legacyResponse = legacyHandler.handle(frame);
                JsonObject response = new JsonObject();
                response.addProperty("protocol", 1);
                response.addProperty("category", "response");
                response.addProperty("type", "legacy.invoke");
                response.addProperty("id", msg.get("id").getAsString());
                JsonObject wrapped = new JsonObject();
                wrapped.add("frame", legacyResponse);
                response.add("data", wrapped);
                send(response.toString());
                return;
            }
            String listKey = data.has("list") ? data.get("list").getAsString() : "";
            JsonObject body = null;
            if ("accessories".equals(listKey)) {
                body = accessoriesHandler.handle("list", new JsonObject());
            }
            if (body == null) {
                return;
            }
            JsonObject response = new JsonObject();
            response.addProperty("protocol", 1);
            response.addProperty("category", "response");
            response.addProperty("type", "legacy.list");
            response.addProperty("id", msg.get("id").getAsString());
            response.add("data", body);
            send(response.toString());
        } catch (Exception e) {
            System.err.println("Connect request failed: " + e.getMessage());
        }
    }

    private void handleStationAction(JsonObject msg, JsonObject data) throws Exception {
        String stationId = data.has("stationId") ? data.get("stationId").getAsString() : "";
        String action = data.has("action") ? data.get("action").getAsString() : "";
        CommandStationConnection match = null;
        if (service != null) {
            for (CommandStationConnection connection : service.getConnections()) {
                if (stationId.equals(connection.getId())) {
                    match = connection;
                    break;
                }
            }
        }
        if (match == null) {
            replyStationAction(msg, false, "Unknown command station");
            return;
        }
        if ("power".equals(action)) {
            String next = "ON".equals(match.getPowerStatus()) ? "OFF" : "ON";
            match.setPower(next);
            replyStationAction(msg, true, "Power " + next);
            return;
        }
        if ("version".equals(action)) {
            match.requestVersion();
            replyStationAction(msg, true, "Version requested");
            return;
        }
        replyStationAction(msg, false, "This command station does not do that");
    }

    private void replyStationAction(JsonObject msg, boolean ok, String message) {
        JsonObject response = new JsonObject();
        response.addProperty("protocol", 1);
        response.addProperty("category", "response");
        response.addProperty("type", "station.action");
        if (msg.has("id")) {
            response.addProperty("id", msg.get("id").getAsString());
        }
        JsonObject body = new JsonObject();
        body.addProperty("ok", ok);
        body.addProperty("message", message);
        response.add("data", body);
        send(response.toString());
    }

    private void handleEstop() throws Exception {
        for (ThrottleSession session : throttleService.getThrottles()) {
            try {
                session.setSpeed(0f);
            } catch (Exception ignore) {
                // best-effort estop across connections
            }
        }
    }

    @Override
    public void onClose(int code, String reason, boolean remote) {
        System.out.println("Connect adapter closed: " + code + " " + reason);
    }

    @Override
    public void onError(Exception ex) {
        System.err.println("Connect adapter error: " + ex.getMessage());
    }
}