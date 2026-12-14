package com.zeyu.phoneai.assistant;

import android.content.Context;
import android.os.SystemClock;
import android.util.Log;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import org.json.JSONObject;

/** Uses the existing paired Phone AI bridge, never a second account or API key. */
final class PetBridgeClient {
    private static final String TAG = "PhoneAI.PetBridge";
    private final Context context;
    private volatile HttpURLConnection connection;
    private volatile boolean cancelled;
    private final String requestId = java.util.UUID.randomUUID().toString().substring(0, 12);

    PetBridgeClient(Context context) { this.context = context.getApplicationContext(); }

    JSONObject mutter() throws Exception {
        return post("/v1/pet/mutter", "application/json", "{}".getBytes(StandardCharsets.UTF_8), 70000);
    }

    JSONObject imageChat(JSONObject request) throws Exception {
        if (request == null) throw new java.io.IOException("图片请求无效");
        if (!request.has("request_id")) request.put("request_id", java.util.UUID.randomUUID().toString());
        byte[] body = request.toString().getBytes(StandardCharsets.UTF_8);
        if (body.length > 8 * 1024 * 1024) throw new java.io.IOException("图片请求过大，请缩小照片");
        return post("/v1/phone/image-chat", "application/json", body, 120000);
    }

    JSONObject geminiVideoFrame(byte[] jpeg, String prompt) throws Exception {
        if (jpeg == null || jpeg.length == 0) throw new java.io.IOException("视频帧无效");
        JSONObject request = new JSONObject()
                .put("image_base64", android.util.Base64.encodeToString(jpeg, android.util.Base64.NO_WRAP));
        if (prompt != null && !prompt.trim().isEmpty()) request.put("prompt", prompt.trim());
        byte[] body = request.toString().getBytes(StandardCharsets.UTF_8);
        if (body.length > 8 * 1024 * 1024) throw new java.io.IOException("视频帧过大，请降低摄像头分辨率");
        return post("/v1/phone/gemini-video/frame", "application/json", body, 60000);
    }

