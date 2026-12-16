package cc.panelsd.connect.daemon;

import cc.panelsd.connect.core.ThrottleSession;
import cc.panelsd.connect.core.events.DccEvent;
import cc.panelsd.connect.core.events.DccEventListener;
import cc.panelsd.connect.core.events.DccEventType;
import cc.panelsd.connect.daemon.DccThrottleService;
import com.google.gson.JsonObject;
import java.io.IOException;
import jmri.Throttle;

/** Publishes command-station throttle changes as the original Connect throttle patch. */
public final class ThrottleEventBroadcaster implements DccEventListener {
    private final JsonBroadcaster broadcaster;
    private final DccThrottleService throttleService;
    
    public ThrottleEventBroadcaster(JsonBroadcaster broadcaster, DccThrottleService throttleService) {
        this.broadcaster = broadcaster;
        this.throttleService = throttleService;
    }
    
    @Override
    public void onEvent(DccEvent event) {
        if (event.getType() != DccEventType.THROTTLE_UPDATED) {
            return;
        }
        
        var payload = event.getPayload();
        String propertyName = (String) payload.get("property");
        if (propertyName == null) {
            return;
        }
        
        // Get address and longAddress from payload
        Object addressObj = payload.get("address");
        Object longAddressObj = payload.get("longAddress");
        if (addressObj == null) {
            return;
        }
        
        int address = ((Number) addressObj).intValue();
        boolean longAddress = longAddressObj != null && ((Boolean) longAddressObj);
        
        // Find the throttle session to get the throttle ID
        ThrottleSession session = null;
        for (ThrottleSession s : throttleService.getThrottles()) {
            if (s.getAddress() == address && s.isLongAddress() == longAddress) {
                session = s;
                break;
            }
        }
        
        // If throttle doesn't exist, try to create it (controller opened a throttle)
        // Note: If the controller is already controlling this throttle, opening it will fail
        // with "in use" error. In that case, we skip tracking it since the controller has control.
        boolean throttleJustCreated = false;
        if (session == null) {
            try {
                String throttleId = throttleService.openThrottle(null, address, longAddress);
                session = throttleService.getThrottle(throttleId);
                if (session == null) {
                    // Failed to create throttle, skip broadcast
                    return;
                }
                throttleJustCreated = true;
            } catch (IOException e) {
                // Throttle creation failed - likely because controller is already controlling it
                // ("address in use"). We can't track throttles that are directly controlled
                // by the controller without our session, so skip the broadcast.
                // The console will still show the controller's messages.
                return;
            }
        }
        
        // Build throttle ID
        String throttleId = session.getConnectionId() + ":" + address + ":" + longAddress;
        
        // Convert property change to WebSocket patch format
        JsonObject patch = new JsonObject();
        patch.addProperty("type", "throttle");
        patch.addProperty("method", "patch");
        JsonObject data = new JsonObject();
        data.addProperty("throttle", throttleId);
        data.addProperty("address", address);
        data.addProperty("longAddress", longAddress);
        
        // If throttle was just created, include opened flag
        if (throttleJustCreated) {
            data.addProperty("opened", true);
        }
        
        Object newValue = payload.get("newValue");
        
        // Map JMRI property names to WebSocket field names
        if (propertyName.equals(Throttle.SPEEDSETTING)) {
            if (newValue instanceof Number) {
                data.addProperty("speed", ((Number) newValue).floatValue());
                // Always include direction when speed is included
                data.addProperty("forward", session.getDirection());
            }
        } else if (propertyName.equals(Throttle.ISFORWARD)) {
            if (newValue instanceof Boolean) {
                data.addProperty("forward", ((Boolean) newValue));
            }
        } else if (propertyName.startsWith("F") && !propertyName.endsWith("Momentary")) {
            // Function change (F0, F1, F2, etc.) - send as functions object
            String funcPart = propertyName.substring(1);
            if (funcPart.matches("\\d+")) {
                try {
                    int funcNum = Integer.parseInt(funcPart);
                    if (newValue instanceof Boolean) {
                        JsonObject functions = new JsonObject();
                        functions.addProperty(String.valueOf(funcNum), ((Boolean) newValue));
                        data.add("functions", functions);
                    }
                } catch (NumberFormatException e) {
                    // Not a valid function number, skip
                    return;
                }
            } else {
                // Not a function property we care about
                return;
            }
        } else {
            // Not a property we broadcast (e.g., Momentary functions)
            return;
        }
        
        patch.add("data", data);
        broadcaster.broadcast(patch);
    }
}