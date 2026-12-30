package com.jarvis.voice;

import android.app.*;
import android.content.*;
import android.content.pm.*;
import android.graphics.*;
import android.graphics.drawable.*;
import android.media.*;
import android.os.*;
import android.provider.Settings;
import android.speech.*;
import android.speech.tts.*;
import android.view.*;
import android.widget.*;
import org.json.JSONArray;
import org.json.JSONObject;
import org.vosk.Model;
import org.vosk.Recognizer;
import org.vosk.SpeakerModel;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Background wake & voice bridge service for AsterDroid (127.0.0.1:8766).
 * Runs offline Vosk wake word detection (with optional SpeakerAuth voice lock)
 * and forwards voice commands directly to AsterDroid without legacy AI fallbacks.
 */
public class WakeService extends Service {
    public static final String ACTION_START = "com.jarvis.voice.WAKE_START";
    public static final String ACTION_STOP = "com.jarvis.voice.WAKE_STOP";
    public static final String EXTRA_WAKE = "aster_wake_trigger";
    public static final String ACTION_STATUS = "com.jarvis.voice.WAKE_STATUS";
    public static final String ACTION_WAKE_UI = "com.jarvis.voice.WAKE_UI";
    public static final String ACTION_CHAT_UPDATED = "com.jarvis.voice.CHAT_UPDATED";

    private static final String CHANNEL_ID = "aster_wake_channel";
    private static final String ALERT_CHANNEL_ID = "aster_wake_alert";
    private static final int NOTIF_ID = 4201, ALERT_NOTIF_ID = 4202, SAMPLE_RATE = 16000;
    private static final String MODEL_ASSET = "model-ru", MODEL_MARKER = ".ready_022";
    private static final String SPK_ASSET = "model-spk", SPK_MARKER = ".ready_spk04";

    // Verified in vosk-model-small-ru-0.22 graph/Gr.fst; zero -стер/-астр/-остр rhymes that steal "Астер/Астр/Астор"
    private static final String WAKE_GRAMMAR =
        "[\"астер\",\"астр\",\"астор\",\"астра\",\"джарвис\"," +
        "\"быстро\",\"просто\",\"после\",\"сейчас\",\"история\",\"система\",\"если\",\"только\",\"это\",\"здесь\",\"что\",\"как\"," +
        "\"старт\",\"стать\",\"стоп\",\"стол\",\"антон\",\"артур\",\"[unk]\"]";

    public static volatile boolean running = false;
    public static volatile String statusText = "Фон выключен";
    public static volatile String lastSpkInfo = "ещё не проверялся";
    public static volatile String lastWakeDbg = "";
    private static volatile boolean micPaused = false, micActiveNow = false;
    private static volatile WakeService instance;

    private final Locale ru = CommandRouter.RU;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final AtomicBoolean stopping = new AtomicBoolean(false);
    private final Object micLock = new Object();
    private final ExecutorService pool = Executors.newCachedThreadPool();

    private Thread worker;
    private Model model;
    private SpeakerModel spkModel;
    private volatile double[] ownerVec;
    private Recognizer vosk;
    private AudioRecord audioRecord;
    private long lastPartialWakeCheckMs = 0L;
    private String lastPartialCandidate = "";
    private WindowManager wm;
    private TextView orb, panelTitle, panelBody;
    private LinearLayout panel;
    private WindowManager.LayoutParams orbParams, panelParams;
    private SharedPreferences prefs;
    private Vault vault;
    private TextToSpeech tts;
    private SpeechRecognizer sr;
    private PowerManager.WakeLock dialogWakeLock;

    private volatile boolean ttsReady, dialogMode, srListening, srPending, aiBusy;
    private volatile boolean awaitingCmd, lastReplyWasQuestion, srReadyReceived, forceCloseAfterSpeak;
    private volatile int speechId, srSession, srRetries, silentRetries, aiGen;
    private volatile int nextMicDelay = 300;
    private volatile long dialogStartedMs = 0L, dialogActivityMs = 0L, micPausedSinceMs = 0L;
    private volatile Runnable ttsTimeoutTask;
    private volatile AtomicBoolean bgWhisperCancel = new AtomicBoolean(false);
    private volatile long lastWakeMs = 0;

    public static void pauseMic() {
        micPaused = true;
        WakeService s = instance;
        if (s == null) return;
        s.micPausedSinceMs = SystemClock.uptimeMillis();
        s.endOverlayDialogInternal(false);
        s.forceStopAudio();
        long end = SystemClock.uptimeMillis() + 300;
        while (micActiveNow && SystemClock.uptimeMillis() < end) {
            try { Thread.sleep(15); } catch (InterruptedException ignored) { break; }
        }
        s.updateOrb(false, false);
    }

    public static void resumeMic() {
        micPaused = false;
        WakeService s = instance;
        if (s == null) return;
        s.micPausedSinceMs = 0L;
        if (s.dialogMode) return;
        synchronized (s.micLock) { s.micLock.notifyAll(); }
        s.updateOrb(true, false);
    }

    public static void syncOrb() {
        WakeService s = instance;
        if (s == null) return;
        if (s.prefs.getBoolean("show_orb", false)) s.showOrbIfAllowed();
        else s.mainHandler.post(() -> {
            if (s.orb != null && s.wm != null) {
                try { s.wm.removeView(s.orb); } catch (Exception ignored) {}
                s.orb = null;
            }
        });
    }

    public static void reloadSpeaker() {
        WakeService s = instance;
        if (s != null) s.ownerVec = SpeakerAuth.load(s);
    }

    public static void stopOverlayDialog() {
        WakeService s = instance;
        if (s != null) s.endOverlayDialogInternal(false);
    }

    private void forceStopAudio() {
        synchronized (micLock) {
            closeAudioLocked();
            micLock.notifyAll();
        }
    }

    private boolean isDeviceLocked() {
        KeyguardManager km = (KeyguardManager) getSystemService(KEYGUARD_SERVICE);
        return km != null && km.isDeviceLocked();
    }

    private boolean isKeyguardUp() {
        KeyguardManager km = (KeyguardManager) getSystemService(KEYGUARD_SERVICE);
        return km != null && (km.isDeviceLocked() || km.isKeyguardLocked());
    }

