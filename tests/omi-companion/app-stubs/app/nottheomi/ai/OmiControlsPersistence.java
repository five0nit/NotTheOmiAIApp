package app.nottheomi.ai;
import android.content.Context;
import android.content.Intent;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
public final class OmiControlsPersistence {
    static boolean enabled, eligible, disarmSucceeds = true;
    static int disarms, restores;
    static String restoreEpoch = "controls-epoch-1";
    static Runnable onDisarm;
    static Function<Context,Intent> factory;
    static final List<Intent> produced = new ArrayList<>();
    static void reset() {
        enabled=false; eligible=false; disarmSucceeds=true; disarms=0; restores=0;
        restoreEpoch="controls-epoch-1"; onDisarm=null; factory=null; produced.clear();
    }
    public static boolean isEnabled(Context context) { return enabled; }
    public static boolean shouldRestore(Context context) { return enabled && eligible; }
    public static boolean disarm(Context context) {
        disarms++; eligible=false; if(onDisarm!=null) onDisarm.run(); return disarmSucceeds;
    }
    public static Intent restoreIntent(Context context) {
        restores++;
        Intent result;
        if(factory!=null) result=factory.apply(context);
        else if(!shouldRestore(context)) result=null;
        else result=new Intent(context,OmiCaptureService.class)
            .setAction(OmiCaptureService.ACTION_RESTORE_CONTROLS)
            .putExtra("address",OmiSettingsActivity.preferences(context).getString("address",""))
            .putExtra("controls_restore_epoch",restoreEpoch);
        produced.add(result); return result;
    }
}
