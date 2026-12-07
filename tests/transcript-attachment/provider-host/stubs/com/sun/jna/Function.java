package com.sun.jna;

import android.os.ParcelFileDescriptor;
import android.system.OsConstants;
import java.util.ArrayList;
import java.util.List;

/** Controls syscall returns while executing the unchanged production bridge. */
public final class Function {
    public static volatile int failCommand = -1;
    public static volatile boolean failInvoke;
    public static final List<int[]> calls = new ArrayList<>();
    public int invokeInt(Object[] arguments) {
        if (arguments.length != 3) throw new AssertionError("Expected three fcntl int arguments");
        for (Object argument : arguments) {
            if (!(argument instanceof Integer)) throw new AssertionError("Expected ABI int arguments");
        }
        int fd = (Integer) arguments[0], command = (Integer) arguments[1], flags = (Integer) arguments[2];
        calls.add(new int[]{fd, command, flags});
        if (failInvoke) throw new IllegalArgumentException("synthetic private native invocation failure");
        ParcelFileDescriptor writer = ParcelFileDescriptor.hostWriter(fd);
        if (command == failCommand) return -1;
        if (command == OsConstants.F_GETFL) {
            if (flags != 0) throw new AssertionError("F_GETFL unused argument must be zero");
            return writer.hostFlags;
        }
        if (command != OsConstants.F_SETFL) throw new AssertionError("Unexpected fcntl command");
        writer.hostFlags = flags;
        writer.hostNonblocking = (flags & OsConstants.O_NONBLOCK) != 0;
        return 0;
    }
}
