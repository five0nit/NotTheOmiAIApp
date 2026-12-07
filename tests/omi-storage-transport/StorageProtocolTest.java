package app.nottheomi.ai;

import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Android-free, dependency-free tests of the actual OmiStorageProtocol implementation.
 * Run with javac/java; assertions are checked even without the JVM's -ea flag.
 *
 * Source boundaries: identity/version recognition alone is NOT read-only authorization.
 * Older firmware may advance READ; only extended INFO's app-owned-reclaim contract
 * grants nonReclaimingContract(). DATA is opaque: there is no sequence/checksum with which
 * to identify equal-payload duplicates or same-size reordering, and no record decoder
 * is exercised here. Tests reject structural duplicates and excess byte counts instead.
 * Wire ACK is optional before BEGIN; these tests do not model Android's ATT callbacks.
 * Reflection only checks bounded allocation and failure/discard buffer zeroization;
 * all protocol transitions are driven through the public production API.
 */
public final class StorageProtocolTest {
    private static int assertions;
    private static int groups;

    private StorageProtocolTest() {}

    public static void main(String[] args) {
        run("constants and exact command bytes", StorageProtocolTest::commands);
        run("strict identity and audited firmware family", StorageProtocolTest::identityAndFirmware);
        run("little-endian status and unsigned counters", StorageProtocolTest::status);
        run("big-endian INFO and supported layouts", StorageProtocolTest::infoLayouts);
        run("INFO malformed geometry and signed-u64 protection", StorageProtocolTest::invalidInfo);
        run("app-owned-reclaim capability/version/ring gates", StorageProtocolTest::contractGates);
        run("bounded READ and transfer constructor ranges", StorageProtocolTest::readBounds);
        run("fragmented opaque DATA and defensive copies", StorageProtocolTest::fragmentedTransfers);
        run("1024-record maximum and sequence upper boundary", StorageProtocolTest::maximumTransfer);
        run("ACK rejection, duplication and ordering", StorageProtocolTest::ackFailures);
        run("BEGIN rejection, duplication and ordering", StorageProtocolTest::beginFailures);
        run("DATA rejection, excess bytes and terminal failure", StorageProtocolTest::dataFailures);
        run("DONE rejection, duplication and ordering", StorageProtocolTest::doneFailures);
        run("partial discard and irreversible terminal state", StorageProtocolTest::discard);
        check(assertions > 100, "suite must execute more than 100 assertions");
        System.out.println("PASS StorageProtocolTest: " + assertions + " assertions in " + groups + " groups");
    }

    private static void commands() {
        equal(444, OmiStorageProtocol.RECORD_BYTES, "record size");
        equal(1024, OmiStorageProtocol.MAX_RECORDS, "record bound");
        equal(44, OmiStorageProtocol.MIN_INFO_MTU, "41-byte INFO plus ATT overhead");
        bytes(new byte[]{0x10}, OmiStorageProtocol.infoCommand(), "exact INFO command");
        byte[] command = OmiStorageProtocol.infoCommand();
        command[0] = 0;
        bytes(new byte[]{0x10}, OmiStorageProtocol.infoCommand(), "INFO command is a fresh array");
        bytes(new byte[]{0x11, 1, 2, 3, 4, 5, 6, 7, 8, 0, 0, 1, 2},
                OmiStorageProtocol.readCommand(0x0102030405060708L, 0x0102),
                "READ opcode/u64 start/u32 count are big endian");
        bytes(new byte[]{0x11, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1},
                OmiStorageProtocol.readCommand(0, 1), "minimum READ");
        bytes(new byte[]{0x11, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 4, 0},
                OmiStorageProtocol.readCommand(0, 1024), "maximum count READ");
        bytes(new byte[]{0x11, 0x7f, -1, -1, -1, -1, -1, -1, -2, 0, 0, 0, 1},
                OmiStorageProtocol.readCommand(Long.MAX_VALUE - 1, 1), "maximum safe start READ");
    }

