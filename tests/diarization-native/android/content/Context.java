package android.content;
import android.content.res.AssetManager;
import java.io.File;
/** HOST TEST ONLY. No model or JNI stubs: supplies real on-disk public assets. */
public final class Context {
    private final File root;
    private final AssetManager assets;
    public Context(File privateRoot, File assetRoot) { root=privateRoot; assets=new AssetManager(assetRoot); }
    public File getNoBackupFilesDir() { return root; }
    public AssetManager getAssets() { return assets; }
}
