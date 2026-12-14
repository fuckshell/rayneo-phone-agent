package com.zeyu.phoneai.assistant;

import android.Manifest;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Range;
import android.util.Size;
import android.view.Surface;
import android.view.TextureView;

import java.io.ByteArrayOutputStream;
import java.util.Collections;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/** One foreground rear-camera preview. All public calls and deliveries run on the UI thread. */
final class PhoneCameraStream implements TextureView.SurfaceTextureListener, AutoCloseable {
    private final TextureView preview;
    private final Consumer<byte[]> onFrame;
    private final Consumer<String> onError;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Runnable timeout = () -> fail("没有收到后摄画面，请重新开启");
    private final Runnable snapshot = this::takeFrame;
    private volatile boolean closed;
    private boolean started, waiting, encoding;
    private CameraDevice device;
    private Surface surface;
    private int frameWidth, frameHeight, rotation;
    private long previousTimestamp;
    private long nextCapture = Long.MAX_VALUE;

    PhoneCameraStream(TextureView preview, Consumer<byte[]> onFrame, Consumer<String> onError) {
        this.preview = preview;
        this.onFrame = onFrame;
        this.onError = onError;
    }

    void start() {
        if (started || closed) return;
        started = true;
        preview.setSurfaceTextureListener(this);
        requestFrame();
        if (preview.isAvailable()) openRearCamera();
    }

    // The caller requests a new frame only after the previous network request finishes.
    void requestFrame() {
        if (!started || closed || waiting || encoding) return;
        SurfaceTexture texture = preview.getSurfaceTexture();
        previousTimestamp = texture == null ? 0 : texture.getTimestamp();
        waiting = true;
        main.postDelayed(timeout, 8000);
    }

    @Override public void onSurfaceTextureAvailable(SurfaceTexture texture, int w, int h) {
        openRearCamera();
    }

    private void openRearCamera() {
        if (closed) return;
        CameraManager manager = preview.getContext().getSystemService(CameraManager.class);
        if (preview.getContext().checkSelfPermission(Manifest.permission.CAMERA)
                != PackageManager.PERMISSION_GRANTED) {
            fail("请允许使用相机后再开启视频");
            return;
        }
        worker.execute(() -> {
            try {
                for (String id : manager.getCameraIdList()) {
                    if (closed) return;
                    CameraCharacteristics info = manager.getCameraCharacteristics(id);
                    if (!Integer.valueOf(CameraCharacteristics.LENS_FACING_BACK)
                            .equals(info.get(CameraCharacteristics.LENS_FACING))) continue;
                    StreamConfigurationMap config = info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
                    if (config == null) continue;
                    Size size = previewSize(config.getOutputSizes(SurfaceTexture.class));
                    if (size == null) continue;
                    if (!closed) manager.openCamera(id, callback(info, size), main);
                    return;
                }
                main.post(() -> fail("没有找到可用的后置摄像头"));
            } catch (SecurityException denied) {
                main.post(() -> fail("请允许使用相机后再开启视频"));
            } catch (CameraAccessException | RuntimeException error) {
                main.post(() -> fail("无法打开后摄，请检查相机是否被占用"));
            }
        });
    }

    private static Size previewSize(Size[] sizes) {
        Size best = null;
        double score = Double.MAX_VALUE;
        if (sizes != null) for (Size size : sizes) {
            int w = Math.max(size.getWidth(), size.getHeight());
            int h = Math.min(size.getWidth(), size.getHeight());
            // Prefer a modest 4:3 preview, never request a full-resolution photo stream.
            double cost = Math.abs(w - 960) + Math.abs(h - 720) + Math.abs(w - h * 4.0 / 3.0);
            if (cost < score) { best = size; score = cost; }
        }
        return best;
    }

    private CameraDevice.StateCallback callback(CameraCharacteristics info, Size size) {
        return new CameraDevice.StateCallback() {
            @Override public void onOpened(CameraDevice camera) {
                if (closed) { camera.close(); return; }
                device = camera;
                SurfaceTexture texture = preview.getSurfaceTexture();
                if (texture == null) { fail("相机预览已关闭"); return; }
                try {
                    texture.setDefaultBufferSize(size.getWidth(), size.getHeight());
                    surface = new Surface(texture);
                    int angle = info.get(CameraCharacteristics.SENSOR_ORIENTATION);
                    boolean swap = angle % 180 != 0;
                    float scale = Math.min(1f, 960f / Math.max(size.getWidth(), size.getHeight()));
                    frameWidth = Math.round(scale * (swap ? size.getHeight() : size.getWidth()));
                    frameHeight = Math.round(scale * (swap ? size.getWidth() : size.getHeight()));
                    updateTransform();
                    worker.execute(() -> configure(camera, info));
                } catch (RuntimeException error) {
                    fail("无法启动后摄预览");
                }
            }

            @Override public void onDisconnected(CameraDevice camera) {
                if (camera != device) camera.close();
                fail("后摄连接已断开");
            }

            @Override public void onError(CameraDevice camera, int error) {
                if (camera != device) camera.close();
                fail("后摄不可用，请检查相机权限或占用情况");
            }
        };
    }

