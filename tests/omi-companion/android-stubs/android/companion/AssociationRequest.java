package android.companion;
import java.util.ArrayList;
import java.util.List;
public final class AssociationRequest {
    public final List<DeviceFilter<?>> testFilters = new ArrayList<>();
    private boolean single, selfManaged;
    private String profile;
    public boolean isSingleDevice() { return single; }
    public boolean isSelfManaged() { return selfManaged; }
    public String getDeviceProfile() { return profile; }
    public static final class Builder {
        private final AssociationRequest request = new AssociationRequest();
        public Builder addDeviceFilter(DeviceFilter<?> filter) { request.testFilters.add(filter); return this; }
        public Builder setSingleDevice(boolean value) { request.single = value; return this; }
        public Builder setSelfManaged(boolean value) { request.selfManaged = value; return this; }
        public Builder setDeviceProfile(String value) { request.profile = value; return this; }
        public AssociationRequest build() { return request; }
    }
}
