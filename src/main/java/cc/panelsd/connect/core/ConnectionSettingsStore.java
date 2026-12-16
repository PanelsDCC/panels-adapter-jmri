package cc.panelsd.connect.core;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Persists user-configured controller connections and role pins ({@code ~/.dcc-io/connections.json}).
 * Auto-discovered USB connections are not stored here unless the user creates them via the HTTP API.
 */
public final class ConnectionSettingsStore {

    public static final int FORMAT_VERSION = 1;

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    private final Path path;
    private final List<ManualConnectionRecord> manualConnections = new ArrayList<>();
    private final RolePin throttlePin = new RolePin();
    private final RolePin accessoryPin = new RolePin();

    public ConnectionSettingsStore() {
        this(defaultPath());
    }

    public ConnectionSettingsStore(Path path) {
        this.path = path;
        loadQuiet();
    }

    public static Path defaultPath() {
        String home = System.getProperty("user.home", ".");
        return Paths.get(home, ".dcc-io", "connections.json");
    }

    public synchronized List<ManualConnectionRecord> getManualConnections() {
        return List.copyOf(manualConnections);
    }

    public synchronized void upsertManualConnection(SystemConfig config) {
        if (config == null || config.getId() == null) {
            return;
        }
        manualConnections.removeIf(r -> config.getId().equals(r.id));
        manualConnections.add(ManualConnectionRecord.fromConfig(config));
        saveQuiet();
    }

    public synchronized void removeManualConnection(String id) {
        if (id == null) {
            return;
        }
        if (manualConnections.removeIf(r -> id.equals(r.id))) {
            saveQuiet();
        }
    }

    /** Remove saved connections of a system type this adapter does not own, and matching role pins. */
    public synchronized void dropSystemType(String systemType) {
        if (systemType == null) {
            return;
        }
        java.util.Set<String> ids = new java.util.HashSet<>();
        for (ManualConnectionRecord rec : manualConnections) {
            if (systemType.equals(rec.systemType)) {
                ids.add(rec.id);
            }
        }
        boolean changed = manualConnections.removeIf(r -> systemType.equals(r.systemType));
        changed = clearPinFor(throttlePin, systemType, ids) || changed;
        changed = clearPinFor(accessoryPin, systemType, ids) || changed;
        if (changed) {
            saveQuiet();
        }
    }

    private static boolean clearPinFor(RolePin pin, String systemType, java.util.Set<String> ids) {
        boolean hit = systemType.equals(pin.systemType) || (pin.connectionId != null && ids.contains(pin.connectionId));
        if (!hit) {
            return false;
        }
        pin.userPinned = false;
        pin.connectionId = null;
        pin.byPath = null;
        pin.systemType = null;
        return true;
    }

    public boolean isThrottlePinned() {
        return throttlePin.userPinned;
    }

    public boolean isAccessoryPinned() {
        return accessoryPin.userPinned;
    }

    public String getPinnedThrottleConnectionId() {
        return throttlePin.connectionId;
    }

    public String getPinnedAccessoryConnectionId() {
        return accessoryPin.connectionId;
    }

  /**
   * Record a user change from {@code POST /connections/setRole}.
   */
    public synchronized void applyUserRole(
            ControllerRole role, boolean enabled, String connectionId, String byPath, String systemType) {
        RolePin pin = role == ControllerRole.THROTTLES ? throttlePin : accessoryPin;
        pin.userPinned = true;
        pin.connectionId = enabled ? connectionId : null;
        pin.byPath = enabled ? byPath : null;
        pin.systemType = enabled ? systemType : null;
        saveQuiet();
    }

    /**
     * When a connection comes up, map pinned roles that used {@code byPath} to the live connection id.
     */
    public synchronized void reconcileConnection(SystemConfig config) {
        if (config == null) {
            return;
        }
        String id = config.getId();
        String byPath = config.getOption("byPath");
        String systemType = config.getSystemType();
        boolean changed = false;
        if (throttlePin.userPinned && matchesPin(throttlePin, id, byPath, systemType)) {
            if (!Objects.equals(throttlePin.connectionId, id)) {
                throttlePin.connectionId = id;
                changed = true;
            }
        }
        if (accessoryPin.userPinned && matchesPin(accessoryPin, id, byPath, systemType)) {
            if (!Objects.equals(accessoryPin.connectionId, id)) {
                accessoryPin.connectionId = id;
                changed = true;
            }
        }
        if (changed) {
            saveQuiet();
        }
    }

    private static boolean matchesPin(RolePin pin, String id, String byPath, String systemType) {
        if (id != null && id.equals(pin.connectionId)) {
            return true;
        }
        if (pin.byPath != null && pin.byPath.equals(byPath)) {
            if (pin.systemType == null || pin.systemType.equals(systemType)) {
                return true;
            }
        }
        return false;
    }

    public synchronized PinnedRoles snapshotPinnedRoles() {
        PinnedRoles p = new PinnedRoles();
        p.throttlePinned = throttlePin.userPinned;
        p.throttleConnectionId = throttlePin.connectionId;
        p.accessoryPinned = accessoryPin.userPinned;
        p.accessoryConnectionId = accessoryPin.connectionId;
        return p;
    }

    public static final class PinnedRoles {
        public boolean throttlePinned;
        public String throttleConnectionId;
        public boolean accessoryPinned;
        public String accessoryConnectionId;
    }

