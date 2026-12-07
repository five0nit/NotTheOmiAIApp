package android.companion;
import android.bluetooth.le.ScanFilter;
public final class BluetoothLeDeviceFilter implements DeviceFilter<Object> {
    public final ScanFilter testScanFilter;
    private BluetoothLeDeviceFilter(ScanFilter value) { testScanFilter = value; }
    public static final class Builder {
        private ScanFilter scan;
        public Builder setScanFilter(ScanFilter value) { scan = value; return this; }
        public BluetoothLeDeviceFilter build() { return new BluetoothLeDeviceFilter(scan); }
    }
}
