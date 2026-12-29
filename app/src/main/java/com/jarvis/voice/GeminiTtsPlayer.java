package com.jarvis.voice;

import android.content.Context;
import android.content.SharedPreferences;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.util.Base64;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Live neural voice playback via Google Gemini TTS (same API key as Gemini chat).
 * Falls back cleanly to Android TextToSpeech on network/quota/API errors.
 */
public class GeminiTtsPlayer {
    public interface Callback {
        void onStarted();
        void onDone();
        void onFallback(String reason);
    }

    public static final String PREF_ENABLED = "gemini_tts_enabled";
    public static final String PREF_VOICE = "gemini_tts_voice";
    public static final String[] VOICES = new String[]{
        "Charon", "Puck", "Fenrir", "Kore", "Aoede"
    };
    private static final String[] TTS_MODELS = new String[]{
        "gemini-3.8-flash-lite-tts",
        "gemini-3.8-flash-tts",
        "gemini-3.1-flash-tts-preview"
    };
    private static final Pattern RATE_PATTERN = Pattern.compile("rate=(\\d+)");

    private static final ExecutorService EXEC = Executors.newSingleThreadExecutor();
    private static volatile AtomicBoolean activeCancel = new AtomicBoolean(false);
    private static volatile AudioTrack activeTrack = null;

    public static boolean isEnabled(Context c) {
        return c.getSharedPreferences("settings", Context.MODE_PRIVATE)
            .getBoolean(PREF_ENABLED, false);
    }

    public static void setEnabled(Context c, boolean enabled) {
        c.getSharedPreferences("settings", Context.MODE_PRIVATE)
            .edit().putBoolean(PREF_ENABLED, enabled).apply();
    }

    public static String getVoice(Context c) {
        SharedPreferences p = c.getSharedPreferences("settings", Context.MODE_PRIVATE);
        String v = p.getString(PREF_VOICE, "Charon");
        return (v == null || v.trim().isEmpty()) ? "Charon" : v.trim();
    }

    public static String cycleVoice(Context c) {
        String cur = getVoice(c);
        int idx = 0;
        for (int i = 0; i < VOICES.length; i++) {
            if (VOICES[i].equals(cur)) { idx = i; break; }
        }
        String next = VOICES[(idx + 1) % VOICES.length];
        c.getSharedPreferences("settings", Context.MODE_PRIVATE)
            .edit().putString(PREF_VOICE, next).apply();
        return next;
    }

    public static boolean shouldUse(Context c, Vault vault) {
        return isEnabled(c) && vault != null && vault.hasSecret(DirectAiClient.secretKeyName(DirectAiClient.PROV_GEMINI));
    }

    public static void stop() {
        activeCancel.set(true);
        AudioTrack t = activeTrack;
        activeTrack = null;
        if (t != null) {
            try { t.pause(); } catch (Exception ignored) {}
            try { t.flush(); } catch (Exception ignored) {}
            try { t.stop(); } catch (Exception ignored) {}
            try { t.release(); } catch (Exception ignored) {}
        }
    }

    public static void speakAsync(Context c, Vault vault, String text, Callback cb) {
        stop();
        final AtomicBoolean cancelFlag = new AtomicBoolean(false);
        activeCancel = cancelFlag;

        final String spoken = text == null ? "" : text.trim();
        if (spoken.isEmpty()) {
            cb.onDone();
            return;
        }
        final String limited = spoken.length() > 900 ? spoken.substring(0, 900) : spoken;
        final String voice = getVoice(c);

        EXEC.execute(() -> {
            String apiKey = "";
            try {
                apiKey = vault.readSecret(DirectAiClient.secretKeyName(DirectAiClient.PROV_GEMINI)).trim();
            } catch (Exception ignored) {}
            if (apiKey.isEmpty()) {
                if (!cancelFlag.get()) cb.onFallback("no_key");
                return;
            }
            if (cancelFlag.get()) return;

            try {
                JSONObject part = new JSONObject().put("text", limited);
                JSONObject content = new JSONObject()
                    .put("role", "user")
                    .put("parts", new JSONArray().put(part));
                JSONObject voiceCfg = new JSONObject()
                    .put("prebuiltVoiceConfig", new JSONObject().put("voiceName", voice));
                JSONObject speechCfg = new JSONObject().put("voiceConfig", voiceCfg);
                JSONObject genCfg = new JSONObject()
                    .put("responseModalities", new JSONArray().put("AUDIO"))
                    .put("speechConfig", speechCfg);
                JSONObject body = new JSONObject()
                    .put("contents", new JSONArray().put(content))
                    .put("generationConfig", genCfg);

                AudioPayload audio = requestWithFallback(apiKey, body.toString(), cancelFlag);
                if (cancelFlag.get()) return;
                if (audio == null || audio.pcm.length < 32) {
                    cb.onFallback("empty_audio");
                    return;
                }
                cb.onStarted();
                playPcm(audio.pcm, audio.sampleRate, cancelFlag);
                if (!cancelFlag.get()) cb.onDone();
            } catch (Exception e) {
                if (!cancelFlag.get()) cb.onFallback(e.getMessage() == null ? "tts_error" : e.getMessage());
            }
        });
    }

