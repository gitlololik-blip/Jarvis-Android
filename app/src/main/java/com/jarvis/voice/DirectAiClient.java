package com.jarvis.voice;

import android.content.Context;
import android.content.SharedPreferences;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.List;

public class DirectAiClient {
    public static final String PROV_ASTERDROID = "asterdroid";
    public static final String PROV_GEMINI = "gemini";
    public static final String PROV_GROQ = "groq";
    public static final String PROV_OPENROUTER = "openrouter";

    private static final String SYSTEM_PROMPT =
        "Ты — Астер, живой и быстрый голосовой помощник на Android. " +
        "Отвечай естественно, дружелюбно и понятно по-русски. " +
        "Для обычных вопросов отвечай кратко (1–4 предложения, удобно слушать вслух), " +
        "для учёбы и проектов объясняй по шагам. Не используй громоздкую разметку и XML-теги.";

    private static final int MAX_CONTEXT = 10;

    public static String getProvider(Context c) {
        return c.getSharedPreferences("settings", Context.MODE_PRIVATE)
            .getString("ai_provider", PROV_ASTERDROID);
    }

    public static void setProvider(Context c, String provider) {
        c.getSharedPreferences("settings", Context.MODE_PRIVATE)
            .edit().putString("ai_provider", provider).apply();
    }

    public static String providerTitle(String p) {
        if (PROV_GEMINI.equals(p)) return "Gemini (Google)";
        if (PROV_GROQ.equals(p)) return "Groq";
        if (PROV_OPENROUTER.equals(p)) return "OpenRouter";
        return "AsterDroid (локальный)";
    }

    public static String defaultModel(String p) {
        if (PROV_GEMINI.equals(p)) return "gemini-3.8-flash";
        if (PROV_GROQ.equals(p)) return "openai/gpt-oss-120b";
        if (PROV_OPENROUTER.equals(p)) return "openrouter/free";
        return "";
    }

    public static String getModel(Context c, String p) {
        SharedPreferences prefs = c.getSharedPreferences("settings", Context.MODE_PRIVATE);
        String saved = prefs.getString("ai_model_" + p, "").trim();
        return saved.isEmpty() ? defaultModel(p) : saved;
    }

    public static void setModel(Context c, String p, String model) {
        String clean = model == null ? "" : model.trim();
        c.getSharedPreferences("settings", Context.MODE_PRIVATE)
            .edit().putString("ai_model_" + p, clean).apply();
    }

    public static String secretKeyName(String provider) {
        return "api_key_" + provider;
    }

    public static String ask(Context c, Vault vault, String userPrompt) throws Exception {
        String provider = getProvider(c);
        String apiKey = vault.readSecret(secretKeyName(provider)).trim();
        if (apiKey.isEmpty()) {
            throw new IOException("Не задан API-ключ для " + providerTitle(provider) + ". Добавьте его в ⚙ Настройках.");
        }
        String model = getModel(c, provider);
        if (PROV_GEMINI.equals(provider)) {
            return askGemini(apiKey, model, userPrompt);
        }
        if (PROV_GROQ.equals(provider)) {
            return askOpenAiCompat(
                "https://api.groq.com/openai/v1/chat/completions",
                apiKey, model, userPrompt, false
            );
        }
        if (PROV_OPENROUTER.equals(provider)) {
            return askOpenAiCompat(
                "https://openrouter.ai/api/v1/chat/completions",
                apiKey, model, userPrompt, true
            );
        }
        throw new IOException("Неизвестный провайдер: " + provider);
    }

