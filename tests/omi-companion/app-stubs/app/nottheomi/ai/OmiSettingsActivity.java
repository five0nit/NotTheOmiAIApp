package app.nottheomi.ai;
import android.content.Context;
import android.content.SharedPreferences;
public final class OmiSettingsActivity {
    static SharedPreferences preferences(Context context) { return context.getSharedPreferences("omi", Context.MODE_PRIVATE); }
}
