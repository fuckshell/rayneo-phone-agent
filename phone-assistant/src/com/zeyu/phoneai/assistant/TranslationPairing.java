package com.zeyu.phoneai.assistant;

import android.content.Context;
import android.system.Os;
import android.util.Base64;
import java.io.*;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.json.JSONObject;

/** Uses the existing phone identity, without sending either pairing secret in plaintext. */
final class TranslationPairing {
    private static final java.nio.charset.Charset UTF8 = StandardCharsets.UTF_8;

    static void provision(Context context, File target) throws IOException {
        File relay = new File(context.getFilesDir(), "relay.json");
        if (!relay.isFile()) throw new TranslationTunnel.ConfigException("请先在 Phone AI 配对手机控制通道，翻译会自动连接");
        HttpURLConnection connection = null;
        File temporary = null;
        try {
            JSONObject identity;
            try (InputStream input = new FileInputStream(relay)) {
                identity = new JSONObject(new String(read(input, 8192), UTF8));
            }
            URL url = new URL(identity.getString("base_url") + "/v1/phone/translation-pairing");
            if (!("http".equals(url.getProtocol()) || "https".equals(url.getProtocol()))
                    || url.getUserInfo() != null || url.getQuery() != null || url.getRef() != null) throw new IOException();
            byte[] token = identity.getString("token").getBytes(UTF8);
            if (token.length < 32) throw new IOException();
            String device = identity.getString("device_id");
            long stamp = System.currentTimeMillis() / 1000;
            byte[] nonce = new byte[32]; new SecureRandom().nextBytes(nonce);
            String nonceHex = hex(nonce);
            byte[] message = ("phone-ai/translation-pairing/v1\n" + device + "\n" + stamp + "\n" + nonceHex).getBytes(UTF8);
            JSONObject request = new JSONObject().put("device_id", device).put("timestamp", stamp)
                    .put("nonce", nonceHex).put("signature", hex(hmac(token, message)));
            byte[] payload = request.toString().getBytes(UTF8);
            connection = (HttpURLConnection) url.openConnection();
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(8000); connection.setReadTimeout(12000);
            connection.setRequestMethod("POST"); connection.setDoOutput(true);
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            connection.setFixedLengthStreamingMode(payload.length);
            try (OutputStream output = connection.getOutputStream()) { output.write(payload); }
            int code = connection.getResponseCode();
            if (code != 200) throw new IOException(code == 401 ? "手机配对校验失败，请重新配对 Phone AI"
                    : "自动连接翻译通道暂未成功，请稍后重试（" + code + "）");
            JSONObject response;
            try (InputStream input = connection.getInputStream()) {
                response = new JSONObject(new String(read(input, 24576), UTF8));
            }
            if (response.getInt("schema") != 1) throw new IOException();
            byte[] key = hmac(token, ("response-key\n" + new String(message, UTF8)).getBytes(UTF8));
            byte[] iv = Base64.decode(response.getString("iv"), Base64.NO_WRAP);
            if (iv.length != 12) throw new IOException();
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv));
            cipher.updateAAD(message);
            byte[] bytes = cipher.doFinal(Base64.decode(response.getString("ciphertext"), Base64.NO_WRAP));
            if (bytes.length > 16384) throw new IOException();
            TranslationTunnel.Config.parse(bytes); // validate BEFORE persisting; never overwrite a valid config
            temporary = File.createTempFile("translation-pair-", ".tmp", context.getFilesDir());
            Os.chmod(temporary.getAbsolutePath(), 0600);
            try (FileOutputStream output = new FileOutputStream(temporary)) {
                output.write(bytes); output.getFD().sync();
            }
            if (!temporary.renameTo(target)) throw new IOException();
        } catch (TranslationTunnel.ConfigException e) { throw e;
        } catch (IOException e) {
            // No server bodies, URLs, secrets or native diagnostics in UI/logs.
            throw new IOException("自动连接翻译通道未成功，请确认电脑服务在线后重试");
        } catch (Exception e) {
            throw new IOException("翻译配对校验未通过，请稍后重试");
        } finally {
            if (connection != null) connection.disconnect();
            if (temporary != null) temporary.delete();
        }
    }

    private static byte[] hmac(byte[] key, byte[] message) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256")); return mac.doFinal(message);
    }
    private static String hex(byte[] bytes) {
        StringBuilder text = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) text.append(String.format(java.util.Locale.ROOT, "%02x", value & 255));
        return text.toString();
    }
    private static byte[] read(InputStream input, int limit) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[2048]; int count;
        while ((count = input.read(buffer)) != -1) {
            if (output.size() + count > limit) throw new IOException();
            output.write(buffer, 0, count);
        }
        return output.toByteArray();
    }
}
