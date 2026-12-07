package android.database;
public interface Cursor extends AutoCloseable {
    boolean moveToFirst();
    int getCount();
    int getColumnCount();
    String[] getColumnNames();
    String getString(int column);
    long getLong(int column);
    boolean isNull(int column);
    void close();
}
