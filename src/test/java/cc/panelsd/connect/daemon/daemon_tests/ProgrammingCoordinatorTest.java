package cc.panelsd.connect.daemon;

import cc.panelsd.connect.core.CvProgrammer;

import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProgrammingCoordinatorTest {

    @Test
    void serviceModeReadAndVerifiedWrite() {
        FakeProgrammer programmer = new FakeProgrammer(true, true, 25);
        ProgrammingCoordinator coordinator = coordinator(station("elite", programmer, null));

        JsonObject targets = call(coordinator, "programming.targets", "control", new JsonObject());
        assertEquals(1, targets.getAsJsonArray("targets").size());
        assertEquals("service-mode", targets.getAsJsonArray("targets").get(0).getAsJsonObject().get("method").getAsString());
        assertTrue(targets.getAsJsonArray("targets").get(0).getAsJsonObject().getAsJsonObject("operations").get("read").getAsBoolean());

        JsonObject openData = new JsonObject();
        openData.addProperty("method", "service-mode");
        openData.addProperty("targetId", "elite");
        JsonObject opened = call(coordinator, "programming.open", "control", openData);
        String sessionId = opened.get("sessionId").getAsString();

        JsonObject read = new JsonObject();
        read.addProperty("sessionId", sessionId);
        read.addProperty("cv", 4);
        JsonObject readResult = call(coordinator, "programming.read", "control", read);
        assertEquals("verified", readResult.get("status").getAsString());
        assertEquals(25, readResult.get("value").getAsInt());

        JsonObject write = new JsonObject();
        write.addProperty("sessionId", sessionId);
        write.addProperty("cv", 4);
        write.addProperty("value", 15);
        JsonObject writeResult = call(coordinator, "programming.write", "control", write);
        assertEquals("verified", writeResult.get("status").getAsString());
        assertEquals(15, writeResult.get("value").getAsInt());
    }

    @Test
    void pomWriteIsAcknowledgedNotVerified() {
        FakeProgrammer ops = new FakeProgrammer(false, true, 0);
        ProgrammingCoordinator coordinator = coordinator(station("elite", null, ops));
        JsonObject targets = call(coordinator, "programming.targets", "control", new JsonObject());
        assertEquals("pom", targets.getAsJsonArray("targets").get(0).getAsJsonObject().get("method").getAsString());
        assertFalse(targets.getAsJsonArray("targets").get(0).getAsJsonObject().getAsJsonObject("operations").get("read").getAsBoolean());

        JsonObject openData = new JsonObject();
        openData.addProperty("method", "pom");
        openData.addProperty("targetId", "elite");
        openData.addProperty("address", 11);
        JsonObject opened = call(coordinator, "programming.open", "control", openData);

        JsonObject write = new JsonObject();
        write.addProperty("sessionId", opened.get("sessionId").getAsString());
        write.addProperty("cv", 3);
        write.addProperty("value", 8);
        JsonObject writeResult = call(coordinator, "programming.write", "control", write);
        assertEquals("acknowledged", writeResult.get("status").getAsString());
        assertFalse(writeResult.get("status").getAsString().equals("verified"));
    }

    @Test
    void secondOpenIsBusyAndMissingProgrammerOmitsTheMethod() {
        FakeProgrammer programmer = new FakeProgrammer(true, true, 1);
        ProgrammingCoordinator coordinator = coordinator(
                station("elite", programmer, null),
                station("bare", null, null));
        JsonObject targets = call(coordinator, "programming.targets", "control", new JsonObject());
        assertEquals(1, targets.getAsJsonArray("targets").size());

        JsonObject openData = new JsonObject();
        openData.addProperty("method", "service-mode");
        openData.addProperty("targetId", "elite");
        call(coordinator, "programming.open", "control", openData);
        JsonObject second = call(coordinator, "programming.open", "other", openData);
        assertEquals("failed", second.get("status").getAsString());
        assertTrue(second.get("message").getAsString().contains("busy"));
    }

    @Test
    void clientDisconnectReleasesTheSession() {
        FakeProgrammer programmer = new FakeProgrammer(true, true, 1);
        ProgrammingCoordinator coordinator = coordinator(station("elite", programmer, null));
        JsonObject openData = new JsonObject();
        openData.addProperty("method", "service-mode");
        openData.addProperty("targetId", "elite");
        JsonObject opened = call(coordinator, "programming.open", "control", openData);
        coordinator.clientLeft("control");
        JsonObject read = new JsonObject();
        read.addProperty("sessionId", opened.get("sessionId").getAsString());
        read.addProperty("cv", 1);
        JsonObject readResult = call(coordinator, "programming.read", "control", read);
        assertEquals("failed", readResult.get("status").getAsString());
        assertTrue(programmer.closed);
    }

    private static JsonObject call(ProgrammingCoordinator coordinator, String type, String source, JsonObject data) {
        AtomicReference<JsonObject> ref = new AtomicReference<>();
        coordinator.handle(type, "req", source, data, ref::set);
        return ref.get();
    }

    private static ProgrammingCoordinator coordinator(Station... stations) {
        List<ProgrammingCoordinator.Station> rows = new ArrayList<>();
        for (Station station : stations) {
            rows.add(station);
        }
        return new ProgrammingCoordinator(() -> rows);
    }

    private static Station station(String id, FakeProgrammer service, FakeProgrammer ops) {
        return new Station(id, service, ops);
    }

    private static final class Station implements ProgrammingCoordinator.Station {
        final String id;
        final FakeProgrammer service;
        final FakeProgrammer ops;

        Station(String id, FakeProgrammer service, FakeProgrammer ops) {
            this.id = id;
            this.service = service;
            this.ops = ops;
        }

        @Override
        public String id() {
            return id;
        }

        @Override
        public String label() {
            return id;
        }

        @Override
        public boolean connected() {
            return true;
        }

        @Override
        public CvProgrammer openService() {
            return service;
        }

        @Override
        public boolean opsAvailable() {
            return ops != null;
        }

        @Override
        public CvProgrammer openOps(int address, boolean longAddress) {
            return ops;
        }
    }

    private static final class FakeProgrammer implements CvProgrammer {
        final boolean canRead;
        final boolean canWrite;
        int value;
        boolean closed;

        FakeProgrammer(boolean canRead, boolean canWrite, int value) {
            this.canRead = canRead;
            this.canWrite = canWrite;
            this.value = value;
        }

        @Override
        public boolean canRead() {
            return canRead;
        }

        @Override
        public boolean canWrite() {
            return canWrite;
        }

        @Override
        public void readCv(int cv, Callback callback) {
            if (!canRead) {
                callback.onResult("failed", null, "Read not supported");
                return;
            }
            callback.onResult("verified", value, null);
        }

        @Override
        public void writeCv(int cv, int value, Callback callback) {
            if (!canWrite) {
                callback.onResult("failed", null, "Write not supported");
                return;
            }
            this.value = value;
            callback.onResult("acknowledged", null, null);
        }

        @Override
        public void close() {
            closed = true;
        }
    }
}
