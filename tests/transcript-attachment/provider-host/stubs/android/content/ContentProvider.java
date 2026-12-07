package android.content;
import android.database.Cursor;
import android.net.Uri;
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;
import java.io.FileNotFoundException;

/** Direct invocation only: no Binder transport or Android lifecycle emulation. */
public abstract class ContentProvider {
    private Context context;
    public void attachHostContext(Context value) { context = value; }
    public Context getContext() { return context; }
    public abstract boolean onCreate();
    public abstract String getType(Uri uri);
    public abstract Cursor query(Uri uri, String[] projection, String selection, String[] args, String sort);
    public abstract Uri insert(Uri uri, ContentValues values);
    public abstract int update(Uri uri, ContentValues values, String selection, String[] args);
    public abstract int delete(Uri uri, String selection, String[] args);
    public abstract ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException;
    public ParcelFileDescriptor openFile(Uri uri, String mode, CancellationSignal cancellation) throws FileNotFoundException {
        return openFile(uri, mode);
    }
}
