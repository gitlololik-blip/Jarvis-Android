package com.jarvis.voice;

import org.json.JSONObject;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.Proxy;
import java.io.*;
import java.nio.charset.StandardCharsets;

public class Bridge {
    private static final String BASE = "http://127.0.0.1:8766";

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
        HttpURLConnection c = (HttpURLConnection)
            new URL(BASE + path).openConnection(Proxy.NO_PROXY);

        try {
            c.setInstanceFollowRedirects(false);
            c.setUseCaches(false);
            c.setConnectTimeout(3500);
            c.setReadTimeout(15000);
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
            c.disconnect();
        }
    }

    public static JSONObject health() throws Exception {
        Reply r = request("GET", "/health", "", null, false);
        if (r.code != 200) throw new IOException("Health");
        JSONObject o = new JSONObject(r.body);
        if (!o.optBoolean("ok", false)) throw new IOException("Not ready");
        return o;
    }

    public static boolean textOnly(JSONObject h) {
        JSONObject tools = h.optJSONObject("tools");
        return tools != null
            && Boolean.FALSE.equals(tools.opt("enabled"))
            && Boolean.FALSE.equals(tools.opt("mcp"))
            && "plan".equals(tools.optString("mode", h.optString("mode")));
    }

    public static boolean auth(String token) throws Exception {
        Reply r = request("GET", "/auth/check", token, null, false);
        return r.code == 200 &&
            new JSONObject(r.body).optBoolean("ok", false);
    }
}
