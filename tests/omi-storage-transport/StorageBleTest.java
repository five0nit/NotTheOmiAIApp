package app.nottheomi.ai;

import android.bluetooth.*;
import android.content.Context;
import android.os.Handler;
import java.nio.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.concentus.*;

/** Real production OmiBle callbacks, deterministic shared single-flight Android fakes. */
public final class StorageBleTest {
    static int assertions, scenarios;
    static void check(boolean value, String why) { assertions++; if (!value) throw new AssertionError(why); }
    static void scenario(String value) { scenarios++; System.out.println("  " + value); }
    static UUID id(String value) { return UUID.fromString(value); }
    static final UUID DIS = id("0000180a-0000-1000-8000-00805f9b34fb"),
        MODEL = id("00002a24-0000-1000-8000-00805f9b34fb"), FW = id("00002a26-0000-1000-8000-00805f9b34fb"),
        HW = id("00002a27-0000-1000-8000-00805f9b34fb"), CCC = id("00002902-0000-1000-8000-00805f9b34fb"),
        STORAGE = id("30295780-4301-eabd-2904-2849adfeae43"), DATA = id("30295781-4301-eabd-2904-2849adfeae43"),
        STATUS = id("30295782-4301-eabd-2904-2849adfeae43"),
        AUDIO = id("19b10001-e8f2-537e-4f6c-d104768a1214"), CODEC = id("19b10002-e8f2-537e-4f6c-d104768a1214"),
        LED = id("19b10005-e8f2-537e-4f6c-d104768a1214");
    static final String ADDRESS = "AA:BB:CC:DD:EE:FF";
    static byte[] text(String value) { return value.getBytes(StandardCharsets.US_ASCII); }
    static byte[] info() { return ByteBuffer.allocate(41).put((byte)2).putLong(10).putLong(12).putInt(4096)
        .putLong(3).putShort((short)444).put((byte)15).put((byte)1).putLong(77).array(); }
    static byte[] status() { return ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
        .putInt(888).putInt(2).putInt(100000).putInt(1).array(); }
    static byte[] begin(long seq, int count) { return ByteBuffer.allocate(13).put((byte)5).putLong(seq).putInt(count).array(); }
    static byte[] done(int status, long seq) { return ByteBuffer.allocate(10).put((byte)4).put((byte)status).putLong(seq).array(); }
    static BluetoothGattCharacteristic characteristic(UUID uuid, int properties) {
        BluetoothGattCharacteristic c = new BluetoothGattCharacteristic(uuid); c.properties = properties;
        if ((properties & 16) != 0) c.add(new BluetoothGattDescriptor(CCC)); return c;
    }
    static Object field(OmiBle ble, String name) {
        try { java.lang.reflect.Field f = OmiBle.class.getDeclaredField(name); f.setAccessible(true); return f.get(ble); }
        catch (ReflectiveOperationException e) { throw new AssertionError(e); }
    }
    static final class Sink implements OmiBle.Listener {
        final List<OmiBle.StorageState> states = new ArrayList<>();
        final List<OmiBle.StorageBatch> batches = new ArrayList<>();
        final List<String> failures = new ArrayList<>();
        Runnable hook;
        int gaps, pcm;
        public void onDevice(String address, String name) {}
        public void onStatus(String value) {}
        public void onButton(int value) {}
        public void onGap() { gaps++; }
        public void onPcm(short[] value) { pcm++; }
        public void onStorageState(OmiBle.StorageState state) { states.add(state); if (hook != null) hook.run(); }
        public void onStorageBatch(OmiBle.StorageBatch batch) { batches.add(batch); }
        public void onStorageTransferFailed(String message) { failures.add(message); }
    }
    static final class Fixture {
        final Context context = new Context(); final Sink sink = new Sink(); final OmiBle ble;
        BluetoothGatt remote;
        BluetoothGattCharacteristic model, firmware, hardware, stat, data, audio, codec, led;
        boolean legacy; int seq;
        Fixture() { Handler.reset(); ble = new OmiBle(context, sink); next(); }
        void next() {
            remote = new BluetoothGatt(); context.adapter.next = remote;
            BluetoothGattService dis = new BluetoothGattService(DIS);
            model = characteristic(MODEL,2); firmware = characteristic(FW,2); hardware = characteristic(HW,2);
            dis.add(model); dis.add(firmware); dis.add(hardware); remote.services.put(DIS,dis);
            BluetoothGattService store = new BluetoothGattService(STORAGE);
            stat = characteristic(STATUS,2); data = characteristic(DATA,24); store.add(stat); store.add(data); remote.services.put(STORAGE,store);
            BluetoothGattService sound = new BluetoothGattService(OmiBle.SERVICE);
            audio = characteristic(AUDIO,16); codec = characteristic(CODEC,2); led = characteristic(LED,10);
            sound.add(audio); sound.add(codec); sound.add(led); remote.services.put(OmiBle.SERVICE,sound);
        }
        void ready(boolean controls) {
            if (controls) ble.connectControls(ADDRESS); else ble.connect(ADDRESS);
            Handler.drain(); check(!ble.storageConnected(), "not storage-ready before discovery");
            remote.callback.onConnectionStateChange(remote,0,2); Handler.drain();
            if (!controls) mtu(247,0);
            check("discover".equals(remote.pending), "discovery owns ATT"); remote.pending=null;
            remote.callback.onServicesDiscovered(remote,0); Handler.drain();
            if (!controls) { read(codec,new byte[]{20},0); descriptor(audio.getDescriptor(CCC),0); }
            check(ble.storageConnected() && remote.pending == null, "storage readiness without metadata");
            check(remote.commands.isEmpty() && remote.reads.stream().noneMatch(c -> c == model || c == stat), "connection does not auto-query/import");
        }
        void read(BluetoothGattCharacteristic target, byte[] bytes, int code) {
            check(remote.pending == target, "read exact pending target " + target.getUuid()); remote.pending=null;
            if (legacy) { target.setValue(bytes); remote.callback.onCharacteristicRead(remote,target,code); }
            else remote.callback.onCharacteristicRead(remote,target,bytes,code);
            Handler.drain();
        }
        void mtu(int size, int code) {
            check("mtu".equals(remote.pending), "MTU serialized"); remote.pending=null;
            remote.callback.onMtuChanged(remote,size,code); Handler.drain();
        }
        void descriptor(BluetoothGattDescriptor target, int code) {
            check(remote.pending == target,"CCC exact pending target"); remote.pending=null;
            remote.callback.onDescriptorWrite(remote,target,code); Handler.drain();
        }
        void ack(int code) {
            check(remote.pending == data,"command exact pending target"); remote.pending=null;
            remote.callback.onCharacteristicWrite(remote,data,code); Handler.drain();
        }
        void notify(byte[] bytes) {
            if (legacy) { data.setValue(bytes); remote.callback.onCharacteristicChanged(remote,data); }
            else remote.callback.onCharacteristicChanged(remote,data,bytes);
            Handler.drain();
        }
        void identity(String name, String version, String board) {
            ble.refreshStorage(); Handler.drain(); check(ble.storageState().busy,"query busy");
            read(model,text(name),0); read(firmware,text(version),0); read(hardware,text(board),0);
        }
        void toInfo() {
            identity("Omi CV 1","3.0.24","5.0"); read(stat,status(),0);
            if ("mtu".equals(remote.pending)) mtu(247,0);
            if (remote.pending instanceof BluetoothGattDescriptor) descriptor(data.getDescriptor(CCC),0);
            check(Arrays.equals(remote.commands.get(remote.commands.size()-1),new byte[]{16}),"only INFO command for inspection");
        }
        void inspected() { toInfo(); ack(0); notify(info()); check(!ble.storageState().busy,"INFO completes"); }
        void start(int count) {
            ble.readStoredAudio(10,count); Handler.drain();
            check(Arrays.equals(remote.commands.get(remote.commands.size()-1),OmiStorageProtocol.readCommand(10,Math.min(count,2))),"finite exact bounded READ");
        }
        byte[] payload(int bytes) {
            byte[] all = new byte[bytes]; for (int i=0;i<bytes;i++) all[i]=(byte)(i*31);
            for (int at=0;at<bytes;) { int count=Math.min(243,bytes-at); byte[] value=new byte[count+1]; value[0]=3;
                System.arraycopy(all,at,value,1,count); notify(value); at+=count; }
            return all;
        }
        void noAudio() {
            check(remote.reads.stream().noneMatch(c -> CODEC.equals(c.getUuid())),"standby never reads codec");
            check(remote.writes.stream().noneMatch(d -> AUDIO.equals(d.getCharacteristic().getUuid())),"standby never subscribes audio");
            check(field(ble,"decoder")==null && field(ble,"audioDeadline")==null && sink.pcm==0,"standby never decodes/watches PCM");
        }
        void noDestructive() {
            for(byte[] command:remote.commands) check(command[0]==16 || command[0]==17,"no STOP/custody/clear/advance/delete opcode");
        }
        void sound() throws Exception {
            OpusEncoder encoder = new OpusEncoder(16000,1,OpusApplication.OPUS_APPLICATION_AUDIO);
            byte[] encoded = new byte[1275]; short[] pcm = new short[320];
            for(int i=0;i<pcm.length;i++) pcm[i]=(short)(Math.sin(i*.1)*1000);
            int n=encoder.encode(pcm,0,pcm.length,encoded,0,encoded.length);
            for(int i=0;i<2;i++) { byte[] wire=new byte[n+3]; wire[0]=(byte)seq; wire[1]=(byte)(seq++>>8);
                System.arraycopy(encoded,0,wire,3,n); remote.callback.onCharacteristicChanged(remote,audio,wire); Handler.drain(); }
        }
    }
    static void successful() {
        for(boolean legacy:new boolean[]{false,true}) {
            scenario("serial model/firmware/status/MTU/CCC/INFO, exact bounded data legacy="+legacy);
            Fixture f=new Fixture(); f.legacy=legacy; f.ready(true); f.inspected();
            OmiBle.StorageState state=f.ble.storageState();
            check(state.supported && state.canImport && state.usedBytes==888 && state.freeBytes==100000 && state.unreadPackets==2
                && state.readSequence==10 && state.writeSequence==12 && state.droppedPackets==3 && state.ringId==77,"typed validated snapshot");
            check(state.model.equals("Omi CV 1") && state.firmware.equals("3.0.24") && state.hardware.equals("5.0"),"DIS strings preserved");
            f.start(1024); f.ack(0); f.notify(begin(10,2)); byte[] expected=f.payload(888);
            check(f.sink.batches.isEmpty(),"DATA alone cannot complete"); f.notify(done(0,12));
            check(f.sink.batches.size()==1 && f.sink.failures.isEmpty() && !f.ble.storageState().busy,"one terminal batch");
            OmiBle.StorageBatch batch=f.sink.batches.get(0);
            check(batch.deviceKey.equals(ADDRESS) && batch.ringId==77 && batch.startSequence==10 && Arrays.equals(batch.records,expected),"batch exact identity and bytes");
            f.notify(done(0,12)); check(f.sink.batches.size()==1 && f.sink.failures.isEmpty() && !f.ble.storageState().canImport,"late DONE is not second completion");
            f.noAudio(); f.noDestructive(); f.ble.stop();
            check(!f.ble.storageConnected() && !f.ble.storageState().canImport,"Stop revokes snapshot immediately"); Handler.drain();
        }
    }
    static void gates() {
        for(String[] identity:new String[][]{{"Omi CV 1","3.0.20","5.0"},{"Omi CV 1","3.0.25","5.0"},
                {"Omi CV 1","4.0.0","5.0"},{"Omi CV 1","03.0.24","5.0"},{"Omi CV 1","3.0.24-beta","5.0"},
                {"Omi DevKit 2","2.0.10","Seeed Xiao BLE Sense"},{"Omi CV 1","3.0.24","6.0"}}) {
            scenario("unknown/legacy identity receives no storage command "+Arrays.toString(identity));
            Fixture f=new Fixture(); f.ready(true); f.identity(identity[0],identity[1],identity[2]);
            check(!f.ble.storageState().supported && !f.ble.storageState().canImport && !f.ble.storageState().busy,"unknown schema unsupported");
            check(f.remote.commands.isEmpty() && !f.remote.reads.contains(f.stat),"unknown fields not interpreted as ring");
            f.ble.readStoredAudio(0,1); Handler.drain(); check(f.sink.failures.size()==1 && f.remote.commands.isEmpty(),"unsupported transfer terminal rejection");
        }
        for(String mode:List.of("legacy-info","version","caps-missing","caps-extra","ring-zero","packet-size","range","info-short")) {
            scenario("unproven contract cannot issue READ: "+mode); Fixture f=new Fixture(); f.ready(true); f.toInfo(); f.ack(0); byte[] bytes=info();
            switch(mode) {
                case "legacy-info": bytes=Arrays.copyOf(bytes,31); break;
                case "version": bytes[32]=2; break;
                case "caps-missing": bytes[31]=9; break;
                case "caps-extra": bytes[31]=31; break;
                case "ring-zero": Arrays.fill(bytes,33,41,(byte)0); break;
                case "packet-size": bytes[30]=0; break;
                case "range": ByteBuffer.wrap(bytes).putLong(1,13); break;
                default: bytes=Arrays.copyOf(bytes,40);
            }
            f.notify(bytes); check(!f.ble.storageState().canImport && !f.ble.storageState().busy,"fail-closed contract gate");
            f.ble.readStoredAudio(10,1); Handler.drain(); check(f.sink.failures.size()==1 && f.remote.commands.size()==1,"no fallback transfer command"); f.noDestructive();
        }
    }
    static void earlyNotifications() {
        scenario("early INFO/DONE cannot release pending native writes"); Fixture f=new Fixture(); f.ready(true); f.toInfo();
        f.notify(info()); check(f.ble.storageState().busy && f.remote.pending==f.data && !f.ble.storageState().canImport,"INFO waits for ATT write callback");
        f.ble.readStoredAudio(10,2); Handler.drain(); check(f.sink.failures.size()==1 && f.remote.pending==f.data,"busy rejection terminal without lane theft");
        f.ack(0); f.start(2); f.notify(begin(10,2)); f.payload(888); f.notify(done(0,12));
        check(f.sink.batches.isEmpty() && f.remote.pending==f.data && f.ble.storageState().busy,"valid DONE waits native ACK");
        f.ack(0); check(f.sink.batches.size()==1 && !f.ble.storageState().busy,"batch only after ACK and DONE");
        scenario("failed native ACK cannot bless early valid DONE"); f=new Fixture(); f.ready(true); f.inspected(); f.start(2);
        f.notify(begin(10,2)); f.payload(888); f.notify(done(0,12)); f.ack(133);
        check(f.sink.batches.isEmpty() && f.sink.failures.size()==1,"ATT failure is failure despite complete early stream");
    }
    static void invalidStreams() {
        for(String mode:List.of("ack-error","duplicate-ack","data-before-begin","begin-range","begin-count","duplicate-begin","early-done", "done-status","done-seq","extra-data","unknown","empty","null")) {
            scenario("malformed transfer fails once: "+mode); Fixture f=new Fixture(); f.ready(true); f.inspected(); f.start(2); f.ack(0);
            switch(mode) {
                case "ack-error": f.notify(new byte[]{1,2}); break;
                case "duplicate-ack": f.notify(new byte[]{1,0}); f.notify(new byte[]{1,0}); break;
                case "data-before-begin": f.notify(new byte[]{3,1}); break;
                case "begin-range": f.notify(begin(11,2)); break;
                case "begin-count": f.notify(begin(10,1)); break;
                case "duplicate-begin": f.notify(begin(10,2)); f.notify(begin(10,2)); break;
                case "early-done": f.notify(begin(10,2)); f.payload(444); f.notify(done(0,12)); break;
                case "done-status": f.notify(begin(10,2)); f.payload(888); f.notify(done(1,12)); break;
                case "done-seq": f.notify(begin(10,2)); f.payload(888); f.notify(done(0,13)); break;
                case "extra-data": f.notify(begin(10,2)); f.payload(888); f.notify(new byte[]{3,1}); break;
                case "unknown": f.notify(new byte[]{100}); break;
                case "null": f.notify(null); break;
                default: f.notify(new byte[0]);
            }
            check(f.sink.batches.isEmpty() && f.sink.failures.size()==1 && !f.ble.storageState().busy,"no partial/fake success");
            f.notify(done(0,12)); check(f.sink.failures.size()==1,"late failure ignored after quarantine");
            check(f.context.adapter.connections==1 && !f.remote.closed,"failure never reconnects"); f.noAudio(); f.noDestructive();
        }
    }
    static void timeoutStages() {
        for(int stage=17;stage<=26;stage++) {
            scenario("optional timeout quarantine stage="+stage); Fixture f=new Fixture(); f.ready(true); f.ble.refreshStorage(); Handler.drain();
            if(stage>=18) f.read(f.model,text("Omi CV 1"),0);
            if(stage>=19) f.read(f.firmware,text("3.0.24"),0);
            if(stage>=20) f.read(f.hardware,text("5.0"),0);
            if(stage>=21) f.read(f.stat,status(),0);
            if(stage>=22) f.mtu(247,0);
            if(stage>=23) f.descriptor(f.data.getDescriptor(CCC),0);
            if(stage>=24) f.ack(0);
            if(stage>=25) { f.notify(info()); f.start(2); }
            if(stage>=26) f.ack(0);
            Object pending=f.remote.pending; int calls=f.remote.calls.size(), commands=f.remote.commands.size(), gaps=f.sink.gaps;
            check((int)field(f.ble,"operation")==stage,"expected storage stage");
            Handler.advance(stage==26?120000:15000);
            check(!f.ble.storageState().busy && !f.ble.storageState().canImport && !f.remote.closed && f.sink.gaps==gaps,"timeout leaves link/audio ownership alone");
            check(f.sink.failures.size()==(stage>=25?1:0),"only transfer timeout emits transfer error");
            f.ble.refreshStorage(); f.ble.readLedBrightness(); Handler.drain();
            check(f.remote.calls.size()==calls && f.remote.commands.size()==commands && f.remote.pending==pending,"no post-timeout optional native overlap");
            f.remote.callback.onCharacteristicWrite(f.remote,f.data,0); f.remote.callback.onMtuChanged(f.remote,247,0); f.notify(info());
            check(f.remote.pending==pending && f.sink.batches.isEmpty(),"late callbacks cannot release quarantined lane");
        }
    }
    static void lifecycle() {
        for(String mode:List.of("cancel","stop","native-loss","replace")) {
            scenario("queued DONE fenced at lifecycle ingress: "+mode); Fixture f=new Fixture(); f.ready(true); f.inspected(); f.start(2); f.ack(0);
            f.notify(begin(10,2)); f.payload(888); BluetoothGatt old=f.remote;
            old.callback.onCharacteristicChanged(old,f.data,done(0,12));
            if(mode.equals("cancel")) f.ble.cancelStorage();
            if(mode.equals("stop")) f.ble.stop();
            if(mode.equals("native-loss")) old.callback.onConnectionStateChange(old,8,0);
            if(mode.equals("replace")) { f.next(); f.ble.connectControls(ADDRESS); }
            Handler.drain();
            check(f.sink.batches.isEmpty() && f.sink.failures.size()==1,"cancelled queued success produces one terminal failure");
            check(!f.ble.storageState().canImport,"connection snapshot revoked");
            if(mode.equals("cancel")) check(!old.closed && f.context.adapter.connections==1,"cancel does not disconnect or reconnect");
            if(mode.equals("native-loss")) { f.next(); Handler.advance(1000); check(f.remote.commands.isEmpty(),"reconnect never retransmits storage"); }
            old.callback.onCharacteristicWrite(old,f.data,0); Handler.drain(); check(f.sink.batches.isEmpty(),"old GATT callbacks fenced");
        }
        for(String mode:List.of("stop-before","stop-after","cancel-before-dispatch","native-loss")) {
            scenario("queued request always terminal: "+mode); Fixture f=new Fixture(); f.ready(true); f.inspected(); int commands=f.remote.commands.size();
            if(mode.equals("stop-before")) f.ble.stop(); f.ble.readStoredAudio(10,2);
            if(mode.equals("stop-after")) f.ble.stop();
            if(mode.equals("cancel-before-dispatch")) f.ble.cancelStorage();
            if(mode.equals("native-loss")) f.remote.callback.onConnectionStateChange(f.remote,8,0);
            Handler.drain(); check(f.sink.failures.size()==1 && f.remote.commands.size()==commands,"stale request rejects without wire work");
        }
        scenario("reentrant busy listener Stop prevents native READ"); Fixture f=new Fixture(); f.ready(true); f.inspected(); int commands=f.remote.commands.size();
        f.sink.hook=()->{if(f.ble.storageState().busy) f.ble.stop();}; f.ble.readStoredAudio(10,2); Handler.drain();
        check(f.sink.failures.size()==1 && f.remote.commands.size()==commands,"listener Stop fences native submission");
    }
    static void uncertainNative() {
        for (String kind : List.of("runtime", "illegal-argument", "security")) {
            scenario("follow-up read exception after submission keeps ATT quarantined: " + kind);
            Fixture f = new Fixture(); BluetoothGatt initial = f.remote;
            f.remote = new BluetoothGatt() {
                @Override public boolean readCharacteristic(BluetoothGattCharacteristic target) {
                    boolean submitted = super.readCharacteristic(target);
                    if (target.getUuid().equals(FW)) {
                        if (kind.equals("illegal-argument")) throw new IllegalArgumentException("fixture native submission");
                        if (kind.equals("security")) throw new SecurityException("fixture native submission");
                        throw new IllegalStateException("fixture native submission");
                    }
                    return submitted;
                }
            };
            f.remote.services.putAll(initial.services); f.context.adapter.next = f.remote;
            f.ready(true); f.ble.refreshStorage(); Handler.drain(); f.read(f.model,text("Omi CV 1"),0);
            check(f.remote.pending == f.firmware && !f.ble.storageState().busy, "uncertain pending read preserved");
            int calls = f.remote.calls.size();
            f.ble.refreshStorage(); f.ble.readLedBrightness(); Handler.drain();
            check(f.remote.calls.size() == calls && f.sink.failures.isEmpty() && !f.remote.closed, "quarantine without native overlap or transfer failure");
            f.remote.callback.onCharacteristicRead(f.remote,f.firmware,text("3.0.24"),0); Handler.drain();
            check(f.remote.calls.size() == calls && !f.ble.storageState().canImport, "late callback cannot start hardware read");
        }
    }
    static void failuresAndLive() throws Exception {
        scenario("idle request rejection never creates worker or connection"); Fixture f=new Fixture(); f.ble.readStoredAudio(0,1); f.ble.refreshStorage(); f.ble.cancelStorage();
        check(f.sink.failures.size()==1 && f.context.adapter.connections==0 && field(f.ble,"worker")==null,"idle no connect");
        for(String mode:List.of("missing-model","read-rejected","read-failed","identity-invalid","status-short","mtu-short","mtu-reject","ccc-failed","info-ACK-failed")) {
            scenario("metadata failure leaves no busy hang: "+mode); f=new Fixture(); f.ready(true);
            if(mode.equals("missing-model")) f.remote.services.remove(DIS);
            if(mode.equals("read-rejected")) f.remote.rejectRead=true;
            f.ble.refreshStorage(); Handler.drain();
            if(!mode.equals("missing-model") && !mode.equals("read-rejected")) {
                f.read(f.model, mode.equals("identity-invalid")?new byte[]{0}:text("Omi CV 1"),mode.equals("read-failed")?133:0);
                if(!mode.equals("identity-invalid") && !mode.equals("read-failed")) {
                    f.read(f.firmware,text("3.0.24"),0); f.read(f.hardware,text("5.0"),0);
                    if(mode.equals("mtu-reject")) f.remote.rejectMtu=true;
                    f.read(f.stat,mode.equals("status-short")?new byte[8]:status(),0);
                    if(!mode.equals("status-short") && !mode.equals("mtu-reject")) {
                        f.mtu(mode.equals("mtu-short")?23:247,0);
                        if(!mode.equals("mtu-short")) {
                            f.descriptor(f.data.getDescriptor(CCC),mode.equals("ccc-failed")?133:0);
                            if(!mode.equals("ccc-failed")) f.ack(133);
                        }
                    }
                }
            }
            check(!f.ble.storageState().busy && !f.ble.storageState().canImport && f.sink.failures.isEmpty(),"metadata error not transfer terminal");
            check(!f.remote.closed && f.context.adapter.connections==1,"metadata failure no reconnect");
        }
        scenario("live metadata preserves real PCM/watchdog; historical READ denied"); f=new Fixture(); f.ready(false); f.inspected();
        check(!f.ble.storageState().canImport && f.ble.storageState().supported,"live metadata available but import denied");
        f.ble.readStoredAudio(10,2); Handler.drain(); check(f.sink.failures.size()==1 && f.remote.commands.size()==1,"live READ never submitted");
        f.sound(); int pcm=f.sink.pcm, gaps=f.sink.gaps; check(pcm>0,"real PCM remains delivered");
        f.ble.refreshStorage(); Handler.drain();
        for(int i=0;i<4;i++) { Handler.advance(4000); f.sound(); }
        check(f.sink.pcm>pcm && f.sink.gaps==gaps && !f.remote.closed && !f.ble.storageState().busy,"metadata timeout quarantines optional only, not PCM");
        check(f.remote.commands.size()==1,"timed-out metadata no retransmission");
    }
    public static void main(String[] args) throws Exception {
        successful(); gates(); earlyNotifications(); invalidStreams(); timeoutStages(); lifecycle(); uncertainNative(); failuresAndLive();
        System.out.println("PASS: "+assertions+" assertions across "+scenarios+" production storage/BLE host scenarios");
    }
}
