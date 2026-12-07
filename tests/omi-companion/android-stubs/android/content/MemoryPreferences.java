package android.content;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
public final class MemoryPreferences implements SharedPreferences {
    public final Map<String,Object> values = new HashMap<>();
    public boolean commitSucceeds = true;
    public RuntimeException readFailure, commitFailure;
    public String getString(String key, String fallback) {
        if(readFailure != null) throw readFailure;
        return (String) values.getOrDefault(key,fallback);
    }
    public boolean getBoolean(String key, boolean fallback) {
        if(readFailure != null) throw readFailure;
        return (Boolean) values.getOrDefault(key,fallback);
    }
    public Editor edit() { return new Editor() {
        private final Map<String,Object> pending = new HashMap<>();
        private final Set<String> removed = new HashSet<>();
        public Editor putString(String k,String v) { pending.put(k,v); return this; }
        public Editor putBoolean(String k,boolean v) { pending.put(k,v); return this; }
        public Editor remove(String k) { removed.add(k); return this; }
        public boolean commit() {
            // Android can update process memory even if persistence fails.
            removed.forEach(values::remove); values.putAll(pending);
            if(commitFailure != null) throw commitFailure;
            return commitSucceeds;
        }
    }; }
}
