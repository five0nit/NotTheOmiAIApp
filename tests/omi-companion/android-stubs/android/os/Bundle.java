package android.os;
import java.util.HashMap;
public class Bundle {
    private final HashMap<String,Object> values = new HashMap<>();
    public String getString(String key, String fallback) { return (String) values.getOrDefault(key, fallback); }
    public boolean getBoolean(String key, boolean fallback) { return (Boolean) values.getOrDefault(key, fallback); }
    public void putString(String key, String value) { values.put(key, value); }
    public void putBoolean(String key, boolean value) { values.put(key, value); }
}