    private static void identityAndFirmware() {
        check("Omi CV 1".equals(OmiStorageProtocol.identity(ascii("Omi CV 1"))), "ASCII identity");
        byte[] limit = new byte[64];
        Arrays.fill(limit, (byte)'X');
        equal(64, OmiStorageProtocol.identity(limit).length(), "64-byte identity accepted");
        check(" Omi CV 1 ".equals(OmiStorageProtocol.identity(ascii(" Omi CV 1 "))),
                "identity preserves whitespace rather than repairing it");
        rejects("null identity", () -> OmiStorageProtocol.identity(null));
        rejects("empty identity", () -> OmiStorageProtocol.identity(new byte[0]));
        rejects("overlong identity", () -> OmiStorageProtocol.identity(new byte[65]));
        for (int value = 0; value <= 255; value++) {
            final byte[] input = {(byte)value};
            if (value >= 32 && value <= 126) {
                equal(value, OmiStorageProtocol.identity(input).charAt(0), "printable ASCII " + value);
            } else {
                rejects("non-ASCII/control identity " + value, () -> OmiStorageProtocol.identity(input));
            }
        }
        rejects("embedded NUL identity", () -> OmiStorageProtocol.identity(new byte[]{'O', 0, 'm', 'i'}));
        rejects("UTF-8 identity", () -> OmiStorageProtocol.identity("Om\u00ed".getBytes(StandardCharsets.UTF_8)));
        for (String firmware : new String[]{"3.0.24"}) {
            check(OmiStorageProtocol.ringFirmware("Omi CV 1", firmware, "5.0"), "supported version " + firmware);
        }
        for (String firmware : new String[]{null, "", "3", "3.0", "3.0.0", "3.0.19", "2.999.999", "3.0.20", "3.0.21", "3.0.25", "3.0.999", "3.1.0", "3.999.999", "003.000.024",
                "4.0.0", "30.0.20", "999.999.999", "3.0000.20", "3.0.0020", "0003.0.20",
                "3.0.20.0", "v3.0.20", "+3.0.20", "-3.0.20", "3.-1.20", "3.0.-20", "3.0.20-beta",
                "3.0.20+build", " 3.0.20", "3.0.20 ", "3.0.20\n", "3.0.20\u0000", "3x0x20", "\uff13.0.20"}) {
            check(!OmiStorageProtocol.ringFirmware("Omi CV 1", firmware, "5.0"), "unsupported version " + firmware);
        }
        for (String model : new String[]{null, "", "Omi", "Omi CV1", "omi cv 1", "Omi CV 2", " Omi CV 1", "Omi CV 1 "}) {
            check(!OmiStorageProtocol.ringFirmware(model, "3.0.24", "5.0"), "exact model gate " + model);
        }
        for (String hardware : new String[]{null, "", "5", "5.00", "05.0", "4.0", "6.0", "5.0 ", " 5.0"}) {
            check(!OmiStorageProtocol.ringFirmware("Omi CV 1", "3.0.24", hardware), "exact hardware gate " + hardware);
        }
    }

    private static void status() {
        OmiStorageProtocol.Status value = OmiStorageProtocol.status(new byte[]{
                0x78, 0x56, 0x34, 0x12, -1, -1, -1, -1, 0, 0, 0, (byte)0x80, 1, 0, 0, 0});
        equal(0x12345678L, value.usedBytes, "status used bytes LE");
        equal(0xffffffffL, value.unreadPackets, "status unread uint32");
        equal(0x80000000L, value.freeBytes, "status free uint32 high bit");
        equal(1, value.rtcValid, "valid RTC");
        value = OmiStorageProtocol.status(new byte[16]);
        equal(0, value.usedBytes, "empty used");
        equal(0, value.unreadPackets, "empty unread");
        equal(0, value.freeBytes, "empty free");
        equal(0, value.rtcValid, "unset RTC");
        byte[] maximum = new byte[16];
        Arrays.fill(maximum, 0, 12, (byte)0xff);
        value = OmiStorageProtocol.status(maximum);
        equal(0xffffffffL, value.usedBytes, "used unsigned maximum");
        equal(0xffffffffL, value.unreadPackets, "unread unsigned maximum");
        equal(0xffffffffL, value.freeBytes, "free unsigned maximum");
        rejects("null status", () -> OmiStorageProtocol.status(null));
        for (int size = 0; size <= 32; size++) {
            if (size == 16) continue;
            final byte[] malformed = new byte[size];
            rejects("status length " + size, () -> OmiStorageProtocol.status(malformed));
        }
        for (int flag : new int[]{2, 127, 255, 256, Integer.MAX_VALUE, Integer.MIN_VALUE, -1}) {
            byte[] malformed = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
                    .putInt(0).putInt(0).putInt(0).putInt(flag).array();
            rejects("invalid RTC uint32 " + flag, () -> OmiStorageProtocol.status(malformed));
        }
    }