    public static String askWithSystem(
        Context c,
        Vault vault,
        String systemPrompt,
        String userPrompt
    ) throws Exception {
        String provider = getProvider(c);
        if (PROV_ASTERDROID.equals(provider)) {
            throw new IOException("Для пошагового управления выберите Gemini, Groq или OpenRouter в ⚙ Настройках.");
        }
        String apiKey = vault.readSecret(secretKeyName(provider)).trim();
        if (apiKey.isEmpty()) {
            throw new IOException("Не задан API-ключ для " + providerTitle(provider) + ".");
        }
        String model = getModel(c, provider);
        if (PROV_GEMINI.equals(provider)) {
            JSONObject body = new JSONObject();
            body.put("system_instruction", new JSONObject()
                .put("parts", new JSONArray().put(new JSONObject().put("text", systemPrompt))));
            body.put("contents", new JSONArray().put(new JSONObject()
                .put("role", "user")
                .put("parts", new JSONArray().put(new JSONObject().put("text", userPrompt)))));
            String resp = postGeminiWithFallback(apiKey, model, body.toString());
            JSONObject o = new JSONObject(resp);
            JSONArray cands = o.optJSONArray("candidates");
            if (cands == null || cands.length() == 0) throw new IOException("Пустой ответ Gemini.");
            JSONArray parts = cands.getJSONObject(0).optJSONObject("content").optJSONArray("parts");
            StringBuilder sb = new StringBuilder();
            if (parts != null) {
                for (int i = 0; i < parts.length(); i++) {
                    sb.append(parts.getJSONObject(i).optString("text", ""));
                }
            }
            return sb.toString().trim();
        }
        String url = PROV_OPENROUTER.equals(provider)
            ? "https://openrouter.ai/api/v1/chat/completions"
            : "https://api.groq.com/openai/v1/chat/completions";
        JSONArray messages = new JSONArray();
        messages.put(new JSONObject().put("role", "system").put("content", systemPrompt));
        messages.put(new JSONObject().put("role", "user").put("content", userPrompt));
        JSONObject body = new JSONObject();
        body.put("model", model);
        body.put("messages", messages);
        body.put("temperature", 0.2);
        java.util.Map<String, String> headers = new java.util.HashMap<>();
        headers.put("Authorization", "Bearer " + apiKey);
        if (PROV_OPENROUTER.equals(provider)) {
            headers.put("HTTP-Referer", "https://github.com/gitlololik-blip/Jarvis-Android");
            headers.put("X-Title", "ASTER Voice Assistant");
        }
        String resp = readResponse(openPost(url, body.toString(), headers), PROV_OPENROUTER.equals(provider) ? "OpenRouter" : "Groq");
        JSONObject o = new JSONObject(resp);
        JSONArray choices = o.optJSONArray("choices");
        if (choices == null || choices.length() == 0) throw new IOException("Пустой ответ модели.");
        return choices.getJSONObject(0).optJSONObject("message").optString("content", "").trim();
    }

    private static String postGeminiWithFallback(String apiKey, String primaryModel, String bodyJson) throws Exception {
        java.util.List<String> candidates = new java.util.ArrayList<>();
        if (primaryModel != null && !primaryModel.trim().isEmpty()) {
            candidates.add(primaryModel.trim());
        }
        String[] fallbacks = new String[]{"gemini-3.6-flash", "gemini-3.5-flash-lite"};
        for (String fb : fallbacks) {
            if (!candidates.contains(fb)) candidates.add(fb);
        }
        java.util.Map<String, String> headers = new java.util.HashMap<>();
        headers.put("x-goog-api-key", apiKey);

        Exception lastErr = null;
        for (int i = 0; i < candidates.size(); i++) {
            String safeModel = candidates.get(i).replaceAll("[^A-Za-z0-9._-]", "");
            String url = "https://generativelanguage.googleapis.com/v1beta/models/" + safeModel + ":generateContent";
            try {
                HttpURLConnection conn = openPost(url, bodyJson, headers);
                return readResponse(conn, "Gemini");
            } catch (IOException e) {
                lastErr = e;
                String msg = e.getMessage() == null ? "" : e.getMessage();
                boolean retryable = msg.contains("HTTP 503") || msg.contains("HTTP 429") || msg.contains("HTTP 500") || msg.contains("HTTP 504");
                if (!retryable || i == candidates.size() - 1) throw e;
            }
        }
        throw lastErr != null ? lastErr : new IOException("Gemini: ошибка запроса.");
    }

    private static String askGemini(String apiKey, String model, String userPrompt) throws Exception {
        JSONObject body = new JSONObject();
        JSONObject sys = new JSONObject();
        sys.put("parts", new JSONArray().put(new JSONObject().put("text", SYSTEM_PROMPT)));
        body.put("system_instruction", sys);

        JSONArray contents = new JSONArray();
        List<ChatMemory.Message> hist = ChatMemory.snapshot();
        int end = hist.size();
        if (end > 0 && hist.get(end - 1).fromUser && hist.get(end - 1).text.equals(userPrompt.trim())) {
            end--;
        }
        int start = Math.max(0, end - MAX_CONTEXT);
        for (int i = start; i < end; i++) {
            ChatMemory.Message m = hist.get(i);
            String txt = m.text.length() > 1500 ? m.text.substring(0, 1500) + "…" : m.text;
            contents.put(new JSONObject()
                .put("role", m.fromUser ? "user" : "model")
                .put("parts", new JSONArray().put(new JSONObject().put("text", txt))));
        }
        contents.put(new JSONObject()
            .put("role", "user")
            .put("parts", new JSONArray().put(new JSONObject().put("text", userPrompt))));
        body.put("contents", contents);

        String resp = postGeminiWithFallback(apiKey, model, body.toString());

        JSONObject o = new JSONObject(resp);
        JSONArray cands = o.optJSONArray("candidates");
        if (cands == null || cands.length() == 0) {
            throw new IOException("Gemini вернул пустой ответ.");
        }
        JSONObject content = cands.getJSONObject(0).optJSONObject("content");
        JSONArray parts = content != null ? content.optJSONArray("parts") : null;
        if (parts == null || parts.length() == 0) {
            throw new IOException("Gemini не вернул текст ответа.");
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.length(); i++) {
            String t = parts.getJSONObject(i).optString("text", "");
            if (!t.isEmpty()) sb.append(t);
        }
        String out = ChatMemory.cleanAiReply(sb.toString());
        return out.isEmpty() ? "Получен пустой ответ." : out;
    }

