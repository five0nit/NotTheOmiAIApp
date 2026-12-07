package android.app;
import android.content.Context;
import android.content.Intent;
import android.content.IntentSender;
import java.util.ArrayList;
import java.util.List;
public class Activity extends Context {
    public static final int RESULT_OK=-1, RESULT_CANCELED=0;
    public final List<IntentSender> testChoosers = new ArrayList<>();
    public int testRequestCode;
    public IntentSender.SendIntentException testChooserFailure;
    public RuntimeException testChooserRuntimeFailure;
    public void startIntentSenderForResult(IntentSender sender, int request, Intent fill,
            int mask, int values, int extra) throws IntentSender.SendIntentException {
        if(testChooserFailure != null) throw testChooserFailure;
        if(testChooserRuntimeFailure != null) throw testChooserRuntimeFailure;
        testChoosers.add(sender); testRequestCode=request; test.log.add("chooser");
    }
}
