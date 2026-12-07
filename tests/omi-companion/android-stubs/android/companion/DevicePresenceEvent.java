package android.companion;
import android.os.ParcelUuid;
public final class DevicePresenceEvent {
    public static final int EVENT_BLE_APPEARED=0, EVENT_BLE_DISAPPEARED=1,
        EVENT_BT_CONNECTED=2, EVENT_BT_DISCONNECTED=3,
        EVENT_SELF_MANAGED_APPEARED=4, EVENT_SELF_MANAGED_DISAPPEARED=5;
    private final int id, event;
    public DevicePresenceEvent(int id, int event, ParcelUuid ignored) { this.id=id; this.event=event; }
    public int getAssociationId() { return id; }
    public int getEvent() { return event; }
}
