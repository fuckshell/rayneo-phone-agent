package com.zeyu.phoneai.assistant;

import android.app.Activity;
import android.Manifest;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.net.Uri;
import android.provider.MediaStore;
import android.view.Gravity;
import android.view.View;
import android.text.Editable;
import android.text.TextWatcher;
import android.widget.LinearLayout;
import android.widget.FrameLayout;
import android.widget.ScrollView;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.ImageButton;
import android.app.AlertDialog;
import android.provider.Settings;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.ExifInterface;
import android.media.MediaRecorder;
import android.util.Base64;
import android.util.Log;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONObject;
import org.json.JSONArray;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicReference;

public final class PhoneAssistantActivity extends Activity {
    private static final String AUDIO_TAG = "PhoneAI.Audio";
    private static final int MIC_REQUEST = 42;
    private static final int NOTIFICATION_REQUEST = 43;
    private static final int LOCATION_REQUEST = 44;
    private static final int SLEEP_REQUEST = 45;
    private static final int PET_PERMISSION_REQUEST = 46;
    private static final int CAMERA_REQUEST = 71;
    private static final int GALLERY_REQUEST = 72;
    private static final int CAMERA_PERMISSION = 73;
    private static final int MAX_IMAGE_BYTES = 4 * 1024 * 1024;
    private static final int MAX_IMAGE_PIXELS = 12_000_000;
    private static final int VIDEO_PERMISSION = 74;
    private static final String[] AUDIO_BASES = {
        "http://127.0.0.1:18880"
    };
    private ScrollView scroll;
    private LinearLayout messageList;
    private Button actionButton;
    private volatile boolean recording;
    private boolean busy;
    private volatile String micOwner = "";
    private final java.util.Set<String> fetching = new java.util.HashSet<>();
    private final VoiceTurns<TextView> voiceTurns = new VoiceTurns<>(
            text -> addMessage("user", text), (bubble, text) -> bubble.setText(text));
    private final java.util.Map<String, Button> receiptButtons = new java.util.HashMap<>();
    private static volatile boolean inForeground;
    private final java.util.Set<String> renderedTaskNotices = new java.util.HashSet<>();
    private final android.content.BroadcastReceiver taskNoticeReceiver = new android.content.BroadcastReceiver() {
        @Override public void onReceive(android.content.Context context, Intent intent) { renderTaskNotices(); }
    };
    private String pendingAnchor;
    private String conversationId = UUID.randomUUID().toString();
    // Immediate replies have no durable notification. Keep their text across theme changes only.
    private static final class Conversation {
        final List<String[]> turns = new ArrayList<>();
        String id;
    }
    private Conversation conversation = new Conversation();

    @Override public Object onRetainNonConfigurationInstance() {
        conversation.id = conversationId;
        return conversation;
    }
    private final ExecutorService imageExecutor = Executors.newSingleThreadExecutor();
    private EditText chatInput;
    private ImageButton imageSend;
    private ChatUi ui;
    private View welcome;
    private LinearLayout photoPanel, shortcuts, livePanel;
    private TextView banner, toolStatus;
    private ImageButton jump;
    private final List<CharSequence> rhythmLines = new ArrayList<>();
    private final Runnable hideBanner = () -> banner.setVisibility(View.GONE);
    private ImageButton removeImage;
    private TextView imageStatus;
    private TextView videoStatus;
    private ImageView imagePreview;
    private LinearLayout imageAttachment;
    private CheckBox rememberImage;
    private EditText personNameInput;
    private Uri pendingCameraUri;
    private Uri imageSourceUri;
    private byte[] imageBytes;
    private Bitmap previewBitmap;
    private String imageId;
    private String imageSource = "unknown";
    private boolean imageUploaded;
    private boolean imageRequestBusy;
    private boolean launchedForImage;
    private boolean voiceStartRequested;
    private int imageGeneration;
    private PetBridgeClient imageClient;
    private PetBridgeClient videoClient;
    private android.view.TextureView videoPreview;
    private PhoneCameraStream cameraStream;
    private boolean videoStreaming;
    private boolean startVideoWhenResumed;
    private int videoGeneration;
    private String videoPrompt = "";
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        android.content.SharedPreferences pending = getSharedPreferences("audio_jobs", MODE_PRIVATE);
        if (pending.contains("session")) conversationId = pending.getString("conversation", conversationId);
        startService(new android.content.Intent(this, PhoneRemoteService.class));
        ui = new ChatUi(this);
        LinearLayout root = ui.column();
        ui.fitWindow(root);
        root.setBackgroundColor(ui.canvas);
        root.setFocusableInTouchMode(true);
        root.addView(buildToolbar(), -1, dp(60));