    byte[] translateScreenshot(byte[] image) throws Exception {
        // A screenshot turn is allowed to finish naturally. The only bounded
        // phase below is connection establishment; the response read remains
        // open until the user cancels it.
        JSONObject response = post("/v1/pet/screenshot-translation", "image/jpeg", image, 0);
        if (!"image/jpeg".equals(response.optString("mime_type"))) throw new java.io.IOException("电脑端未返回翻译图片，请更新服务");
        String encoded = response.getString("image_base64");
        if (encoded.length()>8*1024*1024) throw new java.io.IOException("翻译图片过大");
        byte[] bytes = android.util.Base64.decode(encoded, android.util.Base64.DEFAULT);
        if (bytes.length>6*1024*1024) throw new java.io.IOException("翻译图片过大");
        android.graphics.BitmapFactory.Options options = new android.graphics.BitmapFactory.Options();
        options.inJustDecodeBounds=true;
        android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.length, options);
        if (options.outWidth<=0 || options.outHeight<=0 || (long)options.outWidth*options.outHeight>24000000L)
            throw new java.io.IOException("翻译图片无效");
        return bytes;
    }

    private JSONObject post(String path, String type, byte[] body, int timeout) throws Exception {
        final long started = SystemClock.elapsedRealtime();
        Log.i(TAG, requestId + " start path=" + path + " body_bytes=" + body.length + " timeout_ms=" + timeout);
        if (cancelled) throw new java.io.IOException("已取消");
        JSONObject config;
        long configStarted = SystemClock.elapsedRealtime();
        try (InputStream input = new FileInputStream(new File(context.getFilesDir(), "relay.json"))) {
            config = new JSONObject(new String(read(input, 8192), StandardCharsets.UTF_8));
        } catch (Exception error) { throw new java.io.IOException("Phone AI 尚未完成手机配对"); }
        Log.i(TAG, requestId + " config_ms=" + (SystemClock.elapsedRealtime() - configStarted));
        HttpURLConnection current = (HttpURLConnection) new URL(config.getString("base_url") + path).openConnection();
        connection = current;
        try {
            if (cancelled) throw new java.io.IOException("已取消");
            // Protect only connection establishment. A model response has no
            // artificial deadline and can be cancelled by the caller.
            current.setConnectTimeout(3000);
            current.setInstanceFollowRedirects(false);
            current.setReadTimeout(timeout > 0
                    ? Math.max(1, timeout - (int)(SystemClock.elapsedRealtime() - started)) : 0);
            current.setRequestMethod("POST");
            current.setRequestProperty("Authorization", "Bearer " + config.getString("token"));
            current.setRequestProperty("Content-Type", type);
            if (path.equals("/v1/phone/image-chat")) current.setRequestProperty("X-Async-Result", "1");
            current.setDoOutput(true);
            current.setFixedLengthStreamingMode(body.length);
            try (OutputStream out = current.getOutputStream()) { out.write(body); }
            int code = current.getResponseCode();
            Log.i(TAG, requestId + " response_code=" + code + " wait_ms="
                    + (SystemClock.elapsedRealtime() - started));
            if (code != 200) {
                if (code == 401) throw new java.io.IOException("手机配对已失效，请重新配对");
                if (code == 404) throw new java.io.IOException("电脑端尚未更新桌宠功能");
                JSONObject error = null;
                try (InputStream in = current.getErrorStream()) {
                    if (in != null) error = new JSONObject(new String(read(in, 8192), StandardCharsets.UTF_8));
                } catch (Exception ignored) { }
                throw new java.io.IOException(error == null ? (code == 429
                        ? "正在处理上一条，请稍后再试" : "电脑端暂时不可用，请稍后重试")
                        : error.optString("message", "电脑端暂时不可用，请稍后重试"));
            }
            try (InputStream input = current.getInputStream()) {
                current.setReadTimeout(timeout > 0
                        ? Math.max(1, timeout - (int)(SystemClock.elapsedRealtime() - started)) : 0);
                byte[] response = read(input, path.endsWith("screenshot-translation") ? 9 * 1024 * 1024 : 128 * 1024);
                Log.i(TAG, requestId + " response_read_ms=" + (SystemClock.elapsedRealtime() - started)
                        + " response_bytes=" + response.length);
                return new JSONObject(new String(response, StandardCharsets.UTF_8));
            }
        } catch (java.net.SocketTimeoutException error) {
            Log.w(TAG, requestId + " timeout elapsed_ms=" + (SystemClock.elapsedRealtime() - started));
            throw new java.io.IOException("电脑端连接或响应中断，请检查连接");
        }
        catch (java.net.ConnectException error) {
            Log.w(TAG, requestId + " connect_failed elapsed_ms=" + (SystemClock.elapsedRealtime() - started));
            throw new java.io.IOException("无法连接电脑，请检查网络和 Phone AI 服务");
        }
        catch (Exception error) {
            Log.w(TAG, requestId + " failed elapsed_ms=" + (SystemClock.elapsedRealtime() - started)
                    + " type=" + error.getClass().getSimpleName());
            throw error;
        }
        finally { current.disconnect(); connection = null; Log.i(TAG, requestId + " end elapsed_ms="
                + (SystemClock.elapsedRealtime() - started)); }
    }

    void cancel() {
        cancelled = true;
        HttpURLConnection current = connection;
        if (current != null) {
            Thread disconnect = new Thread(current::disconnect, "pet-disconnect");
            disconnect.setDaemon(true);
            disconnect.start();
        }
    }

    static byte[] read(InputStream input, int limit) throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int count;
        while ((count = input.read(buffer)) != -1) {
            if (output.size() + count > limit) throw new java.io.IOException("内容过大，请缩小范围");
            output.write(buffer, 0, count);
        }
        return output.toByteArray();
    }
}
