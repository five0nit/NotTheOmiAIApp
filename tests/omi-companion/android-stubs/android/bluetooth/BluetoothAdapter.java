package android.bluetooth;
public class BluetoothAdapter {
    public static boolean checkBluetoothAddress(String value) {
        return value != null && value.matches("[0-9A-F]{2}(:[0-9A-F]{2}){5}");
    }
}
