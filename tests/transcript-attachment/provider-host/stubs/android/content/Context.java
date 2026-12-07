package android.content;

import android.net.Uri;
import android.content.pm.PackageManager;
import java.io.File;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** Only cache location, exact read grants, and revocations are modeled. */
public class Context {
    private final File cache;
    public final Set<Uri> reads = ConcurrentHashMap.newKeySet();
    public final Set<Uri> revoked = ConcurrentHashMap.newKeySet();
    public Context(File cache) { this.cache = cache; }
    public Context getApplicationContext() { return this; }
    public File getCacheDir() { return cache; }
    public String getPackageName() { return "app.nottheomi.ai.host"; }
    public int checkUriPermission(Uri uri, int pid, int uid, int flags) {
        return flags == Intent.FLAG_GRANT_READ_URI_PERMISSION && reads.contains(uri) ? 0 : -1;
    }
    public void revokeUriPermission(Uri uri, int flags) {
        if (flags != Intent.FLAG_GRANT_READ_URI_PERMISSION) throw new AssertionError("Unexpected revoke flags");
        reads.remove(uri); revoked.add(uri);
    }
    public PackageManager getPackageManager() { throw new AssertionError("UI/package discovery is outside this host suite"); }
}
