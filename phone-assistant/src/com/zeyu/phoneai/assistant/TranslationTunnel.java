package com.zeyu.phoneai.assistant;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.system.Os;
import org.json.JSONObject;
import java.io.*;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.util.concurrent.*;

/** One app-process owner; start/stop from the existing foreground service. No root required. */
public final class TranslationTunnel implements AutoCloseable {
    public enum State { STOPPED, STARTING, RUNNING, WAITING_NETWORK, RETRYING, ERROR }
    public interface Listener { void onStateChanged(State state, String message); }
    private static TranslationTunnel instance;
    public static synchronized TranslationTunnel get(Context context) {
        if (instance == null) instance = new TranslationTunnel(context.getApplicationContext());
        return instance;
    }

    private final Context context;
    private final ConnectivityManager connectivity;
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "translation-tunnel"); t.setDaemon(true); return t;
    });
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile State state = State.STOPPED;
    private volatile String message = "翻译连接已停止";
    private volatile Listener listener;
    private volatile boolean requested;
    private volatile long generation;
    private long workerGeneration;
    private boolean wanted, registered;
    private Process process;
    private File toml;
    private FileChannel lockChannel;
    private FileLock ownerLock;
    private ScheduledFuture<?> heartbeat;
    private Network lastNetwork;
    private int failures;
    private long nextAttempt, launchedAt, networkChangedAt;
    private final ConnectivityManager.NetworkCallback networkCallback = new ConnectivityManager.NetworkCallback() {
        @Override public void onAvailable(Network network) { networkChanged(); }
        @Override public void onLost(Network network) { networkChanged(); }
        @Override public void onCapabilitiesChanged(Network n, NetworkCapabilities c) { networkChanged(); }
    };

    private TranslationTunnel(Context context) {
        this.context = context;
        connectivity = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
    }
    public State getState() { return state; }
    public String getStatusMessage() { return message; }
    public boolean isStarted() {
        // Startup intent is visible immediately, before the worker can spawn frpc.
        return requested;
    }
    /** Listener is delivered on Android's main thread. Pass null to detach. */
    public void setListener(Listener value) {
        listener = value;
        if (value != null) main.post(() -> { if (listener == value) value.onStateChanged(state, message); });
    }
    private void publish(State value, String text) {
        if (state == value && message.equals(text)) return;
        state = value; message = text;
        Listener target = listener;
        if (target != null) main.post(() -> {
            if (listener == target && state == value && message.equals(text)) target.onStateChanged(value, text);
        });
    }
    public synchronized void start() {
        if (requested) return;
        requested = true;
        final long ticket = ++generation;
        publish(State.STARTING, "正在启动翻译连接");
        worker.execute(() -> {
            if (!requested || ticket != generation) return;
            if (heartbeat != null) { heartbeat.cancel(false); heartbeat = null; }
            cleanup();
            workerGeneration = ticket;
            wanted = true; failures = 0; nextAttempt = 0;
            publish(State.STARTING, "正在启动翻译连接");
            try {
                File directory = privateDirectory();
                lockChannel = new RandomAccessFile(new File(directory, "owner.lock"), "rw").getChannel();
                ownerLock = lockChannel.tryLock();
                if (ownerLock == null) throw new IOException();
                if (connectivity == null) throw new IOException();
                connectivity.registerDefaultNetworkCallback(networkCallback);
                registered = true;
                lastNetwork = connectivity.getActiveNetwork();
                heartbeat = worker.scheduleWithFixedDelay(this::tick, 0, 1, TimeUnit.SECONDS);
            } catch (Exception e) {
                wanted = false; cleanup();
                error("翻译连接无法启动，请检查网络权限或是否在另一进程重复启动");
            }
        });
    }
    /** Asynchronous and idempotent; terminates only this owner's child process. */
    public synchronized void stop() {
        requested = false;
        ++generation;
        worker.execute(() -> {
            wanted = false;
            if (heartbeat != null) { heartbeat.cancel(false); heartbeat = null; }
            cleanup();
            if (!requested) publish(State.STOPPED, "翻译连接已停止");
        });
    }
    @Override public void close() { stop(); }
    private void networkChanged() {
        worker.execute(() -> {
            if (!wanted || !requested || workerGeneration != generation) return;
            Network active = connectivity.getActiveNetwork();
            if (active == null ? lastNetwork != null : !active.equals(lastNetwork)) {
                lastNetwork = active;
                networkChangedAt = SystemClock.elapsedRealtime();
                // Keep exponential backoff when networks flap; only shorten a stable connection's restart.
                nextAttempt = Math.max(nextAttempt, networkChangedAt + 1000);
                destroyChild();
                publish(State.RETRYING, "网络已变化，正在恢复翻译连接");
            }
        });
    }
    private void tick() {
        if (!wanted || !requested || workerGeneration != generation) return;
        try {
            if (connectivity.getActiveNetwork() == null) {
                destroyChild(); publish(State.WAITING_NETWORK, "等待手机联网"); return;
            }
            long now = SystemClock.elapsedRealtime();
            if (process != null) {
                try { process.exitValue(); }
                catch (IllegalThreadStateException alive) {
                    if (now - launchedAt >= 60000) failures = 0;
                    return;
                }
                destroyChild();
                retry(now); return;
            }
            if (now < nextAttempt || now - networkChangedAt < 1000) return;
            Config config = Config.read(context);
            File executable = new File(context.getApplicationInfo().nativeLibraryDir, "libfrpc.so");
            boolean arm64 = false;
            for (String abi : Build.SUPPORTED_ABIS) if ("arm64-v8a".equals(abi)) arm64 = true;
            if (!arm64 || !executable.isFile() || !executable.canExecute()) {
                wanted = false; cleanup();
                error("缺少可执行的 ARM64 翻译组件，请安装包含 libfrpc.so 的安装包"); return;
            }
            writeToml(config);
            process = new ProcessBuilder(executable.getAbsolutePath(), "-c", toml.getAbsolutePath())
                    .directory(context.getFilesDir()).redirectErrorStream(true).start();
            final Process child = process;
            // Never retain raw frp diagnostics: they may contain pairing material.
            Thread drain = new Thread(() -> {
                try (InputStream input = child.getInputStream()) {
                    byte[] buffer = new byte[2048]; while (input.read(buffer) != -1) { /* discard */ }
                } catch (IOException ignored) { }
            }, "translation-frpc-output");
            drain.setDaemon(true); drain.start();
            launchedAt = now;
            publish(State.RUNNING, "翻译组件已启动，等待家用通道响应");
        } catch (ConfigException e) {
            wanted = false; cleanup(); error(e.getMessage());
        } catch (Exception e) {
            destroyChild(); retry(SystemClock.elapsedRealtime());
        }
    }
    private synchronized void error(String text) {
        if (workerGeneration != generation) return;
        requested = false;
        publish(State.ERROR, text);
    }
    private void retry(long now) {
        long seconds = Math.min(60, 1L << Math.min(failures++, 6));
        nextAttempt = now + seconds * 1000;
        publish(State.RETRYING, "翻译连接暂不可用，" + seconds + "秒后重连");
    }
    private File privateDirectory() throws Exception {
        File directory = new File(context.getFilesDir(), "translation");
        if (!directory.isDirectory() && !directory.mkdir()) throw new IOException();
        Os.chmod(directory.getAbsolutePath(), 0700);
        return directory;
    }
    private void writeToml(Config c) throws Exception {
        File directory = privateDirectory();
        toml = new File(directory, "frpc.toml");
        File temporary = File.createTempFile("frpc-", ".tmp", directory);
        try {
            Os.chmod(temporary.getAbsolutePath(), 0600);
            String value = "serverAddr = " + quote(c.serverAddr) + "\nserverPort = " + c.serverPort
                + "\nuser = " + quote(c.user) + "\nloginFailExit = false\ntransport.tls.enable = true"
                + "\nlog.level = \"error\"\n[[visitors]]\nname = \"fluentread-phone\"\ntype = \"stcp\""
                + "\nserverName = " + quote(c.tunnelName) + "\nsecretKey = " + quote(c.tunnelSecret)
                + "\nbindAddr = \"127.0.0.1\"\nbindPort = 19144"
                + "\ntransport.useEncryption = true\ntransport.useCompression = true\n";
            try (FileOutputStream output = new FileOutputStream(temporary)) {
                output.write(value.getBytes("UTF-8")); output.getFD().sync();
            }
            if (!temporary.renameTo(toml)) throw new IOException();
        } finally { temporary.delete(); }
    }
    private static String quote(String value) { return JSONObject.quote(value); }
    private void destroyChild() {
        if (process == null) return;
        Process child = process; process = null;
        child.destroy();
        if (Build.VERSION.SDK_INT >= 26) {
            try {
                if (!child.waitFor(300, TimeUnit.MILLISECONDS)) child.destroyForcibly();
            } catch (InterruptedException e) { child.destroyForcibly(); Thread.currentThread().interrupt(); }
        }
        try { child.getInputStream().close(); } catch (IOException ignored) { }
        try { child.getOutputStream().close(); } catch (IOException ignored) { }
    }
    private void cleanup() {
        destroyChild();
        if (registered) {
            try { connectivity.unregisterNetworkCallback(networkCallback); } catch (Exception ignored) { }
            registered = false;
        }
        if (toml != null) { toml.delete(); toml = null; }
        try { if (ownerLock != null) ownerLock.release(); } catch (IOException ignored) { }
        try { if (lockChannel != null) lockChannel.close(); } catch (IOException ignored) { }
        ownerLock = null; lockChannel = null;
    }

    static final class ConfigException extends IOException {
        ConfigException(String message) { super(message); }
    }
    static final class Config {
        String token, model, serverAddr, user, tunnelName, tunnelSecret;
        int serverPort;
        static synchronized Config read(Context context) throws IOException {
            File file = new File(context.getFilesDir(), "translation.json");
            if (!file.isFile()) TranslationPairing.provision(context, file);
            try {
                Os.chmod(file.getAbsolutePath(), 0600);
                byte[] bytes;
                try (InputStream input = new FileInputStream(file); ByteArrayOutputStream output = new ByteArrayOutputStream()) {
                    byte[] buffer = new byte[2048]; int n;
                    while ((n = input.read(buffer)) != -1) {
                        if (output.size() + n > 16384) throw new IOException();
                        output.write(buffer, 0, n);
                    }
                    bytes = output.toByteArray();
                }
                return parse(bytes);
            } catch (Exception e) { throw new ConfigException("翻译配对资料无效，请重新通过电脑配对"); }
        }
        static Config parse(byte[] bytes) throws Exception {
            JSONObject json = new JSONObject(new String(bytes, "UTF-8"));
            if (json.getInt("schema") != 1) throw new IOException();
            Config c = new Config();
            c.token = field(json, "token"); c.model = field(json, "model");
            c.serverAddr = field(json, "serverAddr"); c.serverPort = json.getInt("serverPort");
            c.user = field(json, "user"); c.tunnelName = field(json, "tunnelName");
            c.tunnelSecret = field(json, "tunnelSecret");
            if (c.serverPort < 1 || c.serverPort > 65535 || !c.token.matches("[\\x21-\\x7e]+")) throw new IOException();
            return c;
        }
        private static String field(JSONObject json, String key) throws Exception {
            String value = json.getString(key);
            if (value.length() == 0 || value.length() > 1024 || value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0
                    || value.indexOf('\0') >= 0) throw new IOException();
            return value;
        }
    }
}
