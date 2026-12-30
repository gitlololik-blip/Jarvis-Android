package com.jarvis.voice;

import org.json.JSONObject;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.Proxy;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

public class Bridge {
    private static final String BASE = "http://127.0.0.1:8766";
    private static final AtomicReference<HttpURLConnection> ACTIVE_VOICE_CONN = new AtomicReference<>(null);

    public static class Reply {
        public int code;
        public String body = "";
        public String job = "";
        public String status = "";
    }

    private static String clean(String s) {
        return s == null ? "" : s.trim();
    }

    public static Reply request(
        String method,
        String path,
        String token,
        String body,
        boolean json
    ) throws Exception {
        return request(method, path, token, body, json, 15000, false);
    }

    public static Reply request(
        String method,
        String path,
        String token,
        String body,
        boolean json,
        int readTimeoutMs
    ) throws Exception {
        return request(method, path, token, body, json, readTimeoutMs, false);
    }

    private static Reply request(
        String method,
        String path,
        String token,
        String body,
        boolean json,
        int readTimeoutMs,
        boolean trackVoice
    ) throws Exception {
        HttpURLConnection c = (HttpURLConnection)
            new URL(BASE + path).openConnection(Proxy.NO_PROXY);
        if (trackVoice) ACTIVE_VOICE_CONN.set(c);

        try {
            c.setInstanceFollowRedirects(false);
            c.setUseCaches(false);
            c.setConnectTimeout(3500);
            c.setReadTimeout(readTimeoutMs);
            c.setRequestMethod(method);
            c.setRequestProperty("Connection", "close");

            if (token != null && !token.isEmpty()) {
                c.setRequestProperty("X-Token", token);
            }

            if (body != null) {
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                c.setDoOutput(true);
                c.setFixedLengthStreamingMode(bytes.length);
                c.setRequestProperty("Content-Type",
                    json ? "application/json; charset=utf-8"
                         : "text/plain; charset=utf-8");

                try (OutputStream out = c.getOutputStream()) {
                    out.write(bytes);
                }
            }

            Reply r = new Reply();
            r.code = c.getResponseCode();
            r.job = clean(c.getHeaderField("X-Job-Id"));
            r.status = clean(c.getHeaderField("X-Status"));

            InputStream in = r.code >= 400
                ? c.getErrorStream() : c.getInputStream();

            if (in != null) {
                try (InputStream input = in;
                     ByteArrayOutputStream output = new ByteArrayOutputStream()) {
                    byte[] buf = new byte[4096];
                    int n;

                    while ((n = input.read(buf)) != -1) {
                        if (output.size() + n > 524288) {
                            throw new IOException("Response too large");
                        }
                        output.write(buf, 0, n);
                    }

                    r.body = new String(
                        output.toByteArray(), StandardCharsets.UTF_8
                    );
                }
            }
            return r;
        } finally {
            if (trackVoice) ACTIVE_VOICE_CONN.compareAndSet(c, null);
            c.disconnect();
        }
    }

    public static void abortActive() {
        HttpURLConnection c = ACTIVE_VOICE_CONN.getAndSet(null);
        if (c != null) {
            try { c.disconnect(); } catch (Exception ignored) {}
        }
    }

    public static JSONObject health() throws Exception {
        Reply r = request("GET", "/health", "", null, false);
        if (r.code != 200) throw new IOException("Health");
        JSONObject o = new JSONObject(r.body);
        if (!o.optBoolean("ok", false)) throw new IOException("Not ready");
        return o;
    }

    /**
     * Accepts AsterDroid server in safe "plan" mode OR "auto" mode (with tools enabled,
     * where destructive actions require confirmation). Explicitly rejects "yolo".
     */
    public static boolean compatibleMode(JSONObject h) {
        if (h == null || !h.optBoolean("ok", false)) return false;
        JSONObject tools = h.optJSONObject("tools");
        String mode = tools != null
            ? tools.optString("mode", h.optString("mode", ""))
            : h.optString("mode", "");
        return "plan".equals(mode) || "auto".equals(mode);
    }

    public static boolean textOnly(JSONObject h) {
        return compatibleMode(h);
    }

    public static String modeLabel(JSONObject h) {
        if (h == null) return "AsterDroid ONLINE";
        JSONObject tools = h.optJSONObject("tools");
        boolean enabled = tools != null && tools.optBoolean("enabled", false);
        String mode = tools != null
            ? tools.optString("mode", h.optString("mode", ""))
            : h.optString("mode", "");
        if (enabled && "auto".equals(mode)) {
            return "AsterDroid ONLINE • AUTO (инструменты)";
        }
        if ("plan".equals(mode)) {
            return "AsterDroid ONLINE • Текстовый режим";
        }
        return "AsterDroid ONLINE • " + mode;
    }

    public static Reply voice(String token, String text) throws Exception {
        return request("POST", "/voice", token, text, false, 130000, true);
    }

    public static boolean auth(String token) throws Exception {
        Reply r = request("GET", "/auth/check", token, null, false);
        return r.code == 200 &&
            new JSONObject(r.body).optBoolean("ok", false);
    }
}
