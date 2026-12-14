package com.zeyu.phoneai.assistant;

import android.app.KeyguardManager;
import android.app.ActivityManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ActivityNotFoundException;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.content.res.Configuration;
import android.media.Ringtone;
import android.media.RingtoneManager;
import android.net.Uri;
import android.graphics.Insets;
import android.graphics.PixelFormat;
import android.graphics.Point;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import android.view.Gravity;
import android.view.Choreographer;
import android.view.View;
import android.view.MotionEvent;
import android.widget.Button;
import android.widget.LinearLayout;
import java.io.File;
import java.io.FileOutputStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.WindowMetrics;

public final class PetOverlayService extends Service implements PetOverlayView.Listener {
    public static final String ACTION_START = "com.zeyu.phoneai.assistant.PET_START";
    public static final String ACTION_STOP = "com.zeyu.phoneai.assistant.PET_STOP";
    private static final String CHANNEL_ID = "phone-ai-pet";
    private static final int NOTIFICATION_ID = 71;
    private static volatile PetOverlayService instance;
    private static final String PREF_PENDING_COMPLETION = "pending_completion";
    private static final String PREF_PENDING_COMPLETION_SUCCESS = "pending_completion_success";
    private static final String PREF_PENDING_COMPLETION_TIME = "pending_completion_time";
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final PetMotion motion = new PetMotion();
    private final PetDrag drag = new PetDrag();
    private Choreographer choreographer;
    private boolean motionFrameScheduled;
    private boolean positionPending;
    private boolean geometryPending;
    private boolean trackingDrag;
    private boolean translationDragActive;
    private long latestMoveTime;
    private long inputAgeTotal;
    private long maxInputAge;
    private int dragMoves;
    private int dragCommits;
    private WindowManager windowManager;
    private boolean accessibilityWindow;
    /** The accessibility service instance that owns the current overlay token. */
    private PhoneAccessibilityService accessibilityOwner;
    /** A dead accessibility instance must not be reused while Android rebinds it. */
    private PhoneAccessibilityService invalidAccessibilityOwner;
    private Runnable accessibilityRetry;
    private boolean watchdogScheduled;
    private PetOverlayView petView;
    private WindowManager.LayoutParams windowParams;
    private boolean attached;
    private long lastTap;
    private long lastFrame;
    private Runnable pendingTap;
    private boolean screenVisible;
    private PetGeometry geometry;
    private int screenLeft;
    private int screenTop;
    private int screenRight;
    private int screenBottom;
    private View toolsMenu;
    private boolean pendingMenu;
    private boolean toolBusy;
    private boolean capturing;
    private boolean destroyed;
    private int captureGeneration;
    private final ExecutorService toolsExecutor = Executors.newFixedThreadPool(2);
    private PetBridgeClient mutterClient;
    private Ringtone completionRingtone;

    private static final long ACCESSIBILITY_RETRY_MS = 500L;
    private static final long OVERLAY_WATCHDOG_MS = 8000L;

    /**
     * Queue a small overlay reminder when a background Phone AI session ends.
     * The preference makes the reminder survive a service restart or a locked screen.
     */
    static void notifyConversationComplete(Context context, boolean success) {
        notifyTaskMessage(context, success ? "回答好啦，双击我回来看看" : "这次没答好，双击我看看", success, true);
    }

    static void notifyTaskMessage(Context context, String text, boolean success, boolean terminal) {
        queueTaskMessage(context, text, success, terminal, null);
    }

    static synchronized boolean queueTaskMessage(Context context, String text, boolean success, boolean terminal, String noticeId) {
        android.content.SharedPreferences prefs = context.getSharedPreferences("pet", MODE_PRIVATE);
        if (noticeId != null && noticeId.equals(prefs.getString("last_task_notice", ""))) return true;
        android.content.SharedPreferences.Editor editor = prefs.edit().putBoolean(PREF_PENDING_COMPLETION, true)
                .putBoolean(PREF_PENDING_COMPLETION_SUCCESS, success)
                .putString("pending_completion_text", text)
                .putBoolean("pending_completion_terminal", terminal)
                .putLong(PREF_PENDING_COMPLETION_TIME, System.currentTimeMillis());
        if (noticeId != null) editor.putString("last_task_notice", noticeId);
        if (!editor.commit()) return false;
        PetOverlayService service = instance;
        if (service != null) {
            service.handler.post(service::showPendingCompletion);
        } else if (isEnabled(context) && Settings.canDrawOverlays(context)) {
            start(context);
        }
        return true;
    }