    private static String askOpenAiCompat(
        String url,
        String apiKey,
        String model,
        String userPrompt,
        boolean openRouter
    ) throws Exception {
        JSONArray messages = new JSONArray();
        messages.put(new JSONObject().put("role", "system").put("content", SYSTEM_PROMPT));

        List<ChatMemory.Message> hist = ChatMemory.snapshot();
        int end = hist.size();
        if (end > 0 && hist.get(end - 1).fromUser && hist.get(end - 1).text.equals(userPrompt.trim())) {
            end--;
        }
        int start = Math.max(0, end - MAX_CONTEXT);
        for (int i = start; i < end; i++) {
            ChatMemory.Message m = hist.get(i);
            String txt = m.text.length() > 1500 ? m.text.substring(0, 1500) + "…" : m.text;
            messages.put(new JSONObject()
                .put("role", m.fromUser ? "user" : "assistant")
                .put("content", txt));
        }
        messages.put(new JSONObject().put("role", "user").put("content", userPrompt));

        JSONObject body = new JSONObject();
        body.put("model", model);
        body.put("messages", messages);
        body.put("temperature", 0.7);

        java.util.Map<String, String> headers = new java.util.HashMap<>();
        headers.put("Authorization", "Bearer " + apiKey);
        if (openRouter) {
            headers.put("HTTP-Referer", "https://github.com/gitlololik-blip/Jarvis-Android");
            headers.put("X-Title", "ASTER Voice Assistant");
        }
        HttpURLConnection conn = openPost(url, body.toString(), headers);
        String resp = readResponse(conn, openRouter ? "OpenRouter" : "Groq");

        JSONObject o = new JSONObject(resp);
        JSONArray choices = o.optJSONArray("choices");
        if (choices == null || choices.length() == 0) {
            throw new IOException("Модель вернула пустой ответ.");
        }
        JSONObject msg = choices.getJSONObject(0).optJSONObject("message");
        String text = msg != null ? msg.optString("content", "") : "";
        String out = ChatMemory.cleanAiReply(text);
        return out.isEmpty() ? "Получен пустой ответ." : out;
    }

    private static HttpURLConnection openPost(
        String urlStr,
        String jsonBody,
        java.util.Map<String, String> headers
    ) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(urlStr).openConnection();
        c.setInstanceFollowRedirects(false);
        c.setUseCaches(false);
        c.setConnectTimeout(10000);
        c.setReadTimeout(45000);
        c.setRequestMethod("POST");
        c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        c.setRequestProperty("Connection", "close");
        if (headers != null) {
            for (java.util.Map.Entry<String, String> e : headers.entrySet()) {
                c.setRequestProperty(e.getKey(), e.getValue());
            }
        }
        byte[] bytes = jsonBody.getBytes(StandardCharsets.UTF_8);
        c.setDoOutput(true);
        c.setFixedLengthStreamingMode(bytes.length);
        try (OutputStream out = c.getOutputStream()) {
            out.write(bytes);
        }
        return c;
    }

    private static String readResponse(HttpURLConnection c, String providerName) throws Exception {
        try {
            int code = c.getResponseCode();
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            String body = "";
            if (in != null) {
                try (InputStream input = in;
                     ByteArrayOutputStream output = new ByteArrayOutputStream()) {
                    byte[] buf = new byte[4096];
                    int n;
                    while ((n = input.read(buf)) != -1) {
                        if (output.size() + n > 524288) throw new IOException("Ответ слишком большой");
                        output.write(buf, 0, n);
                    }
                    body = new String(output.toByteArray(), StandardCharsets.UTF_8);
                }
            }
            if (code == 401 || code == 403) {
                throw new IOException(providerName + ": ключ отклонён (HTTP " + code + "). Проверьте ключ в ⚙ Настройках.");
            }
            if (code == 404) {
                throw new IOException(providerName + ": модель не найдена (HTTP 404). Проверьте имя модели в ⚙ Настройках.");
            }
            if (code == 429) {
                throw new IOException(providerName + ": превышен бесплатный лимит (HTTP 429). Подождите минуту или смените провайдера.");
            }
            if (code < 200 || code >= 300) {
                throw new IOException(providerName + ": ошибка HTTP " + code);
            }
            return body;
        } finally {
            c.disconnect();
        }
    }
}
