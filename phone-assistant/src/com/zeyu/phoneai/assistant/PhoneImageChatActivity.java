package com.zeyu.phoneai.assistant;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;

/** Keep old shortcuts on the same conversation and camera controls as the assistant. */
public final class PhoneImageChatActivity extends Activity {
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        String action = getIntent().getStringExtra("image_action");
        startActivity(new Intent(this, PhoneAssistantActivity.class)
                .putExtra("image_action", "camera".equals(action) ? "camera" : "gallery"));
        finish();
    }
}
