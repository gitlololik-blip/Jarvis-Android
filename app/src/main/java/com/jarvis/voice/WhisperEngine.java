package com.jarvis.voice;

import android.content.Context;
import android.content.SharedPreferences;
import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Locale;

public class WhisperEngine {
    public static final String TIER_BASE = "base";
    public static final String TIER_SMALL = "small";

    public static final String BASE_NAME = "ggml-base-q5_1.bin";
    public static final String BASE_URL =
        "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-base-q5_1.bin";
    private static final long BASE_MIN_BYTES = 50L * 1024L * 1024L;

    public static final String SMALL_NAME = "ggml-small-q5_1.bin";
    public static final String SMALL_URL =
        "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-small-q5_1.bin";
    private static final long SMALL_MIN_BYTES = 160L * 1024L * 1024L;

    public interface ProgressListener {
        void onProgress(int percent, String status);
        void onDone(boolean ok, String message);
    }

    public static volatile boolean nativeLoaded = false;
    public static volatile String loadError = "";
    private static volatile long ctxPtr = 0L;
    private static volatile String loadedTier = "";
    private static final Object LOCK = new Object();

    static {
        try {
            System.loadLibrary("whisper_jni");
            nativeLoaded = true;
        } catch (Throwable t) {
            nativeLoaded = false;
            loadError = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
        }
    }

    private static native long nativeInit(String modelPath);
    private static native String nativeTranscribe(long ctx, short[] pcm, int length, int threads, String lang);
    private static native void nativeFree(long ctx);

    public static String activeTier(Context c) {
        SharedPreferences p = c.getSharedPreferences("settings", Context.MODE_PRIVATE);
        String saved = p.getString("whisper_tier", "");
        if (TIER_SMALL.equals(saved) && isTierReady(c, TIER_SMALL)) return TIER_SMALL;
        if (TIER_BASE.equals(saved) && isTierReady(c, TIER_BASE)) return TIER_BASE;
        if (isTierReady(c, TIER_SMALL)) return TIER_SMALL;
        return TIER_BASE;
    }

    public static File modelFileForTier(Context c, String tier) {
        String name = TIER_SMALL.equals(tier) ? SMALL_NAME : BASE_NAME;
        return new File(new File(c.getFilesDir(), "whisper"), name);
    }

    public static boolean isTierReady(Context c, String tier) {
        File f = modelFileForTier(c, tier);
        long min = TIER_SMALL.equals(tier) ? SMALL_MIN_BYTES : BASE_MIN_BYTES;
        return f.exists() && f.length() >= min;
    }

    public static File modelFile(Context c) {
        return modelFileForTier(c, activeTier(c));
    }

    public static boolean isModelReady(Context c) {
        return isTierReady(c, TIER_SMALL) || isTierReady(c, TIER_BASE);
    }

    public static boolean useWhisper(Context c) {
        SharedPreferences p = c.getSharedPreferences("settings", Context.MODE_PRIVATE);
        String mode = p.getString("stt_engine", "system");
        return "whisper".equals(mode) && nativeLoaded && isModelReady(c);
    }

    public static String statusText(Context c) {
        if (!nativeLoaded) return "Движок Whisper не загружен" + (loadError.isEmpty() ? "" : ": " + loadError);
        SharedPreferences p = c.getSharedPreferences("settings", Context.MODE_PRIVATE);
        String mode = p.getString("stt_engine", "system");
        boolean hasSmall = isTierReady(c, TIER_SMALL);
        boolean hasBase = isTierReady(c, TIER_BASE);
        if (!hasSmall && !hasBase) {
            return "Модели не скачаны • рекомендуется Whisper small (~190 МБ)";
        }
        String tier = activeTier(c);
        long mb = modelFileForTier(c, tier).length() / (1024L * 1024L);
        String tierLabel = TIER_SMALL.equals(tier) ? "small (точный)" : "base (лёгкий)";
        return "Модель " + tierLabel + " (" + mb + " МБ) • режим: " + ("whisper".equals(mode) ? "Whisper" : "Системный");
    }

    public static void ensureLoaded(Context c) throws Exception {
        if (!nativeLoaded) throw new IllegalStateException("libwhisper_jni.so не загружена");
        if (!isModelReady(c)) throw new IllegalStateException("Модель Whisper не скачана");
        String tier = activeTier(c);
        synchronized (LOCK) {
            if (ctxPtr != 0L && tier.equals(loadedTier)) return;
            if (ctxPtr != 0L) {
                try { nativeFree(ctxPtr); } catch (Throwable ignored) {}
                ctxPtr = 0L;
                loadedTier = "";
            }
            long h = nativeInit(modelFileForTier(c, tier).getAbsolutePath());
            if (h == 0L) throw new IllegalStateException("Не удалось загрузить модель Whisper " + tier);
            ctxPtr = h;
            loadedTier = tier;
        }
    }

