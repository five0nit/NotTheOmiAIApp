package android.content;

import java.io.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** Failed commit mutates memory first, like Android; disk survives fixture JVMs. */
public class SharedPreferences {
    public static final Map<String,String> values = new ConcurrentHashMap<>();
    public static final Map<String,Object> booleans = new ConcurrentHashMap<>();
    public static boolean failCommits, throwCommits;
    public static int commits;
    static { reloadDisk(); }
    public String getString(String key, String fallback) { return values.getOrDefault(key, fallback); }
    public boolean getBoolean(String key, boolean fallback) {
        Object value = booleans.get(key); return value == null ? fallback : (Boolean)value;
    }
    private static File disk() {
        return new File(System.getProperty("omi.fixture.dir"), "preferences.properties");
    }
    public static void reloadDisk() {
        values.clear(); booleans.clear();
        File file = disk(); if (!file.isFile()) return;
        Properties data = new Properties();
        try (FileInputStream input = new FileInputStream(file)) { data.load(input); }
        catch (IOException failure) { throw new AssertionError(failure); }
        for (String key : data.stringPropertyNames()) {
            if (key.startsWith("boolean:")) booleans.put(key.substring(8), Boolean.parseBoolean(data.getProperty(key)));
            else values.put(key.substring(7), data.getProperty(key));
        }
    }
    public Editor edit() { return new Editor(); }
    public static final class Editor {
        private final Map<String,Object> pending = new HashMap<>();
        public Editor putBoolean(String key, boolean value) { pending.put(key, value); return this; }
        public Editor putString(String key, String value) { pending.put(key, value); return this; }
        public void apply() { commit(); }
        public boolean commit() {
            commits++;
            pending.forEach((key,value) -> {
                if (value instanceof Boolean) booleans.put(key, value);
                else if (value == null) values.remove(key);
                else values.put(key, (String)value);
            });
            if (throwCommits) throw new IllegalStateException("injected commit failure");
            if (failCommits) return false;
            Properties data = new Properties();
            values.forEach((key,value) -> data.setProperty("string:" + key, value));
            booleans.forEach((key,value) -> data.setProperty("boolean:" + key, value.toString()));
            try (FileOutputStream output = new FileOutputStream(disk())) { data.store(output, "fixture only"); }
            catch (IOException failure) { throw new AssertionError(failure); }
            return true;
        }
    }
}
