package com.zeyu.phoneai.assistant;

import android.service.voice.VoiceInteractionService;
import android.os.Bundle;
import android.util.Log;

public final class PhoneAssistantService extends VoiceInteractionService {
    public static final String TAG = "PhoneAI";
    private static volatile PhoneAssistantService instance;

    static boolean showAssistantFromPet() {
        PhoneAssistantService service = instance;
        if (service == null) return false;
        service.showSession(new Bundle(), 0);
        return true;
    }

    @Override public void onCreate() {
        super.onCreate();
        instance = this;
    }

    @Override public void onDestroy() {
        if (instance == this) instance = null;
        super.onDestroy();
    }

    @Override public void onReady() {
        super.onReady();
        try { startService(new android.content.Intent(this, PhoneRemoteService.class)); }
        catch (Exception e) { Log.e(TAG, "remote_service_start_failed", e); }
        Log.i(TAG, "assistant_ready");
    }
}
