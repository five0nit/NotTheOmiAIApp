package android.content;
public final class ComponentName {
    private final String pkg, name;
    public ComponentName(String pkg, String name) { this.pkg = pkg; this.name = name; }
    public String getPackageName() { return pkg; }
    public String getClassName() { return name; }
    @Override public boolean equals(Object other) {
        return other instanceof ComponentName && pkg.equals(((ComponentName) other).pkg) && name.equals(((ComponentName) other).name);
    }
    @Override public int hashCode() { return 31 * pkg.hashCode() + name.hashCode(); }
}
