package android.content;
public final class ClipDescription {
    private final CharSequence label;
    private final String[] types;
    public ClipDescription(CharSequence label, String[] types) { this.label = label; this.types = types.clone(); }
    public int getMimeTypeCount() { return types.length; }
    public String getMimeType(int index) { return types[index]; }
    public CharSequence getLabel() { return label; }
}
