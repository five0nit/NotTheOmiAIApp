package com.sun.jna;

/** Explicit host boundary double: no JNA loading or native call occurs. */
public final class NativeLibrary {
    private static final NativeLibrary LIBC = new NativeLibrary();
    public static volatile boolean failLoad, failSymbol;
    public static NativeLibrary getInstance(String name) {
        if (!"c".equals(name)) throw new AssertionError("Only libc may be loaded");
        if (failLoad) throw new UnsatisfiedLinkError("synthetic private library failure");
        return LIBC;
    }
    public Function getFunction(String name) {
        if (!"fcntl".equals(name)) throw new AssertionError("Only fcntl may be resolved");
        if (failSymbol) throw new UnsatisfiedLinkError("synthetic private symbol failure");
        return new Function();
    }
}
