package org.sipdroid.sipua;

import android.app.Application;

/** Installs the debug logger and crash-capture as early as possible. */
public class SipdroidApp extends Application {
    @Override
    public void onCreate() {
        super.onCreate();
        DebugLog.init(this);
        SipAppLogs.INSTANCE.startIfEnabled(this);
    }
}