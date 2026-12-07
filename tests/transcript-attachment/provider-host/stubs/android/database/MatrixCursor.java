package android.database;
import java.util.ArrayList;
import java.util.List;
public final class MatrixCursor implements Cursor {
    private final String[] columns;
    private final List<Object[]> rows = new ArrayList<>();
    private int position = -1;
    public MatrixCursor(String[] columns, int capacity) { this.columns = columns.clone(); }
    public void addRow(Object[] values) {
        if (values.length != columns.length) throw new IllegalArgumentException("Column count");
        rows.add(values.clone());
    }
    public boolean moveToFirst() { position = 0; return !rows.isEmpty(); }
    public int getCount() { return rows.size(); }
    public int getColumnCount() { return columns.length; }
    public String[] getColumnNames() { return columns.clone(); }
    public String getString(int column) { Object value = rows.get(position)[column]; return value == null ? null : value.toString(); }
    public long getLong(int column) {
        Object value = rows.get(position)[column];
        if (value == null) return 0;
        return value instanceof Number ? ((Number) value).longValue() : Long.parseLong(value.toString());
    }
    public boolean isNull(int column) { return rows.get(position)[column] == null; }
    public void close() { }
}
