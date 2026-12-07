package android.content;
import java.util.HashMap;
public class Intent {
    private String action;
    public final Class<?> testTarget;
    private final HashMap<String,String> extras = new HashMap<>();
    public Intent() { testTarget = null; }
    public Intent(Context ignored, Class<?> target) { testTarget = target; }
    public Intent setAction(String value) { action=value; return this; }
    public String getAction() { return action; }
    public Intent putExtra(String key, String value) { extras.put(key,value); return this; }
    public String getStringExtra(String key) { return extras.get(key); }
}
