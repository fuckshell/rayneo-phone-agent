package com.zeyu.phoneai.assistant;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** The same root screencap primitive as PhoneRelayWorker; no ADB dependency. */
final class PetScreenshot {
    static byte[] capture() throws Exception {
        Process process = new ProcessBuilder("su", "-c", "screencap -p").start();
        AtomicReference<byte[]> bytes = new AtomicReference<>();
        AtomicReference<Exception> failure = new AtomicReference<>();
        Thread reader = new Thread(() -> {
            try (InputStream in = process.getInputStream()) { bytes.set(PetBridgeClient.read(in, 16 * 1024 * 1024)); }
            catch (Exception error) { failure.set(error); }
        }, "pet-screenshot-reader");
        reader.start();
        try {
            if (!process.waitFor(10, TimeUnit.SECONDS)) throw new java.io.IOException("截图超时，请检查 root 授权");
            reader.join(2000);
            if (failure.get() != null) throw failure.get();
            if (process.exitValue() != 0 || bytes.get() == null) throw new java.io.IOException("截图失败，请检查 Phone AI 的 root 授权");
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(bytes.get(), 0, bytes.get().length, bounds);
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0 || (long) bounds.outWidth * bounds.outHeight > 24000000)
                throw new java.io.IOException("截图不可用");
            Bitmap bitmap = BitmapFactory.decodeByteArray(bytes.get(), 0, bytes.get().length);
            if (bitmap == null) throw new java.io.IOException("截图不可用");
            try {
                int largest = Math.max(bitmap.getWidth(), bitmap.getHeight());
                if (largest > 2400) {
                    Bitmap resized = Bitmap.createScaledBitmap(bitmap,
                            Math.max(1, bitmap.getWidth() * 2400 / largest),
                            Math.max(1, bitmap.getHeight() * 2400 / largest), true);
                    bitmap.recycle(); bitmap = resized;
                }
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                bitmap.compress(Bitmap.CompressFormat.JPEG, 92, out);
                if (out.size() > 4 * 1024 * 1024) throw new java.io.IOException("截图过大");
                return out.toByteArray();
            } finally { bitmap.recycle(); }
        } finally {
            process.destroy();
            try { process.getInputStream().close(); process.getErrorStream().close(); } catch (Exception ignored) { }
        }
    }
}