    private static void infoLayouts() {
        // Literal bytes keep the endian oracle independent from the fixture encoder.
        byte[] wire = {2, 1, 2, 3, 4, 5, 6, 7, 8, 1, 2, 3, 4, 5, 6, 8, 9,
                (byte)0x89, (byte)0xab, (byte)0xcd, (byte)0xef,
                0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, 8, 1, (byte)0xbc,
                (byte)0xaf, 1, (byte)0x80, 1, 2, 3, 4, 5, 6, 7};
        equal(41, wire.length, "extended INFO fixture size");
        for (int size : new int[]{31, 32, 33, 41}) {
            OmiStorageProtocol.Info value = OmiStorageProtocol.info(Arrays.copyOf(wire, size));
            equal(0x0102030405060708L, value.readSequence, "INFO read BE length " + size);
            equal(0x0102030405060809L, value.writeSequence, "INFO write BE length " + size);
            equal(0x89abcdefL, value.capacityPackets, "INFO unsigned capacity length " + size);
            equal(0x1122334455667708L, value.droppedPackets, "INFO dropped BE length " + size);
            equal(444, value.packetSize, "INFO unsigned packet size length " + size);
            equal(size >= 32 ? 0xaf : 0, value.capabilities, "INFO capabilities length " + size);
            equal(size >= 33 ? 1 : 0, value.contractVersion, "INFO version length " + size);
            if (size == 41) {
                check(value.ringId != null, "extended ring identity present");
                equal(0x8001020304050607L, value.ringId.longValue(), "opaque negative ring identity BE");
            } else {
                check(value.ringId == null, "legacy INFO has no ring identity length " + size);
            }
            check(!value.nonReclaimingContract(), "only full extended contract authorizes length " + size);
        }
        OmiStorageProtocol.Info empty = OmiStorageProtocol.info(info(0, 0, 1, 0, 444, 15, 1, 1));
        equal(0, empty.readSequence, "empty read sequence");
        equal(0, empty.writeSequence, "empty write sequence");
        check(empty.nonReclaimingContract(), "empty ring can advertise safe contract");
        OmiStorageProtocol.Info maximum = OmiStorageProtocol.info(
                info(Long.MAX_VALUE - 1, Long.MAX_VALUE, 1, Long.MAX_VALUE, 444, 255, 1, -1));
        equal(Long.MAX_VALUE, maximum.writeSequence, "signed-safe maximum write counter");
        equal(Long.MAX_VALUE, maximum.droppedPackets, "signed-safe maximum dropped counter");
        equal(-1, maximum.ringId.longValue(), "all-one ring ID is opaque, not a signed counter");
        check(!maximum.nonReclaimingContract(), "unknown capabilities do not authorize");
        for (long capacity : new long[]{1, 0x7fffffffL, 0x80000000L, 0xffffffffL}) {
            OmiStorageProtocol.Info full = OmiStorageProtocol.info(info(0, capacity, capacity, 0, 444, 15, 1, 1));
            equal(capacity, full.capacityPackets, "capacity uint32 boundary " + capacity);
            equal(capacity, full.writeSequence - full.readSequence, "full ring geometry " + capacity);
        }
    }

