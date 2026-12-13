package one.plaza.nightwaveplaza.helpers

import android.os.Build
import one.plaza.nightwaveplaza.BuildConfig
import java.util.Locale

object Utils {
    fun getUserAgent(): String {
        return String.format(
            Locale.US,
            "%s/%s (Android %s; %s; %s %s; %s)",
            "NightwavePlaza",
            BuildConfig.VERSION_NAME,
            Build.VERSION.RELEASE,
            Build.MODEL,
            Build.BRAND,
            Build.DEVICE,
            Locale.getDefault().language
        )
    }
}