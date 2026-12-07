package android.content;
import android.net.Uri;
public final class ClipData {
    private final ClipDescription description;
    private final Item item;
    public ClipData(CharSequence label, String[] types, Item item) { description = new ClipDescription(label, types); this.item = item; }
    public ClipDescription getDescription() { return description; }
    public int getItemCount() { return 1; }
    public Item getItemAt(int index) { if (index != 0) throw new IndexOutOfBoundsException(); return item; }
    public static final class Item {
        private final Uri uri;
        public Item(Uri uri) { this.uri = uri; }
        public Uri getUri() { return uri; }
        public CharSequence getText() { return null; }
    }
}
