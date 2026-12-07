package android.net;
public final class MacAddress {
    private final String value;
    private MacAddress(String value) { this.value = value; }
    public static MacAddress fromString(String value) { return new MacAddress(value); }
    @Override public String toString() { return value; }
}
