package com.zeyu.phoneai.assistant;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.util.LruCache;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import org.json.JSONObject;
import org.json.JSONArray;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class PetOverlayView extends View {
    public interface Listener {
        void onTouchStart(float pointerX, float pointerY);
        void onTouchEnd();
        void onDragStart();
        void onTap();
        void onLongPress();
        void onMove(float pointerX, float pointerY, long eventTime);
        void onRelease(float velocityX, float velocityY);
        void onGeometryChanged(PetGeometry geometry);
    }

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService loader = Executors.newSingleThreadExecutor();
    private final ExecutorService dragLoader = Executors.newSingleThreadExecutor();
    private final Map<String, Bitmap> dragFirstFrames = new HashMap<>();
    private final LruCache<String, Bitmap> cache = new LruCache<String, Bitmap>(12 * 1024 * 1024) {
        @Override protected int sizeOf(String key, Bitmap value) { return value.getAllocationByteCount(); }
    };
    private final Listener listener;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Paint bubblePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final int touchSlop;
    private final int maximumVelocity;
    private final float interactionRadius;
    private final Map<String, List<JSONObject>> groups = new HashMap<>();
    private final List<JSONObject> mutterClips = new ArrayList<>();
    private final List<JSONObject> completionClips = new ArrayList<>();
    private final Random random = new Random();
    private PetAnimationPolicy actionPolicy;
    private JSONObject activeClip;
    private String group = "idle";
    private long animationStart = SystemClock.uptimeMillis();
    private long pausedAt = animationStart;
    private long idleDuration = 1200;
    private Bitmap bitmap;
    private Bitmap previousBitmap;
    private PetGeometry bitmapGeometry;
    private PetGeometry previousGeometry;
    private PetGeometry viewportGeometry;
    private boolean geometryLocked;
    private float sourceScale;
    private String renderedId = "";
    private long transitionStart;
    private boolean blendTransition;
    private boolean dragLoading;
    private int playGeneration;
    private long dragRequestedAt;
    private boolean dragDrawPending;
    private boolean trackDrag;
    private Bitmap lastDragBitmap;
    private int dragDrawCount;
    private long firstDragDraw;
    private long lastDragDraw;
    private long maxDragFrameGap;
    private boolean loading;
    private volatile boolean disposed;
    /** WindowManager may detach this view briefly while changing its z-order. */
    private boolean preserveOnDetach;
    private boolean paused = true;
    private boolean loadError;
    private String phrase = "";
    private long phraseUntil;
    private boolean moved;
    private boolean longPressed;
    private int pointerId = -1;
    private float downX;
    private float downY;
    private VelocityTracker velocity;

    public PetOverlayView(Context context, Listener listener) {
        super(context);
        this.listener = listener;
        sourceScale = dp(128) / 270f;
        ViewConfiguration configuration = ViewConfiguration.get(context);
        touchSlop = configuration.getScaledTouchSlop();
        maximumVelocity = configuration.getScaledMaximumFlingVelocity();
        interactionRadius = dp(26);
        bubblePaint.setColor(Color.argb(240, 39, 42, 57));
        textPaint.setColor(Color.WHITE);
        textPaint.setTextSize(dp(12));
        textPaint.setTextAlign(Paint.Align.CENTER);
        setContentDescription("Phone AI 桌宠，单击 Gemini，双击打开 Phone AI，按聆听按钮对话，长按功能菜单，可拖动和甩动");
        setClickable(true);
        setLongClickable(true);
        try (InputStream input = context.getAssets().open("pet/manifest.json")) {
            java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
            byte[] buffer = new byte[1024];
            int count;
            while ((count = input.read(buffer)) != -1) bytes.write(buffer, 0, count);
            JSONArray clips = new JSONObject(bytes.toString("UTF-8")).getJSONArray("clips");
            for (int index = 0; index < clips.length(); index++) {
                JSONObject clip = clips.getJSONObject(index);
                String category = clip.getString("category");
                List<JSONObject> pool = groups.get(category);
                if (pool == null) { pool = new ArrayList<>(); groups.put(category, pool); }
                pool.add(clip);
                if ("random".equals(category) && clip.getString("label").contains("碎碎念"))
                    mutterClips.add(clip);
                if ("random".equals(category)) {
                    String label = clip.getString("label");
                    if (label.contains("雀跃庆祝") || label.contains("放烟花")
                            || label.contains("鲸鱼吐泡泡特效")) completionClips.add(clip);
                }
            }
            List<JSONObject> actions = groups.get("random");
            actionPolicy = new PetAnimationPolicy(actions == null ? 0 : actions.size(), random);
            play("idle");
            idleDuration = 1200;
            List<JSONObject> dragClips = groups.get("drag");
            if (dragClips != null && !dragClips.isEmpty()) prefetchDrag(dragClips.get(0), 1);
        } catch (Exception error) {
            Log.e("PhoneAIPet", "Cannot read animation manifest", error);
        }
    }

    public void playClick() { play("click"); }
    public void playDrag() { if (!"drag".equals(group)) play("drag"); }
    public void playIdle() { play("idle"); }
    public void playMutter() {
        List<JSONObject> candidates = fittingClips(mutterClips);
        if (!candidates.isEmpty()) playClip(pick(candidates));
    }
    public void playCompletion() {
        List<JSONObject> candidates = fittingClips(completionClips);
        if (!candidates.isEmpty()) playClip(pick(candidates));
        else playClick();
    }

    private List<JSONObject> fittingClips(List<JSONObject> pool) {
        List<JSONObject> candidates = new ArrayList<>();
        for (JSONObject clip : pool) {
            JSONArray bounds = clip.optJSONArray("source_crop");
            if (!geometryLocked || viewportGeometry == null || (bounds != null && bounds.length() == 4
                    && viewportGeometry.containsCrop((float) bounds.optDouble(0), (float) bounds.optDouble(1),
                            (float) bounds.optDouble(2), (float) bounds.optDouble(3)))) candidates.add(clip);
        }
        return candidates;
    }

    private void play(String value) {
        if (disposed) return;
        List<JSONObject> pool = groups.get(value);
        if (pool == null || pool.isEmpty()) pool = groups.get("idle");
        if (pool != null && "click".equals(value)) pool = fittingClips(pool);
        if (pool != null && !pool.isEmpty()) playClip(pick(pool));
    }

    private JSONObject pick(List<JSONObject> pool) {
        int index = random.nextInt(pool.size());
        if (pool.size() > 1 && pool.get(index) == activeClip) index = (index + 1) % pool.size();
        return pool.get(index);
    }

    private void playClip(JSONObject clip) {
        String nextGroup = clip.optString("category", "idle");
        blendTransition = !"drag".equals(group) && !"drag".equals(nextGroup);
        activeClip = clip;
        group = nextGroup;
        playGeneration++;
        animationStart = SystemClock.uptimeMillis();
        if ("drag".equals(group)) {
            dragRequestedAt = animationStart;
            dragDrawPending = true;
            trackDrag = true;
            lastDragBitmap = null;
            dragDrawCount = 0;
            maxDragFrameGap = 0;
        }
        idleDuration = 2200 + random.nextInt(1800);
        loadError = false;
        Log.i("PhoneAIPet", "Animation: " + group + " / " + clip.optString("label"));
        requestFrame(clip, 1);
        handler.removeCallbacks(frameTick);
        if (!paused) handler.post(frameTick);
        postInvalidateOnAnimation();
    }

    private void nextAutonomousClip() {
        geometryLocked = false;
        List<JSONObject> actions = groups.get("random");
        if (actions == null || actions.isEmpty() || actionPolicy == null) { playIdle(); return; }
        if (!"idle".equals(group)) {
            int choice = random.nextInt(100);
            if (choice < 15) { playIdle(); return; }
            if (choice < 23 && !"turn".equals(group) && groups.containsKey("turn")) {
                play("turn");
                return;
            }
        }
        playClip(actions.get(actionPolicy.nextAction()));
    }

    public void say(String value) {
        phrase = value == null ? "" : value.replaceAll("\\s+", " ").trim();
        phraseUntil = SystemClock.uptimeMillis() + 7000L;
        invalidate();
        handler.postDelayed(this::invalidate, 7100L);
    }

    public void setPaused(boolean value) {
        if (paused == value) return;
        long now = SystemClock.uptimeMillis();
        if (value) pausedAt = now;
        else animationStart += now - pausedAt;
        paused = value;
        handler.removeCallbacks(frameTick);
        if (value) cancelGesture();
        else if (!disposed) handler.post(frameTick);
    }

    private final Runnable frameTick = new Runnable() {
        @Override public void run() {
            if (disposed || paused) return;
            if (activeClip != null) {
                long elapsed = SystemClock.uptimeMillis() - animationStart;
                boolean finished = "idle".equals(group) ? elapsed >= idleDuration
                        : PetAnimationPolicy.isFinished(elapsed, activeClip.optInt("frames", 1),
                                activeClip.optInt("fps", 12));
                if (finished && !"drag".equals(group) && pointerId == -1) {
                    nextAutonomousClip();
                    elapsed = 0L;
                }
                int count = Math.max(1, activeClip.optInt("frames", 1));
                int fps = Math.max(1, activeClip.optInt("fps", 12));
                requestFrame(activeClip, PetAnimationPolicy.frameIndex(elapsed, count, fps));
                handler.removeCallbacks(this);
                handler.postDelayed(this, PetAnimationPolicy.untilNextFrame(elapsed, fps));
            }
        }
    };

    private void requestFrame(JSONObject clip, int index) {
        String requestedId = clip.optString("id");
        String key = String.format(Locale.US, "pet/%s/f_%04d.webp", clip.optString("path"), index);
        boolean drag = "drag".equals(clip.optString("category"));
        Bitmap cached = drag && index == 1 ? dragFirstFrames.get(requestedId) : cache.get(key);
        if (drag) {
            if (cached != null) showFrame(cached, clip);
            prefetchDrag(clip, index);
            return;
        }
        if (cached != null) { showFrame(cached, clip); return; }
        if (loading || loadError) return;
        loading = true;
        loader.execute(() -> {
            final Bitmap result = decodeFrame(key);
            if (disposed) return;
            handler.post(() -> {
                loading = false;
                if (disposed) return;
                boolean current = activeClip != null && requestedId.equals(activeClip.optString("id"));
                if (result == null) { if (current) loadError = true; return; }
                cache.put(key, result);
                if (current)
                    showFrame(result, clip);
                else if (!paused) {
                    handler.removeCallbacks(frameTick);
                    handler.post(frameTick);
                }
            });
        });
    }

    private Bitmap decodeFrame(String key) {
        try (InputStream input = getContext().getAssets().open(key)) {
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inScaled = false;
            Bitmap decoded = BitmapFactory.decodeStream(input, null, options);
            if (decoded == null) throw new java.io.IOException("Invalid frame: " + key);
            decoded.prepareToDraw();
            return decoded;
        } catch (Exception error) {
            Log.e("PhoneAIPet", "Cannot load " + key, error);
            return null;
        }
    }

    private void prefetchDrag(JSONObject clip, int index) {
        if (disposed || dragLoading) return;
        dragLoading = true;
        int generation = playGeneration;
        int count = Math.max(1, clip.optInt("frames", 1));
        dragLoader.execute(() -> {
            Bitmap requested = null;
            Bitmap first = null;
            for (int offset = 0; offset < 6 && !disposed; offset++) {
                int frame = (index - 1 + offset) % count + 1;
                String key = String.format(Locale.US, "pet/%s/f_%04d.webp", clip.optString("path"), frame);
                Bitmap value = cache.get(key);
                if (value == null) {
                    value = decodeFrame(key);
                    if (value != null && !disposed) cache.put(key, value);
                }
                if (offset == 0) requested = value;
                if (frame == 1) first = value;
            }
            final Bitmap result = requested;
            final Bitmap firstResult = first;
            if (disposed) return;
            handler.post(() -> {
                dragLoading = false;
                if (disposed) return;
                if (firstResult != null) dragFirstFrames.put(clip.optString("id"), firstResult);
                if (!paused && generation == playGeneration && activeClip == clip && result != null
                        && index == PetAnimationPolicy.frameIndex(SystemClock.uptimeMillis() - animationStart,
                                count, clip.optInt("fps", 24)))
                    showFrame(result, clip);
            });
        });
    }

    private void showFrame(Bitmap value, JSONObject clip) {
        if (value == bitmap && clip.optString("id").equals(renderedId)) return;
        String identifier = clip.optString("id");
        if (!identifier.equals(renderedId)) {
            previousBitmap = blendTransition ? bitmap : null;
            previousGeometry = blendTransition ? bitmapGeometry : null;
            JSONArray bounds = clip.optJSONArray("source_crop");
            if (bounds == null || bounds.length() != 4) return;
            bitmapGeometry = new PetGeometry((float) bounds.optDouble(0), (float) bounds.optDouble(1),
                    (float) bounds.optDouble(2), (float) bounds.optDouble(3), sourceScale, dp(36), dp(152));
            if (!geometryLocked || viewportGeometry == null) updateViewport(bitmapGeometry);
            transitionStart = SystemClock.uptimeMillis();
            renderedId = identifier;
        }
        bitmap = value;
        postInvalidateOnAnimation();
    }

    public void setSourceScale(float value) {
        if (Math.abs(sourceScale - value) < .0001f) return;
        sourceScale = value;
        if (bitmapGeometry != null) {
            bitmapGeometry = new PetGeometry(bitmapGeometry.sourceLeft, bitmapGeometry.sourceTop,
                    bitmapGeometry.sourceRight, bitmapGeometry.sourceBottom, value, dp(36), dp(152));
            PetGeometry current = viewportGeometry == null ? bitmapGeometry : viewportGeometry;
            updateViewport(new PetGeometry(current.sourceLeft, current.sourceTop,
                    current.sourceRight, current.sourceBottom, value, dp(36), dp(152)));
            invalidate();
        }
    }

    private void updateViewport(PetGeometry value) {
        boolean changed = viewportGeometry == null || viewportGeometry.width != value.width
                || viewportGeometry.height != value.height
                || Math.abs(viewportGeometry.anchorX - value.anchorX) > .01f
                || Math.abs(viewportGeometry.anchorY - value.anchorY) > .01f;
        viewportGeometry = value;
        if (changed) listener.onGeometryChanged(value);
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (bitmap != null && bitmapGeometry != null && viewportGeometry != null) {
            if (trackDrag && "drag".equals(group) && bitmap != lastDragBitmap
                    && activeClip != null && renderedId.equals(activeClip.optString("id"))) {
                long now = SystemClock.uptimeMillis();
                if (dragDrawCount == 0) firstDragDraw = now;
                else maxDragFrameGap = Math.max(maxDragFrameGap, now - lastDragDraw);
                lastDragDraw = now;
                lastDragBitmap = bitmap;
                dragDrawCount++;
            }
            if (dragDrawPending && activeClip != null && "drag".equals(group)
                    && renderedId.equals(activeClip.optString("id"))) {
                dragDrawPending = false;
                Log.i("PhoneAIPet", "Drag first draw: " + (SystemClock.uptimeMillis() - dragRequestedAt) + "ms");
            }
            float progress = Math.min(1f, (SystemClock.uptimeMillis() - transitionStart) / 220f);
            if (previousBitmap != null && progress < 1f) {
                drawFrame(canvas, previousBitmap, previousGeometry, 1f - progress);
                drawFrame(canvas, bitmap, bitmapGeometry, progress);
                postInvalidateOnAnimation();
            } else { previousBitmap = null; previousGeometry = null;
                drawFrame(canvas, bitmap, bitmapGeometry, 1f); }
        } else {
            paint.setColor(Color.rgb(102, 141, 255));
            canvas.drawCircle(getWidth() / 2f, getHeight() * .65f, dp(24), paint);
        }
        if (!phrase.isEmpty() && SystemClock.uptimeMillis() < phraseUntil) {
            canvas.drawRoundRect(new RectF(dp(2), dp(2), getWidth() - dp(2), dp(36)),
                    dp(12), dp(12), bubblePaint);
            int split = textPaint.breakText(phrase, true, getWidth() - dp(16), null);
            if (split == phrase.length()) canvas.drawText(phrase, getWidth() / 2f, dp(23), textPaint);
            else {
                if (split > 0 && Character.isHighSurrogate(phrase.charAt(split - 1))) split--;
                canvas.drawText(phrase.substring(0, split), getWidth() / 2f, dp(15), textPaint);
                String rest = phrase.substring(split);
                if (textPaint.measureText(rest) > getWidth() - dp(16)) {
                    int end = textPaint.breakText(rest, true,
                            getWidth() - dp(16) - textPaint.measureText("…"), null);
                    if (end > 0 && Character.isHighSurrogate(rest.charAt(end - 1))) end--;
                    rest = rest.substring(0, end) + "…";
                }
                canvas.drawText(rest, getWidth() / 2f, dp(30), textPaint);
            }
        }
    }

    private void drawFrame(Canvas canvas, Bitmap value, PetGeometry geometry, float opacity) {
        if (geometry == null) return;
        float left = viewportGeometry.sourceX(geometry.sourceLeft);
        float top = viewportGeometry.sourceY(geometry.sourceTop);
        float right = viewportGeometry.sourceX(geometry.sourceRight);
        float bottom = viewportGeometry.sourceY(geometry.sourceBottom);
        paint.setAlpha(Math.round(opacity * 255));
        canvas.drawBitmap(value, null, new RectF(left, top, right, bottom), paint);
        paint.setAlpha(255);
    }

    private final Runnable longPress = () -> {
        if (pointerId != -1 && !moved) {
            longPressed = true;
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
            performLongClick();
        }
    };

    @Override public boolean onTouchEvent(MotionEvent event) {
        if (disposed || paused) return false;
        if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
            if (viewportGeometry == null || !viewportGeometry.containsInteractionPoint(
                    event.getX(), event.getY(), interactionRadius)) return false;
            cancelGesture();
            requestUnbufferedDispatch(event);
            geometryLocked = true;
            listener.onTouchStart(event.getRawX(), event.getRawY());
            pointerId = event.getPointerId(0);
            moved = longPressed = false;
            downX = event.getRawX();
            downY = event.getRawY();
            velocity = VelocityTracker.obtain();
            handler.postDelayed(longPress, ViewConfiguration.getLongPressTimeout());
        }
        if (pointerId == -1) return true;
        if (event.getPointerCount() != 1 || event.getPointerId(0) != pointerId
                || event.getActionMasked() == MotionEvent.ACTION_CANCEL) {
            listener.onRelease(0, 0);
            cancelGesture();
            return true;
        }
        MotionEvent screenEvent = MotionEvent.obtain(event);
        screenEvent.offsetLocation(event.getRawX() - event.getX(), event.getRawY() - event.getY());
        velocity.addMovement(screenEvent);
        screenEvent.recycle();
        if (event.getActionMasked() == MotionEvent.ACTION_MOVE) {
            float currentX = event.getRawX();
            float currentY = event.getRawY();
            if (!moved && Math.hypot(currentX - downX, currentY - downY) > touchSlop) {
                moved = true;
                handler.removeCallbacks(longPress);
                listener.onDragStart();
                playDrag();
            }
            if (moved) listener.onMove(currentX, currentY, event.getEventTime());
        } else if (event.getActionMasked() == MotionEvent.ACTION_UP) {
            handler.removeCallbacks(longPress);
            if (moved) {
                listener.onMove(event.getRawX(), event.getRawY(), event.getEventTime());
                if (trackDrag) {
                    trackDrag = false;
                    Log.i("PhoneAIPet", "Drag playback: frames=" + dragDrawCount + " durationMs="
                            + (lastDragDraw - firstDragDraw) + " maxGapMs=" + maxDragFrameGap);
                }
                velocity.computeCurrentVelocity(1000, maximumVelocity);
                listener.onRelease(velocity.getXVelocity(pointerId), velocity.getYVelocity(pointerId));
            } else if (!longPressed) performClick();
            cancelGesture();
        }
        return true;
    }

    private void cancelGesture() {
        boolean finished = pointerId != -1;
        handler.removeCallbacks(longPress);
        pointerId = -1;
        if (velocity != null) { velocity.recycle(); velocity = null; }
        if (finished && !disposed) listener.onTouchEnd();
    }

    @Override public boolean performClick() {
        super.performClick();
        listener.onTap();
        return true;
    }

    @Override public boolean performLongClick() {
        super.performLongClick();
        listener.onLongPress();
        return true;
    }

    public void dispose() {
        preserveOnDetach = false;
        disposed = true;
        cancelGesture();
        handler.removeCallbacksAndMessages(null);
        loader.shutdownNow();
        dragLoader.shutdownNow();
        dragFirstFrames.clear();
        cache.evictAll();
        bitmap = null;
        previousBitmap = null;
        bitmapGeometry = previousGeometry = null;
        viewportGeometry = null;
    }

    void prepareForWindowReattach() {
        preserveOnDetach = true;
    }

    void finishWindowReattach(boolean success) {
        preserveOnDetach = false;
        if (!success) dispose();
    }

    @Override protected void onDetachedFromWindow() {
        if (!preserveOnDetach) dispose();
        super.onDetachedFromWindow();
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
