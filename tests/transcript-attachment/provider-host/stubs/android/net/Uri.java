package android.net;

/** Exact-string URI identity double; deliberately does not normalize tampering. */
public final class Uri {
    private final String value;
    private Uri(String value) { this.value = value; }
    public static Uri parse(String value) { return new Uri(value); }
    @Override public String toString() { return value; }
    @Override public boolean equals(Object other) { return other instanceof Uri && value.equals(((Uri) other).value); }
    @Override public int hashCode() { return value.hashCode(); }
    public static final class Builder {
        private String scheme, authority;
        private final StringBuilder path = new StringBuilder();
        public Builder scheme(String value) { scheme = value; return this; }
        public Builder authority(String value) { authority = value; return this; }
        public Builder appendPath(String value) { path.append('/').append(value); return this; }
        public Uri build() { return parse(scheme + "://" + authority + path); }
    }
}
