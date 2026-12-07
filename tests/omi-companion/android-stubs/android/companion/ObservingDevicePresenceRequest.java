package android.companion;
public final class ObservingDevicePresenceRequest {
    private final int id;
    private ObservingDevicePresenceRequest(int value) { id = value; }
    public int getAssociationId() { return id; }
    public static final class Builder {
        private int id = -1;
        public Builder setAssociationId(int value) { id = value; return this; }
        public ObservingDevicePresenceRequest build() { return new ObservingDevicePresenceRequest(id); }
    }
}
