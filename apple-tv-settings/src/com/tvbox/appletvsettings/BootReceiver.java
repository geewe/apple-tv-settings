package com.tvbox.appletvsettings;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

public class BootReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        try {
            if (Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())
                    || "android.intent.action.QUICKBOOT_POWERON".equals(intent.getAction())) {
                CastService.startIfEnabled(context);
            }
        } catch (Throwable ignore) {}
    }
}