    private void configure(CameraDevice camera, CameraCharacteristics info) {
        if (closed) return;
        try {
            CaptureRequest.Builder request = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            request.addTarget(surface);
            Range<Integer>[] rates = info.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
            if (rates != null) for (Range<Integer> rate : rates) {
                if (rate.getUpper() == 15) {
                    request.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, rate);
                    break;
                }
            }
            camera.createCaptureSession(Collections.singletonList(surface), new CameraCaptureSession.StateCallback() {
                @Override public void onConfigured(CameraCaptureSession session) {
                    if (closed) { session.close(); return; }
                    try {
                        session.setRepeatingRequest(request.build(), null, main);
                        // Give autoexposure a few preview frames before the first readback.
                        nextCapture = SystemClock.uptimeMillis() + 300;
                    } catch (CameraAccessException | RuntimeException error) {
                        fail("无法启动后摄预览");
                    }
                }

                @Override public void onConfigureFailed(CameraCaptureSession session) {
                    fail("无法配置后摄预览");
                }
            }, main);
        } catch (CameraAccessException | RuntimeException error) {
            main.post(() -> fail("无法配置后摄预览"));
        }
    }

    @Override public void onSurfaceTextureSizeChanged(SurfaceTexture texture, int w, int h) {
        updateTransform();
    }

    private void updateTransform() {
        if (frameWidth == 0 || preview.getDisplay() == null) return;
        rotation = preview.getDisplay().getRotation() * 90;
        int w = preview.getWidth(), h = preview.getHeight();
        if (w > 0 && h > 0) preview.setTransform(crop(w, h, frameWidth, frameHeight, rotation, w, h));
    }

    // Android already applies sensor orientation. Undo any stretching, then apply display
    // rotation and the same center crop to both the preview layer and its raw readback.
    private static Matrix crop(int srcW, int srcH, int w, int h, int angle, int destW, int destH) {
        boolean swap = angle % 180 != 0;
        float scale = Math.max((float) destW / (swap ? h : w), (float) destH / (swap ? w : h));
        Matrix matrix = new Matrix();
        matrix.setTranslate(-srcW / 2f, -srcH / 2f);
        matrix.postScale(scale * w / srcW, scale * h / srcH);
        matrix.postRotate(-angle);
        matrix.postTranslate(destW / 2f, destH / 2f);
        return matrix;
    }

    @Override public void onSurfaceTextureUpdated(SurfaceTexture texture) {
        if (closed || preview.getDisplay() == null) return;
        if (rotation != preview.getDisplay().getRotation() * 90) updateTransform();
        if (waiting && SystemClock.uptimeMillis() >= nextCapture
                && texture.getTimestamp() != previousTimestamp) {
            waiting = false;
            encoding = true;
            // TextureView.getBitmap must run outside the current draw pass.
            main.post(snapshot);
        }
    }

    private void takeFrame() {
        if (closed) return;
        int w = preview.getWidth(), h = preview.getHeight();
        if (!preview.isShown() || w <= 0 || h <= 0) { fail("相机预览已关闭"); return; }
        int angle = rotation;
        int longSide = Math.max(frameWidth, frameHeight);
        float factor = (float) longSide / Math.max(w, h);
        int outW = Math.max(1, Math.round(w * factor)), outH = Math.max(1, Math.round(h * factor));
        try {
            Bitmap raw = preview.getBitmap(frameWidth, frameHeight);
            if (raw == null) { fail("无法读取后摄画面"); return; }
            nextCapture = SystemClock.uptimeMillis() + 1000;
            worker.execute(() -> encode(raw, angle, outW, outH));
        } catch (RuntimeException error) {
            fail("无法读取后摄画面");
        }
    }

    private void encode(Bitmap raw, int angle, int w, int h) {
        Bitmap result = raw;
        try {
            if (closed) return;
            int rw = raw.getWidth(), rh = raw.getHeight();
            if (angle != 0 || rw != w || rh != h) {
                result = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                new Canvas(result).drawBitmap(raw, crop(rw, rh, rw, rh, angle, w, h),
                        new Paint(Paint.FILTER_BITMAP_FLAG));
            }
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            if (!result.compress(Bitmap.CompressFormat.JPEG, 84, bytes)) {
                main.post(() -> fail("后摄画面处理失败"));
                return;
            }
            byte[] jpeg = bytes.toByteArray();
            main.post(() -> {
                if (closed) return;
                encoding = false;
                main.removeCallbacks(timeout);
                onFrame.accept(jpeg);
            });
        } catch (RuntimeException error) {
            main.post(() -> fail("后摄画面处理失败"));
        } finally {
            if (raw != result) result.recycle();
            raw.recycle();
        }
    }

    @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture texture) {
        fail("相机预览已关闭");
        return true;
    }

    private void fail(String message) {
        if (closed) return;
        close();
        onError.accept(message);
    }

    @Override public void close() {
        if (closed) return;
        closed = true;
        main.removeCallbacks(timeout);
        main.removeCallbacks(snapshot);
        preview.setSurfaceTextureListener(null);
        // CameraDevice.close also closes the capture session, including a pending one.
        worker.execute(() -> {
            try {
                if (device != null) device.close();
            } finally {
                if (surface != null) surface.release();
            }
        });
        worker.shutdown();
    }
}