    private static void invalidInfo() {
        rejects("null INFO", () -> OmiStorageProtocol.info(null));
        byte[] valid = info(10, 12, 100, 0, 444, 15, 1, 1);
        for (int size = 0; size <= 65; size++) {
            if (size == 31 || size == 32 || size == 33 || size == 41) continue;
            final byte[] malformed = Arrays.copyOf(valid, size);
            rejects("invalid INFO length " + size, () -> OmiStorageProtocol.info(malformed));
        }
        for (int opcode : new int[]{0, 1, 3, 4, 5, 0x10, 0x11, 0x80, 0xff}) {
            for (int size : new int[]{31, 32, 33, 41}) {
                byte[] malformed = Arrays.copyOf(valid, size);
                malformed[0] = (byte)opcode;
                rejects("invalid INFO opcode " + opcode + "/length " + size, () -> OmiStorageProtocol.info(malformed));
            }
        }
        rejects("zero capacity", () -> OmiStorageProtocol.info(info(0, 0, 0, 0, 444, 15, 1, 1)));
        rejects("write before read", () -> OmiStorageProtocol.info(info(12, 11, 100, 0, 444, 15, 1, 1)));
        rejects("span exceeds capacity", () -> OmiStorageProtocol.info(info(10, 111, 100, 0, 444, 15, 1, 1)));
        rejects("max supported counters still need valid geometry", () -> OmiStorageProtocol.info(
                info(0, Long.MAX_VALUE, 0xffffffffL, 0, 444, 15, 1, 1)));
        for (int packetSize : new int[]{0, 1, 443, 445, 1024, 32768, 65535}) {
            rejects("unsupported packet size " + packetSize,
                    () -> OmiStorageProtocol.info(info(10, 12, 100, 0, packetSize, 15, 1, 1)));
        }
        // Each field is independently rejected at both unsigned-u64 high-bit boundaries.
        for (long counter : new long[]{Long.MIN_VALUE, Long.MIN_VALUE + 1, -1}) {
            rejects("unsupported read u64 " + counter,
                    () -> OmiStorageProtocol.info(info(counter, 12, 100, 0, 444, 15, 1, 1)));
            rejects("unsupported write u64 " + counter,
                    () -> OmiStorageProtocol.info(info(10, counter, 100, 0, 444, 15, 1, 1)));
            rejects("unsupported dropped u64 " + counter,
                    () -> OmiStorageProtocol.info(info(10, 12, 100, counter, 444, 15, 1, 1)));
        }
        rejects("two negative counters cannot form apparently valid geometry",
                () -> OmiStorageProtocol.info(info(Long.MIN_VALUE, Long.MIN_VALUE + 1, 100, 0, 444, 15, 1, -1)));
    }

    private static void contractGates() {
        for (int capabilities = 0; capabilities <= 255; capabilities++) {
            OmiStorageProtocol.Info value = OmiStorageProtocol.info(info(0, 1, 1, 0, 444, capabilities, 1, 1));
            equal(capabilities, value.capabilities, "unsigned capabilities " + capabilities);
            check(value.nonReclaimingContract() == (capabilities == 15), "required four capabilities " + capabilities);
        }
        for (int version = 0; version <= 255; version++) {
            OmiStorageProtocol.Info value = OmiStorageProtocol.info(info(0, 1, 1, 0, 444, 15, version, 1));
            equal(version, value.contractVersion, "unsigned contract version " + version);
            check(value.nonReclaimingContract() == (version == 1), "audited contract version only " + version);
        }
        for (long ringId : new long[]{0, 1, Long.MAX_VALUE, Long.MIN_VALUE, -1}) {
            OmiStorageProtocol.Info value = OmiStorageProtocol.info(info(0, 1, 1, 0, 444, 15, 1, ringId));
            equal(ringId, value.ringId.longValue(), "opaque ring bits preserved " + ringId);
            check(value.nonReclaimingContract() == (ringId != 0), "nonzero ring gate " + ringId);
        }
        byte[] safe = info(0, 1, 1, 0, 444, 15, 1, 1);
        for (int size : new int[]{31, 32, 33}) {
            check(!OmiStorageProtocol.info(Arrays.copyOf(safe, size)).nonReclaimingContract(), "legacy INFO denied " + size);
        }
        check(!OmiStorageProtocol.ringFirmware("Omi CV 1", "3.0.20", "5.0"), "older firmware not authorized");
        check(!OmiStorageProtocol.info(Arrays.copyOf(safe, 31)).nonReclaimingContract(),
                "firmware recognition cannot authorize legacy auto-advancing READ");
    }

    private static void readBounds() {
        for (long start : new long[]{-1, Long.MIN_VALUE, Long.MAX_VALUE}) {
            badRange(start, 1);
        }
        for (int count : new int[]{Integer.MIN_VALUE, -1, 0, 1025, Integer.MAX_VALUE}) {
            badRange(0, count);
        }
        badRange(Long.MAX_VALUE - 1, 2);
        badRange(Long.MAX_VALUE - 1023, 1024);
        for (long start : new long[]{0, 1, 0x0102030405060708L, Long.MAX_VALUE - 1024}) {
            for (int count : new int[]{1, 2, 1023, 1024}) {
                byte[] command = OmiStorageProtocol.readCommand(start, count);
                equal(13, command.length, "bounded READ length");
                ByteBuffer decoded = ByteBuffer.wrap(command).order(ByteOrder.BIG_ENDIAN);
                equal(0x11, decoded.get() & 255, "READ opcode");
                equal(start, decoded.getLong(), "READ start round trip");
                equal(count, decoded.getInt(), "READ count round trip");
                OmiStorageProtocol.Transfer transfer = new OmiStorageProtocol.Transfer(start, count);
                equal(start, transfer.startSequence, "transfer public start");
                equal(count, transfer.count, "transfer public count");
                equal(count * OmiStorageProtocol.RECORD_BYTES, buffer(transfer).length, "exact bounded allocation");
                check(!transfer.complete(), "new transfer incomplete");
                rejects("new transfer cannot expose records", transfer::records);
            }
        }
    }

