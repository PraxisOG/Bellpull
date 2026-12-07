package dev.praxis.foldchat;

import android.content.Context;
import android.os.SystemClock;
import org.json.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** One on-device CPU server. Only the app knows the per-launch bearer token. */
final class Engine {
    private final File libraries, model, work;
    private volatile Process child;
    private volatile HttpURLConnection active;
    private int port;
    private String key;
    private volatile String lastLog = "";
    private static final String ALIAS = "foldchat";
    // Closing Java's pipe (including process death) terminates the child. Android's installed
    // native library directory is executable; no backend code is downloaded by the app.
    private static final String SUPERVISE =
        "exec 3<&0; \"$@\" </dev/null 3<&- & engine=$!; " +
        "(cat <&3 >/dev/null; kill -KILL \"$engine\" 2>/dev/null) & guard=$!; " +
        "wait \"$engine\"; result=$?; kill \"$guard\" 2>/dev/null; exit \"$result\"";

    Engine(Context app, File model) {
        libraries = new File(app.getApplicationInfo().nativeLibraryDir);
        this.model = model;
        work = app.getNoBackupFilesDir();
    }
    boolean alive() { Process p = child; return p != null && p.isAlive(); }

    void start() throws Exception {
        close();
        key = UUID.randomUUID().toString() + UUID.randomUUID();
        try (ServerSocket probe = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) { port = probe.getLocalPort(); }
        ProcessBuilder pb = new ProcessBuilder("/system/bin/sh", "-c", SUPERVISE, "foldchat",
            new File(libraries, "libfoldchat_exec.so").toString(), "-m", model.toString(),
            "--host", "127.0.0.1", "--port", Integer.toString(port), "--alias", ALIAS,
            "--load-mode", "mmap", "--lazy-mode", "on", "-ngl", "0", "-c", "2048", "-np", "1",
            "-t", "4", "--threads-http", "2", "--poll", "0", "-b", "64", "-ub", "32", "--fit", "off", "--no-warmup", "--no-ui",
            "--offline", "--no-mmproj", "--jinja", "--chat-template-kwargs", "{\"reasoning_effort\":\"off\"}");
        pb.directory(libraries);
        pb.redirectErrorStream(true);
        pb.environment().put("LD_LIBRARY_PATH", libraries.toString());
        pb.environment().put("HOME", work.toString());
        pb.environment().put("LLAMA_API_KEY", key);
        lastLog = "";
        Process p = pb.start();
        child = p;
        new Thread(() -> {
            try (BufferedReader r = reader(p.getInputStream())) {
                String s;
                while ((s=r.readLine()) != null) if (!s.trim().isEmpty())
                    lastLog = s.substring(0, Math.min(220, s.length()));
            } catch (IOException ignored) {}
        }, "native-log").start();
        long deadline = SystemClock.elapsedRealtime() + 15 * 60_000L;
        while (p.isAlive() && SystemClock.elapsedRealtime() < deadline) {
            HttpURLConnection c = open("/health", 1500);
            try {
                if (c.getResponseCode() == 200 && "ok".equals(new JSONObject(body(c)).optString("status"))) {
                    HttpURLConnection models = open("/v1/models", 2000);
                    try {
                        if (models.getResponseCode() == 200 &&
                            ALIAS.equals(new JSONObject(body(models)).getJSONArray("data").getJSONObject(0).getString("id"))) return;
                    } finally { models.disconnect(); }
                }
            } catch (IOException ignored) {
                // Expected before the native listener is ready.
            } finally { c.disconnect(); }
            Thread.sleep(350);
        }
        throw new IOException(p.isAlive() ? "Load timed out after 15 minutes." :
            "Engine exited (" + p.exitValue() + "). " + lastLog);
    }

    private HttpURLConnection open(String path, int timeout) throws IOException {
        HttpURLConnection c = (HttpURLConnection)new URL("http://127.0.0.1:" + port + path).openConnection(Proxy.NO_PROXY);
        c.setInstanceFollowRedirects(false);
        c.setConnectTimeout(2000);
        c.setReadTimeout(timeout);
        c.setRequestProperty("Authorization", "Bearer " + key);
        return c;
    }
    private static BufferedReader reader(InputStream in) {
        return new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
    }
    private static String body(HttpURLConnection c) throws IOException {
        InputStream in = c.getResponseCode() < 400 ? c.getInputStream() : c.getErrorStream();
        if (in == null) return "";
        try (BufferedReader r = reader(in)) {
            StringBuilder b = new StringBuilder();
            for (String s; (s=r.readLine()) != null && b.length()<65_536;) b.append(s);
            return b.toString();
        }
    }
    interface Output { void token(String s) throws InterruptedIOException; }

    int reply(JSONArray messages, Output out) throws Exception {
        HttpURLConnection c = open("/v1/chat/completions", 600_000);
        active = c;
        try {
            JSONObject data = new JSONObject().put("model", ALIAS).put("messages", messages)
                .put("stream", true).put("stream_options", new JSONObject().put("include_usage",true))
                .put("chat_template_kwargs", new JSONObject().put("reasoning_effort","off"))
                .put("max_tokens", 384).put("temperature", 0.7);
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type","application/json");
            byte[] bytes = data.toString().getBytes(StandardCharsets.UTF_8);
            c.setFixedLengthStreamingMode(bytes.length);
            try (OutputStream s = c.getOutputStream()) { s.write(bytes); }
            if (c.getResponseCode() != 200) {
                String detail = body(c);
                try { detail = new JSONObject(detail).getJSONObject("error").getString("message"); }
                catch (JSONException ignored) {}
                throw new IOException("Chat returned HTTP " + c.getResponseCode() + ". " + detail);
            }
            int tokens = 0;
            try (BufferedReader r = reader(c.getInputStream())) {
                String line;
                while ((line=r.readLine()) != null) {
                    if (!line.startsWith("data:")) continue;
                    String payload = line.substring(5).trim();
                    if ("[DONE]".equals(payload)) return tokens;
                    JSONObject chunk = new JSONObject(payload);
                    if (chunk.has("error")) throw new IOException(chunk.getJSONObject("error").optString("message","Generation failed."));
                    JSONObject usage = chunk.optJSONObject("usage");
                    if (usage != null) tokens = usage.optInt("completion_tokens",tokens);
                    JSONArray choices = chunk.optJSONArray("choices");
                    if (choices == null || choices.length()==0) continue;
                    JSONObject delta = choices.getJSONObject(0).optJSONObject("delta");
                    if (delta != null && !delta.isNull("content")) out.token(delta.getString("content"));
                }
            }
            throw new IOException("Engine disconnected before finishing its reply.");
        } finally { active = null; c.disconnect(); }
    }
    void interruptReply() {
        HttpURLConnection c = active;
        if (c != null) new Thread(c::disconnect, "stop-reply").start();
    }
    void close() {
        Process p = child;
        child = null;
        if (p == null) return;
        try { p.getOutputStream().close(); } catch (IOException ignored) {}
        try { p.waitFor(3, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
}