    private void acquireDialogLock(long ms) {
        try {
            if (dialogWakeLock == null) {
                PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
                if (pm != null) {
                    dialogWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "aster:dialog");
                    dialogWakeLock.setReferenceCounted(false);
                }
            }
            if (dialogWakeLock != null) {
                dialogWakeLock.acquire(ms);
            }
        } catch (Exception ignored) {}
    }

    private void releaseDialogLock() {
        try {
            if (dialogWakeLock != null && dialogWakeLock.isHeld()) dialogWakeLock.release();
        } catch (Exception ignored) {}
    }

    @Override
    public void onCreate() {
        super.onCreate();
        prefs = getSharedPreferences("settings", MODE_PRIVATE);
        vault = new Vault(this);
        wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        createChannels();
        initTts();
        instance = this;
    }

    private void initTts() {
        tts = new TextToSpeech(this, res -> {
            if (res == TextToSpeech.SUCCESS && tts != null) {
                ttsReady = tts.setLanguage(ru) >= 0;
                tts.setSpeechRate(prefs.getFloat("rate", 1.0f));
                tts.setPitch(prefs.getFloat("pitch", 0.85f));
                tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                    @Override public void onStart(String id) {}
                    @Override public void onDone(String id) { onTtsDone(id); }
                    @Override public void onError(String id) { onTtsDone(id); }
                });
            }
        });
    }

    private void cancelTtsTimeout() {
        Runnable t = ttsTimeoutTask;
        if (t != null) {
            mainHandler.removeCallbacks(t);
            ttsTimeoutTask = null;
        }
    }

    private void onTtsDone(String id) {
        mainHandler.post(() -> {
            if (!id.equals("bg" + speechId) || stopping.get() || aiBusy) return;
            cancelTtsTimeout();
            dialogActivityMs = SystemClock.uptimeMillis();
            boolean forceClose = forceCloseAfterSpeak;
            forceCloseAfterSpeak = false;
            boolean keepOpen = !forceClose && (awaitingCmd
                || lastReplyWasQuestion
                || prefs.getBoolean("continuous_dialog", false));
            awaitingCmd = false;
            lastReplyWasQuestion = false;
            if (dialogMode && keepOpen && !MainActivity.inForeground) {
                int d = nextMicDelay;
                nextMicDelay = 300;
                scheduleBgMic(d);
            } else {
                endOverlayDialogInternal(true);
            }
        });
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : ACTION_START;
        if (ACTION_STOP.equals(action)) {
            shutdownService();
            return START_NOT_STICKY;
        }
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            setStatus("Нет разрешения на микрофон");
            stopSelf();
            return START_NOT_STICKY;
        }
        try {
            Notification n = buildNotification("Загружаю офлайн-модель…");
            if (Build.VERSION.SDK_INT >= 30) {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
            } else {
                startForeground(NOTIF_ID, n);
            }
        } catch (Exception e) {
            setStatus("Не удалось запустить фоновый микрофон");
            stopSelf();
            return START_NOT_STICKY;
        }
        if (!running) {
            running = true;
            stopping.set(false);
            micPaused = false;
            micPausedSinceMs = 0L;
            showOrbIfAllowed();
            setStatus("Загружаю модель «Астер»…");
            startWorker();
        } else {
            showOrbIfAllowed();
            if (!dialogMode) resumeMic();
        }
        return START_STICKY;
    }

    private void startWorker() {
        worker = new Thread(() -> {
            try {
                File modelDir = ensureModelDir(this);
                if (stopping.get()) return;
                model = new Model(modelDir.getAbsolutePath());
                ownerVec = SpeakerAuth.load(this);
                try {
                    File spkDir = ensureSpkDir(this);
                    if (spkDir != null) spkModel = new SpeakerModel(spkDir.getAbsolutePath());
                } catch (Throwable ignored) {
                    spkModel = null;
                }
                try { vosk = new Recognizer(model, (float) SAMPLE_RATE, WAKE_GRAMMAR); }
                catch (Exception e) { vosk = new Recognizer(model, (float) SAMPLE_RATE); }
                try { if (spkModel != null) vosk.setSpeakerModel(spkModel); } catch (Exception ignored) {}
                try { vosk.setWords(true); } catch (Exception ignored) {}
                try { vosk.setPartialWords(true); } catch (Exception ignored) {}

                setStatus(Settings.canDrawOverlays(this)
                    ? "Фон активен: жду «Астер»"
                    : "Фон активен (дайте доступ поверх окон)");
                updateNotification("Слушаю «Астер» для AsterDroid");
                updateOrb(true, false);

                short[] buf = new short[2048];
                while (!stopping.get() && running) {
                    if (micPaused || dialogMode) {
                        closeAudio();
                        micActiveNow = false;
                        lastPartialCandidate = "";
                        long now = SystemClock.uptimeMillis();
                        if (!dialogMode && micPaused && !MainActivity.inForeground
                            && micPausedSinceMs > 0 && now - micPausedSinceMs > 4000L) {
                            micPaused = false;
                            micPausedSinceMs = 0L;
                            continue;
                        }
                        if (dialogMode && dialogStartedMs > 0) {
                            if (now - dialogStartedMs > 200000L) {
                                dialogActivityMs = now;
                                mainHandler.post(() -> endOverlayDialogInternal(true));
                            } else if (!aiBusy && !srListening && !srPending && ttsTimeoutTask == null
                                && dialogActivityMs > 0 && now - dialogActivityMs > 9000L) {
                                dialogActivityMs = now;
                                mainHandler.post(() -> endOverlayDialogInternal(true));
                            }
                        }
                        synchronized (micLock) {
                            if (!stopping.get() && (micPaused || dialogMode)) {
                                try { micLock.wait(500); } catch (InterruptedException ignored) {}
                            }
                        }
                        continue;
                    }
                    AudioRecord rec = ensureAudio();
                    if (rec == null) {
                        micActiveNow = false;
                        sleepQuiet(400);
                        continue;
                    }
                    micActiveNow = true;
                    int read;
                    try { read = rec.read(buf, 0, buf.length); }
                    catch (Exception e) {
                        closeAudio();
                        micActiveNow = false;
                        sleepQuiet(250);
                        continue;
                    }
                    if (read <= 0) {
                        if (read < 0) { closeAudio(); micActiveNow = false; sleepQuiet(250); }
                        continue;
                    }
                    if (micPaused || dialogMode || stopping.get()) continue;
                    try {
                        if (vosk.acceptWaveForm(buf, read)) {
                            String json = vosk.getResult();
                            lastPartialCandidate = "";
                            if (matchesStrictWake(json)) {
                                vosk.reset();
                                onWakeDetected();
                            }
                        } else {
                            long nowMs = SystemClock.uptimeMillis();
                            if (nowMs - lastPartialWakeCheckMs >= 180L) {
                                lastPartialWakeCheckMs = nowMs;
                                String partial = vosk.getPartialResult();
                                if (matchesPartialWake(partial)) {
                                    lastPartialCandidate = "";
                                    vosk.reset();
                                    onWakeDetected();
                                }
                            }
                        }
                    } catch (Exception e) {
                        lastPartialCandidate = "";
                        sleepQuiet(100);
                    }
                }
            } catch (Throwable t) {
                setStatus("Ошибка фонового движка: " + t.getMessage());
                updateNotification("Ошибка модели «Астер»");
                mainHandler.post(this::shutdownService);
            } finally {
                micActiveNow = false;
                closeAudio();
                releaseVosk();
            }
        }, "AsterWakeLoop");
        worker.start();
    }

    private void onWakeDetected() {
        long now = SystemClock.uptimeMillis();
        if (now - lastWakeMs < 2000) return;
        lastWakeMs = now;
        lastPartialCandidate = "";
        micPaused = true;
        micPausedSinceMs = now;
        closeAudio();
        micActiveNow = false;
        playFeedback();

        if (MainActivity.inForeground) {
            updateOrb(false, true);
            Intent i = new Intent(ACTION_WAKE_UI);
            i.setPackage(getPackageName());
            sendBroadcast(i);
            return;
        }
        mainHandler.post(this::startOverlayDialog);
    }

    private void startOverlayDialog() {
        if (stopping.get() || !running || MainActivity.inForeground) return;
        long now = SystemClock.uptimeMillis();
        dialogMode = true;
        dialogStartedMs = now;
        dialogActivityMs = now;
        micPausedSinceMs = 0L;
        lastPartialCandidate = "";
        srRetries = 0;
        silentRetries = 0;
        aiBusy = false;
        awaitingCmd = false;
        lastReplyWasQuestion = false;
        forceCloseAfterSpeak = false;
        cancelTtsTimeout();
        acquireDialogLock(180000L);
        if (tts != null) {
            tts.setSpeechRate(prefs.getFloat("rate", 1.0f));
            tts.setPitch(prefs.getFloat("pitch", 0.85f));
        }
        updateOrb(false, true);
        if (!isKeyguardUp()) {
            showPanel("AsterDroid", "Слушаю команду…");
        }
        updateNotification("AsterDroid слушает…");
        if (prefs.getBoolean("speak_wake_greeting", false)) {
            awaitingCmd = true;
            speakBg("Слушаю.");
        } else {
            scheduleBgMic(110);
        }
    }

    private void endOverlayDialogInternal(boolean resumeVosk) {
        dialogMode = false;
        dialogStartedMs = 0L;
        dialogActivityMs = 0L;
        lastPartialCandidate = "";
        aiBusy = false;
        awaitingCmd = false;
        lastReplyWasQuestion = false;
        forceCloseAfterSpeak = false;
        aiGen++;
        speechId++;
        srSession++;
        srPending = false;
        bgWhisperCancel.set(true);
        Bridge.abortActive();
        boolean was = srListening;
        srListening = false;
        cancelTtsTimeout();
        releaseDialogLock();
        mainHandler.post(() -> {
            cancelTtsTimeout();
            if (tts != null) { try { tts.stop(); } catch (Exception ignored) {} }
            if (was && sr != null) { try { sr.cancel(); } catch (Exception ignored) {} }
            releaseSr();
            hidePanel();
            if (resumeVosk && running && !stopping.get()) {
                updateNotification("Слушаю «Астер» для AsterDroid");
                mainHandler.postDelayed(() -> {
                    if (running && !stopping.get() && !dialogMode && !MainActivity.inForeground) {
                        micPaused = false;
                        micPausedSinceMs = 0L;
                        synchronized (micLock) { micLock.notifyAll(); }
                        updateOrb(true, false);
                    }
                }, 400);
            }
        });
    }

    private void speakBg(String text) {
        String clean = text == null ? "" : text;
        if (!isKeyguardUp()) setPanel("AsterDroid", clean);
        dialogActivityMs = SystemClock.uptimeMillis();
        cancelTtsTimeout();
        final int curSpeech = ++speechId;
        if (!ttsReady || tts == null || !dialogMode || stopping.get()) {
            boolean forceClose = forceCloseAfterSpeak;
            forceCloseAfterSpeak = false;
            boolean keepOpen = !forceClose && (awaitingCmd || lastReplyWasQuestion || prefs.getBoolean("continuous_dialog", false));
            awaitingCmd = false;
            lastReplyWasQuestion = false;
            if (dialogMode && keepOpen && !MainActivity.inForeground && !aiBusy) scheduleBgMic(300);
            else endOverlayDialogInternal(true);
            return;
        }
        int limit = Math.min(3500, TextToSpeech.getMaxSpeechInputLength());
        String spoken = clean.length() > limit ? clean.substring(0, limit) : clean;
        long timeoutMs = Math.max(4000L, Math.min(25000L, spoken.length() * 95L + 2500L));
        Runnable task = () -> onTtsDone("bg" + curSpeech);
        ttsTimeoutTask = task;
        mainHandler.postDelayed(task, timeoutMs);
        if (tts.speak(spoken, TextToSpeech.QUEUE_FLUSH, null, "bg" + curSpeech) == TextToSpeech.ERROR) {
            cancelTtsTimeout();
            forceCloseAfterSpeak = false;
            awaitingCmd = false;
            lastReplyWasQuestion = false;
            endOverlayDialogInternal(true);
        }
    }

    private void scheduleBgMic(long delay) {
        final int session = ++srSession;
        srPending = true;
        boolean useW = WhisperEngine.useWhisper(this);
        if (!isKeyguardUp()) {
            setPanel(
                useW ? "Слушаю (Whisper)" : "AsterDroid • Слушаю",
                srRetries == 0 ? "Говорите команду…" : "Повторяю микрофон…"
            );
        }
        mainHandler.postDelayed(() -> {
            if (session != srSession || !dialogMode || stopping.get() || aiBusy || MainActivity.inForeground) {
                if (session == srSession) srPending = false;
                return;
            }
            srPending = false;
            startBgSr(session);
        }, delay);
    }

    private void releaseSr() {
        SpeechRecognizer old = sr;
        sr = null;
        if (old != null) {
            try { old.cancel(); } catch (Exception ignored) {}
            try { old.destroy(); } catch (Exception ignored) {}
        }
    }

    private void startBgSr(final int session) {
        if (session != srSession || srListening || !dialogMode || stopping.get()) return;
        dialogActivityMs = SystemClock.uptimeMillis();
        if (WhisperEngine.useWhisper(this)) {
            startBgWhisper(session);
            return;
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            showPanelError("Распознавание речи недоступно");
            return;
        }
        try {
            releaseSr();
            sr = SpeechRecognizer.createSpeechRecognizer(this);
            final SpeechRecognizer cur = sr;
            cur.setRecognitionListener(new RecognitionListener() {
                private boolean ok() { return session == srSession && cur == sr && srListening && dialogMode && !stopping.get(); }
                @Override public void onReadyForSpeech(Bundle b) {
                    if (!ok()) return;
                    srReadyReceived = true;
                    dialogActivityMs = SystemClock.uptimeMillis();
                    if (!isKeyguardUp()) setPanel("AsterDroid", "Говорите…");
                }
                @Override public void onBeginningOfSpeech() {
                    if (!ok()) return;
                    dialogActivityMs = SystemClock.uptimeMillis();
                    if (!isKeyguardUp()) setPanel("Слушаю…", "");
                }
                @Override public void onRmsChanged(float rms) {}
                @Override public void onBufferReceived(byte[] b) {}
                @Override public void onEndOfSpeech() {
                    if (!ok()) return;
                    dialogActivityMs = SystemClock.uptimeMillis();
                    if (!isKeyguardUp()) setPanel("Распознаю…", "");
                }
                @Override public void onError(int err) { if (ok()) onBgSrError(session, err); }
                @Override public void onPartialResults(Bundle b) {
                    if (!ok()) return;
                    dialogActivityMs = SystemClock.uptimeMillis();
                    ArrayList<String> l = b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                    if (l != null && !l.isEmpty() && !isKeyguardUp()) {
                        setPanel("Слушаю…", l.get(0));
                    }
                }
                @Override public void onResults(Bundle b) {
                    if (!ok()) return;
                    srListening = false; srPending = false; srSession++; srRetries = 0; silentRetries = 0;
                    dialogActivityMs = SystemClock.uptimeMillis();
                    ArrayList<String> l = b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                    releaseSr();
                    if (l == null || l.isEmpty()) { scheduleBgMic(500); return; }
                    handleBgCommand(l.get(0));
                }
                @Override public void onEvent(int e, Bundle b) {}
            });
            Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
            intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
            intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ru-RU");
            intent.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
            intent.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3);
            srReadyReceived = false;
            srListening = true;
            cur.startListening(intent);
            mainHandler.postDelayed(() -> {
                if (session == srSession && srListening && !srReadyReceived && cur == sr && !stopping.get()) {
                    onBgSrError(session, 5);
                }
            }, 7000);
            mainHandler.postDelayed(() -> {
                if (session == srSession && srListening && cur == sr && !stopping.get()) {
                    releaseSr(); srListening = false; srPending = false; endOverlayDialogInternal(true);
                }
            }, 14000);
        } catch (Exception e) {
            onBgSrError(session, 5);
        }
    }

    private void startBgWhisper(final int session) {
        final AtomicBoolean cancelFlag = new AtomicBoolean(false);
        bgWhisperCancel = cancelFlag;
        srListening = true;
        dialogActivityMs = SystemClock.uptimeMillis();
        if (!isKeyguardUp()) setPanel("Слушаю (Whisper)…", "Говорите команду…");
        pool.execute(() -> {
            try {
                WhisperRecorder.Result rec = WhisperRecorder.capture(cancelFlag, new WhisperRecorder.Callback() {
                    @Override public void onRms(float rms) {}
                    @Override public void onSpeechStart() {
                        dialogActivityMs = SystemClock.uptimeMillis();
                        if (!cancelFlag.get() && session == srSession && dialogMode && !isKeyguardUp()) {
                            setPanel("Слушаю речь (Whisper)…", "");
                        }
                    }
                });
                if (cancelFlag.get() || session != srSession || !dialogMode || stopping.get()) {
                    srListening = false;
                    return;
                }
                if (!rec.heardSpeech || rec.pcm == null) {
                    srListening = false;
                    dialogActivityMs = SystemClock.uptimeMillis();
                    mainHandler.post(() -> {
                        if (session != srSession || !dialogMode || stopping.get()) return;
                        if (silentRetries < 2) { silentRetries++; scheduleBgMic(500); }
                        else endOverlayDialogInternal(true);
                    });
                    return;
                }
                dialogActivityMs = SystemClock.uptimeMillis();
                if (!isKeyguardUp()) setPanel("Распознаю (Whisper)…", "Обработка на телефоне…");
                String text = WhisperEngine.transcribe(this, rec.pcm, rec.length);
                if (cancelFlag.get() || session != srSession || !dialogMode || stopping.get()) {
                    srListening = false;
                    return;
                }
                srListening = false; srPending = false; srSession++; srRetries = 0; silentRetries = 0;
                dialogActivityMs = SystemClock.uptimeMillis();
                final String finalText = text == null ? "" : text.trim();
                mainHandler.post(() -> {
                    if (finalText.isEmpty()) {
                        if (dialogMode && !stopping.get()) scheduleBgMic(450);
                    } else {
                        handleBgCommand(finalText);
                    }
                });
            } catch (Throwable t) {
                srListening = false;
                dialogActivityMs = SystemClock.uptimeMillis();
                mainHandler.post(() -> {
                    if (session == srSession && dialogMode && !stopping.get()) {
                        showPanelError("Whisper: " + (t.getMessage() == null ? "ошибка" : t.getMessage()));
                    }
                });
            }
        });
    }

    private void onBgSrError(int session, int err) {
        srListening = false; srPending = false; srSession++;
        dialogActivityMs = SystemClock.uptimeMillis();
        releaseSr();
        if ((err == 6 || err == 7) && dialogMode) {
            if (silentRetries < 1) { silentRetries++; scheduleBgMic(500); return; }
            endOverlayDialogInternal(true);
            return;
        }
        if ((err == 11 || err == 8 || err == 5 || err == 9 || err == 3) && dialogMode) {
            if (WhisperEngine.nativeLoaded && WhisperEngine.isModelReady(this)) {
                final int nextSess = ++srSession;
                startBgWhisper(nextSess);
                return;
            }
            if (srRetries < 1 && (err == 11 || err == 8 || err == 5)) {
                srRetries++;
                scheduleBgMic(900);
                return;
            }
        }
        if (isKeyguardUp()) {
            awaitingCmd = false;
            lastReplyWasQuestion = false;
            forceCloseAfterSpeak = true;
            speakBg("Не удалось распознать речь при выключенном экране.");
            return;
        }
        showPanelError("Фон микрофона Google отклонён (ошибка " + err + "). Скачайте Whisper в ⚙.");
    }

    private void showPanelError(String msg) {
        dialogActivityMs = SystemClock.uptimeMillis();
        setPanel("AsterDroid", msg);
        if (!Settings.canDrawOverlays(this)) {
            Intent open = new Intent(this, MainActivity.class);
            open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            open.putExtra(EXTRA_WAKE, true);
            postWakeAlert(open);
        }
        mainHandler.postDelayed(() -> {
            if (dialogMode && !aiBusy) endOverlayDialogInternal(true);
        }, 3500);
    }

    private void handleBgCommand(String raw) {
        dialogActivityMs = SystemClock.uptimeMillis();
        if (!isKeyguardUp()) setPanel("Вы сказали", raw);

        CommandRouter.Action act = CommandRouter.routeAsterDroid(this, raw);
        switch (act.type) {
            case END_DIALOG:
                endOverlayDialogInternal(true);
                break;
            case SPEAK:
                if (act.arg.isEmpty()) endOverlayDialogInternal(true);
                else speakBg(act.arg);
                break;
            case CHECK_LINK:
                speakBg("Откройте AsterDroid Voice для проверки связи.");
                break;
            case OPEN_FULL_APP:
                openFullApp();
                break;
            case MEDIA_NEXT:
                CommandRouter.dispatchMediaKey(this, KeyEvent.KEYCODE_MEDIA_NEXT);
                nextMicDelay = 600;
                speakBg("Следующий трек.");
                break;
            case MEDIA_PREV:
                CommandRouter.dispatchMediaKey(this, KeyEvent.KEYCODE_MEDIA_PREVIOUS);
                nextMicDelay = 600;
                speakBg("Предыдущий трек.");
                break;
            case MEDIA_PAUSE:
                CommandRouter.dispatchMediaKey(this, KeyEvent.KEYCODE_MEDIA_PAUSE);
                nextMicDelay = 600;
                speakBg("Пауза.");
                break;
            case MEDIA_PLAY:
                CommandRouter.dispatchMediaKey(this, KeyEvent.KEYCODE_MEDIA_PLAY);
                nextMicDelay = 600;
                speakBg("Включаю.");
                break;
            case VOLUME_UP:
                CommandRouter.adjustVolume(this, true);
                nextMicDelay = 550;
                speakBg("Громче.");
                break;
            case VOLUME_DOWN:
                CommandRouter.adjustVolume(this, false);
                nextMicDelay = 550;
                speakBg("Тише.");
                break;
            case LOCK_SCREEN:
                if (AsterAccessibilityService.isEnabled()) {
                    boolean okLock = AsterAccessibilityService.lockScreen();
                    awaitingCmd = false;
                    lastReplyWasQuestion = false;
                    forceCloseAfterSpeak = true;
                    speakBg(okLock ? "Выключаю экран." : "Не удалось выключить экран.");
                } else {
                    askAsterDroidBg(act.arg);
                }
                break;
            case UNLOCK_SCREEN:
                handleUnlockBg(act.arg);
                break;
            case ASK_ASTERDROID:
            default:
                askAsterDroidBg(raw);
                break;
        }
    }

    private void openFullApp() {
        endOverlayDialogInternal(false);
        Intent open = new Intent(this, MainActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        try { startActivity(open); } catch (Exception ignored) {}
    }

    private void notifyChatUpdated() {
        Intent i = new Intent(ACTION_CHAT_UPDATED);
        i.setPackage(getPackageName());
        sendBroadcast(i);
    }

    private void handleUnlockBg(String rawCmd) {
        if (!isKeyguardUp()) {
            speakBg("Экран уже разблокирован.");
            return;
        }
        if (!isDeviceLocked()) {
            if (!AsterAccessibilityService.isEnabled()) {
                speakBg("Включите спец. возможности для AsterDroid Voice, чтобы разблокировать свайпом.");
                return;
            }
            setPanel("Разблокирую…", "");
            pool.execute(() -> {
                String res = AsterAccessibilityService.trySwipeUnlock(this);
                mainHandler.post(() -> {
                    if ("unlocked".equals(res)) {
                        nextMicDelay = 700;
                        speakBg("Экран разблокирован.");
                    } else {
                        speakBg("Не удалось смахнуть экран блокировки.");
                    }
                });
            });
            return;
        }

        if (!AsterAccessibilityService.isEnabled()) {
            speakBg("Для разблокировки голосом включите спец. возможности в настройках AsterDroid Voice.");
            return;
        }
        if (!vault.hasSecret("unlock_pin")) {
            speakBg("Сначала сохраните PIN в настройках AsterDroid Voice.");
            return;
        }
        if (!prefs.getBoolean("pin_unlock_enabled", false)) {
            speakBg("Включите «Разблокировка голосом» в настройках AsterDroid Voice.");
            return;
        }

        setPanel("Разблокирую…", "");
        pool.execute(() -> {
            char[] pinChars = null;
            try {
                String saved = vault.readSecret("unlock_pin");
                if (saved == null || saved.isEmpty()) {
                    mainHandler.post(() -> speakBg("PIN не найден в хранилище."));
                    return;
                }
                pinChars = saved.toCharArray();
                String res = AsterAccessibilityService.tryUnlockWithPin(this, pinChars);
                mainHandler.post(() -> {
                    if ("unlocked".equals(res)) {
                        nextMicDelay = 700;
                        speakBg("Экран разблокирован.");
                    } else if (res != null && res.startsWith("pad_not_found")) {
                        String diag = res.contains("|") ? res.substring(res.indexOf('|') + 1) : "нет деталей";
                        ChatMemory.add(false, "Не удалось найти цифровую панель PIN (" + diag + ").");
                        notifyChatUpdated();
                        speakBg("Не нашёл кнопки PIN на экране блокировки. Подробности в чате.");
                    } else if (res != null && res.startsWith("still_locked")) {
                        String diag = res.contains("|") ? res.substring(res.indexOf('|') + 1) : "";
                        ChatMemory.add(false, "Цифры PIN вводились, но экран остался заблокирован (" + diag + ").");
                        notifyChatUpdated();
                        speakBg("Экран остался заблокирован. Проверьте PIN.");
                    } else {
                        speakBg("Не удалось разблокировать экран автоматически.");
                    }
                });
            } catch (Exception e) {
                mainHandler.post(() -> speakBg("Ошибка при чтении PIN из хранилища."));
            } finally {
                if (pinChars != null) java.util.Arrays.fill(pinChars, '\0');
            }
        });
    }

    private void askAsterDroidBg(String rawPrompt) {
        final String prompt = CommandRouter.stripWakePreserveCase(rawPrompt);
        if (prompt.getBytes(StandardCharsets.UTF_8).length > 16384) {
            speakBg("Слишком длинный запрос.");
            return;
        }
        ChatMemory.add(true, prompt);
        notifyChatUpdated();
        String payload = ChatMemory.buildVoicePrompt(prompt);
        if (payload.getBytes(StandardCharsets.UTF_8).length > 15500) {
            payload = prompt;
        }
        final String toSend = payload;

        acquireDialogLock(180000L);
        aiBusy = true;
        dialogActivityMs = SystemClock.uptimeMillis();
        final int cur = ++aiGen;
        if (!isKeyguardUp()) setPanel("AsterDroid выполняет…", prompt);
        pool.execute(() -> {
            try {
                String token = vault.read();
                if (token.isEmpty()) {
                    finishAiBg(cur, "Сначала выполните сопряжение с AsterDroid в настройках.", false);
                    return;
                }
                JSONObject h = Bridge.health();
                if (!Bridge.compatibleMode(h) || !Bridge.auth(token)) {
                    finishAiBg(cur, "Проверьте сервер AsterDroid и сопряжение.", false);
                    return;
                }
                if (h.optBoolean("busy", false)) {
                    finishAiBg(cur, "AsterDroid сейчас занят прошлой задачей.", false);
                    return;
                }
                if (cur != aiGen || !dialogMode) return;

                Bridge.Reply vr = Bridge.voice(token, toSend);
                if (cur != aiGen || !dialogMode) return;
                if (vr.code == 401) {
                    finishAiBg(cur, "Авторизация отклонена. Проверьте сопряжение.", false);
                    return;
                }
                if (vr.code == 200 && !vr.body.trim().isEmpty()) {
                    if ("cancelled".equals(vr.status)) {
                        finishAiBg(cur, "Отменено.", false);
                    } else if ("error".equals(vr.status)) {
                        finishAiBg(cur, "Ошибка AsterDroid.", false);
                    } else {
                        finishAiBg(cur, ChatMemory.cleanAiReply(vr.body), true);
                    }
                    return;
                }

                String jobId = "";
                if (vr.code == 202 && vr.job.matches("[A-Za-z0-9_-]{1,128}")) {
                    jobId = vr.job;
                } else if (vr.code == 404 || vr.code == 405) {
                    Bridge.Reply acc = Bridge.request("POST", "/cmd", token, toSend, false);
                    if (acc.code != 200 || !acc.job.matches("[A-Za-z0-9_-]{1,128}")) {
                        finishAiBg(cur, "Сервер занят или отклонил запрос.", false);
                        return;
                    }
                    jobId = acc.job;
                } else {
                    finishAiBg(cur, "Сервер занят или вернул HTTP " + vr.code, false);
                    return;
                }

                long deadline = SystemClock.elapsedRealtime() + 180000L;
                while (cur == aiGen && dialogMode && SystemClock.elapsedRealtime() < deadline) {
                    dialogActivityMs = SystemClock.uptimeMillis();
                    Bridge.Reply r = Bridge.request("GET", "/result?id=" + jobId + "&wait=8", token, null, false);
                    if (r.code == 202 || r.code == 204) { sleepQuiet(250); continue; }
                    if (r.code == 200 && "done".equals(r.status) && !r.body.trim().isEmpty()) {
                        finishAiBg(cur, ChatMemory.cleanAiReply(r.body), true);
                        return;
                    }
                    if ("cancelled".equals(r.status)) {
                        finishAiBg(cur, "Отменено.", false);
                        return;
                    }
                    finishAiBg(cur, "Ошибка AsterDroid.", false);
                    return;
                }
                if (cur == aiGen) finishAiBg(cur, "Истекло время ожидания.", false);
            } catch (Throwable e) {
                if (cur == aiGen && dialogMode) finishAiBg(cur, "Нет связи с AsterDroid.", false);
            }
        });
    }

    private void finishAiBg(int cur, String text, boolean saveToMemory) {
        final String msg = text == null ? "" : text;
        if (saveToMemory && !msg.isEmpty()) {
            ChatMemory.add(false, msg);
            notifyChatUpdated();
        }
        mainHandler.post(() -> {
            if (cur != aiGen) return;
            aiBusy = false;
            dialogActivityMs = SystemClock.uptimeMillis();
            lastReplyWasQuestion = saveToMemory && !msg.isEmpty() && msg.trim().endsWith("?");
            nextMicDelay = 300;
            if (dialogMode && !MainActivity.inForeground && !stopping.get()) speakBg(msg);
            else if (dialogMode) endOverlayDialogInternal(!MainActivity.inForeground);
        });
    }

    private AudioRecord ensureAudio() {
        synchronized (micLock) {
            if (audioRecord != null) {
                if (audioRecord.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) return audioRecord;
                closeAudioLocked();
            }
            int minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            int bufSize = Math.max(8192, minBuf * 2);
            for (int src : new int[]{MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.MIC}) {
                try {
                    AudioRecord rec = new AudioRecord(src, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufSize);
                    if (rec.getState() == AudioRecord.STATE_INITIALIZED) {
                        rec.startRecording();
                        if (rec.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) {
                            audioRecord = rec;
                            return rec;
                        }
                    }
                    rec.release();
                } catch (Exception ignored) {}
            }
            return null;
        }
    }

    private void closeAudio() {
        synchronized (micLock) { closeAudioLocked(); }
    }

    private void closeAudioLocked() {
        if (audioRecord != null) {
            try { if (audioRecord.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) audioRecord.stop(); } catch (Exception ignored) {}
            try { audioRecord.release(); } catch (Exception ignored) {}
            audioRecord = null;
        }
    }

    private void releaseVosk() {
        if (vosk != null) { try { vosk.close(); } catch (Exception ignored) {} vosk = null; }
        if (spkModel != null) { try { spkModel.close(); } catch (Exception ignored) {} spkModel = null; }
        if (model != null) { try { model.close(); } catch (Exception ignored) {} model = null; }
    }

    private boolean matchesPartialWake(String partialJson) {
        if (partialJson == null || partialJson.isEmpty()) {
            lastPartialCandidate = "";
            return false;
        }
        AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
        if (am != null && am.isMusicActive()) {
            lastPartialCandidate = "";
            return false;
        }
        boolean speakerLockOn = prefs.getBoolean("speaker_lock", false)
            && (ownerVec != null || SpeakerAuth.load(this) != null);
        if (speakerLockOn) {
            lastPartialCandidate = "";
            return false;
        }
        try {
            JSONObject obj = new JSONObject(partialJson);
            JSONArray pr = obj.optJSONArray("partial_result");
            if (pr == null || pr.length() == 0 || pr.length() > 4) {
                lastPartialCandidate = "";
                return false;
            }
            int realWords = 0;
            String candidate = "";
            double candidateDur = 0.0;
            for (int i = 0; i < pr.length(); i++) {
                JSONObject w = pr.getJSONObject(i);
                String word = CommandRouter.norm(w.optString("word", ""));
                if (word.isEmpty() || "[unk]".equals(word)) continue;
                realWords++;
                double dur = w.optDouble("end", 0.0) - w.optDouble("start", 0.0);
                if (("астер".equals(word) || "астор".equals(word) || "астра".equals(word) || "джарвис".equals(word))
                    && dur >= 0.18 && dur <= 1.30) {
                    candidate = word;
                    candidateDur = dur;
                }
            }
            if (realWords >= 1 && realWords <= 2 && !candidate.isEmpty()) {
                if (candidate.equals(lastPartialCandidate)) {
                    lastPartialCandidate = "";
                    lastWakeDbg = String.format(Locale.US, "%s (partial, %.2fs)", candidate, candidateDur);
                    setStatus("Слышал: " + lastWakeDbg + " ✓");
                    return true;
                }
                lastPartialCandidate = candidate;
                return false;
            }
        } catch (Exception ignored) {}
        lastPartialCandidate = "";
        return false;
    }

    private boolean matchesStrictWake(String json) {
        if (json == null || json.isEmpty()) return false;
        try {
            JSONObject obj = new JSONObject(json);
            JSONArray arr = obj.optJSONArray("result");
            if (arr == null || arr.length() == 0 || arr.length() > 8) return false;
            AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
            boolean media = am != null && am.isMusicActive();
            if (media && prefs.getBoolean("mute_on_media", false)) return false;

            double[] owner = prefs.getBoolean("speaker_lock", false)
                ? (ownerVec != null ? ownerVec : SpeakerAuth.load(this))
                : null;
            if (owner != null) ownerVec = owner;
            boolean speakerLockOn = owner != null;

            int realWords = 0;
            boolean hit = false;
            String bestDbg = "";
            String wakeDbg = "";
            double wakeDur = 0.0;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject w = arr.getJSONObject(i);
                String word = CommandRouter.norm(w.optString("word", ""));
                double conf = w.optDouble("conf", 0.0);
                double dur = w.optDouble("end", 0.0) - w.optDouble("start", 0.0);
                if (!word.isEmpty() && !"[unk]".equals(word)) {
                    realWords++;
                    bestDbg = String.format(Locale.US, "%s (%.2f, %.2fs)", word, conf, dur);
                }
                double minConf;
                if ("астер".equals(word)) minConf = media ? (speakerLockOn ? 0.56 : 0.64) : 0.45;
                else if ("астра".equals(word)) minConf = media ? (speakerLockOn ? 0.58 : 0.68) : 0.48;
                else if ("астор".equals(word)) minConf = media ? (speakerLockOn ? 0.60 : 0.70) : 0.50;
                else if ("астр".equals(word)) minConf = media ? (speakerLockOn ? 0.64 : 0.72) : 0.52;
                else if ("джарвис".equals(word)) minConf = media ? (speakerLockOn ? 0.58 : 0.62) : 0.48;
                else continue;

                wakeDbg = String.format(Locale.US, "%s (%.2f, %.2fs)", word, conf, dur);
                double minDur = media ? 0.20 : 0.14;
                double maxDur = "астр".equals(word) ? 1.20 : 1.35;
                if (conf >= minConf && dur >= minDur && dur <= maxDur) {
                    hit = true;
                    wakeDur = dur;
                }
            }
            if (!wakeDbg.isEmpty()) bestDbg = wakeDbg;
            int maxWords = media ? (speakerLockOn ? 3 : 2) : 6;
            if (realWords == 0 || realWords > maxWords) hit = false;
            if (!bestDbg.isEmpty()) lastWakeDbg = bestDbg;
            if (!hit) {
                if (!bestDbg.isEmpty()) setStatus("Слышал: " + bestDbg);
                return false;
            }
            if (speakerLockOn) {
                double[] cur = SpeakerAuth.extract(json);
                if (cur == null) {
                    lastSpkInfo = "мало звука (кадров: " + SpeakerAuth.frames(json) + ")";
                    if (!bestDbg.isEmpty()) setStatus("Слышал: " + bestDbg + " (мало звука)");
                    return false;
                }
                double sim = SpeakerAuth.cosine(owner, cur);
                double minSim = prefs.getFloat("speaker_min_sim", 0.50f);
                if (media) minSim = Math.max(minSim, 0.55);
                else if (wakeDur > 0 && wakeDur < 0.70) minSim = Math.max(0.40, minSim - 0.10);
                boolean pass = sim >= minSim;
                lastSpkInfo = String.format(Locale.US, "%.2f (%s)", sim, pass ? "принят" : "чужой");
                if (!bestDbg.isEmpty()) {
                    setStatus("Слышал: " + bestDbg + (pass ? " ✓" : String.format(Locale.US, " (чужой %.2f)", sim)));
                }
                return pass;
            }
            if (!bestDbg.isEmpty()) setStatus("Слышал: " + bestDbg + " ✓");
            return true;
        } catch (Exception ignored) {}
        return false;
    }

    private void playFeedback() {
        try {
            Vibrator v = (Vibrator) getSystemService(VIBRATOR_SERVICE);
            if (v != null && v.hasVibrator()) {
                v.vibrate(VibrationEffect.createOneShot(70, VibrationEffect.DEFAULT_AMPLITUDE));
            }
        } catch (Exception ignored) {}
        try {
            ToneGenerator tg = new ToneGenerator(AudioManager.STREAM_NOTIFICATION, 55);
            tg.startTone(ToneGenerator.TONE_PROP_BEEP, 120);
            mainHandler.postDelayed(tg::release, 260);
        } catch (Exception ignored) {}
    }

    private void postWakeAlert(Intent open) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) return;
        PendingIntent pi = PendingIntent.getActivity(this, 10, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification n = new Notification.Builder(this, ALERT_CHANNEL_ID)
            .setSmallIcon(R.drawable.jarvis_icon).setContentTitle("AsterDroid")
            .setContentText("Нажмите, чтобы открыть голосовой ввод")
            .setContentIntent(pi).setAutoCancel(true).setTimeoutAfter(8000).build();
        try { nm.notify(ALERT_NOTIF_ID, n); } catch (Exception ignored) {}
    }

    public static File ensureModelDir(Context c) throws IOException {
        return ensureAssetDir(c, MODEL_ASSET, "vosk-model-ru", MODEL_MARKER, "am/final.mdl");
    }

    public static File ensureSpkDir(Context c) throws IOException {
        return ensureAssetDir(c, SPK_ASSET, "vosk-model-spk", SPK_MARKER, "final.ext.raw");
    }

    private static File ensureAssetDir(Context c, String asset, String folder, String markerName, String checkFile) throws IOException {
        File target = new File(c.getFilesDir(), folder);
        File marker = new File(target, markerName), check = new File(target, checkFile);
        if (marker.exists() && check.exists()) return target;
        deleteRecursiveStatic(target);
        if (!target.mkdirs()) throw new IOException("Cannot create dir: " + folder);
        copyAssetFolderStatic(c, asset, target);
        if (!check.exists()) throw new IOException("Files missing in assets/" + asset);
        try (FileOutputStream out = new FileOutputStream(marker)) { out.write('1'); }
        return target;
    }

    private static void copyAssetFolderStatic(Context c, String assetPath, File dst) throws IOException {
        String[] list = c.getAssets().list(assetPath);
        if (list != null && list.length > 0) {
            if (!dst.exists() && !dst.mkdirs()) throw new IOException("mkdir failed: " + dst);
            for (String e : list) copyAssetFolderStatic(c, assetPath + "/" + e, new File(dst, e));
        } else {
            File p = dst.getParentFile();
            if (p != null && !p.exists()) p.mkdirs();
            try (InputStream in = c.getAssets().open(assetPath); OutputStream out = new FileOutputStream(dst)) {
                byte[] b = new byte[16384];
                int n;
                while ((n = in.read(b)) != -1) out.write(b, 0, n);
            }
        }
    }

    private static void deleteRecursiveStatic(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] k = f.listFiles();
            if (k != null) for (File c : k) deleteRecursiveStatic(c);
        }
        f.delete();
    }

    private void showPanel(String title, String body) {
        if (!Settings.canDrawOverlays(this)) return;
        if (panel == null) {
            panel = new LinearLayout(this);
            panel.setOrientation(LinearLayout.VERTICAL);
            panel.setPadding(dp(14), dp(10), dp(14), dp(10));
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(Color.argb(242, 8, 20, 32));
            bg.setCornerRadius(dp(18));
            bg.setStroke(dp(1), Color.rgb(73, 222, 255));
            panel.setBackground(bg);

            LinearLayout top = new LinearLayout(this);
            top.setOrientation(LinearLayout.HORIZONTAL);
            top.setGravity(Gravity.CENTER_VERTICAL);
            panelTitle = new TextView(this);
            panelTitle.setTextColor(Color.rgb(73, 222, 255));
            panelTitle.setTextSize(14);
            panelTitle.setTypeface(Typeface.DEFAULT_BOLD);
            top.addView(panelTitle, new LinearLayout.LayoutParams(0, -2, 1));

            TextView openBtn = new TextView(this);
            openBtn.setText(" ↗ ");
            openBtn.setTextSize(16);
            openBtn.setTextColor(Color.rgb(200, 240, 255));
            openBtn.setOnClickListener(v -> openFullApp());
            top.addView(openBtn);

            TextView stopBtn = new TextView(this);
            stopBtn.setText("  ■ ");
            stopBtn.setTextSize(15);
            stopBtn.setTextColor(Color.rgb(255, 110, 120));
            stopBtn.setOnClickListener(v -> endOverlayDialogInternal(true));
            top.addView(stopBtn);

            panel.addView(top);
            panelBody = new TextView(this);
            panelBody.setTextColor(Color.rgb(230, 245, 252));
            panelBody.setTextSize(14);
            panelBody.setMaxLines(4);
            panelBody.setPadding(0, dp(4), 0, 0);
            panel.addView(panelBody);

            panelParams = new WindowManager.LayoutParams(
                getResources().getDisplayMetrics().widthPixels - dp(28),
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            );
            panelParams.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
            panelParams.y = dp(48);
            try { wm.addView(panel, panelParams); } catch (Exception e) { panel = null; return; }
        }
        setPanel(title, body);
    }

    private void setPanel(String title, String body) {
        mainHandler.post(() -> {
            if (panelTitle != null) panelTitle.setText(title);
            if (panelBody != null) panelBody.setText(body == null ? "" : body);
        });
    }

    private void hidePanel() {
        if (panel != null && wm != null) {
            try { wm.removeView(panel); } catch (Exception ignored) {}
            panel = null; panelTitle = null; panelBody = null;
        }
    }

    private void showOrbIfAllowed() {
        mainHandler.post(() -> {
            if (!running || stopping.get() || orb != null || !prefs.getBoolean("show_orb", false) || !Settings.canDrawOverlays(this)) return;
            int size = dp(48);
            orb = new TextView(this);
            orb.setText("A"); orb.setTextSize(18);
            orb.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
            orb.setTextColor(Color.rgb(220, 250, 255));
            orb.setGravity(Gravity.CENTER);
            orb.setBackground(orbBg(Color.rgb(6, 40, 56), Color.rgb(73, 222, 255)));
            orb.setAlpha(0.88f);
            orbParams = new WindowManager.LayoutParams(size, size, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN, PixelFormat.TRANSLUCENT);
            orbParams.gravity = Gravity.TOP | Gravity.START;
            orbParams.x = prefs.getInt("orb_x", dp(12));
            orbParams.y = prefs.getInt("orb_y", dp(260));
            orb.setOnTouchListener(new View.OnTouchListener() {
                float sx, sy; int ox, oy; boolean drag;
                @Override public boolean onTouch(View v, MotionEvent e) {
                    if (orbParams == null || wm == null) return false;
                    if (e.getAction() == MotionEvent.ACTION_DOWN) {
                        sx = e.getRawX(); sy = e.getRawY(); ox = orbParams.x; oy = orbParams.y; drag = false; return true;
                    } else if (e.getAction() == MotionEvent.ACTION_MOVE) {
                        int dx = Math.round(e.getRawX() - sx), dy = Math.round(e.getRawY() - sy);
                        if (Math.abs(dx) > dp(6) || Math.abs(dy) > dp(6)) {
                            drag = true; orbParams.x = Math.max(0, ox + dx); orbParams.y = Math.max(dp(40), oy + dy);
                            try { wm.updateViewLayout(orb, orbParams); } catch (Exception ignored) {}
                        }
                        return true;
                    } else if (e.getAction() == MotionEvent.ACTION_UP) {
                        if (drag) prefs.edit().putInt("orb_x", orbParams.x).putInt("orb_y", orbParams.y).apply();
                        else if (dialogMode) endOverlayDialogInternal(true);
                        else { lastWakeMs = 0; onWakeDetected(); }
                        return true;
                    }
                    return false;
                }
            });
            try { wm.addView(orb, orbParams); } catch (Exception e) { orb = null; }
        });
    }

    private void updateOrb(boolean listeningBg, boolean woken) {
        mainHandler.post(() -> {
            if (orb == null) return;
            if (woken) { orb.setText("•"); orb.setAlpha(1f); orb.setBackground(orbBg(Color.rgb(46, 20, 74), Color.rgb(190, 120, 255))); }
            else if (listeningBg) { orb.setText("A"); orb.setAlpha(0.88f); orb.setBackground(orbBg(Color.rgb(6, 40, 56), Color.rgb(73, 222, 255))); }
            else { orb.setText("A"); orb.setAlpha(0.45f); orb.setBackground(orbBg(Color.rgb(14, 24, 34), Color.rgb(114, 148, 167))); }
        });
    }

    private GradientDrawable orbBg(int fill, int stroke) {
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.OVAL); g.setColor(fill); g.setStroke(dp(2), stroke); return g;
    }

    private void removeOverlays() {
        mainHandler.post(() -> {
            hidePanel();
            if (orb != null && wm != null) { try { wm.removeView(orb); } catch (Exception ignored) {} orb = null; }
        });
    }

    private int dp(int n) { return Math.round(n * getResources().getDisplayMetrics().density); }

    private void createChannels() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) return;
        NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "Фоновое ожидание «Астер»", NotificationManager.IMPORTANCE_LOW);
        ch.setShowBadge(false);
        nm.createNotificationChannel(ch);
        nm.createNotificationChannel(new NotificationChannel(ALERT_CHANNEL_ID, "Вызов «Астер»", NotificationManager.IMPORTANCE_HIGH));
    }

    private Notification buildNotification(String text) {
        int flags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        Intent open = new Intent(this, MainActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        Intent stop = new Intent(this, WakeService.class);
        stop.setAction(ACTION_STOP);
        return new Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.jarvis_icon).setContentTitle("AsterDroid Voice").setContentText(text)
            .setContentIntent(PendingIntent.getActivity(this, 1, open, flags)).setOngoing(true)
            .addAction(new Notification.Action.Builder(
                Icon.createWithResource(this, R.drawable.jarvis_icon), "Выключить",
                PendingIntent.getService(this, 2, stop, flags)).build()).build();
    }

    private void updateNotification(String text) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null && running) {
            try { nm.notify(NOTIF_ID, buildNotification(text)); } catch (Exception ignored) {}
        }
    }

    private void setStatus(String s) {
        statusText = s;
        Intent i = new Intent(ACTION_STATUS);
        i.setPackage(getPackageName());
        sendBroadcast(i);
    }

    private void sleepQuiet(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) {}
    }

    private void shutdownService() {
        if (stopping.getAndSet(true)) return;
        running = false; dialogMode = false; micPaused = true; aiGen++;
        bgWhisperCancel.set(true);
        cancelTtsTimeout();
        releaseDialogLock();
        mainHandler.post(this::releaseSr);
        if (tts != null) { try { tts.stop(); tts.shutdown(); } catch (Exception ignored) {} tts = null; }
        closeAudio(); removeOverlays(); pool.shutdownNow();
        setStatus("Фон выключен");
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    @Override
    public void onDestroy() {
        stopping.set(true); running = false; dialogMode = false; micPaused = true; aiGen++;
        bgWhisperCancel.set(true);
        cancelTtsTimeout();
        releaseDialogLock();
        releaseSr();
        if (tts != null) { try { tts.stop(); tts.shutdown(); } catch (Exception ignored) {} tts = null; }
        closeAudio(); removeOverlays(); pool.shutdownNow();
        if (instance == this) instance = null;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }
}