    private static void fragmentedTransfers() {
        final long start = 0x0102030405060708L;
        byte[] payload = pattern(2 * OmiStorageProtocol.RECORD_BYTES);
        for (int split : new int[]{1, 2, 31, 443, 444, 445, 887}) {
            OmiStorageProtocol.Transfer transfer = new OmiStorageProtocol.Transfer(start, 2);
            if ((split & 1) == 1) transfer.accept(new byte[]{1, 0});
            transfer.accept(begin(start, 2));
            check(!transfer.complete(), "BEGIN is not completion at split " + split);
            transfer.accept(data(Arrays.copyOfRange(payload, 0, split)));
            check(!transfer.complete(), "first DATA fragment incomplete at split " + split);
            rejects("partial bytes withheld at split " + split, transfer::records);
            transfer.accept(data(Arrays.copyOfRange(payload, split, payload.length)));
            check(!transfer.complete(), "all DATA still requires DONE at split " + split);
            rejects("complete bytes withheld before DONE at split " + split, transfer::records);
            transfer.accept(done(start + 2, 0));
            check(transfer.complete(), "fragmented transfer complete at split " + split);
            bytes(payload, transfer.records(), "exact fragmented bytes at split " + split);
            byte[] exposed = transfer.records();
            exposed[0] ^= (byte)0xff;
            bytes(payload, transfer.records(), "records defensive clone at split " + split);
        }
        OmiStorageProtocol.Transfer singles = new OmiStorageProtocol.Transfer(0, 1);
        singles.accept(begin(0, 1)); // A notification transfer need not have a wire ACK.
        byte[] record = pattern(444);
        for (byte value : record) singles.accept(new byte[]{3, value});
        check(!singles.complete(), "single-byte fragments await DONE");
        singles.accept(done(1, 0));
        bytes(record, singles.records(), "single-byte fragmentation exact");

        OmiStorageProtocol.Transfer identical = new OmiStorageProtocol.Transfer(0, 2);
        identical.accept(begin(0, 2));
        byte[] silence = data(new byte[444]);
        identical.accept(silence);
        identical.accept(silence);
        identical.accept(done(2, 0));
        check(identical.complete(), "equal-payload records are not structural duplicates");
        bytes(new byte[888], identical.records(), "identical opaque records preserved");

        OmiStorageProtocol.Transfer copied = new OmiStorageProtocol.Transfer(0, 1);
        copied.accept(begin(0, 1));
        byte[] notification = data(record);
        copied.accept(notification);
        Arrays.fill(notification, (byte)0);
        copied.accept(done(1, 0));
        bytes(record, copied.records(), "DATA copied on receipt, not retained by reference");
    }

    private static void maximumTransfer() {
        int count = OmiStorageProtocol.MAX_RECORDS;
        long start = Long.MAX_VALUE - count;
        OmiStorageProtocol.Transfer transfer = new OmiStorageProtocol.Transfer(start, count);
        byte[] payload = pattern(count * OmiStorageProtocol.RECORD_BYTES);
        transfer.accept(new byte[]{1, 0});
        transfer.accept(begin(start, count));
        int offset = 0;
        int[] fragments = {1, 17, 443, 445, 1024, 4093};
        int fragmentIndex = 0;
        while (offset < payload.length) {
            int length = Math.min(fragments[fragmentIndex++ % fragments.length], payload.length - offset);
            transfer.accept(data(Arrays.copyOfRange(payload, offset, offset + length)));
            offset += length;
        }
        check(!transfer.complete(), "maximum transfer requires DONE");
        rejects("maximum transfer withheld before DONE", transfer::records);
        transfer.accept(done(Long.MAX_VALUE, 0));
        check(transfer.complete(), "1024 records complete at maximum safe sequence");
        equal(count * OmiStorageProtocol.RECORD_BYTES, transfer.records().length, "maximum exact output length");
        bytes(payload, transfer.records(), "maximum fragmented bytes exact");
        OmiStorageProtocol.Transfer boundary = new OmiStorageProtocol.Transfer(Long.MAX_VALUE - 1, 1);
        boundary.accept(begin(Long.MAX_VALUE - 1, 1));
        boundary.accept(data(pattern(444)));
        boundary.accept(done(Long.MAX_VALUE, 0));
        check(boundary.complete(), "one-record endpoint Long.MAX_VALUE is supported");
        bytes(pattern(444), boundary.records(), "upper sequence boundary bytes exact");
    }

