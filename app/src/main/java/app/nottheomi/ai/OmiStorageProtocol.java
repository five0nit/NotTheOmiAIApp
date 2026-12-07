package app.nottheomi.ai;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/** Strict, Android-free Omi CV1 ring wire protocol.
 * Selectively adapted from BasedHardware/omi (MIT), copyright 2024 Based Hardware
 * Contributors, commit 3f98d03e8b95b6cba1b4458b2d467afad444a332:
 * app/lib/services/devices/ring_protocol.dart and omi/firmware/omi/src/lib/core/storage.c.
 * Only INFO and bounded READ are encodable. No reclaim/custody/clear commands.
 */
public final class OmiStorageProtocol {
    public static final int RECORD_BYTES = 444, MAX_RECORDS = 1024;
    public static final int MIN_INFO_MTU = 44;
    private OmiStorageProtocol() {}

    public static boolean ringFirmware(String model, String firmware, String hardware) {
        // Pinned source-build identity, not a semantic-version threshold. Unknown
        // and future firmware stay unsupported even if they share service UUIDs.
        return "Omi CV 1".equals(model) && "5.0".equals(hardware) && "3.0.24".equals(firmware);
    }
    public static String identity(byte[] bytes) {
        require(bytes != null && bytes.length > 0 && bytes.length <= 64, "Missing device identity");
        for (byte b : bytes) require((b & 255) >= 32 && (b & 255) <= 126, "Invalid device identity");
        return new String(bytes, java.nio.charset.StandardCharsets.US_ASCII);
    }
    public static final class Status {
        public final long usedBytes, unreadPackets, freeBytes, rtcValid;
        private Status(ByteBuffer b) {
            usedBytes = uint(b.getInt()); unreadPackets = uint(b.getInt());
            freeBytes = uint(b.getInt()); rtcValid = uint(b.getInt());
            require(rtcValid <= 1, "Invalid storage clock flag");
        }
    }
    public static Status status(byte[] value) {
        require(value != null && value.length == 16, "Invalid storage status length");
        return new Status(ByteBuffer.wrap(value).order(ByteOrder.LITTLE_ENDIAN));
    }
    public static final class Info {
        public final long readSequence, writeSequence, capacityPackets, droppedPackets;
        public final int packetSize, capabilities, contractVersion;
        public final Long ringId;
        private Info(byte[] value) {
            ByteBuffer b = ByteBuffer.wrap(value).order(ByteOrder.BIG_ENDIAN); b.get();
            readSequence = nonnegative(b.getLong()); writeSequence = nonnegative(b.getLong());
            capacityPackets = uint(b.getInt()); droppedPackets = nonnegative(b.getLong());
            packetSize = b.getShort() & 65535;
            capabilities = value.length >= 32 ? b.get() & 255 : 0;
            contractVersion = value.length >= 33 ? b.get() & 255 : 0;
            ringId = value.length == 41 ? b.getLong() : null; // opaque u64 bit pattern
            require(packetSize == RECORD_BYTES && capacityPackets > 0 && writeSequence >= readSequence
                && writeSequence - readSequence <= capacityPackets, "Invalid ring geometry");
        }
        /** Older 3.0.20-era builds auto-advance after BLE sends, even on READ.
         * The audited v1 app-owned-reclaim contract advertises all four bits and
         * a ring identity. This gate excludes download-driven reclamation;
         * INFO/READ may still flush pending writes or repair overwritten slots.
         * Do NOT send CUSTODY_ENABLE to try to change semantics. */
        public boolean nonReclaimingContract() {
            return contractVersion == 1 && capabilities == 15 && ringId != null && ringId != 0;
        }
    }
    public static Info info(byte[] value) {
        require(value != null && (value.length == 31 || value.length == 32 || value.length == 33 || value.length == 41)
            && value[0] == 2, "Invalid ring INFO");
        return new Info(value);
    }
    public static byte[] infoCommand() { return new byte[]{0x10}; }
    public static byte[] readCommand(long startSequence, int count) {
        bounds(startSequence, count);
        return ByteBuffer.allocate(13).order(ByteOrder.BIG_ENDIAN).put((byte)0x11).putLong(startSequence).putInt(count).array();
    }
    private static void bounds(long start, int count) {
        require(start >= 0 && count > 0 && count <= MAX_RECORDS && start <= Long.MAX_VALUE - count, "Invalid bounded read range");
    }
    private static long uint(int value) { return value & 0xffffffffL; }
    private static long nonnegative(long value) { require(value >= 0, "Ring counter exceeds supported range"); return value; }
    private static void require(boolean ok, String message) { if (!ok) throw new IllegalArgumentException(message); }

    /** One strictly bounded transfer, including notifications received before ATT ACK.
     * DATA has no sequence/checksum: BLE ordering is required; extra bytes and
     * duplicate BEGIN/DONE are rejected. Payload equality is NOT a duplicate test
     * (consecutive silence records may legitimately be identical). */
    public static final class Transfer {
        public final long startSequence;
        public final int count;
        private final byte[] bytes;
        private int received;
        private boolean began, ack, done, failed;
        public Transfer(long startSequence, int count) {
            bounds(startSequence, count); this.startSequence = startSequence; this.count = count;
            bytes = new byte[count * RECORD_BYTES];
        }
        public void accept(byte[] value) {
            try {
                require(!done && !failed && value != null && value.length > 0, "Late or empty storage notification");
                ByteBuffer b = ByteBuffer.wrap(value).order(ByteOrder.BIG_ENDIAN); int opcode = b.get() & 255;
                if (opcode == 1) {
                    require(value.length == 2 && !ack && !began && b.get() == 0, "Storage command rejected or duplicate ACK"); ack = true;
                } else if (opcode == 5) {
                    require(value.length == 13 && !began && b.getLong() == startSequence && uint(b.getInt()) == count,
                        "Storage READ_BEGIN range mismatch"); began = true;
                } else if (opcode == 3) {
                    require(began && value.length > 1 && value.length - 1 <= bytes.length - received, "Storage DATA outside bounded read");
                    System.arraycopy(value, 1, bytes, received, value.length - 1); received += value.length - 1;
                } else if (opcode == 4) {
                    require(value.length == 10 && began && b.get() == 0 && b.getLong() == startSequence + count
                        && received == bytes.length, "Storage DONE incomplete or mismatched"); done = true;
                } else throw new IllegalArgumentException("Unexpected storage notification");
            } catch (RuntimeException e) { failed = true; Arrays.fill(bytes, (byte)0); throw e; }
        }
        public boolean complete() { return done && !failed; }
        public byte[] records() { require(complete(), "Storage transfer not complete"); return bytes.clone(); }
        public void discard() { Arrays.fill(bytes, (byte)0); failed = true; }
    }
}