    private void loadQuiet() {
        if (!Files.isRegularFile(path)) {
            return;
        }
        try {
            String raw = Files.readString(path, StandardCharsets.UTF_8);
            JsonObject root = GSON.fromJson(raw, JsonObject.class);
            if (root == null) {
                return;
            }
            manualConnections.clear();
            if (root.has("manualConnections") && root.get("manualConnections").isJsonArray()) {
                for (JsonElement el : root.getAsJsonArray("manualConnections")) {
                    if (!el.isJsonObject()) {
                        continue;
                    }
                    ManualConnectionRecord rec = ManualConnectionRecord.fromJson(el.getAsJsonObject());
                    if (rec != null) {
                        manualConnections.add(rec);
                    }
                }
            }
            if (root.has("roles") && root.get("roles").isJsonObject()) {
                JsonObject roles = root.getAsJsonObject("roles");
                throttlePin.readFrom(roles, "throttle");
                accessoryPin.readFrom(roles, "accessory");
            }
        } catch (Exception e) {
            System.err.println("ConnectionSettingsStore: could not load " + path + ": " + e.getMessage());
        }
    }

    private synchronized void saveQuiet() {
        try {
            Files.createDirectories(path.getParent());
            JsonObject root = new JsonObject();
            root.addProperty("version", FORMAT_VERSION);
            JsonArray manual = new JsonArray();
            for (ManualConnectionRecord rec : manualConnections) {
                manual.add(rec.toJson());
            }
            root.add("manualConnections", manual);
            JsonObject roles = new JsonObject();
            throttlePin.writeTo(roles, "throttle");
            accessoryPin.writeTo(roles, "accessory");
            root.add("roles", roles);
            Files.writeString(path, GSON.toJson(root), StandardCharsets.UTF_8);
        } catch (IOException e) {
            System.err.println("ConnectionSettingsStore: could not save " + path + ": " + e.getMessage());
        }
    }

    public static final class ManualConnectionRecord {
        public String id;
        public String systemType;
        public String userName;
        public String systemPrefix;
        public Map<String, String> options = new HashMap<>();

        public SystemConfig toConfig() {
            SystemConfig.Builder b = SystemConfig.builder(id, systemType);
            if (userName != null) {
                b.userName(userName);
            }
            if (systemPrefix != null) {
                b.systemPrefix(systemPrefix);
            }
            for (Map.Entry<String, String> e : options.entrySet()) {
                b.option(e.getKey(), e.getValue());
            }
            return b.build();
        }

        static ManualConnectionRecord fromConfig(SystemConfig config) {
            ManualConnectionRecord r = new ManualConnectionRecord();
            r.id = config.getId();
            r.systemType = config.getSystemType();
            r.userName = config.getUserName();
            r.systemPrefix = config.getSystemPrefix();
            r.options = new HashMap<>(config.getOptions());
            return r;
        }

        static ManualConnectionRecord fromJson(JsonObject o) {
            if (!o.has("id") || !o.has("systemType")) {
                return null;
            }
            ManualConnectionRecord r = new ManualConnectionRecord();
            r.id = o.get("id").getAsString();
            r.systemType = o.get("systemType").getAsString();
            if (o.has("userName")) {
                r.userName = o.get("userName").getAsString();
            }
            if (o.has("systemPrefix")) {
                r.systemPrefix = o.get("systemPrefix").getAsString();
            }
            if (o.has("options") && o.get("options").isJsonObject()) {
                for (Map.Entry<String, JsonElement> e : o.getAsJsonObject("options").entrySet()) {
                    if (e.getValue().isJsonPrimitive()) {
                        r.options.put(e.getKey(), e.getValue().getAsString());
                    }
                }
            }
            return r;
        }

        JsonObject toJson() {
            JsonObject o = new JsonObject();
            o.addProperty("id", id);
            o.addProperty("systemType", systemType);
            if (userName != null) {
                o.addProperty("userName", userName);
            }
            if (systemPrefix != null) {
                o.addProperty("systemPrefix", systemPrefix);
            }
            JsonObject opts = new JsonObject();
            for (Map.Entry<String, String> e : options.entrySet()) {
                opts.addProperty(e.getKey(), e.getValue());
            }
            o.add("options", opts);
            return o;
        }
    }

    private static final class RolePin {
        boolean userPinned;
        String connectionId;
        String byPath;
        String systemType;

        void readFrom(JsonObject roles, String key) {
            if (!roles.has(key) || !roles.get(key).isJsonObject()) {
                return;
            }
            JsonObject o = roles.getAsJsonObject(key);
            userPinned = o.has("userPinned") && o.get("userPinned").getAsBoolean();
            connectionId = stringOrNull(o, "connectionId");
            byPath = stringOrNull(o, "byPath");
            systemType = stringOrNull(o, "systemType");
        }

        void writeTo(JsonObject roles, String key) {
            JsonObject o = new JsonObject();
            o.addProperty("userPinned", userPinned);
            if (connectionId != null) {
                o.addProperty("connectionId", connectionId);
            }
            if (byPath != null) {
                o.addProperty("byPath", byPath);
            }
            if (systemType != null) {
                o.addProperty("systemType", systemType);
            }
            roles.add(key, o);
        }
    }

    private static String stringOrNull(JsonObject o, String key) {
        return o.has(key) && !o.get(key).isJsonNull() ? o.get(key).getAsString() : null;
    }
}