    public static String transcribe(Context c, short[] pcm, int length) throws Exception {
        if (pcm == null || length < 1600) return "";
        ensureLoaded(c);
        int cores = Runtime.getRuntime().availableProcessors();
        int threads = Math.max(2, Math.min(6, cores - 2));
        String raw;
        synchronized (LOCK) {
            if (ctxPtr == 0L) throw new IllegalStateException("Whisper не инициализирован");
            raw = nativeTranscribe(ctxPtr, pcm, length, threads, "ru");
        }
        return cleanText(raw);
    }

    public static void release() {
        synchronized (LOCK) {
            if (ctxPtr != 0L) {
                try { nativeFree(ctxPtr); } catch (Throwable ignored) {}
                ctxPtr = 0L;
                loadedTier = "";
            }
        }
    }

    public static void deleteModel(Context c) {
        release();
        for (String name : new String[]{BASE_NAME, SMALL_NAME}) {
            File f = new File(new File(c.getFilesDir(), "whisper"), name);
            if (f.exists()) f.delete();
            File part = new File(f.getParentFile(), name + ".part");
            if (part.exists()) part.delete();
        }
    }

    public static String cleanText(String s) {
        if (s == null) return "";
        String t = s.replaceAll("\\[[^\\]]*\\]", " ")
                    .replaceAll("\\([^\\)]*\\)", " ")
                    .replaceAll("\\*[^\\*]*\\*", " ")
                    .replaceAll("\\s+", " ")
                    .trim();
        String low = t.toLowerCase(new Locale("ru", "RU"));
        if (low.isEmpty()
            || low.equals("музыка")
            || low.equals("тишина")
            || low.equals("аплодисменты")
            || low.equals("смех")
            || low.contains("редактор субтитров")
            || low.contains("субтитры")
            || low.contains("продолжение следует")
            || low.contains("спасибо за просмотр")
            || low.contains("подписывайтесь")) {
            return "";
        }
        return t;
    }

    public static void downloadModel(Context c, ProgressListener listener) {
        downloadTier(c, TIER_BASE, listener);
    }

    public static void downloadTier(Context c, String tier, ProgressListener listener) {
        final boolean isSmall = TIER_SMALL.equals(tier);
        final String modelName = isSmall ? SMALL_NAME : BASE_NAME;
        final String modelUrl = isSmall ? SMALL_URL : BASE_URL;
        final long minBytes = isSmall ? SMALL_MIN_BYTES : BASE_MIN_BYTES;

        File dir = new File(c.getFilesDir(), "whisper");
        if (!dir.exists() && !dir.mkdirs()) {
            listener.onDone(false, "Не удалось создать папку для модели");
            return;
        }
        File target = new File(dir, modelName);
        File part = new File(dir, modelName + ".part");
        HttpURLConnection conn = null;
        try {
            String urlStr = modelUrl;
            for (int hop = 0; hop < 6; hop++) {
                conn = (HttpURLConnection) new URL(urlStr).openConnection();
                conn.setInstanceFollowRedirects(false);
                conn.setConnectTimeout(15000);
                conn.setReadTimeout(45000);
                conn.setRequestProperty("User-Agent", "ASTER-Android/0.10");
                int code = conn.getResponseCode();
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    String loc = conn.getHeaderField("Location");
                    conn.disconnect();
                    if (loc == null || loc.isEmpty()) throw new Exception("Пустой редирект");
                    urlStr = loc;
                    continue;
                }
                if (code != 200) throw new Exception("HTTP " + code);
                break;
            }
            if (conn == null) throw new Exception("Нет ответа от сервера");
            long total = conn.getContentLengthLong();
            long done = 0;
            int lastPct = -1;
            try (InputStream in = new BufferedInputStream(conn.getInputStream(), 32768);
                 FileOutputStream out = new FileOutputStream(part)) {
                byte[] buf = new byte[32768];
                int n;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                    done += n;
                    if (total > 0) {
                        int pct = (int) Math.min(99, (done * 100L) / total);
                        if (pct != lastPct) {
                            lastPct = pct;
                            listener.onProgress(pct, String.format(Locale.US, "Скачиваю %s: %d%% (%.1f / %.1f МБ)",
                                isSmall ? "small" : "base", pct, done / 1048576.0, total / 1048576.0));
                        }
                    } else if (lastPct < 0) {
                        lastPct = 0;
                        listener.onProgress(0, String.format(Locale.US, "Скачано: %.1f МБ", done / 1048576.0));
                    }
                }
            }
            if (part.length() < minBytes) {
                part.delete();
                throw new Exception("Файл скачался не полностью");
            }
            if (target.exists()) target.delete();
            if (!part.renameTo(target)) throw new Exception("Не удалось сохранить модель");
            release();
            c.getSharedPreferences("settings", Context.MODE_PRIVATE)
                .edit()
                .putString("whisper_tier", isSmall ? TIER_SMALL : TIER_BASE)
                .putString("stt_engine", "whisper")
                .apply();
            listener.onProgress(100, "Готово!");
            listener.onDone(true, "Whisper " + (isSmall ? "small (точный)" : "base") + " скачан и включён");
        } catch (Throwable t) {
            if (part.exists()) part.delete();
            listener.onDone(false, "Ошибка загрузки: " + (t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage()));
        } finally {
            if (conn != null) conn.disconnect();
        }
    }
}
