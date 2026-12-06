package thia.gestalter.android.platform;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.net.Uri;

/** Opens web addresses in the device's browser. */
public final class Browser {
    private Browser() {}

    /** Returns false when no app on this device opens web pages. */
    public static boolean open(Activity activity, String url) {
        if (url == null || !url.matches("https?://\\S+")) return false;
        try {
            activity.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
            return true;
        } catch (ActivityNotFoundException error) {
            return false;
        }
    }
}