    private static void ackFailures() {
        for (int size : new int[]{0, 1, 3, 4, 13}) {
            fails("ACK length " + size, new OmiStorageProtocol.Transfer(7, 1), Arrays.copyOf(new byte[]{1, 0}, size));
        }
        for (int status : new int[]{1, 2, 127, 128, 255}) {
            fails("failed ACK " + status, new OmiStorageProtocol.Transfer(7, 1), new byte[]{1, (byte)status});
        }
        OmiStorageProtocol.Transfer duplicate = new OmiStorageProtocol.Transfer(7, 1);
        duplicate.accept(new byte[]{1, 0});
        check(!duplicate.complete(), "ACK alone is not completion");
        rejects("ACK alone exposes nothing", duplicate::records);
        fails("duplicate ACK", duplicate, new byte[]{1, 0});
        fails("ACK after BEGIN", begun(7, 1), new byte[]{1, 0});
        fails("failed ACK after partial DATA", partial(), new byte[]{1, 1});
        fails("successful ACK out of order after DATA", partial(), new byte[]{1, 0});
        fails("ACK after DONE", completed(), new byte[]{1, 0});
    }

    private static void beginFailures() {
        for (int size = 0; size <= 16; size++) {
            if (size == 13) continue;
            fails("BEGIN length " + size, new OmiStorageProtocol.Transfer(7, 1), Arrays.copyOf(begin(7, 1), size));
        }
        for (long start : new long[]{0, 6, 8, -1, Long.MIN_VALUE, Long.MAX_VALUE}) {
            fails("BEGIN mismatched start " + start, new OmiStorageProtocol.Transfer(7, 1), begin(start, 1));
        }
        for (int count : new int[]{0, 2, 1024, 1025, -1, Integer.MIN_VALUE}) {
            fails("BEGIN mismatched count " + count, new OmiStorageProtocol.Transfer(7, 1), begin(7, count));
        }
        byte[] littleEndian = ByteBuffer.allocate(13).order(ByteOrder.LITTLE_ENDIAN)
                .put((byte)5).putLong(7).putInt(1).array();
        fails("little-endian BEGIN rejected", new OmiStorageProtocol.Transfer(7, 1), littleEndian);
        fails("duplicate BEGIN", begun(7, 1), begin(7, 1));
        fails("duplicate BEGIN after partial DATA", partial(), begin(7, 1));
        fails("BEGIN after DONE", completed(), begin(7, 1));
        OmiStorageProtocol.Transfer afterAck = new OmiStorageProtocol.Transfer(7, 1);
        afterAck.accept(new byte[]{1, 0});
        fails("mismatched BEGIN after ACK", afterAck, begin(8, 1));
    }

    private static void dataFailures() {
        fails("null notification", new OmiStorageProtocol.Transfer(7, 1), null);
        fails("empty notification", new OmiStorageProtocol.Transfer(7, 1), new byte[0]);
        fails("DATA before BEGIN", new OmiStorageProtocol.Transfer(7, 1), data(new byte[]{42}));
        OmiStorageProtocol.Transfer ackOnly = new OmiStorageProtocol.Transfer(7, 1);
        ackOnly.accept(new byte[]{1, 0});
        fails("DATA after ACK without BEGIN", ackOnly, data(new byte[]{42}));
        fails("empty DATA payload", begun(7, 1), new byte[]{3});
        fails("DATA one byte over capacity", begun(7, 1), data(pattern(445)));
        OmiStorageProtocol.Transfer excess = begun(7, 1);
        excess.accept(data(pattern(444)));
        fails("extra DATA after exact capacity", excess, data(new byte[]{42}));
        OmiStorageProtocol.Transfer repeated = begun(7, 1);
        byte[] repeatedFrame = data(pattern(300));
        repeated.accept(repeatedFrame);
        fails("repeated DATA rejected for excess bytes, not payload equality", repeated, repeatedFrame);
        fails("DATA after DONE", completed(), data(new byte[]{42}));
        for (int opcode : new int[]{0, 2, 6, 0x10, 0x11, 127, 128, 255}) {
            fails("unexpected opcode " + opcode, partial(), new byte[]{(byte)opcode, 0});
        }
        fails("null after partial DATA", partial(), null);
        fails("empty after partial DATA", partial(), new byte[0]);
    }

