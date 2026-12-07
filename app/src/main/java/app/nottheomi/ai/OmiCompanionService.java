package app.nottheomi.ai;

import android.companion.AssociationInfo;
import android.companion.CompanionDeviceService;
import android.companion.DevicePresenceEvent;
import android.os.Build;

/** System-bound, signature-protected presence callbacks; never a second BLE owner. */
@SuppressWarnings("deprecation")
@android.annotation.TargetApi(31)
public final class OmiCompanionService extends CompanionDeviceService {
    private OmiCompanionPolicy policy;

    private void appeared(int id, String address) {
        // Existing capture/standby already has the only owner. Presence does not replace it.
        if (OmiCaptureService.active || OmiCaptureService.controlsActive) return;
        if (policy == null) policy = new OmiCompanionPolicy(new OmiCompanion.Boundary(this));
        OmiCompanion.presenceResult(policy.appeared(id, address));
    }

    @Override public void onDeviceAppeared(String address) {
        if (Build.VERSION.SDK_INT >= 31 && Build.VERSION.SDK_INT < 33) appeared(-1, address);
    }

    @Override public void onDeviceAppeared(AssociationInfo association) {
        if (Build.VERSION.SDK_INT >= 33 && Build.VERSION.SDK_INT < 36 && association != null
                && (Build.VERSION.SDK_INT < 35 || !association.isSelfManaged())
                && association.getDeviceMacAddress() != null)
            appeared(association.getId(), association.getDeviceMacAddress().toString());
    }

    @Override public void onDevicePresenceEvent(DevicePresenceEvent event) {
        if (Build.VERSION.SDK_INT < 36 || event == null) return;
        if (event.getEvent() == DevicePresenceEvent.EVENT_BLE_APPEARED
                || event.getEvent() == DevicePresenceEvent.EVENT_BT_CONNECTED)
            appeared(event.getAssociationId(), null);
        // Disappearance/disconnection are observations, never a command to close GATT or capture.
    }

    @Override public void onDeviceDisappeared(String address) { }
    @Override public void onDeviceDisappeared(AssociationInfo association) { }
}
