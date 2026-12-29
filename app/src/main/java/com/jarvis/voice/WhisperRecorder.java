package com.jarvis.voice;

import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.media.audiofx.AcousticEchoCanceler;
import android.media.audiofx.AutomaticGainControl;
import android.media.audiofx.NoiseSuppressor;
import android.os.SystemClock;
import java.util.concurrent.atomic.AtomicBoolean;

public class WhisperRecorder {
    public static final int SAMPLE_RATE = 16000;
    private static final int MAX_SAMPLES = SAMPLE_RATE * 10; // 10 sec max
    private static final int CHUNK = 1600; // 100 ms

    public interface Callback {
        void onRms(float rms);
        void onSpeechStart();
    }

    public static class Result {
        public final short[] pcm;
        public final int length;
        public final boolean heardSpeech;
        public Result(short[] pcm, int length, boolean heardSpeech) {
            this.pcm = pcm;
            this.length = length;
            this.heardSpeech = heardSpeech;
        }
    }

    public static Result capture(AtomicBoolean cancelled, Callback cb) {
        int minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        );
        int bufSize = Math.max(8192, minBuf * 2);
        AudioRecord rec = null;
        NoiseSuppressor ns = null;
        AcousticEchoCanceler aec = null;
        AutomaticGainControl agc = null;
        try {
            for (int src : new int[]{MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.MIC}) {
                try {
                    AudioRecord candidate = new AudioRecord(
                        src, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT, bufSize
                    );
                    if (candidate.getState() == AudioRecord.STATE_INITIALIZED) {
                        int sid = candidate.getAudioSessionId();
                        try { if (NoiseSuppressor.isAvailable()) { ns = NoiseSuppressor.create(sid); if (ns != null) ns.setEnabled(true); } } catch (Throwable ignored) {}
                        try { if (AcousticEchoCanceler.isAvailable()) { aec = AcousticEchoCanceler.create(sid); if (aec != null) aec.setEnabled(true); } } catch (Throwable ignored) {}
                        try { if (AutomaticGainControl.isAvailable()) { agc = AutomaticGainControl.create(sid); if (agc != null) agc.setEnabled(true); } } catch (Throwable ignored) {}
                        candidate.startRecording();
                        if (candidate.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) {
                            rec = candidate;
                            break;
                        }
                    }
                    candidate.release();
                } catch (Exception ignored) {}
            }
            if (rec == null) return new Result(null, 0, false);

            short[] out = new short[MAX_SAMPLES];
            short[] buf = new short[CHUNK];
            int pos = 0;

            long startMs = SystemClock.uptimeMillis();
            long lastVoiceMs = startMs;
            boolean speaking = false;

            double noiseSum = 0.0;
            int noiseCount = 0;
            double threshold = 450.0;

            while (!cancelled.get() && pos + CHUNK <= MAX_SAMPLES) {
                int n = rec.read(buf, 0, buf.length);
                if (n <= 0) {
                    if (n < 0) break;
                    continue;
                }
                double sumSq = 0.0;
                for (int i = 0; i < n; i++) {
                    double v = buf[i];
                    sumSq += v * v;
                }
                double rms = Math.sqrt(sumSq / n);
                if (cb != null) cb.onRms((float) (rms / 600.0));

                long now = SystemClock.uptimeMillis();

                // First 250ms: estimate ambient noise floor
                if (!speaking && now - startMs < 250) {
                    noiseSum += rms;
                    noiseCount++;
                    double floor = noiseSum / noiseCount;
                    threshold = Math.max(320.0, Math.min(1800.0, floor * 2.4 + 140.0));
                }

                // Keep a short pre-roll before speech starts
                if (!speaking) {
                    if (rms >= threshold) {
                        speaking = true;
                        lastVoiceMs = now;
                        if (cb != null) cb.onSpeechStart();
                        System.arraycopy(buf, 0, out, pos, n);
                        pos += n;
                    } else {
                        // Rolling 400ms pre-roll inside out[0..6400)
                        int keep = Math.min(pos + n, SAMPLE_RATE / 2);
                        if (pos + n <= keep) {
                            System.arraycopy(buf, 0, out, pos, n);
                            pos += n;
                        } else {
                            int shift = pos + n - keep;
                            if (shift < pos) System.arraycopy(out, shift, out, 0, pos - shift);
                            int dst = Math.max(0, pos - shift);
                            System.arraycopy(buf, 0, out, dst, n);
                            pos = dst + n;
                        }
                        if (now - startMs > 5500) {
                            return new Result(null, 0, false);
                        }
                    }
                } else {
                    System.arraycopy(buf, 0, out, pos, n);
                    pos += n;
                    if (rms >= threshold * 0.78) {
                        lastVoiceMs = now;
                    }
                    if (now - lastVoiceMs > 700) {
                        break;
                    }
                }
            }

            if (cancelled.get() || !speaking || pos < SAMPLE_RATE / 3) {
                return new Result(null, 0, false);
            }
            return new Result(out, pos, true);
        } finally {
            if (ns != null) { try { ns.release(); } catch (Throwable ignored) {} }
            if (aec != null) { try { aec.release(); } catch (Throwable ignored) {} }
            if (agc != null) { try { agc.release(); } catch (Throwable ignored) {} }
            if (rec != null) {
                try {
                    if (rec.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) rec.stop();
                } catch (Exception ignored) {}
                try { rec.release(); } catch (Exception ignored) {}
            }
        }
    }
}
