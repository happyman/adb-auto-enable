package com.tpn.adbautoenable;

import android.content.Context;
import android.os.Build;

/** Entry point: the modern NSD callback APIs only exist on Android 14+ (API 34). */
final class AdbDiscovery {
    private AdbDiscovery() {}

    static AdbEndpoint discover(Context context) {
        if (Build.VERSION.SDK_INT >= 34) return AdbDiscoveryModern.discover(context);
        return AdbDiscoveryLegacy.discover(context);
    }
}
