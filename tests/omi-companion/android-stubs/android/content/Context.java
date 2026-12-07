package android.content;
import android.companion.CompanionDeviceManager;
import android.content.pm.PackageManager;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
public class Context {
    public static final int MODE_PRIVATE=0;
    public static Environment test = new Environment();
    public static final class Environment {
        public final Map<String,MemoryPreferences> preferences = new HashMap<>();
        public CompanionDeviceManager manager = new CompanionDeviceManager();
        public final PackageManager packages = new PackageManager();
        public final List<String> log = new ArrayList<>();
        public final List<Intent> foreground = new ArrayList<>();
        public RuntimeException startFailure;
        public boolean startReturnsNull;
        public int foregroundAttempts, forbiddenCalls;
    }
    public SharedPreferences getSharedPreferences(String name, int mode) { return test.preferences.computeIfAbsent(name, n -> new MemoryPreferences()); }
    public PackageManager getPackageManager() { return test.packages; }
    public <T> T getSystemService(Class<T> type) { return type == CompanionDeviceManager.class ? type.cast(test.manager) : null; }
    public ComponentName startForegroundService(Intent intent) {
        test.log.add("foreground:"+intent.getAction()); test.foregroundAttempts++;
        if(test.startFailure != null) throw test.startFailure;
        if(test.startReturnsNull) return null;
        test.foreground.add(intent);
        return new ComponentName("app.nottheomi.ai", "OmiCaptureService");
    }
    public ComponentName startService(Intent intent) { test.forbiddenCalls++; throw new AssertionError("non-foreground start forbidden"); }
    public boolean stopService(Intent intent) { test.forbiddenCalls++; throw new AssertionError("capture/standby stop forbidden"); }
}
