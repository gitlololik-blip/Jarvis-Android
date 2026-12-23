package com.jarvis.voice;

import android.content.Context;
import android.content.SharedPreferences;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.Locale;

public class SpeakerAuth {
    private static final String PREF = "settings";
    private static final String KEY_VEC = "owner_spk_vec";
    private static final String KEY_COUNT = "owner_spk_count";

    public static double[] extract(String voskJson) {
        if (voskJson == null || voskJson.isEmpty()) return null;
        try {
            JSONArray a = new JSONObject(voskJson).optJSONArray("spk");
            if (a == null || a.length() < 16) return null;
            double[] v = new double[a.length()];
            for (int i = 0; i < a.length(); i++) v[i] = a.optDouble(i, 0.0);
            return normalize(v);
        } catch (Exception e) {
            return null;
        }
    }

    public static int frames(String voskJson) {
        if (voskJson == null || voskJson.isEmpty()) return 0;
        try { return new JSONObject(voskJson).optInt("spk_frames", 0); }
        catch (Exception e) { return 0; }
    }

    public static double[] normalize(double[] v) {
        double sum = 0.0;
        for (double x : v) sum += x * x;
        double n = Math.sqrt(sum);
        if (n < 1e-9) return null;
        double[] out = new double[v.length];
        for (int i = 0; i < v.length; i++) out[i] = v[i] / n;
        return out;
    }

    public static double cosine(double[] a, double[] b) {
        if (a == null || b == null || a.length != b.length) return -1.0;
        double dot = 0.0, na = 0.0, nb = 0.0;
        for (int i = 0; i < a.length; i++) {
            dot += a[i] * b[i]; na += a[i] * a[i]; nb += b[i] * b[i];
        }
        double d = Math.sqrt(na) * Math.sqrt(nb);
        return d < 1e-9 ? -1.0 : dot / d;
    }

    public static void save(Context c, double[] sample, boolean merge) {
        SharedPreferences p = c.getSharedPreferences(PREF, Context.MODE_PRIVATE);
        double[] normSample = normalize(sample);
        if (normSample == null) return;
        double[] finalVec = normSample;
        int count = 1;
        if (merge) {
            double[] old = load(c);
            int oldCount = Math.max(1, p.getInt(KEY_COUNT, 1));
            if (old != null && old.length == normSample.length) {
                double[] avg = new double[old.length];
                for (int i = 0; i < old.length; i++) avg[i] = old[i] * oldCount + normSample[i];
                double[] n = normalize(avg);
                if (n != null) { finalVec = n; count = oldCount + 1; }
            }
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < finalVec.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(String.format(Locale.US, "%.6f", finalVec[i]));
        }
        p.edit().putString(KEY_VEC, sb.toString()).putInt(KEY_COUNT, count).putBoolean("speaker_lock", true).apply();
    }

    public static double[] load(Context c) {
        String s = c.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(KEY_VEC, "");
        if (s.isEmpty()) return null;
        try {
            String[] parts = s.split(",");
            if (parts.length < 16) return null;
            double[] v = new double[parts.length];
            for (int i = 0; i < parts.length; i++) v[i] = Double.parseDouble(parts[i]);
            return normalize(v);
        } catch (Exception e) { return null; }
    }

    public static int sampleCount(Context c) {
        return load(c) == null ? 0 : c.getSharedPreferences(PREF, Context.MODE_PRIVATE).getInt(KEY_COUNT, 1);
    }

    public static void clear(Context c) {
        c.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .remove(KEY_VEC).remove(KEY_COUNT).putBoolean("speaker_lock", false).apply();
    }
}
