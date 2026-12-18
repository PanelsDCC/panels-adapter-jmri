package cc.panelsd.connect.daemon;

import cc.panelsd.connect.core.CommandStationConnection;
import cc.panelsd.connect.core.CvProgrammer;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Programming sessions for one JMRI adapter. Connect only routes the frames;
 * this class owns the programmer lease and never treats an unverified write as verified.
 */
public final class ProgrammingCoordinator {

    public interface Station {
        String id();

        String label();

        boolean connected();

        CvProgrammer openService();

        boolean opsAvailable();

        CvProgrammer openOps(int address, boolean longAddress);
    }

    private final Supplier<List<Station>> stations;
    private final Map<String, Slot> sessions = new LinkedHashMap<>();
    private final Map<String, Slot> leaseByConnection = new LinkedHashMap<>();

    public ProgrammingCoordinator(Supplier<List<Station>> stations) {
        this.stations = stations;
    }

    public static Station station(CommandStationConnection connection) {
        return new Station() {
            @Override
            public String id() {
                return connection.getId();
            }

            @Override
            public String label() {
                java.util.Map<String, String> info = connection.getCommandStationInfo();
                if (info != null) {
                    String model = info.get("model");
                    if (model != null && !model.isBlank()) {
                        return model;
                    }
                }
                return connection.getId();
            }

            @Override
            public boolean connected() {
                return connection.isConnected();
            }

            @Override
            public CvProgrammer openService() {
                return connection.openServiceProgrammer();
            }

            @Override
            public boolean opsAvailable() {
                return connection.opsModeAvailable();
            }

            @Override
            public CvProgrammer openOps(int address, boolean longAddress) {
                return connection.openOpsProgrammer(address, longAddress);
            }
        };
    }

    public void clientLeft(String participantId) {
        List<Slot> owned = new ArrayList<>();
        synchronized (this) {
            for (Slot slot : sessions.values()) {
                if (participantId != null && participantId.equals(slot.owner)) {
                    owned.add(slot);
                }
            }
            for (Slot slot : owned) {
                drop(slot);
            }
        }
        for (Slot slot : owned) {
            slot.programmer.close();
        }
    }

    public void handle(String type, String requestId, String source, JsonObject data, Consumer<JsonObject> reply) {
        JsonObject body = data != null ? data : new JsonObject();
        if ("programming.targets".equals(type)) {
            reply.accept(targets());
            return;
        }
        if ("programming.open".equals(type)) {
            open(requestId, source, body, reply);
            return;
        }
        if ("programming.close".equals(type)) {
            close(source, body, reply);
            return;
        }
        if ("programming.read".equals(type) || "programming.write".equals(type)) {
            operate(type, source, body, reply);
            return;
        }
        reply.accept(failed("Unsupported programming request"));
    }

    private JsonObject targets() {
        JsonArray rows = new JsonArray();
        for (Station station : stations.get()) {
            if (!station.connected()) {
                continue;
            }
            CvProgrammer service = station.openService();
            if (service != null) {
                rows.add(target(station, "service-mode", "Programming track", "track", true, service));
                service.close();
            }
            if (station.opsAvailable()) {
                CvProgrammer ops = station.openOps(3, false);
                if (ops != null) {
                    rows.add(target(station, "pom", "Programming on main", "dcc-address", false, ops));
                    ops.close();
                }
            }
        }
        JsonObject out = new JsonObject();
        out.addProperty("status", "acknowledged");
        out.add("targets", rows);
        return out;
    }

    private static JsonObject target(
            Station station,
            String method,
            String action,
            String targetType,
            boolean exclusive,
            CvProgrammer programmer) {
        JsonObject row = new JsonObject();
        row.addProperty("targetId", station.id());
        row.addProperty("method", method);
        row.addProperty("label", station.label() + " " + action);
        row.addProperty("targetType", targetType);
        row.addProperty("exclusive", exclusive);
        JsonObject operations = new JsonObject();
        operations.addProperty("read", programmer.canRead());
        operations.addProperty("write", programmer.canWrite());
        row.add("operations", operations);
        return row;
    }

    private void open(String requestId, String source, JsonObject data, Consumer<JsonObject> reply) {
        String method = text(data, "method");
        String targetId = text(data, "targetId");
        Station station = find(targetId);
        if (station == null || !station.connected()) {
            reply.accept(failed("Unknown programming target"));
            return;
        }
        synchronized (this) {
            if (leaseByConnection.containsKey(station.id())) {
                reply.accept(failed("Programming resource busy"));
                return;
            }
        }
        CvProgrammer programmer;
        if ("service-mode".equals(method)) {
            programmer = station.openService();
        } else if ("pom".equals(method)) {
            int address = data.has("address") ? data.get("address").getAsInt() : 0;
            boolean longAddress = data.has("longAddress") && data.get("longAddress").getAsBoolean();
            if (address < 1) {
                reply.accept(failed("Address required"));
                return;
            }
            programmer = station.openOps(address, longAddress);
        } else {
            reply.accept(failed("Unknown programming method"));
            return;
        }
        if (programmer == null) {
            reply.accept(failed("Programming method is not available"));
            return;
        }
        Slot slot = new Slot(
                "prog-" + UUID.randomUUID().toString().substring(0, 8),
                source,
                station.id(),
                programmer);
        synchronized (this) {
            if (leaseByConnection.containsKey(station.id())) {
                programmer.close();
                reply.accept(failed("Programming resource busy"));
                return;
            }
            sessions.put(slot.sessionId, slot);
            leaseByConnection.put(station.id(), slot);
        }
        JsonObject ok = new JsonObject();
        ok.addProperty("status", "acknowledged");
        ok.addProperty("sessionId", slot.sessionId);
        JsonObject operations = new JsonObject();
        operations.addProperty("read", programmer.canRead());
        operations.addProperty("write", programmer.canWrite());
        ok.add("operations", operations);
        reply.accept(ok);
    }

