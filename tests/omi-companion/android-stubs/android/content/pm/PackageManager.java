package android.content.pm;
public class PackageManager {
    public static final String FEATURE_COMPANION_DEVICE_SETUP = "android.software.companion_device_setup";
    public boolean companionFeature = true;
    public boolean hasSystemFeature(String feature) { return companionFeature && FEATURE_COMPANION_DEVICE_SETUP.equals(feature); }
}
