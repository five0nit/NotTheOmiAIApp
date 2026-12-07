package android.content;

/** Shared capture/BLE boundary; string and typed lookup use the same power owner. */
public class Context {
    public static final int MODE_PRIVATE = 0;
    public static final String BLUETOOTH_SERVICE = "bluetooth", POWER_SERVICE = "power";
    public static String denied;
    public static final java.util.Set<String> checked = java.util.concurrent.ConcurrentHashMap.newKeySet();
    public final android.bluetooth.BluetoothAdapter adapter = new android.bluetooth.BluetoothAdapter();
    public final android.os.PowerManager power = new android.os.PowerManager();
    private final android.bluetooth.BluetoothManager bluetooth = new android.bluetooth.BluetoothManager(adapter);

    public int checkSelfPermission(String permission) {
        checked.add(permission); return permission.equals(denied) ? -1 : 0;
    }
    public SharedPreferences getSharedPreferences(String name, int mode) {
        if (!name.equals("omi")) throw new AssertionError("prefs");
        return new SharedPreferences();
    }
    public Context getApplicationContext() { return this; }
    public java.io.File getNoBackupFilesDir() { return new java.io.File(System.getProperty("omi.fixture.dir"), "no-backup"); }
    public static Intent serviceIntent;
    public static boolean failStartService, nullStartService;
    public static int foregroundServiceStarts;
    public static boolean failForegroundService;
    public Object startForegroundService(Intent intent) {
        if (failForegroundService) throw new IllegalStateException("fixture foreground start denied");
        foregroundServiceStarts++; serviceIntent = intent; return new Object();
    }
    public Object startService(Intent intent) {
        if (failStartService) throw new IllegalStateException("fixture service start denied");
        if (nullStartService) return null;
        serviceIntent = intent; return new Object();
    }
    public Object getSystemService(String name) {
        if (POWER_SERVICE.equals(name)) return power;
        if (BLUETOOTH_SERVICE.equals(name)) return bluetooth;
        return null;
    }
    public <T> T getSystemService(Class<T> type) {
        if (type == android.os.PowerManager.class) return type.cast(power);
        if (type == android.bluetooth.BluetoothManager.class) return type.cast(bluetooth);
        try { return type.getDeclaredConstructor().newInstance(); }
        catch (Exception failure) { throw new RuntimeException(failure); }
    }
    public android.content.pm.PackageManager getPackageManager() { return new android.content.pm.PackageManager(); }
    public String getPackageName() { return "app.nottheomi.ai"; }
}