    private void close(String source, JsonObject data, Consumer<JsonObject> reply) {
        String sessionId = text(data, "sessionId");
        Slot slot;
        synchronized (this) {
            slot = sessions.get(sessionId);
            if (slot == null) {
                reply.accept(failed("No programming session"));
                return;
            }
            if (!mayClose(slot, source, data)) {
                reply.accept(failed("Programming session is owned by another client"));
                return;
            }
            drop(slot);
        }
        slot.programmer.close();
        JsonObject ok = new JsonObject();
        ok.addProperty("status", "acknowledged");
        ok.addProperty("sessionId", sessionId);
        reply.accept(ok);
    }

    private void operate(String type, String source, JsonObject data, Consumer<JsonObject> reply) {
        String sessionId = text(data, "sessionId");
        int cv = data.has("cv") ? data.get("cv").getAsInt() : 0;
        if (cv < 1 || cv > 65535) {
            reply.accept(failed("CV out of range"));
            return;
        }
        Slot slot;
        int generation;
        synchronized (this) {
            slot = sessions.get(sessionId);
            if (slot == null) {
                reply.accept(failed("No programming session"));
                return;
            }
            if (source != null && !source.isEmpty() && !source.equals(slot.owner)) {
                reply.accept(failed("Programming session is owned by another client"));
                return;
            }
            generation = slot.generation;
        }
        if ("programming.read".equals(type)) {
            if (!slot.programmer.canRead()) {
                reply.accept(result("failed", cv, null, "Read not supported"));
                return;
            }
            slot.programmer.readCv(cv, (status, value, message) -> {
                if (!current(slot, generation)) {
                    return;
                }
                reply.accept(result(status, cv, value, message));
            });
            return;
        }
        int value = data.has("value") ? data.get("value").getAsInt() : -1;
        if (value < 0 || value > 255) {
            reply.accept(failed("Value out of range"));
            return;
        }
        if (!slot.programmer.canWrite()) {
            reply.accept(result("failed", cv, null, "Write not supported"));
            return;
        }
        final int written = value;
        slot.programmer.writeCv(cv, written, (status, ignored, message) -> {
            if (!current(slot, generation)) {
                return;
            }
            if (!"acknowledged".equals(status)) {
                reply.accept(result(status != null ? status : "failed", cv, null, message));
                return;
            }
            if (!slot.programmer.canRead()) {
                reply.accept(result("acknowledged", cv, written, null));
                return;
            }
            slot.programmer.readCv(cv, (readStatus, readValue, readMessage) -> {
                if (!current(slot, generation)) {
                    return;
                }
                if ("verified".equals(readStatus) && readValue != null && readValue == written) {
                    reply.accept(result("verified", cv, readValue, null));
                } else if ("verified".equals(readStatus)) {
                    reply.accept(result("failed", cv, readValue, "Readback did not match the written value"));
                } else {
                    reply.accept(result("unknown", cv, null, readMessage != null ? readMessage : "Write was acknowledged but not read back"));
                }
            });
        });
    }

    private boolean current(Slot slot, int generation) {
        synchronized (this) {
            return sessions.get(slot.sessionId) == slot && slot.generation == generation;
        }
    }

    private void drop(Slot slot) {
        slot.generation += 1;
        sessions.remove(slot.sessionId);
        leaseByConnection.remove(slot.connectionId, slot);
    }

    private static boolean mayClose(Slot slot, String source, JsonObject data) {
        if ("connect".equals(source)) {
            return true;
        }
        if (data.has("reason") && "timeout".equals(data.get("reason").getAsString())) {
            return true;
        }
        return source == null || source.isEmpty() || source.equals(slot.owner);
    }

    private Station find(String id) {
        for (Station station : stations.get()) {
            if (station.id().equals(id)) {
                return station;
            }
        }
        return null;
    }

    private static String text(JsonObject data, String key) {
        return data != null && data.has(key) && !data.get(key).isJsonNull() ? data.get(key).getAsString() : "";
    }

    private static JsonObject failed(String message) {
        JsonObject body = new JsonObject();
        body.addProperty("status", "failed");
        body.addProperty("message", message);
        return body;
    }

    private static JsonObject result(String status, int cv, Integer value, String message) {
        JsonObject body = new JsonObject();
        body.addProperty("status", status);
        body.addProperty("cv", cv);
        if (value != null) {
            body.addProperty("value", value);
        }
        if (message != null && !message.isBlank()) {
            body.addProperty("message", message);
        }
        return body;
    }

    private static final class Slot {
        final String sessionId;
        final String owner;
        final String connectionId;
        final CvProgrammer programmer;
        int generation;

        Slot(String sessionId, String owner, String connectionId, CvProgrammer programmer) {
            this.sessionId = sessionId;
            this.owner = owner;
            this.connectionId = connectionId;
            this.programmer = programmer;
        }
    }
}
