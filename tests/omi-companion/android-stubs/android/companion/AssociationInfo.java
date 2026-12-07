package android.companion;
import android.net.MacAddress;
public final class AssociationInfo {
    private final int id;
    private final MacAddress address;
    private final boolean self;
    // Test-only constructor: framework constructs real AssociationInfo objects.
    public AssociationInfo(int id, String address, boolean self) {
        this.id = id; this.address = address == null ? null : MacAddress.fromString(address); this.self = self;
    }
    public int getId() { return id; }
    public MacAddress getDeviceMacAddress() { return address; }
    boolean testSelfManaged() { return self; }
    public boolean isSelfManaged() {
        if (android.os.Build.VERSION.SDK_INT < 35) throw new AssertionError("isSelfManaged requires API 35");
        return self;
    }
}