    private static void doneFailures() {
        for (int size = 0; size <= 13; size++) {
            if (size == 10) continue;
            fails("DONE length " + size, full(), Arrays.copyOf(done(8, 0), size));
        }
        fails("DONE before BEGIN", new OmiStorageProtocol.Transfer(7, 1), done(8, 0));
        OmiStorageProtocol.Transfer ackOnly = new OmiStorageProtocol.Transfer(7, 1);
        ackOnly.accept(new byte[]{1, 0});
        fails("DONE after ACK without BEGIN", ackOnly, done(8, 0));
        fails("DONE without DATA", begun(7, 1), done(8, 0));
        fails("DONE with partial DATA", partial(), done(8, 0));
        OmiStorageProtocol.Transfer shortByOne = begun(7, 1);
        shortByOne.accept(data(pattern(443)));
        fails("DONE one byte short", shortByOne, done(8, 0));
        for (int status : new int[]{1, 2, 127, 128, 255}) {
            fails("failed DONE status " + status, full(), done(8, status));
        }
        for (long next : new long[]{0, 6, 7, 9, -1, Long.MIN_VALUE, Long.MAX_VALUE}) {
            fails("DONE wrong next sequence " + next, full(), done(next, 0));
        }
        byte[] littleEndian = ByteBuffer.allocate(10).order(ByteOrder.LITTLE_ENDIAN)
                .put((byte)4).put((byte)0).putLong(8).array();
        fails("little-endian DONE rejected", full(), littleEndian);
        fails("duplicate DONE", completed(), done(8, 0));
        OmiStorageProtocol.Transfer transfer = full();
        transfer.accept(new byte[]{4, 0, 0, 0, 0, 0, 0, 0, 0, 8});
        check(transfer.complete(), "literal big-endian DONE accepted");
        bytes(pattern(444), transfer.records(), "literal DONE exposes exact bytes");
    }

    private static void discard() {
        OmiStorageProtocol.Transfer partial = partial();
        byte[] internal = buffer(partial);
        check(hasNonzero(internal), "partial fixture contains bytes to wipe");
        partial.discard();
        check(!partial.complete(), "partial discard incomplete");
        check(allZero(internal), "partial discard zeroes retained buffer");
        rejects("partial discard blocks records", partial::records);
        fails("discard prevents restart", partial, begin(7, 1));
        partial.discard();
        check(allZero(internal), "repeated discard remains zero");
        check(!partial.complete(), "repeated discard remains incomplete");

        OmiStorageProtocol.Transfer fresh = new OmiStorageProtocol.Transfer(7, 1);
        fresh.discard();
        rejects("fresh discard blocks records", fresh::records);
        fails("fresh discard blocks ACK", fresh, new byte[]{1, 0});

        OmiStorageProtocol.Transfer complete = completed();
        byte[] previouslyReturned = complete.records();
        byte[] completeInternal = buffer(complete);
        check(hasNonzero(completeInternal), "completed fixture contains bytes to wipe");
        complete.discard();
        check(!complete.complete(), "discard revokes completed transfer");
        check(allZero(completeInternal), "completed discard zeroes internal bytes");
        rejects("completed discard blocks future records", complete::records);
        bytes(pattern(444), previouslyReturned, "discard cannot erase an already returned defensive copy");
        fails("discarded completion cannot resume", complete, done(8, 0));

        OmiStorageProtocol.Transfer poisoned = partial();
        fails("malformed frame poisons partial transfer", poisoned, new byte[]{3});
        fails("failed transfer rejects valid continuation", poisoned, data(pattern(431)));
        fails("failed transfer rejects DONE", poisoned, done(8, 0));
        poisoned.discard();
        check(allZero(buffer(poisoned)), "discard after protocol failure remains zero");
    }

    private static void badRange(long start, int count) {
        rejects("READ invalid range " + start + "/" + count, () -> OmiStorageProtocol.readCommand(start, count));
        rejects("Transfer invalid range " + start + "/" + count, () -> new OmiStorageProtocol.Transfer(start, count));
    }

