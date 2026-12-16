package cc.panelsd.connect.daemon;

import cc.panelsd.connect.core.events.DccEvent;
import cc.panelsd.connect.core.events.DccEventListener;
import cc.panelsd.connect.core.impl.DccIoServiceImpl;
import com.google.gson.Gson;
import com.google.gson.JsonObject;
import org.java_websocket.client.WebSocketClient;

/**
 * Publishes JMRI-side events onto the Connect WebSocket (legacy + envelope).
 */
public final class ConnectAdapterEventBridge implements DccEventListener {

    private final ConnectAdapterClient client;
    private final Gson gson = new Gson();

    public ConnectAdapterEventBridge(ConnectAdapterClient client) {
        this.client = client;
    }

  public static void wire(DccIoServiceImpl service, ConnectAdapterClient client) {
        ConnectAdapterEventBridge bridge = new ConnectAdapterEventBridge(client);
        service.getEventBus().addListener(bridge);
    }

    @Override
    public void onEvent(DccEvent event) {
        if (client == null || !client.isOpen()) {
            return;
        }
        JsonObject frame = new JsonObject();
        frame.addProperty("protocol", 1);
        frame.addProperty("category", "event");
        frame.addProperty("type", "dcc." + event.getType().name().toLowerCase());
        JsonObject data = new JsonObject();
        if (event.getPayload() != null) {
            data.add("payload", gson.toJsonTree(event.getPayload()));
        }
        frame.add("data", data);
        client.send(frame.toString());

        JsonObject legacy = new JsonObject();
        legacy.addProperty("type", "status");
        legacy.addProperty("method", "patch");
        legacy.add("data", data);
        client.send(legacy.toString());
    }
}