        FrameLayout chat = new FrameLayout(this);
        scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setClickable(true);
        scroll.setFocusable(false);
        scroll.setVerticalScrollBarEnabled(false);
        messageList = ui.column();
        messageList.setPadding(dp(16), dp(10), dp(16), dp(16));
        scroll.addView(messageList, new ScrollView.LayoutParams(-1, -2));
        chat.addView(scroll);
        welcome = new WelcomeView(this, ui, () -> actionButton.performClick());
        chat.addView(welcome);
        jump = ui.tool(R.drawable.ic_chevron_down, "回到最新消息", v -> scrollToLatest());
        jump.setVisibility(View.GONE);
        jump.setElevation(dp(3));
        jump.setBackground(ui.ripple(ui.paper, 24));
        FrameLayout.LayoutParams jumpParams = new FrameLayout.LayoutParams(dp(48), dp(48),
                Gravity.BOTTOM | Gravity.END);
        jumpParams.setMargins(0, 0, dp(16), dp(12));
        chat.addView(jump, jumpParams);
        scroll.setOnScrollChangeListener((v, x, y, oldX, oldY) -> updateJump());
        scroll.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if (b - t != ob - ot && jump.getVisibility() != View.VISIBLE) scrollToLatest();
        });
        root.addView(chat, new LinearLayout.LayoutParams(-1, 0, 1));
        banner = ui.label("", 14, ui.ink, false);
        banner.setPadding(dp(16), dp(10), dp(16), dp(10));
        banner.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        banner.setVisibility(View.GONE);
        banner.setOnClickListener(v -> hideBanner.run());
        root.addView(banner, -1, -2);
        LinearLayout composer = buildImageComposer();
        root.addView(composer, -1, -2);
        setContentView(root);
        final Intent launchIntent = getIntent();
        final String initialImageAction = state == null ? launchIntent.getStringExtra("image_action") : null;
        if (state != null) pendingCameraUri = state.getParcelable("camera_uri");
        launchedForImage = initialImageAction != null;
        voiceStartRequested = launchIntent.getBooleanExtra("start_voice", false);
        if (state != null) voiceStartRequested = false;
        if (initialImageAction != null) composer.post(() -> handleImageAction(initialImageAction));
        if (PetOverlayService.isEnabled(this) && Settings.canDrawOverlays(this))
            PetOverlayService.start(this);
        RhythmScheduler.reschedule(this);
        RhythmSyncJobService.schedule(this);
        refreshRhythmStatus("启动同步");
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED)
            sampleLocation(null, false);
        if (android.os.Build.VERSION.SDK_INT >= 34
                && checkSelfPermission("android.permission.health.READ_SLEEP") == PackageManager.PERMISSION_GRANTED)
            readSleep();
        if (!RhythmScheduler.exactTimingAvailable(this))
            addStatus("作息提醒可能延迟：系统尚未允许精确定时", true);
        // Only one runtime permission prompt may be active. Let an explicit
        // voice or camera launch request its own permission first.
        if (!voiceStartRequested && !launchedForImage && android.os.Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, NOTIFICATION_REQUEST);
        if (getLastNonConfigurationInstance() instanceof Conversation) {
            conversation = (Conversation) getLastNonConfigurationInstance();
            conversationId = conversation.id;
            renderTaskNotices();
            for (String[] turn : conversation.turns) {
                voiceBubble(turn[0], turn[1], VoiceTurns.Source.SAVED);
                addVoiceReply(turn[0], turn[2]);
            }
            scrollToLatest();
        }
        resumePendingAudio();
        if (voiceStartRequested && !launchedForImage) startListening();
    }

    @Override protected void onResume() {
        super.onResume();
        inForeground = true;
        android.content.IntentFilter filter = new android.content.IntentFilter(TaskNotifications.ACTION);
        if (android.os.Build.VERSION.SDK_INT >= 33) registerReceiver(taskNoticeReceiver, filter, RECEIVER_NOT_EXPORTED);
        else registerReceiver(taskNoticeReceiver, filter);
        imageExecutor.execute(() -> {
            try { TaskNotifications.deliverPending(this); }
            catch (Exception error) { Log.w("PhoneAI.Tasks", "notice_resume_retry:" + error.getClass().getSimpleName()); }
        });
        renderTaskNotices();
        if (startVideoWhenResumed) {
            startVideoWhenResumed = false;
            startGeminiVideo();
        }
    }

    @Override protected void onPause() {
        inForeground = false;
        startVideoWhenResumed = false;
        if (videoStreaming) stopGeminiVideo();
        unregisterReceiver(taskNoticeReceiver);
        super.onPause();
    }

    @Override protected void onNewIntent(android.content.Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        String imageAction = intent.getStringExtra("image_action");
        if (imageAction != null) {
            launchedForImage = true;
            if (recording) recording = false;
            if (chatInput != null) chatInput.post(() -> handleImageAction(imageAction));
            return;
        }
        launchedForImage = false;
        voiceStartRequested = intent.getBooleanExtra("start_voice", false);
        if (voiceStartRequested) startListening();
    }

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode == VIDEO_PERMISSION) {
            if (results.length == 0 || results[0] != PackageManager.PERMISSION_GRANTED) {
                videoPrompt = "";
                addStatus("未获得相机权限，无法识别画面", true);
            } else if (inForeground) {
                startGeminiVideo();
            } else {
                startVideoWhenResumed = true;
            }
            return;
        }
        if (requestCode == CAMERA_PERMISSION) {
            boolean granted = results.length > 0;
            for (int result : results) granted &= result == PackageManager.PERMISSION_GRANTED;
            if (granted) openCamera();
            else setImageStatus("没有完整的相机权限，暂时不能拍照", true);
            return;
        }
        if (requestCode == NOTIFICATION_REQUEST) {
            if (results.length == 0 || results[0] != PackageManager.PERMISSION_GRANTED)
                addStatus("通知未授权，作息提醒无法弹出", true);
            return;
        }
        if (requestCode == LOCATION_REQUEST) {
            if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED)
                sampleLocation(pendingAnchor, true);
            else addStatus("位置权限未授权；天气与通勤学习不可用", true);
            pendingAnchor = null;
            return;
        }
        if (requestCode == SLEEP_REQUEST) {
            if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) readSleep();
            else addStatus("睡眠数据未授权，作息提醒仍照常运行", true);
            return;
        }
        if (requestCode == MIC_REQUEST && voiceStartRequested && !launchedForImage) {
            if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) {
                startListening();
            } else {
                addStatus("未授予麦克风权限，请允许录音后再试", true);
                setActionButtonState("聆听", "重新请求麦克风权限", true);
            }
        }
    }

    private void requestSleep() {
        if (android.os.Build.VERSION.SDK_INT < 34) {
            addStatus("系统不支持内置 Health Connect 睡眠读取", true);
        } else if (checkSelfPermission("android.permission.health.READ_SLEEP") != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{"android.permission.health.READ_SLEEP"}, SLEEP_REQUEST);
        } else readSleep();
    }

    private void readSleep() {
        RhythmSleep.readRecent(this, sleep -> {
            RhythmStore.queueSleep(this, sleep);
            refreshRhythmStatus("睡眠同步", sleep);
        });
    }

    private void refreshRhythmStatus(String reason) {
        refreshRhythmStatus(reason, null);
    }

    private void refreshRhythmStatus(String reason, JSONObject localSleep) {
        new Thread(() -> RhythmSync.refresh(getApplicationContext(), (plan, refreshed) ->
                runOnUiThread(() -> renderRhythmStatus(reason, plan, localSleep, refreshed))),
                "rhythm-" + reason).start();
    }

    private void renderRhythmStatus(String reason, JSONObject plan, JSONObject localSleep,
                                    boolean refreshed) {
        // Replace the previous sync result instead of leaving an old local
        // Health Connect error visible above a newer COROS result.
        clearRhythmStatus();
        JSONObject sleep = plan == null ? null : plan.optJSONObject("sleep");
        if (sleep != null && "records_ok".equals(sleep.optString("status"))) {
            addRhythmStatus(formatCorosSleep(sleep), false);
        } else if (localSleep != null && "records_ok".equals(localSleep.optString("status"))) {
            addRhythmStatus("Health Connect 睡眠：最近一次 "
                    + localSleep.optLong("duration_minutes") + " 分钟（电脑端 COROS 等待同步）", false);
        } else if (reason.contains("睡眠") && !hasUsableCachedSleep(plan)) {
            String status = sleep == null ? "unavailable" : sleep.optString("status", "unavailable");
            // Health Connect no_records/error is not evidence that COROS has no
            // sleep data; COROS is normally delivered by the computer-side MCP.
            // Keep a source-specific pending message only when neither source
            // has a usable record. Never describe a local no_records result as
            // proof that COROS has no data.
            if ("permission_required".equals(status))
                addRhythmStatus("手机健康数据尚未授权；电脑端 COROS 等待同步", true);
            else if ("no_records".equals(status))
                addRhythmStatus("手机健康数据暂未读到记录；正在等待电脑端 COROS 同步", true);
            else
                addRhythmStatus("睡眠同步状态：" + status, true);
        }

        JSONObject weather = null;
        JSONObject reminder = plan == null ? null : plan.optJSONObject("weather_reminder");
        if (reminder != null) weather = reminder.optJSONObject("weather");
        JSONObject location = plan == null ? null : plan.optJSONObject("location");
        if (weather != null && "ok".equals(weather.optString("status"))) {
            long target = RhythmReceiver.weatherTargetMillis(reminder, weather);
            long now = System.currentTimeMillis();
            boolean fresh = RhythmPolicy.weatherDisplayFresh(now,
                    RhythmScheduler.parseTime(weather.optString("fetched_at")),
                    RhythmScheduler.parseTime(weather.optString("valid_until")), target,
                    true, java.util.TimeZone.getDefault());
            StringBuilder message = new StringBuilder("天气预报（")
                    .append(RhythmPolicy.weatherTargetLabel(now, target, java.util.TimeZone.getDefault()))
                    .append("）：");
            if (weather.has("district")) message.append(weather.optString("district"));
            if (weather.has("temperature_c")) message.append(" · ").append(weather.optDouble("temperature_c"))
                    .append("℃");
            if (weather.has("advice")) message.append(" · ").append(weather.optString("advice"));
            message.append("（").append(weather.optString("source", "Amap")).append("）");
            if ("older".equals(weather.optString("location_age"))) message.append(" · 定位较早");
            if (!fresh) message.append(" · 预报已过期，等待更新");
            addRhythmStatus(message.toString(), !fresh);
        }
        if (location != null && "ok".equals(location.optString("status"))) {
            String address = location.optString("address", location.optString("district", "已解析位置"));
            addRhythmStatus("当前位置：" + address + " · 高德反查 · "
                    + location.optString("sample_at", "时间未知"), false);
        } else if (reason.contains("位置")) {
            addRhythmStatus("高德定位等待同步；已保留手机样本", true);
        }
        if (refreshed && reason.contains("同步")) addRhythmStatus("电脑端作息、COROS 与高德状态已同步", false);
    }

    private String formatCorosSleep(JSONObject sleep) {
        long minutes = 0;
        String wakeDate = "";
        JSONArray records = sleep.optJSONArray("records");
        if (records != null && records.length() > 0) {
            JSONObject latest = records.optJSONObject(records.length() - 1);
            if (latest != null) {
                minutes = latest.optLong("main_sleep_minutes");
                wakeDate = latest.optString("wake_date", "");
            }
        }
        String duration = minutes > 0 ? (minutes / 60) + "小时" + (minutes % 60) + "分钟" : "有记录";
        String queried = sleep.optString("queried_at", "");
        return "COROS 睡眠：" + duration + (wakeDate.isEmpty() ? "" : "（" + wakeDate + "）")
                + " · 电脑端 COROS MCP" + (queried.isEmpty() ? "" : " · 更新于 " + queried);
    }

    private boolean hasUsableCachedSleep(JSONObject plan) {
        JSONObject cached = plan == null ? null : plan.optJSONObject("sleep");
        return cached != null && "records_ok".equals(cached.optString("status"));
    }

    private void showPlaces() {
        String[] options = {"同步当前位置与高德天气", RhythmLocation.HOME1, RhythmLocation.HOME2, RhythmLocation.SCHOOL};
        new AlertDialog.Builder(this).setTitle("高德位置与天气")
                .setItems(options, (dialog, which) -> requestLocation(which == 0 ? null : options[which]))
                .setNegativeButton("取消", null).show();
    }

    private void requestLocation(String label) {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            pendingAnchor = label;
            requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION}, LOCATION_REQUEST);
        } else sampleLocation(label, true);
    }

    private void sampleLocation(String label, boolean showResult) {
        RhythmLocation.sample(this, sample -> {
            if (sample == null) {
                addStatus("定位关闭、超时或精度不足；未更新地点", true);
                return;
            }
            if (label == null) {
                RhythmStore.queueSample(this, sample, null, null);
                if (showResult)
                    addStatus("手机位置样本已发送（精度约 " + Math.round(sample.optDouble("accuracy_m"))
                            + " 米），等待电脑端高德反查…", false);
                refreshRhythmStatus("位置同步");
                return;
            }
            String detail = label + "（精度约 " + Math.round(sample.optDouble("accuracy_m")) + " 米）";
            new AlertDialog.Builder(this).setTitle("确认常用地点")
                    .setMessage("将当前位置标记为 " + detail + "？")
                    .setNegativeButton("取消", null)
                    .setPositiveButton("确认", (dialog, which) -> {
                        if (RhythmLocation.saveAnchor(this, label, sample)) {
                            addStatus("已记录 " + label, false);
                            refreshRhythmStatus("位置同步");
                        }
                    }).show();
        });
    }

    private View buildToolbar() {
        LinearLayout bar = ui.row();
        bar.setPadding(dp(20), 0, dp(8), 0);
        TextView title = ui.label("Phone AI", 21, ui.ink, true);
        title.setCompoundDrawablesRelative(ui.icon(R.drawable.ic_audio_lines, ui.accent, 28), null, null, null);
        title.setCompoundDrawablePadding(dp(9));
        bar.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        ImageButton pet = ui.tool(R.drawable.ic_paw_print, "启动桌宠；长按收起", v -> togglePet());
        pet.setOnLongClickListener(v -> { hidePet(); return true; });
        bar.addView(pet, dp(48), dp(48));
        bar.addView(ui.tool(R.drawable.ic_sliders_horizontal, "日常工具与状态", v -> showTools()), dp(48), dp(48));
        return bar;
    }

    private void hidePet() {
        PetOverlayService.stop(this);
        addStatus("桌宠已收起", false);
    }

    private void showTools() {
        ChatUi.Sheet sheet = ui.new Sheet("日常工具");
        sheet.action(R.drawable.ic_cloud_sun, "天气与穿衣建议", "立即获取出门天气和穿衣建议", () -> {
            addStatus("正在更新天气…", false);
            RhythmReceiver.forceWeather(getApplicationContext());
            refreshRhythmStatus("天气强制同步");
        });
        sheet.action(R.drawable.ic_moon, "睡眠记录", "睡眠数据授权与状态", this::requestSleep);
        sheet.action(R.drawable.ic_map_pin, "常用地点", "位置与通勤设置", this::showPlaces);
        boolean pet = PetOverlayService.isEnabled(this);
        String name = pet ? "收起桌宠" : "启动桌宠";
        sheet.action(R.drawable.ic_paw_print, name, name, pet ? this::hidePet : this::togglePet);
        toolStatus = ui.label("", 14, ui.muted, false);
        toolStatus.setLineSpacing(dp(4), 1);
        toolStatus.setPadding(0, dp(12), 0, dp(4));
        sheet.content.addView(toolStatus, -1, -2);
        showRhythmLines();
        sheet.dialog.setOnDismissListener(dialog -> toolStatus = null);
        sheet.show();
    }

    private void showRhythmLines() {
        if (toolStatus == null) return;
        android.text.SpannableStringBuilder text = new android.text.SpannableStringBuilder();
        for (CharSequence line : rhythmLines) {
            if (text.length() != 0) text.append("\n\n");
            text.append(line);
        }
        toolStatus.setText(text);
        toolStatus.setVisibility(text.length() == 0 ? View.GONE : View.VISIBLE);
    }

    private View shortcut(int icon, String name, Runnable run) {
        Button button = ui.button(name, 0, Color.TRANSPARENT, ui.ink);
        button.setTextSize(12);
        button.setPadding(0, dp(6), 0, dp(6));
        button.setCompoundDrawablePadding(dp(4));
        button.setCompoundDrawables(null, ui.icon(icon, ui.ink, 23), null, null);
        button.setOnClickListener(v -> run.run());
        return button;
    }

    private LinearLayout buildImageComposer() {
        LinearLayout panel = ui.column();
        panel.setBackgroundColor(ui.paper);
        View line = new View(this);
        line.setBackgroundColor(ui.line);
        panel.addView(line, -1, 1);
        panel.addView(buildLivePanel(), -1, -2);
        photoPanel = ui.column();
        photoPanel.setPadding(dp(12), dp(8), dp(12), dp(10));
        imageAttachment = ui.row();
        imagePreview = new ImageView(this);
        imagePreview.setScaleType(ImageView.ScaleType.CENTER_CROP);
        imagePreview.setContentDescription("当前对话图片");
        imagePreview.setBackground(ui.shape(ui.canvas, 8));
        imagePreview.setClipToOutline(true);
        imageAttachment.addView(imagePreview, dp(46), dp(46));
        imageStatus = ui.label("", 13, ui.muted, false);
        imageStatus.setPadding(dp(10), 0, dp(4), 0);
        imageStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        imageAttachment.addView(imageStatus, new LinearLayout.LayoutParams(0, -2, 1));
        rememberImage = new CheckBox(this);
        rememberImage.setText("记住");
        rememberImage.setTextColor(ui.ink);
        rememberImage.setTextSize(14);
        rememberImage.setButtonTintList(android.content.res.ColorStateList.valueOf(ui.accent));
        rememberImage.setOnCheckedChangeListener((v, checked) ->
                personNameInput.setVisibility(checked ? View.VISIBLE : View.GONE));
        imageAttachment.addView(rememberImage, -2, dp(48));
        removeImage = ui.tool(R.drawable.ic_x, "退出图片对话", v -> clearImageAttachment(true));
        imageAttachment.addView(removeImage, dp(48), dp(48));
        photoPanel.addView(imageAttachment, -1, -2);
        personNameInput = ui.input("关联人物（可选）：姓名或微信号");
        personNameInput.setSingleLine(true);
        personNameInput.setVisibility(View.GONE);
        photoPanel.addView(personNameInput, -1, -2);
        LinearLayout row = ui.row();
        row.setPadding(0, dp(8), 0, 0);
        row.addView(ui.tool(R.drawable.ic_plus, "更换照片", v -> showImagePicker()), dp(48), dp(48));
        chatInput = ui.input("想问这张图什么？");
        chatInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                updateImageSendState();
            }
            @Override public void afterTextChanged(Editable s) { }
        });
        row.addView(chatInput, new LinearLayout.LayoutParams(0, -2, 1));
        imageSend = ui.tool(R.drawable.ic_arrow_up, "发送图片消息", v -> sendImageMessage());
        imageSend.setImageDrawable(ui.icon(R.drawable.ic_arrow_up, ui.onAccent, 24));
        imageSend.setBackground(ui.ripple(ui.accent, 24));
        LinearLayout.LayoutParams sendParams = new LinearLayout.LayoutParams(dp(48), dp(48));
        sendParams.leftMargin = dp(8);
        row.addView(imageSend, sendParams);
        photoPanel.addView(row, -1, -2);
        panel.addView(photoPanel, -1, -2);

        shortcuts = ui.row();
        shortcuts.setPadding(dp(8), dp(10), dp(16), dp(10));
        shortcuts.addView(shortcut(R.drawable.ic_camera, "拍照", this::openCamera), new LinearLayout.LayoutParams(0, -2, 1));
        shortcuts.addView(shortcut(R.drawable.ic_images, "相册", this::openGallery), new LinearLayout.LayoutParams(0, -2, 1));
        shortcuts.addView(shortcut(R.drawable.ic_video, "实时识别", this::showVideoSheet), new LinearLayout.LayoutParams(0, -2, 1.25f));
        actionButton = ui.button("聆听", R.drawable.ic_mic, ui.accent, ui.onAccent);
        actionButton.setContentDescription("开始语音聆听");
        actionButton.setOnClickListener(v -> {
            if (recording) {
                recording = false;
                setActionButtonState("结束", "正在结束录音…", false);
            } else startListening();
        });
        LinearLayout.LayoutParams actionParams = new LinearLayout.LayoutParams(0, dp(54), 1.8f);
        actionParams.leftMargin = dp(8);
        shortcuts.addView(actionButton, actionParams);
        panel.addView(shortcuts, -1, -2);
        updateImageSendState();
        return panel;
    }

    private void showImagePicker() {
        if (imageRequestBusy) { addStatus("上一张图片还在处理", false); return; }
        ChatUi.Sheet sheet = ui.new Sheet("更换图片");
        sheet.action(R.drawable.ic_camera, "拍照", "打开系统相机", this::openCamera);
        sheet.action(R.drawable.ic_images, "从相册选择", "打开相册", this::openGallery);
        sheet.show();
    }
    private void handleImageAction(String action) {
        if ("camera".equals(action)) openCamera();
        else if ("gallery".equals(action)) openGallery();
    }

    private void openCamera() {
        if (android.os.Build.VERSION.SDK_INT >= 23
                && checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(cameraPermissions(), CAMERA_PERMISSION);
            setImageStatus("请允许 Phone AI 使用相机", true); return;
        }
        if (android.os.Build.VERSION.SDK_INT < 29
                && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, CAMERA_PERMISSION);
            setImageStatus("请允许 Phone AI 保存临时照片", true); return;
        }
        try {
            ContentValues values = new ContentValues();
            values.put(MediaStore.Images.Media.DISPLAY_NAME, "PhoneAI-" + System.currentTimeMillis() + ".jpg");
            values.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                values.put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/PhoneAI");
            }
            pendingCameraUri = getContentResolver().insert(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
            if (pendingCameraUri == null) throw new Exception("camera_uri");
            Intent intent = new Intent(MediaStore.ACTION_IMAGE_CAPTURE);
            // The system camera cannot write a MediaStore row marked pending by a different app.
            intent.setClipData(android.content.ClipData.newRawUri("PhoneAI", pendingCameraUri));
            intent.putExtra(MediaStore.EXTRA_OUTPUT, pendingCameraUri);
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            startActivityForResult(intent, CAMERA_REQUEST);
            setImageStatus("相机已打开，拍照后会回到 Phone AI", false);
        } catch (Exception error) {
            deletePendingCamera(); setImageStatus("无法打开相机，请检查相机权限", true);
        }
    }

    private void openGallery() {
        try {
            Intent intent = android.os.Build.VERSION.SDK_INT >= 33
                    ? new Intent(MediaStore.ACTION_PICK_IMAGES)
                    : new Intent(Intent.ACTION_PICK, MediaStore.Images.Media.EXTERNAL_CONTENT_URI);
            intent.setType("image/*");
            startActivityForResult(intent, GALLERY_REQUEST);
            setImageStatus("请选择一张照片", false);
        } catch (RuntimeException error) { setImageStatus("无法打开相册，请稍后重试", true); }
    }

    private String[] cameraPermissions() {
        if (android.os.Build.VERSION.SDK_INT < 29)
            return new String[]{Manifest.permission.CAMERA, Manifest.permission.WRITE_EXTERNAL_STORAGE};
        return new String[]{Manifest.permission.CAMERA};
    }

    private void selectImage(Uri uri, String source) {
        if (uri == null) return;
        loadAttachment(() -> readAndCompress(uri), source, "正在压缩照片并准备上传…", "照片读取失败，请换一张图片");
    }

    private void loadAttachment(java.util.concurrent.Callable<byte[]> loader, String source,
                                String loadingMessage, String errorMessage) {
        final int request = ++imageGeneration;
        if (imageClient != null) imageClient.cancel();
        setImageStatus(loadingMessage, false);
        imageExecutor.execute(() -> {
            try {
                byte[] compressed = loader.call();
                Bitmap bitmap = BitmapFactory.decodeByteArray(compressed, 0, compressed.length);
                if (bitmap == null) throw new Exception("decode_image");
                if (request != imageGeneration) { bitmap.recycle(); return; }
                runOnUiThread(() -> {
                    if (request != imageGeneration) { bitmap.recycle(); return; }
                    if (previewBitmap != null) previewBitmap.recycle();
                    previewBitmap = bitmap;
                    imagePreview.setImageBitmap(bitmap);
                    imagePreview.setVisibility(View.VISIBLE);
                    imageAttachment.setVisibility(View.VISIBLE);
                    imageStatus.setVisibility(View.VISIBLE);
                    rememberImage.setVisibility(View.VISIBLE);
                    removeImage.setVisibility(View.VISIBLE);
                    rememberImage.setChecked(false);
                    personNameInput.setText("");
                    chatInput.setHint("想问这张图什么？");
                    imageBytes = compressed;
                    imageSource = source;
                    if (!"camera".equals(source)) imageSourceUri = null;
                    imageId = UUID.randomUUID().toString().replace("-", "");
                    imageUploaded = false;
                    updateImageSendState();
                    setImageStatus("已添加照片", false);
                });
            } catch (Exception error) {
                Log.e("PhoneAI.Camera", "attachment failed=" + error.getClass().getSimpleName()
                        + ":" + error.getMessage(), error);
                runOnUiThread(() -> {
                    if (request == imageGeneration) setImageStatus(errorMessage, true);
                });
            }
        });
    }

    private byte[] readAndCompress(Uri uri) throws Exception {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        try (InputStream input = getContentResolver().openInputStream(uri)) {
            if (input == null) throw new Exception("image_open");
            BitmapFactory.decodeStream(input, null, bounds);
        }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0
                || (long) bounds.outWidth * bounds.outHeight > 100_000_000L)
            throw new Exception("image_dimensions");
        int sample = 1;
        while ((long) (bounds.outWidth / sample) * (bounds.outHeight / sample) > MAX_IMAGE_PIXELS
                || bounds.outWidth / sample > 2400 || bounds.outHeight / sample > 2400) sample *= 2;
        BitmapFactory.Options options = new BitmapFactory.Options(); options.inSampleSize = sample;
        Bitmap bitmap;
        try (InputStream input = getContentResolver().openInputStream(uri)) {
            bitmap = BitmapFactory.decodeStream(input, null, options);
        }
        if (bitmap == null) throw new Exception("decode_image");
        try {
            // JPEG recompression strips EXIF. Normalize the pixels before sending them.
            int orientation = ExifInterface.ORIENTATION_NORMAL;
            try (InputStream input = getContentResolver().openInputStream(uri)) {
                if (input != null) orientation = new ExifInterface(input).getAttributeInt(
                        ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
            } catch (java.io.IOException ignored) { }
            android.graphics.Matrix transform = new android.graphics.Matrix();
            switch (orientation) {
                case ExifInterface.ORIENTATION_FLIP_HORIZONTAL: transform.setScale(-1, 1); break;
                case ExifInterface.ORIENTATION_FLIP_VERTICAL: transform.setScale(1, -1); break;
                case ExifInterface.ORIENTATION_ROTATE_180: transform.setRotate(180); break;
                case ExifInterface.ORIENTATION_ROTATE_90: transform.setRotate(90); break;
                case ExifInterface.ORIENTATION_ROTATE_270: transform.setRotate(270); break;
                case ExifInterface.ORIENTATION_TRANSPOSE: transform.setRotate(90); transform.postScale(-1, 1); break;
                case ExifInterface.ORIENTATION_TRANSVERSE: transform.setRotate(-90); transform.postScale(-1, 1); break;
            }
            if (!transform.isIdentity()) {
                Bitmap rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.getWidth(), bitmap.getHeight(), transform, true);
                if (rotated != bitmap) bitmap.recycle();
                bitmap = rotated;
            }
            int quality = 88; byte[] result;
            do {
                ByteArrayOutputStream output = new ByteArrayOutputStream();
                if (!bitmap.compress(Bitmap.CompressFormat.JPEG, quality, output))
                    throw new Exception("compress_image");
                result = output.toByteArray(); quality -= 8;
            } while (result.length > MAX_IMAGE_BYTES && quality >= 60);
            if (result.length > MAX_IMAGE_BYTES) throw new Exception("image_too_large");
            return result;
        } finally { bitmap.recycle(); }
    }

    private void sendImageMessage() {
        if (imageBytes == null || imageBytes.length == 0) {
            setImageStatus("请先点击 + 添加一张照片", true); return;
        }
        String text = chatInput.getText().toString().trim();
        if (text.length() == 0 && imageUploaded) {
            setImageStatus("请先输入想聊的内容", true); return;
        }
        if (text.length() == 0) text = "请直接描述这张图片。";
        if (text.length() > 4000) { setImageStatus("这条消息太长了，请缩短后再发", true); return; }
        final String outgoingText = text;
        if (imageRequestBusy) return;
        imageRequestBusy = true;
        updateImageSendState();
        setImageStatus("OpenClaw 正在看这张照片…", false);
        final boolean shouldRemember = rememberImage.isChecked();
        final String personName = shouldRemember ? personNameInput.getText().toString().trim() : "";
        final boolean includeImage = !imageUploaded;
        final byte[] currentImage = imageBytes;
        final String currentImageId = imageId;
        final int request = ++imageGeneration;
        final PetBridgeClient client = new PetBridgeClient(this);
        imageClient = client;
        final String source = imageSource;
        imageExecutor.execute(() -> {
            try {
                JSONObject body = new JSONObject().put("conversation_id", conversationId)
                        .put("image_id", currentImageId).put("text", outgoingText)
                        .put("remember", shouldRemember).put("mime_type", "image/jpeg")
                        .put("source", source);
                if (!personName.isEmpty()) body.put("person_name", personName);
                if (includeImage)
                    body.put("image_base64", Base64.encodeToString(currentImage, Base64.NO_WRAP));
                JSONObject result = client.imageChat(body);
                if (request != imageGeneration) return;
                final boolean accepted = result.optBoolean("accepted");
                if (accepted && !getSharedPreferences("image_jobs", MODE_PRIVATE).edit()
                        .putString("session", result.getString("session_id")).commit())
                    throw new java.io.IOException("任务已交给电脑，手机暂未保存状态；结果仍会单独送达，请勿重复发送");
                String answer = result.optString("answer", "OpenClaw 没有返回回答");
                boolean saved = result.optBoolean("remembered", false);
                boolean profileUpdated = result.optBoolean("profile_updated", false);
                String profilePerson = result.optString("profile_person", "");
                runOnUiThread(() -> {
                    if (request != imageGeneration) return;
                    imageUploaded = true;
                    imageRequestBusy = accepted;
                    addImageMessage("user", outgoingText, includeImage ? currentImage : null);
                    addMessage("assistant", answer);
                    setImageStatus(accepted ? "已提交，等待回复" : profileUpdated ? "已写入人物卡：" + profilePerson
                            : (saved ? "已记住这张图片" : "当前图片"), false);
                    imageSourceUri = null;
                    chatInput.setHint("继续追问这张图…");
                    if (outgoingText.equals(chatInput.getText().toString().trim())) chatInput.setText("");
                    updateImageSendState();
                    if (accepted) renderTaskNotices();
                    scrollToLatest();
                });
            } catch (Exception error) {
                runOnUiThread(() -> {
                    if (request != imageGeneration) return;
                    imageRequestBusy = false;
                    setImageStatus(error.getMessage() == null ? "图片聊天暂时失败，请重试"
                            : error.getMessage(), true);
                    updateImageSendState();
                });
            }
        });
    }

    private void setImageStatus(String text, boolean error) {
        if (imageBytes == null || error) {
            addStatus(text, error);
            if (imageBytes != null) imageStatus.setText("当前图片");
            return;
        }
        hideBanner.run();
        imageStatus.setText(text);
    }
    private void deletePendingCamera() { deleteUri(pendingCameraUri); pendingCameraUri = null; }
    private void deleteUri(Uri uri) {
        if (uri != null) try { getContentResolver().delete(uri, null, null); }
        catch (RuntimeException ignored) { }
    }

    private void clearImageAttachment(boolean announce) {
        imageGeneration++;
        if (imageClient != null) imageClient.cancel();
        imageRequestBusy = false;
        imageUploaded = false;
        imageBytes = null;
        imageId = null;
        imageSource = "unknown";
        deletePendingCamera();
        deleteUri(imageSourceUri);
        imageSourceUri = null;
        if (previewBitmap != null) { previewBitmap.recycle(); previewBitmap = null; }
        if (imagePreview != null) {
            imagePreview.setImageDrawable(null);
            imagePreview.setVisibility(View.GONE);
        }
        if (rememberImage != null) {
            rememberImage.setChecked(false);
            rememberImage.setVisibility(View.GONE);
        }
        if (removeImage != null) removeImage.setVisibility(View.GONE);
        if (personNameInput != null) {
            personNameInput.setText("");
            personNameInput.setVisibility(View.GONE);
        }
        if (imageAttachment != null) imageAttachment.setVisibility(View.GONE);
        updateImageSendState();
        if (announce) {
            getSystemService(android.view.inputmethod.InputMethodManager.class)
                    .hideSoftInputFromWindow(chatInput.getWindowToken(), 0);
            chatInput.setText("");
        }
    }

    private View buildLivePanel() {
        livePanel = ui.row();
        livePanel.setVisibility(View.GONE);
        livePanel.setPadding(dp(12), dp(10), dp(12), dp(10));
        FrameLayout viewport = new FrameLayout(this);
        viewport.setBackground(ui.shape(ui.canvas, 14));
        viewport.setClipToOutline(true);
        videoPreview = new android.view.TextureView(this);
        videoPreview.setContentDescription("手机后摄预览");
        viewport.addView(videoPreview, -1, -1);
        livePanel.addView(viewport, dp(96), dp(128));

        LinearLayout details = ui.column();
        details.setPadding(dp(12), 0, 0, 0);
        LinearLayout bar = ui.row();
        bar.addView(ui.label("后摄识别", 14, ui.accent, true), new LinearLayout.LayoutParams(0, -2, 1));
        Button stop = ui.button("停止", R.drawable.ic_square, ui.danger, ui.onDanger);
        ui.describe(stop, "停止后摄识别");
        stop.setOnClickListener(v -> stopGeminiVideo());
        bar.addView(stop, -2, -2);
        details.addView(bar, -1, -2);
        ScrollView result = new ScrollView(this);
        videoStatus = ui.label("", 15, ui.ink, false);
        videoStatus.setHintTextColor(ui.muted);
        videoStatus.setLineSpacing(0, 1.12f);
        videoStatus.setPadding(0, dp(5), dp(5), 0);
        videoStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        result.addView(videoStatus, -1, -2);
        details.addView(result, new LinearLayout.LayoutParams(-1, 0, 1));
        livePanel.addView(details, new LinearLayout.LayoutParams(0, dp(128), 1));
        return livePanel;
    }

    private void showVideoSheet() {
        if (videoStreaming) return;
        ChatUi.Sheet sheet = ui.new Sheet("实时识别");
        TextView info = ui.label("后摄画面将发送给 Gemini 识别，最多每秒一张。离开此页自动停止。",
                14, ui.muted, false);
        info.setPadding(0, dp(4), 0, dp(16));
        sheet.content.addView(info, -1, -2);
        EditText prompt = ui.input("想让我留意什么？（选填）");
        sheet.content.addView(prompt, -1, -2);
        Button start = ui.button("开始识别", R.drawable.ic_video, ui.accent, ui.onAccent);
        start.setOnClickListener(v -> {
            String question = prompt.getText().toString().trim();
            if (question.codePointCount(0, question.length()) > 1000) {
                prompt.setError("请将问题缩短到 1000 字以内");
                return;
            }
            sheet.dialog.dismiss();
            videoPrompt = question;
            if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
                startGeminiVideo();
            else requestPermissions(new String[]{Manifest.permission.CAMERA}, VIDEO_PERMISSION);
        });
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-2, -2);
        params.topMargin = dp(16);
        params.gravity = Gravity.END;
        sheet.content.addView(start, params);
        sheet.show();
    }

    private void startGeminiVideo() {
        if (videoStreaming || !inForeground || isFinishing() || isDestroyed()) return;
        videoStreaming = true;
        final int generation = ++videoGeneration;
        if (!videoPrompt.isEmpty()) {
            addMessage("user", videoPrompt);
            scrollToLatest();
        }
        videoStatus.setText("");
        videoStatus.setHint("正在打开后摄…");
        livePanel.setVisibility(View.VISIBLE);
        updateComposer();
        cameraStream = new PhoneCameraStream(videoPreview, jpeg -> sendVideoFrame(generation, jpeg),
                message -> videoError(generation, message));
        cameraStream.start();
    }

    private void stopGeminiVideo() {
        if (!videoStreaming) return;
        videoStreaming = false;
        videoGeneration++;
        if (cameraStream != null) cameraStream.close();
        cameraStream = null;
        if (videoClient != null) videoClient.cancel();
        videoClient = null;
        videoPrompt = "";
        livePanel.setVisibility(View.GONE);
        updateComposer();
        String answer = videoStatus.getText().toString();
        if (!answer.isEmpty()) {
            addMessage("assistant", answer);
            scrollToLatest();
        }
    }

    private void videoError(int generation, String message) {
        if (!videoStreaming || generation != videoGeneration) return;
        stopGeminiVideo();
        addStatus(message == null || message.isEmpty() ? "画面识别失败，请重试" : message, true);
    }

    private void sendVideoFrame(int generation, byte[] frame) {
        if (!videoStreaming || generation != videoGeneration) return;
        videoStatus.setHint("正在识别画面…");
        PetBridgeClient client = new PetBridgeClient(this);
        videoClient = client;
        String prompt = videoPrompt;
        imageExecutor.execute(() -> {
            try {
                JSONObject result = client.geminiVideoFrame(frame, prompt);
                String answer = result.optString("text", "").trim();
                if (answer.isEmpty()) throw new java.io.IOException("没有收到识别结果，请重试");
                runOnUiThread(() -> {
                    if (!videoStreaming || generation != videoGeneration) return;
                    videoClient = null;
                    if (!answer.contentEquals(videoStatus.getText())) videoStatus.setText(answer);
                    cameraStream.requestFrame();
                });
            } catch (Exception error) {
                runOnUiThread(() -> videoError(generation, error.getMessage()));
            }
        });
    }

    private void startListening() {
        if (busy) return;
        if (videoStreaming) stopGeminiVideo();
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            voiceStartRequested = true;
            launchedForImage = false;
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, MIC_REQUEST);
            return;
        }
        final String session = UUID.randomUUID().toString();
        micOwner = session;
        fetching.add(session);
        busy = true;
        recording = true;
        setActionButtonState("结束", "结束当前录音", true);
        new Thread(new Runnable() { @Override public void run() { captureAndUpload(session); } }, "phone-ai-audio").start();
        // A power-button launch starts in onCreate, before onResume drains
        // the inbox. Draw older replies first, without delaying the microphone.
        if (!inForeground) renderTaskNotices();
        voiceBubble(session, "正在打开麦克风…", VoiceTurns.Source.STATUS);
    }

    private void captureAndUpload(String session) {
        final int sampleRate = 16000;
        int min = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        int bufferSize = Math.max(min, 6400);
        AudioRecord record = null;
        final BlockingQueue<byte[]> queue = new LinkedBlockingQueue<>();
        final byte[] uploadEnd = new byte[0];
        final AtomicReference<Exception> uploadError = new AtomicReference<>();
        final AtomicReference<String> uploadBase = new AtomicReference<>();
        String stage = "record_init";
        Thread uploader = null;
        try {
            // Capture the first syllable even when the USB probe times out.
            // The uploader drains queued PCM in order once a route is available.
            uploader = new Thread(() -> {
                try {
                    String base = selectAudioBase();
                    uploadBase.set(base);
                    while (true) {
                        byte[] chunk = queue.take();
                        if (chunk == uploadEnd) break;
                        // Never retry an ambiguous chunk: it may have been appended.
                        uploadChunk(base, session, chunk);
                    }
                } catch (Exception error) {
                    if (error instanceof InterruptedException) Thread.currentThread().interrupt();
                    uploadError.set(error);
                }
            }, "phone-ai-audio-upload");
            uploader.start();
            record = new AudioRecord(MediaRecorder.AudioSource.MIC, sampleRate, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, bufferSize);
            if (record.getState() != AudioRecord.STATE_INITIALIZED)
                throw new java.io.IOException("Microphone initialization failed");
            stage = "recording";
            record.startRecording();
            if (record.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING)
                throw new java.io.IOException("Microphone failed to start");
            runOnUiThread(() -> {
                if (recording && session.equals(micOwner))
                    voiceBubble(session, "正在聆听…", VoiceTurns.Source.STATUS);
            });
            // Do not cut speech at a fixed five-second boundary. Wait until
            // speech has started and then observe a trailing silence window;
            // keep a generous hard cap as a fail-safe.
            final long startedAt = System.currentTimeMillis();
            final long preSpeechDeadline = startedAt + 8000L;
            final long hardDeadline = startedAt + 30000L;
            final long trailingSilenceMs = 1800L;
            boolean speechStarted = false;
            long silentSince = 0L;
            double noiseFloor = 0.0;
            double speechLevel = 0.0;
            int calibrationFrames = 0;
            byte[] buffer = new byte[3200];
            while (System.currentTimeMillis() < hardDeadline && recording && uploadError.get() == null) {
                int n = record.read(buffer, 0, buffer.length);
                if (n > 0) {
                    byte[] chunk = java.util.Arrays.copyOf(buffer, n);
                    // The queue is unbounded but the hard recording cap keeps
                    // its worst case below one megabyte. Capture never waits
                    // for an HTTP round trip.
                    if (!queue.offer(chunk)) queue.put(chunk);
                    long now = System.currentTimeMillis();
                    double rms = pcmRms(buffer, n);
                    if (calibrationFrames < 5) {
                        noiseFloor = calibrationFrames == 0 ? rms : (noiseFloor * calibrationFrames + rms) / (calibrationFrames + 1);
                        calibrationFrames++;
                    }
                    double startThreshold = Math.max(420.0, noiseFloor * 1.8);
                    double silenceThreshold = Math.max(220.0, Math.max(noiseFloor * 1.35, speechLevel * 0.18));
                    if (rms >= startThreshold) {
                        speechStarted = true;
                        speechLevel = Math.max(speechLevel * 0.9, rms);
                        silentSince = 0L;
                    } else if (speechStarted) {
                        if (rms >= silenceThreshold) silentSince = 0L;
                        else if (silentSince == 0L) silentSince = now;
                        else if (now - silentSince >= trailingSilenceMs) break;
                    } else if (now >= preSpeechDeadline) {
                        break;
                    }
                } else if (n < 0) {
                    throw new java.io.IOException("Microphone read failed: " + n);
                }
            }
            record.stop(); record.release(); record = null;
            recording = false;
            if (calibrationFrames == 0 && uploadError.get() == null) {
                stage = "too_short";
                throw new java.io.IOException("No audio samples");
            }
            runOnUiThread(() -> {
                voiceBubble(session, "正在转写…", VoiceTurns.Source.STATUS);
                setActionButtonState("处理中", "正在处理，请稍候", false);
            });
            stage = "upload_wait";
            queue.put(uploadEnd);
            uploader.join(60000L);
            if (uploader.isAlive()) {
                uploader.interrupt();
                throw new java.io.IOException("audio upload timed out");
            }
            Exception streamError = uploadError.get();
            String base = uploadBase.get();
            if (streamError != null) {
                if (base == null) stage = "bridge_probe";
                throw new java.io.IOException("audio upload failed: " + streamError.getMessage(), streamError);
            }
            // Finish is durable and idempotent by session ID. Poll its receipt;
            // never create a replacement task when an HTTP connection is lost.
            stage = "finish_request";
            rememberAudio(base, session);
            JSONObject result = awaitAudioResult(base, session, conversationId);
            showAudioResult(result, base, session, false);
        } catch (Exception e) {
            String failedStage = stage;
            Log.e(AUDIO_TAG, "capture_failed; stage=" + failedStage
                    + "; type=" + e.getClass().getSimpleName()
                    + "; message=" + safeErrorMessage(e), e);
            runOnUiThread(new Runnable() { @Override public void run() {
                finishReceiptQuery(session);
                addStatus(audioFailureMessage(failedStage, e), true);
                if (audioPrefs().contains("base:" + session)) {
                    voiceBubble(session, "语音已录，待取回结果", VoiceTurns.Source.STATUS);
                    offerReceipt(session);
                } else {
                    voiceBubble(session, "finish_request".equals(failedStage)
                            ? "未取得转写" : "语音未发送", VoiceTurns.Source.STATUS);
                }
                scrollToLatest();
                if (!inForeground) PetOverlayService.notifyConversationComplete(PhoneAssistantActivity.this, false);
            } });
        } finally {
            if (session.equals(micOwner)) recording = false;
            if (uploader != null && uploader.isAlive()) uploader.interrupt();
            if (record != null) { try { record.stop(); } catch (Exception ignored) {} record.release(); }
        }
    }

    private void showAudioResult(JSONObject result, String base, String session, boolean recovered) throws Exception {
            if (isDestroyed() || isFinishing()) return;
            base = audioPrefs().getString("base:" + session, base);
            final JSONObject asr = result.optJSONObject("asr");
            String text = asr == null || asr.isNull("text") ? "" : asr.optString("text").trim();
            String fallback = asr != null && "empty".equals(asr.optString("status"))
                    ? "没听清，请再说一次" : "语音未能转写";
            runOnUiThread(() -> voiceBubble(session, text.isEmpty() ? fallback : text,
                    text.isEmpty() ? VoiceTurns.Source.STATUS : VoiceTurns.Source.FINAL));
            TaskNotifications.receive(this, result.optJSONArray("notices"));
            if (!result.optString("notification_id").isEmpty()) {
                TaskNotifications.fillTranscript(this, session, text.isEmpty()
                        ? audioPrefs().getString("transcript:" + session, "") : text);
                // A delayed result is already a durable, separate inbox message.
                // The inbox is text only; do not replay phone actions from it.
                runOnUiThread(() -> {
                    renderTaskNotices();
                    forgetAudio(session);
                    finishReceiptQuery(session);
                });
                return;
            }
            String rawResponse = result.optString("reply", "电脑没有返回处理结果，请重试");
            String responseText = result.optString("display_reply", rawResponse);
            JSONObject action = result.optJSONObject("action");
            if (!recovered && action != null && "alarm".equals(action.optString("kind"))
                    && "pending_phone".equals(action.optString("status"))) {
                int hour = action.getInt("hour"), minute = action.getInt("minute");
                if (hour < 0 || hour > 23 || minute < 0 || minute > 59)
                    throw new IllegalArgumentException("Invalid alarm time");
                android.content.Intent alarm = new android.content.Intent(android.provider.AlarmClock.ACTION_SET_ALARM)
                    .putExtra(android.provider.AlarmClock.EXTRA_HOUR, hour)
                    .putExtra(android.provider.AlarmClock.EXTRA_MINUTES, minute)
                    .putExtra(android.provider.AlarmClock.EXTRA_MESSAGE, "Phone AI")
                    .putExtra(android.provider.AlarmClock.EXTRA_SKIP_UI, true);
                try {
                    startActivity(alarm);
                    responseText = String.format(java.util.Locale.CHINA,
                        "已向系统时钟设置 %02d:%02d 的闹钟。", hour, minute);
                } catch (android.content.ActivityNotFoundException | SecurityException error) {
                    responseText = "无法打开系统时钟，本次没有设置闹钟。";
                }
            }
            if (!recovered && action != null && "alarm_delete".equals(action.optString("kind"))
                    && "pending_phone_delete".equals(action.optString("status"))) {
                String deletion = deleteAlarmFromClock(action);
                if ("deleted".equals(deletion)) {
                    responseText = "已删除匹配的闹钟。";
                } else if ("not_found".equals(deletion)) {
                    responseText = "未找到匹配的闹钟，没有删除任何闹钟。";
                } else {
                    responseText = "删除闹钟失败，系统没有确认删除。";
                }
                try {
                    if (!"deleted".equals(deletion)) runOnUiThread(() ->
                            addStatus("快捷删除未完成，正在交给手机 Agent 检查时钟。", false));
                    JSONObject receipt = new JSONObject().put("session_id", session).put("status", deletion);
                    byte[] body = receipt.toString().getBytes("UTF-8");
                    JSONObject outcome = new JSONObject(postTo(base + "/v1/phone/action-result",
                            session, body, body.length));
                    responseText = outcome.optString("reply", responseText);
                } catch (Exception receiptError) {
                    if (!"deleted".equals(deletion)) responseText += " Agent 接续失败，请重试；未报告删除成功。";
                }
            }
            if (recovered && action != null && action.optString("status").startsWith("pending_phone"))
                responseText = "已收回电脑结果；手机操作尚未确认，为避免重复操作，请检查系统时钟。";
            final String reply = responseText;
            runOnUiThread(() -> {
                finishReceiptQuery(session);
                forgetAudio(session);
                String heard = voiceTurns.transcript(session);
                conversation.turns.add(new String[]{session, heard.isEmpty() ? fallback : heard, reply});
                addVoiceReply(session, reply);
                scrollToLatest();
                if (!inForeground) PetOverlayService.notifyConversationComplete(this, true);
            });
    }

    private android.content.SharedPreferences audioPrefs() {
        return getSharedPreferences("audio_jobs", MODE_PRIVATE);
    }

    private void rememberAudio(String base, String session) throws java.io.IOException {
        if (!audioPrefs().edit().putString("base:" + session, base)
                .putString("conversation:" + session, conversationId).commit())
            throw new java.io.IOException("cannot save pending receipt");
    }

    private void releaseMic(String session) {
        if (session.equals(micOwner)) {
            recording = false;
            busy = false;
            micOwner = "";
            setActionButtonState("再听", "再次聆听", true);
        }
    }

    private void finishReceiptQuery(String session) {
        fetching.remove(session);
        releaseMic(session);
    }

    private void forgetAudio(String session) {
        audioPrefs().edit().remove("base:" + session).remove("conversation:" + session)
                .remove("transcript:" + session).apply();
        Button row = receiptButtons.remove(session);
        if (row != null) messageList.removeView(row);
    }

    private void offerReceipt(String session) {
        if (receiptButtons.containsKey(session)) return;
        Button button = new Button(this);
        button.setText("查询这条语音的结果");
        styleReceipt(button);
        button.setOnClickListener(v -> {
            if (!busy) queryReceipt(session);
            else android.widget.Toast.makeText(this, "请等当前语音结束后再查询", android.widget.Toast.LENGTH_SHORT).show();
        });
        receiptButtons.put(session, button);
        messageList.addView(button);
    }

    private void resumePendingAudio() {
        android.content.SharedPreferences prefs = audioPrefs();
        String legacy = prefs.getString("session", "");
        if (!legacy.isEmpty()) {
            prefs.edit().putString("base:" + legacy, prefs.getString("base", AUDIO_BASES[0]))
                    .putString("conversation:" + legacy, conversationId)
                    .remove("session").remove("base").remove("conversation").apply();
        }
        for (String key : prefs.getAll().keySet()) if (key.startsWith("base:")) {
            String session = key.substring(5);
            String saved = prefs.getString("transcript:" + session, "");
            voiceBubble(session, saved.isEmpty() ? "语音已录，待取回结果" : saved,
                    saved.isEmpty() ? VoiceTurns.Source.STATUS : VoiceTurns.Source.SAVED);
            offerReceipt(session);
        }
        // Automatically recover the stranded receipt on upgrade. Other receipts remain independently queryable.
        if (!legacy.isEmpty()) queryReceipt(legacy);
    }

    private void queryReceipt(String session) {
        String base = audioPrefs().getString("base:" + session, "");
        String conversation = audioPrefs().getString("conversation:" + session, "");
        if (busy || base.isEmpty() || !fetching.add(session)) return;
        micOwner = session;
        busy = true;
        voiceBubble(session, "正在取回转写…", VoiceTurns.Source.STATUS);
        setActionButtonState("等待结果", "正在收回上次任务结果", false);
        new Thread(() -> {
            try {
                showAudioResult(awaitAudioResult(base, session, conversation), base, session, true);
            } catch (Exception error) {
                runOnUiThread(() -> {
                    finishReceiptQuery(session);
                    voiceBubble(session, "暂未取回转写", VoiceTurns.Source.STATUS);
                    addStatus(audioFailureMessage("finish_request", error), true);
                });
            }
        }, "phone-ai-audio-resume").start();
    }

    private String audioFailureMessage(String stage, Exception error) {
        if ("too_short".equals(stage)) return "录音太短，请再说一次";
        if ("bridge_probe".equals(stage)) return "电脑桥接不可达 · 请检查电脑桥接是否在线 · 点击“再听”重试";
        if ("record_init".equals(stage) || "recording".equals(stage))
            return "手机麦克风不可用 · 请检查麦克风权限或是否被其他应用占用 · 点击“再听”重试";
        if ("upload_chunk".equals(stage) || "upload_wait".equals(stage))
            return "音频上传失败 · 电脑桥接连接中断或超时 · 点击“再听”重试";
        if ("finish_request".equals(stage))
            return error instanceof UnknownReceipt ? "电脑找不到这条语音的任务记录，可以重新聆听。"
                    : error instanceof ReceiptFormatException ? "任务回执过大或格式异常，已停止重试。可以继续聆听。"
                    : "暂未取回结果，可以继续聆听；点这条语音的查询按钮可取回原任务，无需重说。";
        return "音频流程失败 · 请点击“再听”重试";
    }

    private String safeErrorMessage(Throwable error) {
        String message = error == null ? "" : error.getMessage();
        if (message == null || message.trim().isEmpty()) return "";
        return message.replaceAll("https?://[^\\s]+", "<url>").replaceAll("[\\r\\n]+", " ");
    }

    /** Delete an existing Motorola Clock row; this never calls ACTION_SET_ALARM. */
    private String deleteAlarmFromClock(JSONObject action) {
        final android.net.Uri alarms = android.net.Uri.parse(
                "content://com.motorola.cn.deskclock.alarmclock/alarms");
        android.database.Cursor cursor = null;
        try {
            cursor = getContentResolver().query(alarms,
                    new String[]{"id", "hour", "minute", "label", "enable"},
                    null, null, null);
            if (cursor == null) throw new IllegalStateException("alarm_provider_empty");
            List<AlarmRow> rows = new ArrayList<>();
            while (cursor.moveToNext()) {
                int idColumn = cursor.getColumnIndex("id");
                int hourColumn = cursor.getColumnIndex("hour");
                int minuteColumn = cursor.getColumnIndex("minute");
                int labelColumn = cursor.getColumnIndex("label");
                if (idColumn < 0 || hourColumn < 0 || minuteColumn < 0) continue;
                rows.add(new AlarmRow(cursor.getLong(idColumn), cursor.getInt(hourColumn),
                        cursor.getInt(minuteColumn), labelColumn >= 0 ? cursor.getString(labelColumn) : ""));
            }
            AlarmRow selected = selectAlarmRow(rows, action);
            if (selected != null) {
                android.net.Uri target = android.net.Uri.parse(
                        "content://com.motorola.cn.deskclock.alarmclock/alarm/" + selected.id);
                if (getContentResolver().delete(target, new android.os.Bundle()) > 0) {
                    try (android.database.Cursor verify = getContentResolver().query(alarms,
                            new String[]{"id"}, null, null, null)) {
                        if (verify == null) return "error";
                        while (verify.moveToNext()) {
                            if (verify.getLong(0) == selected.id) return "error";
                        }
                        return "deleted";
                    }
                }
            }
        } catch (Exception ignored) {
            // Motorola's provider requires a signature permission which this
            // user-installed assistant cannot hold. Continue through root.
        } finally {
            if (cursor != null) cursor.close();
        }
        return deleteAlarmViaRoot(action);
    }

    private static final class AlarmRow {
        final long id;
        final int hour;
        final int minute;
        final String label;

        AlarmRow(long id, int hour, int minute, String label) {
            this.id = id;
            this.hour = hour;
            this.minute = minute;
            this.label = label == null ? "" : label;
        }
    }

    /** A resolved ID must still match its observed time; never substitute another row. */
    private static AlarmRow selectAlarmRow(List<AlarmRow> rows, JSONObject action) {
        final int requestedHour = action.optInt("hour", -1);
        final int requestedMinute = action.optInt("minute", -1);
        final boolean hasRequestedTime = requestedHour >= 0 && requestedMinute >= 0;
        AlarmRow selected = null;
        if (action.has("alarm_id")) {
            long id = action.optLong("alarm_id", -1);
            if (!hasRequestedTime) return null;
            for (AlarmRow row : rows) {
                if (row.id == id && row.hour == requestedHour && row.minute == requestedMinute) return row;
            }
            return null;
        }
        if (!hasRequestedTime) return null;
        for (AlarmRow row : rows) {
            if (hasRequestedTime && (row.hour != requestedHour || row.minute != requestedMinute)) continue;
            if (selected != null) return null;
            selected = row;
        }
        return selected;
    }

    static JSONObject readAlarmInventory() throws Exception {
        RootResult query = runRootCommand("content query --uri content://com.motorola.cn.deskclock.alarmclock/alarms"
                + " --projection id:hour:minute:label:enable");
        if (!validAlarmQuery(query)) throw new IllegalStateException("alarm_inventory_unavailable");
        org.json.JSONArray alarms = new org.json.JSONArray();
        for (AlarmRow row : parseAlarmRows(query.stdout)) {
            alarms.put(new JSONObject().put("id", row.id).put("hour", row.hour)
                    .put("minute", row.minute).put("label", row.label));
        }
        return new JSONObject().put("alarms", alarms);
    }

    /** Root can query the signature-protected provider even when the app UID cannot. */
    private String deleteAlarmViaRoot(JSONObject action) {
        final String uri = "content://com.motorola.cn.deskclock.alarmclock/alarms";
        try {
            RootResult query = runRootCommand("content query --uri " + uri
                    + " --projection id:hour:minute:label:enable");
            if (!validAlarmQuery(query)) return "error";
            List<AlarmRow> rows = parseAlarmRows(query.stdout);
            AlarmRow selected = selectAlarmRow(rows, action);
            if (selected == null) return "not_found";
            String apk = getInstalledApkPath();
            String helper = "CLASSPATH=" + shellQuote(apk)
                    + " app_process / com.zeyu.phoneai.assistant.RootAlarmProviderHelper delete "
                    + selected.id;
            RootResult deletion = runRootCommand(helper);
            // A failed provider/helper call is an execution error, not proof
            // that the requested alarm did not exist.
            if (deletion.exitCode != 0 || !deletion.stdout.contains("deleted=1")) return "error";
            RootResult verify = runRootCommand("content query --uri " + uri
                    + " --projection id:hour:minute:label:enable");
            if (!validAlarmQuery(verify)) return "error";
            for (AlarmRow row : parseAlarmRows(verify.stdout)) {
                if (row.id == selected.id) return "error";
            }
            return "deleted";
        } catch (Exception error) {
            return "error";
        }
    }

    private static String getInstalledApkPath() throws Exception {
        RootResult result = runRootCommand("pm path com.zeyu.phoneai.assistant");
        for (String line : result.stdout.split("\\r?\\n")) {
            if (line.startsWith("package:")) return line.substring("package:".length()).trim();
        }
        throw new IllegalStateException("phone_ai_apk_not_found");
    }

    private static String shellQuote(String value) {
        return "'" + value.replace("'", "'\\''") + "'";
    }

    private static final class RootResult {
        final int exitCode;
        final String stdout;

        RootResult(int exitCode, String stdout) {
            this.exitCode = exitCode;
            this.stdout = stdout;
        }
    }

    private static RootResult runRootCommand(String command) throws Exception {
        Process process = new ProcessBuilder(new String[]{"su", "-c", command})
                .redirectErrorStream(true).start();
        Thread timeout = new Thread(() -> {
            try { Thread.sleep(15000); process.destroyForcibly(); }
            catch (InterruptedException ignored) {}
        });
        timeout.setDaemon(true);
        timeout.start();
        try {
        BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream(), "UTF-8"));
        StringBuilder output = new StringBuilder();
        String line;
        while ((line = reader.readLine()) != null) output.append(line).append('\n');
        int exitCode = process.waitFor();
        return new RootResult(exitCode, output.toString());
        } finally {
            timeout.interrupt();
            process.destroy();
        }
    }

    private static boolean validAlarmQuery(RootResult result) {
        if (result.exitCode != 0) return false;
        String output = result.stdout.trim();
        if ("No result found.".equals(output)) return true;
        if (output.contains("Exception") || output.contains("Error") || output.contains("[ERROR]")) return false;
        List<AlarmRow> rows = parseAlarmRows(output);
        int reported = 0;
        for (String line : output.split("\\r?\\n")) if (line.startsWith("Row:")) reported++;
        return reported > 0 && rows.size() == reported;
    }

    private static List<AlarmRow> parseAlarmRows(String output) {
        List<AlarmRow> rows = new ArrayList<>();
        Pattern idPattern = Pattern.compile("(?:^|\\s)id=(-?\\d+)");
        Pattern hourPattern = Pattern.compile("(?:^|\\s)hour=(-?\\d+)");
        Pattern minutePattern = Pattern.compile("(?:^|\\s)minute=(-?\\d+)");
        Pattern labelPattern = Pattern.compile("(?:^|\\s)label=([^,]*)");
        for (String line : output.split("\\r?\\n")) {
            Matcher id = idPattern.matcher(line), hour = hourPattern.matcher(line),
                    minute = minutePattern.matcher(line), label = labelPattern.matcher(line);
            if (!id.find() || !hour.find() || !minute.find()) continue;
            rows.add(new AlarmRow(Long.parseLong(id.group(1)), Integer.parseInt(hour.group(1)),
                    Integer.parseInt(minute.group(1)), label.find() ? label.group(1).trim() : ""));
        }
        return rows;
    }

    /** Adaptive local VAD only controls endpointing; Gemini still transcribes. */
    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private static double pcmRms(byte[] data, int length) {
        if (length < 2) return 0.0;
        long sum = 0L;
        int count = length / 2;
        for (int i = 0; i + 1 < length; i += 2) {
            short sample = (short) ((data[i] & 0xff) | (data[i + 1] << 8));
            sum += (long) sample * sample;
        }
        return Math.sqrt((double) sum / count);
    }

    private void voiceBubble(String session, String text, VoiceTurns.Source source) {
        if (!voiceTurns.update(session, text, source)) return;
        if (source == VoiceTurns.Source.PROGRESS && audioPrefs().contains("base:" + session))
            audioPrefs().edit().putString("transcript:" + session, voiceTurns.transcript(session)).apply();
        scrollToLatest();
    }

    private void updateJump() {
        boolean up = messageList.getHeight() - scroll.getScrollY() - scroll.getHeight() > dp(80);
        jump.setVisibility(up ? View.VISIBLE : View.GONE);
    }

    private final Runnable followMessages = () -> {
        if (scroll != null) {
            scroll.scrollTo(0, Math.max(0, messageList.getHeight() - scroll.getHeight()));
            updateJump();
        }
    };

    private boolean following;

    private void scrollToLatest() {
        if (following) return;
        following = true;
        scroll.getViewTreeObserver().addOnPreDrawListener(new android.view.ViewTreeObserver.OnPreDrawListener() {
            @Override public boolean onPreDraw() {
                scroll.getViewTreeObserver().removeOnPreDrawListener(this);
                following = false;
                followMessages.run();
                return true;
            }
        });
        scroll.invalidate();
    }

    private void styleReceipt(Button button) {
        welcome.setVisibility(View.GONE);
        button.setTextSize(14);
        button.setTextColor(ui.accent);
        button.setLetterSpacing(0);
        button.setMinHeight(dp(48));
        button.setBackground(ui.ripple(ui.tint, 8));
        button.setCompoundDrawablesRelative(ui.icon(R.drawable.ic_refresh_cw, ui.accent, 20), null, null, null);
        button.setPadding(dp(16), 0, dp(16), 0);
        button.setStateListAnimator(null);
    }

    private LinearLayout messageRow(boolean mine) {
        welcome.setVisibility(View.GONE);
        LinearLayout row = ui.row();
        row.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        row.setGravity((mine ? Gravity.RIGHT : Gravity.LEFT) | Gravity.TOP);
        row.setPadding(mine ? dp(40) : 0, dp(7), mine ? 0 : dp(32), dp(7));
        if (!mine) {
            ImageView mark = new ImageView(this);
            mark.setImageDrawable(ui.icon(R.drawable.ic_audio_lines, ui.accent, 20));
            mark.setPadding(dp(6), dp(6), dp(6), dp(6));
            mark.setBackground(ui.shape(ui.tint, 16));
            mark.setContentDescription("Phone AI");
            LinearLayout.LayoutParams avatar = new LinearLayout.LayoutParams(dp(32), dp(32));
            avatar.setMargins(0, dp(4), dp(9), 0);
            row.addView(mark, avatar);
        }
        messageList.addView(row, -1, -2);
        return row;
    }

    private TextView messageText(String text, boolean mine) {
        TextView body = ui.label(text.trim(), 16, mine ? ui.onAccent : ui.ink, false);
        body.setLineSpacing(dp(2), 1.1f);
        body.setTextIsSelectable(true);
        body.setMaxWidth(dp(540));
        return body;
    }

    private TextView addMessage(String role, String text) {
        if (messageList == null || text == null || text.trim().isEmpty()) return null;
        boolean mine = "user".equals(role);
        TextView bubble = messageText(text, mine);
        bubble.setPadding(dp(15), dp(10), dp(15), dp(11));
        bubble.setBackground(ui.shape(mine ? ui.accent : ui.paper, 17));
        messageRow(mine).addView(bubble, -2, -2);
        return bubble;
    }
    private void addVoiceReply(String session, String text) {
        TextView reply = addMessage("assistant", text);
        TextView previous = voiceTurns.anchorReply(session, reply);
        if (previous == null) return;
        int index = messageList.indexOfChild((View) previous.getParent());
        View row = (View) reply.getParent();
        if (index >= 0 && messageList.indexOfChild(row) != index + 1) {
            messageList.removeView(row);
            messageList.addView(row, index + 1);
        }
    }

    private void renderTaskNotices() {
        try {
            JSONArray notices = TaskNotifications.inbox(this);
            boolean added = false;
            for (int i = 0; i < notices.length(); i++) {
                JSONObject notice = notices.getJSONObject(i);
                String id = notice.optString("session_id");
                boolean terminal = notice.optBoolean("terminal");
                boolean fresh = renderedTaskNotices.add(notice.getString("id"));
                // A receipt can fill in a transcript after its notification was
                // already drawn. Only deduplicate the assistant's side.
                String transcript = notice.isNull("transcript") ? "" : notice.optString("transcript").trim();
                if (!transcript.isEmpty()) {
                    voiceBubble(id, transcript, terminal ? VoiceTurns.Source.TERMINAL : VoiceTurns.Source.WAITING);
                    if (terminal && audioPrefs().contains("base:" + id)) forgetAudio(id);
                } else if (fresh && !id.isEmpty() && !id.startsWith("img-")) {
                    voiceBubble(id, terminal ? "语音未能转写" : "正在转写…", VoiceTurns.Source.STATUS);
                }
                if (!fresh) continue;
                String pendingImage = getSharedPreferences("image_jobs", MODE_PRIVATE).getString("session", "");
                if (terminal && !pendingImage.isEmpty() && id.equals(pendingImage)) {
                    getSharedPreferences("image_jobs", MODE_PRIVATE).edit().remove("session").apply();
                    imageRequestBusy = false;
                    if (imageUploaded && imageBytes != null) imageStatus.setText("当前图片");
                    updateImageSendState();
                }
                addVoiceReply(id, notice.getString("text"));
                added = true;
            }
            if (added) scrollToLatest();
        } catch (Exception error) { Log.w("PhoneAI.Tasks", "Cannot display saved task messages", error); }
    }

    private void addImageMessage(String role, String text, byte[] image) {
        if (image == null) { addMessage(role, text); return; }
        LinearLayout bubble = ui.column();
        bubble.setPadding(dp(6), dp(6), dp(6), dp(10));
        bubble.setBackground(ui.shape(ui.accent, 17));
        ImageView photo = new ImageView(this);
        photo.setContentDescription("我发送的照片");
        photo.setScaleType(ImageView.ScaleType.CENTER_CROP);
        photo.setBackground(ui.shape(ui.canvas, 12));
        photo.setClipToOutline(true);
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = 2;
        photo.setImageBitmap(BitmapFactory.decodeByteArray(image, 0, image.length, options));
        bubble.addView(photo, -1, dp(160));
        TextView body = messageText(text, true);
        body.setPadding(dp(8), dp(8), dp(8), 0);
        bubble.addView(body, -1, -2);
        messageRow(true).addView(bubble, dp(228), -2);
    }

    private void updateComposer() {
        boolean photo = imageBytes != null && !videoStreaming && !busy;
        photoPanel.setVisibility(photo ? View.VISIBLE : View.GONE);
        shortcuts.setVisibility(!videoStreaming && !photo ? View.VISIBLE : View.GONE);
        welcome.setVisibility(messageList.getChildCount() == 0 && !videoStreaming && !photo
                ? View.VISIBLE : View.GONE);
        for (int i = 0; i < shortcuts.getChildCount() - 1; i++) {
            View item = shortcuts.getChildAt(i);
            item.setEnabled(!busy);
            item.setAlpha(busy ? .45f : 1f);
        }
    }

    private void updateImageSendState() {
        if (imageSend == null) return;
        boolean ready = !imageRequestBusy && imageBytes != null && imageBytes.length > 0
                && (!imageUploaded || !chatInput.getText().toString().trim().isEmpty());
        imageSend.setEnabled(ready);
        imageSend.setAlpha(ready ? 1f : .4f);
        updateComposer();
    }

    private void addStatus(String text, boolean error) {
        if (banner == null || text == null || text.trim().isEmpty()) return;
        banner.removeCallbacks(hideBanner);
        banner.setText(text.trim());
        banner.setTextColor(error ? ui.danger : ui.accent);
        banner.setBackgroundColor(error ? ui.alert : ui.tint);
        banner.setVisibility(View.VISIBLE);
        banner.postDelayed(hideBanner, error ? 6500 : 3000);
    }

    private void addRhythmStatus(String text, boolean error) {
        android.text.SpannableString line = new android.text.SpannableString(text.trim());
        if (error) line.setSpan(new android.text.style.ForegroundColorSpan(ui.danger), 0, line.length(), 0);
        rhythmLines.add(line);
        showRhythmLines();
    }

    private void clearRhythmStatus() {
        rhythmLines.clear();
        showRhythmLines();
    }

    private void setActionButtonState(String label, String description, boolean enabled) {
        boolean stop = "结束".equals(label);
        int foreground = stop ? ui.onDanger : ui.onAccent;
        int icon = stop ? R.drawable.ic_square : (enabled ? R.drawable.ic_mic : R.drawable.ic_audio_lines);
        actionButton.setCompoundDrawablesRelative(ui.icon(icon, foreground, 22), null, null, null);
        actionButton.setTextColor(foreground);
        actionButton.setBackground(ui.ripple(stop ? ui.danger : ui.accent, 27));
        actionButton.setText(label);
        actionButton.setContentDescription(description);
        actionButton.setEnabled(enabled);
        actionButton.setAlpha(enabled ? 1f : .6f);
        updateComposer();
    }
    private void togglePet() {
        try (java.io.InputStream ignored = getAssets().open("pet/manifest.json")) {
            // The public build omits third-party animation frames.
        } catch (java.io.IOException missing) {
            addStatus("当前版本未包含桌宠动画资源", true);
            return;
        }
        if (android.os.Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(this)) {
            startActivityForResult(new android.content.Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    android.net.Uri.parse("package:" + getPackageName())), PET_PERMISSION_REQUEST);
            addStatus("请允许 Phone AI 显示桌宠悬浮窗", false);
            return;
        }
        PetOverlayService.start(this);
        addStatus("桌宠已出现：双击打开 Phone AI，按聆听按钮对话，长按功能菜单", false);
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, android.content.Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == CAMERA_REQUEST) {
            Uri uri = pendingCameraUri;
            pendingCameraUri = null;
            if (resultCode != RESULT_OK || uri == null) {
                deleteUri(uri);
                setImageStatus("已取消拍照", false);
                return;
            }
            imageSourceUri = uri;
            selectImage(uri, "camera");
            return;
        }
        if (requestCode == GALLERY_REQUEST) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null)
                selectImage(data.getData(), "gallery");
            else setImageStatus("已取消选择", false);
            return;
        }
        if (requestCode == PET_PERMISSION_REQUEST) {
            if (Settings.canDrawOverlays(this)) togglePet();
            else addStatus("桌宠悬浮窗尚未授权，可再次点击桌宠按钮开启", false);
        }
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        if (pendingCameraUri != null) state.putParcelable("camera_uri", pendingCameraUri);
    }

    @Override protected void onDestroy() {
        recording = false;
        if (videoStreaming) stopGeminiVideo();
        imageGeneration++;
        if (imageClient != null) imageClient.cancel();
        imageExecutor.shutdownNow();
        if (previewBitmap != null) { previewBitmap.recycle(); previewBitmap = null; }
        if (!isChangingConfigurations()) deletePendingCamera();
        super.onDestroy();
    }

    private String selectAudioBase() throws Exception {
        Exception last = null;
        for (String base : AUDIO_BASES) {
            try {
                // Only select a route before uploading; retrying a chunk after
                // an ambiguous network failure can append the audio twice.
                HttpURLConnection probe = (HttpURLConnection) new URL(base + "/health").openConnection();
                try {
                    probe.setConnectTimeout(1500);
                    probe.setReadTimeout(2000);
                    int code = probe.getResponseCode();
                    Log.i(AUDIO_TAG, "health_probe; route=" + base + "; code=" + code);
                    if (code != 200) throw new java.io.IOException("Bridge unhealthy");
                } finally { probe.disconnect(); }
            } catch (Exception error) {
                Log.w(AUDIO_TAG, "health_probe_failed; route=" + base
                        + "; type=" + error.getClass().getSimpleName());
                last = error;
                continue;
            }
            return base;
        }
        throw last == null ? new java.io.IOException("audio bridge unavailable") : last;
    }

    private void uploadChunk(String base, String session, byte[] data) throws Exception {
        postTo(base + "/v1/audio/chunk", session, data, data.length);
    }

    private static final class UnknownReceipt extends Exception {}
    private static final class ReceiptFormatException extends Exception {}

    private JSONObject awaitAudioResult(String base, String session, String conversation) throws Exception {
        long started = android.os.SystemClock.elapsedRealtime();
        long deadline = started + 1_200_000L;
        boolean background = false;
        int failures = 0;
        while (true) {
            if (isDestroyed() || isFinishing()) throw new java.io.IOException("screen closed");
            JSONObject result;
            try {
                String raw = postTo(base + "/v1/audio/finish", session, new byte[]{0}, 1, conversation);
                try { result = new JSONObject(raw); } catch (org.json.JSONException malformed) { throw new ReceiptFormatException(); }
            } catch (BridgeHttpException error) {
                if (error.code == 404) {
                    runOnUiThread(() -> forgetAudio(session));
                    throw new UnknownReceipt();
                }
                if (error.code < 500 && error.code != 408 && error.code != 429) throw error;
                if (++failures >= 2) throw error;
                base = alternateAudioBase(base);
                continue;
            } catch (java.io.IOException error) {
                if (++failures >= 2 || android.os.SystemClock.elapsedRealtime() >= deadline) throw error;
                base = alternateAudioBase(base);
                continue;
            }
            failures = 0;
            String status = result.optString("task_status");
            if (!"queued".equals(status) && !"running".equals(status)) {
                if (audioPrefs().contains("base:" + session)) audioPrefs().edit().putString("base:" + session, base).apply();
                return result;
            }
            JSONObject asr = result.optJSONObject("asr");
            String heard = asr == null || asr.isNull("text") ? "" : asr.optString("text").trim();
            if (!heard.isEmpty())
                runOnUiThread(() -> voiceBubble(session, heard, VoiceTurns.Source.PROGRESS));
            JSONArray notices = result.optJSONArray("notices");
            if (notices != null && notices.length() > 0) {
                TaskNotifications.receive(this, notices);
                runOnUiThread(this::renderTaskNotices);
            }
            long now = android.os.SystemClock.elapsedRealtime();
            if (now >= deadline) throw new java.io.IOException("still processing");
            if (!background && now - started >= 45000L) {
                background = true;
                runOnUiThread(() -> {
                    releaseMic(session);
                    addStatus("这条语音还在处理，结果会显示在这里。可以继续聆听。", false);
                });
            }
            Thread.sleep(background ? 5000L : 1000L);
        }
    }

    private String alternateAudioBase(String base) {
        return AUDIO_BASES.length > 1 && AUDIO_BASES[0].equals(base) ? AUDIO_BASES[1] : AUDIO_BASES[0];
    }

    private static final class BridgeHttpException extends java.io.IOException {
        final int code;
        BridgeHttpException(int code) { super("bridge HTTP " + code); this.code = code; }
    }

    private String postTo(String endpoint, String session, byte[] data, int length) throws Exception {
        return postTo(endpoint, session, data, length, conversationId);
    }

    private String postTo(String endpoint, String session, byte[] data, int length, String conversation) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(endpoint).openConnection();
        final String path = new URL(endpoint).getPath();
        final long startedAt = System.nanoTime();
        int code = -1;
        try {
        c.setRequestMethod("POST"); c.setDoOutput(true); c.setConnectTimeout(2000);
        c.setReadTimeout(endpoint.endsWith("/finish") ? 40000 : endpoint.endsWith("/action-result") ? 600000 : 30000);
        c.setRequestProperty("Content-Type", "application/octet-stream");
        c.setRequestProperty("X-Session-Id", session);
        c.setRequestProperty("X-Conversation-Id", conversation);
        if (endpoint.endsWith("/finish")) c.setRequestProperty("X-Transcript-Progress", "1");
        if (endpoint.endsWith("/finish")) c.setRequestProperty("X-Async-Result", "1");
        if (endpoint.endsWith("/finish")) c.setRequestProperty("X-Task-Notices", "1");
        // Every command is explicitly phone-originated. The PC is an execution
        // plane, while RayNeo records remain a passive knowledge source.
        c.setRequestProperty("X-Command-Origin", "phone-agent");
        if (endpoint.endsWith("/action-result")) {
            try (InputStream configInput = new java.io.FileInputStream(
                    new java.io.File(getFilesDir(), "relay.json"))) {
                ByteArrayOutputStream configBytes = new ByteArrayOutputStream();
                byte[] buffer = new byte[1024]; int count;
                while ((count = configInput.read(buffer)) != -1) configBytes.write(buffer, 0, count);
                JSONObject config = new JSONObject(configBytes.toString("UTF-8"));
                c.setRequestProperty("Authorization", "Bearer " + config.getString("token"));
            }
        }
        c.setFixedLengthStreamingMode(length);
        OutputStream out = c.getOutputStream(); out.write(data, 0, length); out.close();
        code = c.getResponseCode();
        InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
        ByteArrayOutputStream received = new ByteArrayOutputStream();
        if (in != null) { byte[] buffer = new byte[4096]; int n;
            while ((n = in.read(buffer)) != -1) { if (received.size() + n > (endpoint.endsWith("/finish") ? 512 * 1024 : 65536)) throw new ReceiptFormatException(); received.write(buffer, 0, n); }
            in.close();
        }
        Log.i(AUDIO_TAG, "http; path=" + path + "; code=" + code
                + "; bytes=" + length + "; ms=" + ((System.nanoTime() - startedAt) / 1_000_000L));
        if (code < 200 || code >= 300) throw new BridgeHttpException(code);
        return received.toString("UTF-8");
        } catch (Exception error) {
            Log.w(AUDIO_TAG, "http_failed; path=" + path + "; code=" + code
                    + "; type=" + error.getClass().getSimpleName()
                    + "; ms=" + ((System.nanoTime() - startedAt) / 1_000_000L));
            throw error;
        } finally { c.disconnect(); }
    }
}
