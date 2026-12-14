package com.zeyu.phoneai.assistant;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.provider.Settings;
import android.util.Log;

/** Restores the enabled pet after an APK update or device reboot. */
public final class PetRecoveryReceiver extends BroadcastReceiver {
    private static final String TAG = "PhoneAIPet.Recovery";

    @Override public void onReceive(Context context, Intent intent) {
        Context app = context.getApplicationContext();
        if (!PetOverlayService.isEnabled(app) || !Settings.canDrawOverlays(app)) {
            Log.i(TAG, "pet_recovery_skipped enabled=" + PetOverlayService.isEnabled(app)
                    + " overlay=" + Settings.canDrawOverlays(app));
            return;
        }
        try {
            PetOverlayService.start(app);
            Log.i(TAG, "pet_recovery_requested action="
                    + (intent == null ? "" : intent.getAction()));
        } catch (RuntimeException error) {
            Log.e(TAG, "pet_recovery_start_failed", error);
        }
    }
}
