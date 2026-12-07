package android.bluetooth.le;
public final class ScanFilter {
    private final String address;
    private ScanFilter(String value) { address = value; }
    public String getDeviceAddress() { return address; }
    public static final class Builder {
        private String address;
        public Builder setDeviceAddress(String value) { address = value; return this; }
        public ScanFilter build() { return new ScanFilter(address); }
    }
}