    private static class AudioPayload {
        final byte[] pcm;
        final int sampleRate;
        AudioPayload(byte[] pcm, int sampleRate) {
            this.pcm = pcm;
            this.sampleRate = sampleRate;
        }
    }

    private static AudioPayload requestWithFallback(String apiKey, String jsonBody, AtomicBoolean cancelFlag) throws Exception {
        Exception lastErr = null;
        for (String model : TTS_MODELS) {
            if (cancelFlag.get()) return null;
            HttpURLConnection conn = null;
            try {
                String url = "https://generativelanguage.googleapis.com/v1beta/models/" + model + ":generateContent";
                conn = (HttpURLConnection) new URL(url).openConnection();
                conn.setInstanceFollowRedirects(false);
                conn.setUseCaches(false);
                conn.setConnectTimeout(10000);
                conn.setReadTimeout(25000);
                conn.setRequestMethod("POST");
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                conn.setRequestProperty("x-goog-api-key", apiKey);
                conn.setRequestProperty("Connection", "close");
                byte[] bytes = jsonBody.getBytes(StandardCharsets.UTF_8);
                conn.setDoOutput(true);
                conn.setFixedLengthStreamingMode(bytes.length);
                try (OutputStream out = conn.getOutputStream()) {
                    out.write(bytes);
                }

                int code = conn.getResponseCode();
                InputStream in = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
                String resp = "";
                if (in != null) {
                    try (InputStream input = in;
                         ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
                        byte[] buf = new byte[8192];
                        int n;
                        while ((n = input.read(buf)) != -1) {
                            if (cancelFlag.get()) return null;
                            if (bos.size() + n > 16 * 1024 * 1024) throw new IOException("Audio too large");
                            bos.write(buf, 0, n);
                        }
                        resp = new String(bos.toByteArray(), StandardCharsets.UTF_8);
                    }
                }
                if (code < 200 || code >= 300) {
                    lastErr = new IOException("HTTP " + code);
                    continue;
                }
                return parseAudioResponse(resp);
            } catch (Exception e) {
                lastErr = e;
            } finally {
                if (conn != null) conn.disconnect();
            }
        }
        throw lastErr != null ? lastErr : new IOException("Gemini TTS unavailable");
    }

    private static AudioPayload parseAudioResponse(String json) throws Exception {
        JSONObject o = new JSONObject(json);
        JSONArray cands = o.optJSONArray("candidates");
        if (cands == null || cands.length() == 0) return null;
        JSONObject content = cands.getJSONObject(0).optJSONObject("content");
        JSONArray parts = content != null ? content.optJSONArray("parts") : null;
        if (parts == null) return null;
        for (int i = 0; i < parts.length(); i++) {
            JSONObject inline = parts.getJSONObject(i).optJSONObject("inlineData");
            if (inline == null) inline = parts.getJSONObject(i).optJSONObject("inline_data");
            if (inline == null) continue;
            String mime = inline.optString("mimeType", inline.optString("mime_type", ""));
            String b64 = inline.optString("data", "");
            if (b64.isEmpty()) continue;
            byte[] raw = Base64.decode(b64, Base64.DEFAULT);
            int sampleRate = 24000;
            Matcher m = RATE_PATTERN.matcher(mime);
            if (m.find()) {
                try { sampleRate = Integer.parseInt(m.group(1)); } catch (Exception ignored) {}
            }
            // Strip 44-byte RIFF/WAVE header if returned as audio/wav
            if (raw.length > 44 && raw[0] == 'R' && raw[1] == 'I' && raw[2] == 'F' && raw[3] == 'F') {
                int wavRate = (raw[24] & 0xFF)
                    | ((raw[25] & 0xFF) << 8)
                    | ((raw[26] & 0xFF) << 16)
                    | ((raw[27] & 0xFF) << 24);
                if (wavRate >= 8000 && wavRate <= 48000) sampleRate = wavRate;
                byte[] pcm = new byte[raw.length - 44];
                System.arraycopy(raw, 44, pcm, 0, pcm.length);
                return new AudioPayload(pcm, sampleRate);
            }
            return new AudioPayload(raw, sampleRate);
        }
        return null;
    }

    private static void playPcm(byte[] pcm, int sampleRate, AtomicBoolean cancelFlag) {
        int minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        );
        int bufSize = Math.max(minBuf * 2, 8192);
        AudioTrack track = new AudioTrack.Builder()
            .setAudioAttributes(new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build())
            .setAudioFormat(new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(sampleRate)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build())
            .setBufferSizeInBytes(bufSize)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build();
        activeTrack = track;
        try {
            track.play();
            int off = 0;
            int chunk = 4096;
            while (off < pcm.length && !cancelFlag.get()) {
                int len = Math.min(chunk, pcm.length - off);
                int written = track.write(pcm, off, len);
                if (written <= 0) break;
                off += written;
            }
            if (!cancelFlag.get()) {
                try {
                    long durationMs = (long) ((pcm.length / 2.0) / sampleRate * 1000.0);
                    if (durationMs > 50) Thread.sleep(Math.min(250L, durationMs / 10));
                } catch (InterruptedException ignored) {}
            }
        } finally {
            if (activeTrack == track) activeTrack = null;
            try { track.stop(); } catch (Exception ignored) {}
            try { track.release(); } catch (Exception ignored) {}
        }
    }
}
