package android.content;
import android.net.Uri;
import java.util.HashMap;
import java.util.Map;

/** Value container, not Android intent resolution or permission delivery. */
public class Intent {
    public static final String ACTION_SEND = "android.intent.action.SEND", ACTION_SENDTO = "android.intent.action.SENDTO";
    public static final String EXTRA_SUBJECT = "android.intent.extra.SUBJECT", EXTRA_TEXT = "android.intent.extra.TEXT", EXTRA_STREAM = "android.intent.extra.STREAM";
    public static final int FLAG_GRANT_READ_URI_PERMISSION = 1, FLAG_GRANT_WRITE_URI_PERMISSION = 2;
    public static final int FLAG_GRANT_PERSISTABLE_URI_PERMISSION = 64, FLAG_GRANT_PREFIX_URI_PERMISSION = 128;
    private final String action;
    private String type, pkg;
    private Uri data;
    private ComponentName component;
    private ClipData clip;
    private int flags;
    private final Map<String, Object> extras = new HashMap<>();
    public Intent(String action) { this.action = action; }
    public Intent(String action, Uri data) { this(action); this.data = data; }
    public Intent setType(String value) { type = value; return this; }
    public Intent setPackage(String value) { pkg = value; return this; }
    public Intent setComponent(ComponentName value) { component = value; return this; }
    public Intent putExtra(String key, String value) { extras.put(key, value); return this; }
    public Intent putExtra(String key, Uri value) { extras.put(key, value); return this; }
    public Intent addFlags(int value) { flags |= value; return this; }
    public void setClipData(ClipData value) { clip = value; }
    public String getAction() { return action; }
    public String getType() { return type; }
    public String getPackage() { return pkg; }
    public Uri getData() { return data; }
    public ComponentName getComponent() { return component; }
    public ClipData getClipData() { return clip; }
    public int getFlags() { return flags; }
    public Object getExtra(String key) { return extras.get(key); }
    public Map<String, Object> hostExtras() { return Map.copyOf(extras); }
}
