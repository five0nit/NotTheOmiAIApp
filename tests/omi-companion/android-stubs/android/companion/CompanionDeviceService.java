package android.companion;
public abstract class CompanionDeviceService extends android.app.Service {
    public void onDeviceAppeared(String address) { }
    public void onDeviceAppeared(AssociationInfo association) { }
    public void onDeviceDisappeared(String address) { }
    public void onDeviceDisappeared(AssociationInfo association) { }
    public void onDevicePresenceEvent(DevicePresenceEvent event) { }
}