    public static boolean isEnabled(Context context) {
        return context.getSharedPreferences("pet", MODE_PRIVATE).getBoolean("enabled", false);
    }

    public static void start(Context context) {
        if (!Settings.canDrawOverlays(context)) {
            Log.w("PhoneAIPet", "start_skipped_overlay_permission_missing");
            return;
        }
        context.getSharedPreferences("pet", MODE_PRIVATE).edit().putBoolean("enabled", true).apply();
        Intent intent = new Intent(context, PetOverlayService.class).setAction(ACTION_START);
        try {
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent);
            else context.startService(intent);
            Log.i("PhoneAIPet", "start_requested");
        } catch (RuntimeException error) {
            Log.e("PhoneAIPet", "start_failed", error);
        }
    }

    public static void stop(Context context) {
        context.getSharedPreferences("pet", MODE_PRIVATE).edit().putBoolean("enabled", false).apply();
        context.stopService(new Intent(context, PetOverlayService.class));
    }

    private final BroadcastReceiver screenReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) { updateScreenState(); }
    };

    @Override public void onCreate() {
        super.onCreate();
        instance = this;
        Log.i("PhoneAIPet", "service_created");
        // Do not create the pet with the ordinary application overlay while
        // the accessibility service is still binding.  That window tier is
        // below translation overlays and is exactly what caused the pet to
        // disappear behind translated text on Moto.
        windowManager = null;
        accessibilityWindow = false;
        choreographer = Choreographer.getInstance();
        IntentFilter filter = new IntentFilter(Intent.ACTION_SCREEN_OFF);
        filter.addAction(Intent.ACTION_SCREEN_ON);
        filter.addAction(Intent.ACTION_USER_PRESENT);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(screenReceiver, filter, RECEIVER_EXPORTED);
        else registerReceiver(screenReceiver, filter);
        handler.postDelayed(overlayWatchdog, OVERLAY_WATCHDOG_MS);
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        Log.i("PhoneAIPet", "service_start action=" + (intent == null ? "" : intent.getAction()));
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            getSharedPreferences("pet", MODE_PRIVATE).edit().putBoolean("enabled", false).apply();
            stopSelf();
            return START_NOT_STICKY;
        }
        if (!Settings.canDrawOverlays(this)) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (Build.VERSION.SDK_INT >= 34)
            startForeground(NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        else startForeground(NOTIFICATION_ID, notification());
        TranslationTunnel.get(this).start();
        if (!attached) startOrWaitForAccessibility();
        else updateScreenState();
        return START_STICKY;
    }

    /** Start only after the accessibility service owns the window manager. */
    private void startOrWaitForAccessibility() {
        if (destroyed) return;
        PhoneAccessibilityService owner = PhoneAccessibilityService.getInstance();
        WindowManager accessibilityManager = PhoneAccessibilityService.getAccessibilityWindowManager();
        if (owner == null || accessibilityManager == null || owner == invalidAccessibilityOwner) {
            scheduleAccessibilityRetry();
            return;
        }
        if (attached && owner == accessibilityOwner) return;
        if (attached) detachPetForAccessibilityRebind("accessibility_instance_changed");
        accessibilityOwner = owner;
        invalidAccessibilityOwner = null;
        if (accessibilityManager != null) {
            windowManager = accessibilityManager;
            accessibilityWindow = true;
            startPet();
            return;
        }
        scheduleAccessibilityRetry();
    }

    private void scheduleAccessibilityRetry() {
        if (accessibilityRetry == null) {
            accessibilityRetry = () -> {
                accessibilityRetry = null;
                startOrWaitForAccessibility();
            };
        }
        handler.removeCallbacks(accessibilityRetry);
        handler.postDelayed(accessibilityRetry, ACCESSIBILITY_RETRY_MS);
        Log.i("PhoneAIPet", "Waiting for accessibility service before attaching pet");
    }

    /** Called by PhoneAccessibilityService.onServiceConnected(). */
    static void onAccessibilityReady() {
        PetOverlayService service = instance;
        if (service != null) service.handler.post(service::startOrWaitForAccessibility);
    }

    /**
     * Keep the pet above same-tier accessibility overlays such as translation.
     * WindowManager orders windows in insertion order within the same type;
     * reinsert the existing pet after a translation batch is added.
     */
    static void bringToFront() {
        PetOverlayService service = instance;
        if (service != null) service.handler.post(service::reinsertPetAtTop);
    }

    private void reinsertPetAtTop() {
        if (destroyed || !attached || petView == null || windowManager == null || windowParams == null) return;
        PetOverlayView current = petView;
        current.prepareForWindowReattach();
        boolean reattached = false;
        try {
            windowManager.removeViewImmediate(current);
            windowManager.addView(current, windowParams);
            attached = true;
            reattached = true;
            Log.d("PhoneAIPet", "Pet overlay reinserted above translation");
        } catch (RuntimeException error) {
            Log.w("PhoneAIPet", "Cannot reinsert pet above translation", error);
            attached = false;
        } finally {
            current.finishWindowReattach(reattached);
        }
        if (!reattached && !destroyed) startOrWaitForAccessibility();
    }

    /**
     * AccessibilityService owns the token used by TYPE_ACCESSIBILITY_OVERLAY.
     * Android removes that token when the service is rebound, so discard the
     * old view before the next service instance tries to attach a new one.
     */
    static void onAccessibilityLost(PhoneAccessibilityService lost) {
        PetOverlayService service = instance;
        if (service != null) {
            service.handler.post(() -> service.handleAccessibilityLost(lost));
        }
    }

    private void handleAccessibilityLost(PhoneAccessibilityService lost) {
        if (destroyed) return;
        if (lost != null) invalidAccessibilityOwner = lost;
        detachPetForAccessibilityRebind("accessibility_service_destroyed");
        scheduleAccessibilityRetry();
    }

    private void detachPetForAccessibilityRebind(String reason) {
        stopMotion();
        cancelTap();
        pendingMenu = false;
        hideToolsMenu();
        if (petView != null && windowManager != null) {
            try { windowManager.removeView(petView); }
            catch (RuntimeException error) {
                Log.w("PhoneAIPet", "Overlay already removed during rebind: " + reason, error);
            }
        }
        if (petView != null) petView.dispose();
        petView = null;
        attached = false;
        windowParams = null;
        geometry = null;
        windowManager = null;
        accessibilityWindow = false;
        screenVisible = false;
        motionFrameScheduled = false;
        Log.i("PhoneAIPet", "Overlay detached for accessibility rebind: " + reason);
    }

    private final Runnable overlayWatchdog = new Runnable() {
        @Override public void run() {
            if (destroyed) return;
            watchdogScheduled = false;
            if (isEnabled(PetOverlayService.this)
                    && Settings.canDrawOverlays(PetOverlayService.this)) {
                PhoneAccessibilityService current = PhoneAccessibilityService.getInstance();
                boolean ownerChanged = current != null && current != accessibilityOwner;
                boolean viewLost = attached && petView != null && petView.getParent() == null;
                if (!attached || ownerChanged || viewLost) {
                    if (ownerChanged || viewLost) {
                        if (current != null && current != accessibilityOwner)
                            invalidAccessibilityOwner = accessibilityOwner;
                        detachPetForAccessibilityRebind(viewLost ? "window_missing" : "watchdog_owner_changed");
                    }
                    startOrWaitForAccessibility();
                }
            }
            if (!destroyed && !watchdogScheduled) {
                watchdogScheduled = true;
                handler.postDelayed(this, OVERLAY_WATCHDOG_MS);
            }
        }
    };

    private void startPet() {
        if (!accessibilityWindow || windowManager == null) {
            startOrWaitForAccessibility();
            return;
        }
        petView = new PetOverlayView(this, this);
        // The pet must be above the translation windows.  An accessibility
        // overlay is the only app-visible window tier above ordinary overlay
        // windows. The user must enable the accessibility service in Settings.
        int petWindowType = WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY;
        windowParams = new WindowManager.LayoutParams(dp(152), dp(180),
                petWindowType,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                        | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT);
        windowParams.gravity = Gravity.TOP | Gravity.LEFT;
        windowParams.setTitle("Phone AI Pet");
        if (Build.VERSION.SDK_INT >= 30) windowParams.setFitInsetsTypes(0);
        configureBounds();
        Point display = displaySize();
        motion.move(display.x - windowParams.width - dp(12), display.y - windowParams.height - dp(88));
        windowParams.x = Math.round(motion.x);
        windowParams.y = Math.round(motion.y);
        try {
            windowManager.addView(petView, windowParams);
            attached = true;
            Log.i("PhoneAIPet", "Overlay attached type=" + petWindowType);
            getSharedPreferences("pet", MODE_PRIVATE).edit().putBoolean("enabled", true).apply();
            updateScreenState();
            handler.post(this::showPendingCompletion);
            Log.i("PhoneAIPet", "Overlay attached");
        } catch (RuntimeException error) {
            Log.e("PhoneAIPet", "Cannot attach overlay", error);
            petView.dispose();
            petView = null;
            attached = false;
            windowManager = null;
            accessibilityWindow = false;
            scheduleAccessibilityRetry();
        }
    }

    private Notification notification() {
        NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26) manager.createNotificationChannel(new NotificationChannel(
                CHANNEL_ID, "Phone AI 桌宠", NotificationManager.IMPORTANCE_LOW));
        int flags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        PendingIntent open = PendingIntent.getActivity(this, 71, assistantIntent(), flags);
        PendingIntent close = PendingIntent.getService(this, 72,
                new Intent(this, PetOverlayService.class).setAction(ACTION_STOP), flags);
        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID) : new Notification.Builder(this);
        return builder.setSmallIcon(android.R.drawable.ic_menu_view)
                .setContentTitle("Phone AI 桌宠已在陪伴")
                .setContentText("单击 Gemini，双击打开 Phone AI，长按功能菜单")
                .setContentIntent(open).setOngoing(true)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, "收起桌宠", close).build();
    }

    private Intent assistantIntent() {
        return new Intent(this, PhoneAssistantActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP
                        | Intent.FLAG_ACTIVITY_SINGLE_TOP);
    }

    /**
     * Bring the existing Phone AI page forward when possible. Starting the
     * activity from the overlay service every time can create a second task
     * on some Android launchers, especially for an assistant-typed task.
     */
    private boolean openAssistantPageFromPet() {
        ActivityManager activityManager = (ActivityManager) getSystemService(ACTIVITY_SERVICE);
        if (activityManager != null) {
            for (ActivityManager.AppTask appTask : activityManager.getAppTasks()) {
                ActivityManager.RecentTaskInfo taskInfo = appTask.getTaskInfo();
                if (taskInfo == null) continue;
                ComponentName base = taskInfo.baseActivity;
                ComponentName top = taskInfo.topActivity;
                boolean isPhoneAiTask = (base != null && PhoneAssistantActivity.class.getName().equals(base.getClassName()))
                        || (top != null && PhoneAssistantActivity.class.getName().equals(top.getClassName()));
                if (!isPhoneAiTask) continue;
                try {
                    appTask.moveToFront();
                    Log.i("PhoneAIPet", "Double tap: brought existing Phone AI task to front, taskId=" + taskInfo.id);
                    return true;
                } catch (RuntimeException error) {
                    Log.w("PhoneAIPet", "Cannot bring existing Phone AI task to front", error);
                }
            }
        }
        try {
            startActivity(assistantIntent());
            Log.i("PhoneAIPet", "Double tap: opened Phone AI page");
            return true;
        } catch (ActivityNotFoundException | SecurityException error) {
            Log.w("PhoneAIPet", "Cannot open Phone AI page", error);
            return false;
        }
    }

    private void openGemini() {
        Intent intent = getPackageManager().getLaunchIntentForPackage("com.google.android.apps.bard");
        if (intent == null) {
            petView.say("没有找到 Gemini，请先安装并启用应用");
            Log.w("PhoneAIPet", "Single tap: Gemini launcher unavailable");
            return;
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            startActivity(intent);
            Log.i("PhoneAIPet", "Single tap: opened Gemini");
        } catch (ActivityNotFoundException | SecurityException error) {
            petView.say("暂时无法打开 Gemini");
            Log.w("PhoneAIPet", "Cannot open Gemini", error);
        }
    }

    @Override public void onTouchStart(float pointerX, float pointerY) {
        hideToolsMenu();
        pendingMenu = false;
        stopMotion();
        drag.begin(pointerX, pointerY,
                motion.x + (geometry == null ? windowParams.width / 2f : geometry.anchorX),
                motion.y + (geometry == null ? windowParams.height - dp(6) : geometry.anchorY));
        requestInteractionRefresh(true);
    }

    private void stopMotion() {
        motion.stop();
        choreographer.removeFrameCallback(motionFrame);
        motionFrameScheduled = false;
    }

    @Override public void onTouchEnd() {
        if (!motion.isMoving()) requestInteractionRefresh(false);
        if (pendingMenu) { pendingMenu = false; showToolsMenu(); }
    }

    private void requestInteractionRefresh(boolean active) {
        float rate = active ? 60f : 0f;
        if (windowParams == null || windowParams.preferredRefreshRate == rate) return;
        windowParams.preferredRefreshRate = rate;
        geometryPending = true;
        updatePosition();
        Log.i("PhoneAIPet", "Interaction refresh request: " + rate);
    }

    private void cancelTap() {
        if (pendingTap != null) handler.removeCallbacks(pendingTap);
        pendingTap = null;
        lastTap = 0;
    }

    @Override public void onDragStart() {
        cancelTap();
        pendingMenu = false;
        hideToolsMenu();
        trackingDrag = true;
        translationDragActive = true;
        ScreenTranslation.onPetDragStart();
        dragMoves = dragCommits = 0;
        inputAgeTotal = maxInputAge = 0;
    }

    @Override public void onTap() {
        long now = SystemClock.uptimeMillis();
        if (pendingTap != null && now - lastTap <= 360L) {
            cancelTap();
            petView.playClick();
            if (!openAssistantPageFromPet()) {
                petView.say("Phone AI 助理还没有就绪");
            }
            return;
        }
        lastTap = now;
        pendingTap = () -> {
            pendingTap = null;
            petView.playClick();
            openGemini();
        };
        handler.postDelayed(pendingTap, 360L);
    }

    @Override public void onLongPress() {
        cancelTap();
        pendingMenu = true;
    }

    private void showToolsMenu() {
        if (!attached || !screenVisible || capturing || destroyed) return;
        hideToolsMenu();
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(8), dp(8), dp(8), dp(8));
        GradientDrawable background = new GradientDrawable();
        background.setColor(Color.rgb(26, 34, 51)); background.setCornerRadius(dp(20));
        background.setStroke(dp(1), Color.rgb(104, 161, 197)); panel.setBackground(background);
        String[] labels = {"碎碎念", "文字翻译", "截图翻译", "拍照聊天", "相册聊天"};
        for (int i = 0; i < labels.length; i++) {
            final int action = i;
            Button button = new Button(this);
            button.setText(labels[i]); button.setAllCaps(false); button.setTextColor(Color.WHITE);
            button.setBackgroundTintList(android.content.res.ColorStateList.valueOf(Color.rgb(43, 64, 86)));
            if (action == 1) {
                GradientDrawable stateDot = new GradientDrawable();
                stateDot.setShape(GradientDrawable.OVAL);
                stateDot.setColor(ScreenTranslation.isEnabled(this) ? Color.rgb(85, 210, 125) : Color.rgb(220, 82, 92));
                stateDot.setSize(dp(10), dp(10));
                button.setCompoundDrawablesWithIntrinsicBounds(stateDot, null, null, null);
                button.setCompoundDrawablePadding(dp(8));
                button.setContentDescription("文字翻译，" + (ScreenTranslation.isEnabled(this) ? "已开启" : "已关闭"));
            }
            panel.addView(button, new LinearLayout.LayoutParams(-1, dp(48)));
            button.setOnClickListener(v -> {
                hideToolsMenu();
                if (action == 0) requestMutter();
                else if (action == 1) ScreenTranslation.toggle(this);
                else if (action == 2) captureTranslation();
                else openImageChat(action == 3 ? "camera" : "gallery");
            });
        }
        panel.setOnTouchListener((v, event) -> {
            if (event.getActionMasked() == MotionEvent.ACTION_OUTSIDE) { hideToolsMenu(); return true; }
            return false;
        });
        int width = Math.min(dp(200), screenRight - screenLeft);
        int height = dp(256);
        WindowManager.LayoutParams params = new WindowManager.LayoutParams(width, height,
                windowParams.type, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL | WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
                PixelFormat.TRANSLUCENT);
        params.gravity = Gravity.TOP | Gravity.LEFT;
        if (Build.VERSION.SDK_INT >= 30) params.setFitInsetsTypes(0);
        params.x = Math.max(screenLeft, Math.min(screenRight - width, windowParams.x));
        params.y = Math.max(screenTop, Math.min(screenBottom - height, windowParams.y - height));
        params.setTitle("Phone AI Pet Tools");
        try { windowManager.addView(panel, params); toolsMenu = panel; }
        catch (RuntimeException error) { petView.say("菜单暂时无法打开"); }
    }

    private void hideToolsMenu() {
        if (toolsMenu == null) return;
        try { windowManager.removeView(toolsMenu); } catch (RuntimeException ignored) { }
        toolsMenu = null;
    }

    private void openImageChat(String action) {
        if (!screenVisible || destroyed) return;
        try {
            // Image chat lives in the same composer as the double-tap Phone AI
            // page. This keeps the text input, + picker, voice control and image
            // conversation in one place instead of opening a second window.
            startActivity(assistantIntent().putExtra("image_action", action));
        } catch (RuntimeException error) { petView.say("暂时无法打开 Phone AI 图片聊天"); }
    }

    private void requestMutter() {
        if (toolBusy) { petView.say("等鲸鲸想完这一句嘛"); return; }
        toolBusy = true;
        petView.say("让我想想，想对你说什么…");
        mutterClient = new PetBridgeClient(this);
        final PetBridgeClient client = mutterClient;
        toolsExecutor.execute(() -> {
            String reply;
            try {
                org.json.JSONObject result = client.mutter();
                reply = result.getString("text");
                getSharedPreferences("pet", MODE_PRIVATE).edit().putString("last_mutter", reply)
                        .putString("last_mutter_source", result.optString("source"))
                        .putLong("last_mutter_time", System.currentTimeMillis()).apply();
            }
            catch (Exception error) { reply = error.getMessage() == null ? "暂时联系不上 OpenClaw" : error.getMessage(); }
            final String text = reply;
            handler.post(() -> {
                toolBusy = false;
                if (!destroyed && attached && screenVisible) { petView.playMutter(); petView.say(text); }
            });
        });
    }

    private void openTranslation(boolean screenshot) {
        if (!screenVisible || destroyed) return;
        try { startActivity(new Intent(this, PetTranslationActivity.class)
                .putExtra("screenshot", screenshot).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); }
        catch (RuntimeException error) { petView.say("暂时无法打开翻译"); }
    }

    private void captureTranslation() {
        if (capturing || !screenVisible) return;
        ScreenTranslation.stop();
        capturing = true;
        final int request = ++captureGeneration;
        petView.setVisibility(View.INVISIBLE);
        handler.postDelayed(() -> {
            if (destroyed || request != captureGeneration || !screenVisible) { finishCapture(request, null); return; }
            toolsExecutor.execute(() -> {
                Exception failure = null;
                try {
                    byte[] bytes = PetScreenshot.capture();
                    synchronized (PetOverlayService.this) {
                        if (destroyed || request != captureGeneration) return;
                        try (FileOutputStream out = new FileOutputStream(new File(getCacheDir(), "pet-translation.jpg"))) { out.write(bytes); }
                    }
                } catch (Exception error) { failure = error; }
                final Exception error = failure;
                handler.post(() -> finishCapture(request, error));
            });
        }, 180L);
    }

    private void finishCapture(int request, Exception error) {
        if (destroyed || request != captureGeneration) return;
        capturing = false;
        updateScreenState();
        if (error != null) { if (screenVisible) petView.say(error.getMessage()); return; }
        if (screenVisible && new File(getCacheDir(), "pet-translation.jpg").isFile()) openTranslation(true);
    }

    @Override public void onMove(float pointerX, float pointerY, long eventTime) {
        float anchorX = geometry == null ? windowParams.width / 2f : geometry.anchorX;
        float anchorY = geometry == null ? windowParams.height - dp(6) : geometry.anchorY;
        motion.move(drag.anchorX(pointerX) - anchorX - motion.x,
                drag.anchorY(pointerY) - anchorY - motion.y);
        latestMoveTime = eventTime;
        dragMoves++;
        positionPending = true;
        scheduleMotionFrame();
    }

    @Override public void onRelease(float velocityX, float velocityY) {
        pendingMenu = false;
        if (positionPending) updatePosition();
        if (trackingDrag) {
            trackingDrag = false;
            Log.i("PhoneAIPet", "Drag position: moves=" + dragMoves + " commits=" + dragCommits
                    + " meanInputAgeMs=" + (dragCommits == 0 ? 0 : inputAgeTotal / dragCommits)
                    + " maxInputAgeMs=" + maxInputAge);
        }
        motion.fling(velocityX, velocityY);
        Log.i("PhoneAIPet", "Release: fling=" + motion.isMoving());
        if (motion.isMoving() && screenVisible) {
            petView.playDrag();
            lastFrame = SystemClock.uptimeMillis();
            scheduleMotionFrame();
        } else {
            petView.playIdle();
            finishPetDragTranslation();
        }
    }

    private void finishPetDragTranslation() {
        if (!translationDragActive) return;
        translationDragActive = false;
        ScreenTranslation.onPetDragEnd();
    }

    private void scheduleMotionFrame() {
        if (motionFrameScheduled || !attached || !screenVisible) return;
        motionFrameScheduled = true;
        choreographer.postFrameCallback(motionFrame);
    }

    private final Choreographer.FrameCallback motionFrame = new Choreographer.FrameCallback() {
        @Override public void doFrame(long frameTimeNanos) {
            motionFrameScheduled = false;
            if (!attached || !screenVisible) return;
            if (motion.isMoving()) {
                long now = frameTimeNanos / 1000000L;
                boolean moving = motion.step(Math.max(0, now - lastFrame) / 1000f);
                lastFrame = now;
                positionPending = true;
                if (moving) scheduleMotionFrame();
                else {
                    requestInteractionRefresh(false);
                    petView.playIdle();
                    Log.i("PhoneAIPet", "Fling settled");
                    finishPetDragTranslation();
                }
            }
            if (positionPending) updatePosition();
        }
    };

    private void updatePosition() {
        if (!attached) return;
        if (positionPending && trackingDrag) {
            long age = Math.max(0, SystemClock.uptimeMillis() - latestMoveTime);
            inputAgeTotal += age;
            maxInputAge = Math.max(maxInputAge, age);
            dragCommits++;
        }
        positionPending = false;
        int nextX = Math.round(motion.x);
        int nextY = Math.round(motion.y);
        if (windowParams.x == nextX && windowParams.y == nextY
                && !geometryPending) return;
        windowParams.x = nextX;
        windowParams.y = nextY;
        geometryPending = false;
        try { windowManager.updateViewLayout(petView, windowParams); }
        catch (RuntimeException error) {
            Log.e("PhoneAIPet", "Cannot update overlay", error);
            invalidAccessibilityOwner = accessibilityOwner;
            detachPetForAccessibilityRebind("window_update_failed");
            scheduleAccessibilityRetry();
        }
    }

    @Override public void onGeometryChanged(PetGeometry value) {
        geometryPending = true;
        float anchorX = motion.x + (geometry == null ? windowParams.width / 2f : geometry.anchorX);
        float anchorY = motion.y + (geometry == null ? windowParams.height - dp(6) : geometry.anchorY);
        geometry = value;
        windowParams.width = value.width;
        windowParams.height = value.height;
        updateMotionBounds();
        motion.move(anchorX - value.anchorX - motion.x, anchorY - value.anchorY - motion.y);
        updatePosition();
        Log.i("PhoneAIPet", "Geometry: sourceScale=" + value.scale + " window=" + value.width + "x" + value.height);
        Log.i("PhoneAIPet", "Body anchor: " + (motion.x + value.anchorX) + "," + (motion.y + value.anchorY));
    }

    private void updateMotionBounds() {
        if (geometry == null) motion.setBounds(screenLeft, screenTop,
                screenRight - windowParams.width, screenBottom - windowParams.height);
        else motion.setBounds(geometry.minimumWindowX(screenLeft), geometry.minimumWindowY(screenTop),
                geometry.maximumWindowX(screenRight), geometry.maximumWindowY(screenBottom));
    }

    private Point displaySize() {
        Point size = new Point();
        windowManager.getDefaultDisplay().getSize(size);
        if (Build.VERSION.SDK_INT >= 30) {
            android.graphics.Rect bounds = windowManager.getCurrentWindowMetrics().getBounds();
            size.set(bounds.width(), bounds.height());
        }
        return size;
    }

    private void configureBounds() {
        geometryPending = true;
        Point size = displaySize();
        int left = 0, top = dp(28), right = 0, bottom = dp(28);
        if (Build.VERSION.SDK_INT >= 30) {
            WindowMetrics metrics = windowManager.getCurrentWindowMetrics();
            Insets insets = metrics.getWindowInsets().getInsetsIgnoringVisibility(
                    WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            left = insets.left; top = insets.top; right = insets.right; bottom = insets.bottom;
        }
        screenLeft = left;
        screenTop = top;
        screenRight = size.x - right;
        screenBottom = size.y - bottom;
        float scale = Math.min(dp(128) / 270f, Math.min((screenRight - screenLeft) / 640f,
                Math.max(1, screenBottom - screenTop - dp(36)) / 360f));
        petView.setSourceScale(scale);
        if (geometry == null) {
            windowParams.width = Math.min(dp(152), Math.max(1, screenRight - screenLeft));
            windowParams.height = Math.min(dp(180), Math.max(1, screenBottom - screenTop));
        }
        updateMotionBounds();
    }

    private void updateScreenState() {
        if (!attached) return;
        PowerManager power = (PowerManager) getSystemService(POWER_SERVICE);
        KeyguardManager lock = (KeyguardManager) getSystemService(KEYGUARD_SERVICE);
        screenVisible = power.isInteractive() && !lock.isKeyguardLocked();
        if (!screenVisible) {
            ScreenTranslation.stop();
            translationDragActive = false;
            stopMotion(); requestInteractionRefresh(false); cancelTap();
            pendingMenu = false; hideToolsMenu();
            synchronized (this) { captureGeneration++; new File(getCacheDir(), "pet-translation.jpg").delete(); }
            capturing = false;
        }
        else { configureBounds(); updatePosition(); handler.post(this::showPendingCompletion); }
        petView.setVisibility(screenVisible ? (capturing ? View.INVISIBLE : View.VISIBLE) : View.GONE);
        petView.setPaused(!screenVisible);
        Log.i("PhoneAIPet", "Screen visible=" + screenVisible);
    }

    private void showPendingCompletion() {
        if (destroyed || !attached || petView == null || !screenVisible) return;
        android.content.SharedPreferences prefs = getSharedPreferences("pet", MODE_PRIVATE);
        if (!prefs.getBoolean(PREF_PENDING_COMPLETION, false)) return;
        boolean success = prefs.getBoolean(PREF_PENDING_COMPLETION_SUCCESS, true);
        String text = prefs.getString("pending_completion_text", success ? "回答好啦，双击我回来看看" : "这次没答好，双击我看看");
        boolean terminal = prefs.getBoolean("pending_completion_terminal", true);
        prefs.edit().remove(PREF_PENDING_COMPLETION)
                .remove(PREF_PENDING_COMPLETION_SUCCESS)
                .remove("pending_completion_text").remove("pending_completion_terminal")
                .remove(PREF_PENDING_COMPLETION_TIME).apply();
        if (terminal) { playCompletionSound(); petView.playCompletion(); }
        petView.say(text);
        Log.i("PhoneAIPet", "Conversation completion reminder shown; success=" + success);
    }

    private void playCompletionSound() {
        try {
            Uri uri = RingtoneManager.getActualDefaultRingtoneUri(this, RingtoneManager.TYPE_NOTIFICATION);
            if (uri == null) uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION);
            if (uri == null) {
                Log.w("PhoneAIPet", "No default notification sound configured");
                return;
            }
            if (completionRingtone != null && completionRingtone.isPlaying()) completionRingtone.stop();
            completionRingtone = RingtoneManager.getRingtone(this, uri);
            if (completionRingtone == null) return;
            if (Build.VERSION.SDK_INT >= 21) completionRingtone.setAudioAttributes(
                    new android.media.AudioAttributes.Builder()
                            .setUsage(android.media.AudioAttributes.USAGE_NOTIFICATION)
                            .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build());
            else completionRingtone.setStreamType(android.media.AudioManager.STREAM_NOTIFICATION);
            completionRingtone.play();
        } catch (RuntimeException error) {
            Log.w("PhoneAIPet", "Cannot play default notification sound", error);
        }
    }

    @Override public void onConfigurationChanged(Configuration configuration) {
        super.onConfigurationChanged(configuration);
        ScreenTranslation.stop();
        pendingMenu = false; hideToolsMenu();
        if (attached) {
            stopMotion();
            requestInteractionRefresh(false);
            configureBounds();
            updatePosition();
            updateScreenState();
        }
    }

    @Override public void onDestroy() {
        ScreenTranslation.stop();
        translationDragActive = false;
        TranslationTunnel.get(this).stop();
        synchronized (this) { destroyed = true; captureGeneration++; new File(getCacheDir(), "pet-translation.jpg").delete(); }
        hideToolsMenu();
        if (mutterClient != null) mutterClient.cancel();
        if (completionRingtone != null && completionRingtone.isPlaying()) completionRingtone.stop();
        toolsExecutor.shutdownNow();
        if (accessibilityRetry != null) handler.removeCallbacks(accessibilityRetry);
        handler.removeCallbacks(overlayWatchdog);
        watchdogScheduled = false;
        handler.removeCallbacksAndMessages(null);
        choreographer.removeFrameCallback(motionFrame);
        motion.stop();
        unregisterReceiver(screenReceiver);
        if (petView != null) petView.dispose();
        if (attached) {
            try { windowManager.removeView(petView); }
            catch (RuntimeException error) { Log.w("PhoneAIPet", "Overlay already removed", error); }
        }
        attached = false;
        if (instance == this) instance = null;
        stopForeground(true);
        Log.i("PhoneAIPet", "Overlay stopped");
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }
}
