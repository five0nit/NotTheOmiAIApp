package app.nottheomi.ai;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.telephony.TelephonyManager;

/** Protected broadcast is a wake-up signal only; never inspect extras or caller identity. */
public final class PhoneCallReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        if (intent != null && TelephonyManager.ACTION_PHONE_STATE_CHANGED.equals(intent.getAction()))
            OmiCaptureService.refreshCallVibrations();
    }
}