    private static void fails(String label, OmiStorageProtocol.Transfer transfer, byte[] notification) {
        byte[] internal = buffer(transfer);
        rejects(label, () -> transfer.accept(notification));
        check(!transfer.complete(), label + ": failure revokes completion");
        check(allZero(internal), label + ": failure wipes internal bytes");
        rejects(label + ": no partial records", transfer::records);
        rejects(label + ": failure is terminal", () -> transfer.accept(begin(transfer.startSequence, transfer.count)));
        check(allZero(internal), label + ": failed restart leaves buffer zero");
    }

    private static OmiStorageProtocol.Transfer begun(long start, int count) {
        OmiStorageProtocol.Transfer transfer = new OmiStorageProtocol.Transfer(start, count);
        transfer.accept(begin(start, count));
        return transfer;
    }

    private static OmiStorageProtocol.Transfer partial() {
        OmiStorageProtocol.Transfer transfer = begun(7, 1);
        transfer.accept(data(pattern(13)));
        return transfer;
    }

    private static OmiStorageProtocol.Transfer full() {
        OmiStorageProtocol.Transfer transfer = begun(7, 1);
        transfer.accept(data(pattern(444)));
        return transfer;
    }

    private static OmiStorageProtocol.Transfer completed() {
        OmiStorageProtocol.Transfer transfer = full();
        transfer.accept(done(8, 0));
        check(transfer.complete(), "completed fixture must start complete");
        return transfer;
    }

    private static byte[] info(long read, long write, long capacity, long dropped,
                               int packetSize, int capabilities, int version, long ringId) {
        return ByteBuffer.allocate(41).order(ByteOrder.BIG_ENDIAN).put((byte)2)
                .putLong(read).putLong(write).putInt((int)capacity).putLong(dropped)
                .putShort((short)packetSize).put((byte)capabilities).put((byte)version).putLong(ringId).array();
    }

    private static byte[] begin(long start, int count) {
        return ByteBuffer.allocate(13).order(ByteOrder.BIG_ENDIAN)
                .put((byte)5).putLong(start).putInt(count).array();
    }

    private static byte[] done(long nextSequence, int status) {
        return ByteBuffer.allocate(10).order(ByteOrder.BIG_ENDIAN)
                .put((byte)4).put((byte)status).putLong(nextSequence).array();
    }

    private static byte[] data(byte[] payload) {
        byte[] notification = new byte[payload.length + 1];
        notification[0] = 3;
        System.arraycopy(payload, 0, notification, 1, payload.length);
        return notification;
    }

    private static byte[] pattern(int size) {
        byte[] bytes = new byte[size];
        for (int i = 0; i < size; i++) bytes[i] = (byte)(i * 31 + i / 251 + 17);
        return bytes;
    }

    private static byte[] ascii(String value) {
        return value.getBytes(StandardCharsets.US_ASCII);
    }

    private static byte[] buffer(OmiStorageProtocol.Transfer transfer) {
        try {
            Field field = OmiStorageProtocol.Transfer.class.getDeclaredField("bytes");
            field.setAccessible(true);
            return (byte[])field.get(transfer);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("Unable to inspect private buffer for zeroization", e);
        }
    }

    private static boolean allZero(byte[] bytes) {
        for (byte value : bytes) if (value != 0) return false;
        return true;
    }

    private static boolean hasNonzero(byte[] bytes) {
        return !allZero(bytes);
    }

    private static void rejects(String label, Runnable action) {
        try {
            action.run();
        } catch (IllegalArgumentException expected) {
            assertions++;
            return;
        } catch (RuntimeException unexpected) {
            throw new AssertionError(label + ": expected IllegalArgumentException, got "
                    + unexpected.getClass().getName(), unexpected);
        }
        throw new AssertionError(label + ": expected IllegalArgumentException");
    }

    private static void bytes(byte[] expected, byte[] actual, String label) {
        check(Arrays.equals(expected, actual), label + ": expected " + expected.length
                + " bytes, actual " + (actual == null ? "null" : actual.length));
    }

    private static void equal(long expected, long actual, String label) {
        check(expected == actual, label + ": expected " + expected + ", actual " + actual);
    }

    private static void check(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
        assertions++;
    }

    private static void run(String label, Runnable test) {
        int before = assertions;
        test.run();
        groups++;
        System.out.println("PASS " + label + ": " + (assertions - before) + " assertions");
    }
}
