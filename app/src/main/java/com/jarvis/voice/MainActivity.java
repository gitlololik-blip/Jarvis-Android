package com.jarvis.voice;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.KeyguardManager;
import android.content.*;
import android.content.pm.*;
import android.graphics.*;
import android.graphics.drawable.GradientDrawable;
import android.media.*;
import android.net.Uri;
import android.os.*;
import android.provider.Settings;
import android.speech.*;
import android.speech.tts.*;
import android.text.InputFilter;
import android.text.InputType;
import android.view.*;
import android.widget.*;
import org.json.JSONObject;
import org.vosk.Model;
import org.vosk.Recognizer;
import org.vosk.SpeakerModel;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

public class MainActivity extends Activity {
    public static volatile boolean inForeground = false;

    private static final int BG = Color.rgb(7, 11, 18);
    private static final int SURFACE = Color.rgb(14, 22, 34);
    private static final int USER_BUBBLE = Color.rgb(16, 56, 74);
    private static final int BORDER = Color.rgb(26, 62, 82);
    private static final int CYAN = Color.rgb(73, 222, 255);
    private static final int GREEN = Color.rgb(65, 235, 164);
    private static final int ORANGE = Color.rgb(255, 172, 62);
    private static final int RED = Color.rgb(255, 85, 110);
    private static final int PURPLE = Color.rgb(164, 100, 255);
    private static final int MUTED = Color.rgb(122, 148, 168);
    private static final int TEXT = Color.rgb(228, 244, 252);

    private TextView status, connection, bgStatus;
    private Button bgToggle, orbToggle, micBtn, stopBtn;
    private EditText input;
    private CoreView core;
    private ScrollView chatScroll;
    private LinearLayout chatContainer;

    private TextToSpeech tts;
    private SpeechRecognizer recognizer;
    private Vault vault;
    private SharedPreferences prefs;

    private boolean voiceReady;
    private boolean listening;
    private boolean micPending;
    private boolean micActive;
    private boolean dialogMode;
    private boolean wakePending;
    private int dialogSilentRetries;
    private int micSession;
    private int micRetries;
    private final Handler micHandler = new Handler(Looper.getMainLooper());
    private boolean busy;
    private boolean destroyed;

    private volatile String job = "";
    private volatile boolean stopRequested;
    private volatile boolean cancelSent;
    private volatile int generation;
    private volatile AtomicBoolean whisperCancel = new AtomicBoolean(false);
    private volatile AtomicBoolean agentCancel = new AtomicBoolean(false);
    private boolean lastFgReplyWasQuestion;
    private int speechId;

    private final ExecutorService pool = Executors.newFixedThreadPool(4);

    private final BroadcastReceiver wakeUiReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (inForeground) triggerWakeGreeting();
        }
    };
    private final BroadcastReceiver wakeStatusReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            refreshBgUi();
        }
    };
    private final BroadcastReceiver chatUpdatedReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            renderChat();
        }
    };

    private int dp(int n) {
        return Math.round(n * getResources().getDisplayMetrics().density);
    }

    private GradientDrawable shape(int color, int border, int radius) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(radius));
        g.setStroke(dp(1), border);
        return g;
    }

    private TextView label(String s, int size, int color) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(size);
        t.setTextColor(color);
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(4), dp(3), dp(4), dp(3));
        return t;
    }

    private Button button(String text, View.OnClickListener listener) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(13);
        b.setTextColor(CYAN);
        b.setBackground(shape(SURFACE, BORDER, 14));
        b.setOnClickListener(listener);
        b.setMinHeight(dp(42));
        b.setMinimumHeight(dp(42));
        b.setPadding(dp(10), dp(4), dp(10), dp(4));
        return b;
    }

    private void add(LinearLayout p, View v, int height, int margin) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, height < 0 ? -2 : dp(height));
        lp.setMargins(0, dp(margin), 0, 0);
        p.addView(v, lp);
    }

    private LinearLayout row() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.HORIZONTAL);
        l.setGravity(Gravity.CENTER_VERTICAL);
        return l;
    }

    private void cell(LinearLayout l, View v) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1);
        lp.setMargins(dp(3), 0, dp(3), 0);
        l.addView(v, lp);
    }

    private void ui(Runnable r) {
        runOnUiThread(() -> {
            if (!destroyed && !isFinishing()) r.run();
        });
    }

    private void state(String text, int c, float energy) {
        status.setText(text);
        status.setTextColor(c);
        core.state(c, energy);
    }

    private void link(String text, int c) {
        connection.setText("●  " + text);
        connection.setTextColor(c);
    }

    private void refreshBgUi() {
        if (bgToggle == null || bgStatus == null) return;
        boolean on = WakeService.running;
        bgToggle.setText(on ? "◎ Фон: ВКЛ" : "◎ Фон: выкл");
        bgToggle.setTextColor(on ? GREEN : CYAN);
        bgToggle.setBackground(shape(on ? Color.rgb(12, 38, 34) : SURFACE, on ? GREEN : BORDER, 14));
        if (on && !Settings.canDrawOverlays(this)) {
            bgStatus.setText("Фон слушает • Для окна вне приложений включите «Поверх окон» в ⚙");
            bgStatus.setTextColor(ORANGE);
        } else {
            bgStatus.setText(WakeService.statusText);
            bgStatus.setTextColor(on ? GREEN : MUTED);
        }
        if (orbToggle != null && prefs != null) {
            boolean showOrb = prefs.getBoolean("show_orb", false);
            orbToggle.setText(showOrb ? "Кружок: вкл" : "Кружок: выкл");
            orbToggle.setTextColor(showOrb ? GREEN : MUTED);
        }
    }

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        vault = new Vault(this);
        prefs = getSharedPreferences("settings", MODE_PRIVATE);

        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);
        root.setPadding(dp(12), dp(8), dp(12), dp(8));
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            v.setPadding(dp(12), insets.getSystemWindowInsetTop() + dp(6),
                dp(12), insets.getSystemWindowInsetBottom() + dp(6));
            return insets;
        });

        // Header bar (AsterDroid-style minimal)
        LinearLayout header = row();
        LinearLayout titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        TextView title = new TextView(this);
        title.setText("ASTERDROID VOICE  v0.12.1");
        title.setTextSize(17);
        title.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        title.setTextColor(CYAN);
        titleCol.addView(title);
        connection = new TextView(this);
        connection.setText("●  Проверяю сервер");
        connection.setTextSize(11);
        connection.setTextColor(ORANGE);
        titleCol.addView(connection);
        header.addView(titleCol, new LinearLayout.LayoutParams(0, -2, 1));

        Button clearBtn = button("Очистить", v -> {
            ChatMemory.clear();
            renderChat();
            toast("Чат очищен");
        });
        clearBtn.setTextSize(12);
        header.addView(clearBtn, new LinearLayout.LayoutParams(-2, dp(38)));

        View spacer = new View(this);
        header.addView(spacer, new LinearLayout.LayoutParams(dp(6), 1));

        Button cfgBtn = button("⚙", v -> settings());
        cfgBtn.setTextSize(17);
        header.addView(cfgBtn, new LinearLayout.LayoutParams(dp(44), dp(38)));
        root.addView(header, new LinearLayout.LayoutParams(-1, -2));

        // Compact Core orb + status row
        LinearLayout coreRow = row();
        coreRow.setPadding(0, dp(4), 0, dp(4));
        core = new CoreView(this);
        core.setOnClickListener(v -> listen());
        coreRow.addView(core, new LinearLayout.LayoutParams(dp(74), dp(74)));

        LinearLayout stCol = new LinearLayout(this);
        stCol.setOrientation(LinearLayout.VERTICAL);
        stCol.setPadding(dp(10), 0, 0, 0);
        status = new TextView(this);
        status.setText("Готов к работе");
        status.setTextSize(16);
        status.setTypeface(Typeface.DEFAULT_BOLD);
        status.setTextColor(CYAN);
        stCol.addView(status);
        bgStatus = new TextView(this);
        bgStatus.setText("Фон выключен");
        bgStatus.setTextSize(11);
        bgStatus.setTextColor(MUTED);
        stCol.addView(bgStatus);
        coreRow.addView(stCol, new LinearLayout.LayoutParams(0, -2, 1));
        root.addView(coreRow, new LinearLayout.LayoutParams(-1, -2));

        // Scrollable chat area
        chatScroll = new ScrollView(this);
        chatScroll.setFillViewport(true);
        chatScroll.setBackground(shape(Color.rgb(9, 14, 23), Color.rgb(18, 38, 52), 16));
        chatContainer = new LinearLayout(this);
        chatContainer.setOrientation(LinearLayout.VERTICAL);
        chatContainer.setPadding(dp(10), dp(10), dp(10), dp(10));
        chatScroll.addView(chatContainer, new ScrollView.LayoutParams(-1, -2));
        LinearLayout.LayoutParams chatLp = new LinearLayout.LayoutParams(-1, 0, 1);
        chatLp.setMargins(0, dp(6), 0, dp(8));
        root.addView(chatScroll, chatLp);

        // Quick toggle row
        LinearLayout toggles = row();
        bgToggle = button("◎ Фон: выкл", v -> toggleBackgroundWake());
        cell(toggles, bgToggle);
        orbToggle = button("Кружок: выкл", v -> {
            boolean next = !prefs.getBoolean("show_orb", false);
            prefs.edit().putBoolean("show_orb", next).apply();
            WakeService.syncOrb();
            refreshBgUi();
        });
        cell(toggles, orbToggle);
        stopBtn = button("■ Стоп", v -> onStopClicked());
        stopBtn.setTextColor(Color.rgb(255, 130, 145));
        cell(toggles, stopBtn);
        add(root, toggles, -1, 0);

        // Input bar
        LinearLayout dock = row();
        dock.setPadding(0, dp(8), 0, 0);
        input = new EditText(this);
        input.setTextColor(Color.WHITE);
        input.setHintTextColor(MUTED);
        input.setHint("Голосовая или текстовая задача для AsterDroid…");
        input.setTextSize(14);
        input.setMaxLines(4);
        input.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        input.setBackground(shape(SURFACE, BORDER, 16));
        input.setPadding(dp(12), dp(10), dp(12), dp(10));
        input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(8000)});
        LinearLayout.LayoutParams inLp = new LinearLayout.LayoutParams(0, -2, 1);
        inLp.setMargins(0, 0, dp(6), 0);
        dock.addView(input, inLp);

        micBtn = button("🎙", v -> listen());
        micBtn.setTextSize(18);
        dock.addView(micBtn, new LinearLayout.LayoutParams(dp(48), dp(46)));

        View sp2 = new View(this);
        dock.addView(sp2, new LinearLayout.LayoutParams(dp(5), 1));

        Button sendBtn = button("➤", v -> processInput(input.getText().toString().trim()));
        sendBtn.setTextSize(18);
        sendBtn.setTextColor(Color.rgb(220, 250, 255));
        sendBtn.setBackground(shape(Color.rgb(20, 74, 96), CYAN, 14));
        dock.addView(sendBtn, new LinearLayout.LayoutParams(dp(48), dp(46)));
        root.addView(dock, new LinearLayout.LayoutParams(-1, -2));

        setContentView(root);

        if (ChatMemory.snapshot().isEmpty()) {
            ChatMemory.add(false, "Голосовой пульт для AsterDroid (127.0.0.1:8766). Включите «◎ Фон», позовите «Астер», «Астра» или «Джарвис» даже вне любого приложения — и сразу говорите задачу, она пойдёт напрямую в AsterDroid.");
        }
        renderChat();

        registerInternalReceiver(wakeUiReceiver, WakeService.ACTION_WAKE_UI);
        registerInternalReceiver(wakeStatusReceiver, WakeService.ACTION_STATUS);
        registerInternalReceiver(chatUpdatedReceiver, WakeService.ACTION_CHAT_UPDATED);

        tts = new TextToSpeech(this, result -> {
            if (result == TextToSpeech.SUCCESS && tts != null) {
                voiceReady = tts.setLanguage(CommandRouter.RU) >= 0;
                applyVoice();
                tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                    @Override public void onStart(String id) {}
                    @Override public void onDone(String id) { finishSpeech(id); }
                    @Override public void onError(String id) { finishSpeech(id); }
                });
            }
        });

        handleWakeIntent(getIntent());
        if (prefs.getBoolean("bg_wake", false) && !WakeService.running
            && checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            startWakeServiceNow();
        }
        refreshBgUi();
        check();
    }

    private void registerInternalReceiver(BroadcastReceiver r, String action) {
        IntentFilter f = new IntentFilter(action);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(r, f, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(r, f);
    }

    private void renderChat() {
        ui(() -> {
            if (chatContainer == null) return;
            chatContainer.removeAllViews();
            for (ChatMemory.Message msg : ChatMemory.snapshot()) {
                LinearLayout wrap = new LinearLayout(this);
                wrap.setOrientation(LinearLayout.HORIZONTAL);
                wrap.setGravity(msg.fromUser ? Gravity.END : Gravity.START);
                LinearLayout.LayoutParams wlp = new LinearLayout.LayoutParams(-1, -2);
                wlp.setMargins(msg.fromUser ? dp(42) : 0, dp(4), msg.fromUser ? 0 : dp(34), dp(4));

                TextView bubble = new TextView(this);
                bubble.setText(msg.text);
                bubble.setTextSize(14);
                bubble.setTextColor(msg.fromUser ? Color.WHITE : TEXT);
                bubble.setTextIsSelectable(true);
                bubble.setPadding(dp(12), dp(9), dp(12), dp(9));
                bubble.setBackground(shape(
                    msg.fromUser ? USER_BUBBLE : SURFACE,
                    msg.fromUser ? CYAN : BORDER,
                    14
                ));
                wrap.addView(bubble, new LinearLayout.LayoutParams(-2, -2));
                chatContainer.addView(wrap, wlp);
            }
            chatScroll.post(() -> chatScroll.fullScroll(View.FOCUS_DOWN));
        });
    }

    private void addBotMessageAndSpeak(String text) {
        ChatMemory.add(false, text);
        renderChat();
        speak(text);
    }

    private void onStopClicked() {
        if (busy) cancelJob();
        else silence();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleWakeIntent(intent);
    }

    private void handleWakeIntent(Intent intent) {
        if (intent != null && intent.getBooleanExtra(WakeService.EXTRA_WAKE, false)) {
            intent.removeExtra(WakeService.EXTRA_WAKE);
            wakePending = true;
            if (micActive) triggerWakeGreeting();
        }
    }

    private void triggerWakeGreeting() {
        wakePending = false;
        if (busy || listening || micPending || destroyed) return;
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return;
        WakeService.pauseMic();
        dialogMode = true;
        dialogSilentRetries = 0;
        lastFgReplyWasQuestion = false;
        micRetries = 0;
        input.setText("");
        if (prefs.getBoolean("speak_wake_greeting", false) && voiceReady && tts != null) {
            lastFgReplyWasQuestion = true;
            speak("Слушаю.");
        } else {
            scheduleMic(120);
        }
    }

    private void toggleBackgroundWake() {
        if (WakeService.running) {
            Intent stop = new Intent(this, WakeService.class);
            stop.setAction(WakeService.ACTION_STOP);
            startService(stop);
            prefs.edit().putBoolean("bg_wake", false).apply();
            return;
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 22);
            return;
        }
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 23);
        }
        startWakeServiceNow();
    }

    private void startWakeServiceNow() {
        Intent start = new Intent(this, WakeService.class);
        start.setAction(WakeService.ACTION_START);
        try {
            startForegroundService(start);
            prefs.edit().putBoolean("bg_wake", true).apply();
            toast("Запускаю фоновый режим «Астер»");
            if (!Settings.canDrawOverlays(this)) {
                ChatMemory.add(false, "Фон запущен. Для всплывающего окна поверх других приложений откройте «⚙» → «Разрешить поверх окон».");
                renderChat();
            }
            refreshBgUi();
        } catch (Exception e) {
            ChatMemory.add(false, "Не удалось запустить фоновый сервис: " + e.getMessage());
            renderChat();
        }
    }

    private void openOverlaySettings() {
        try {
            startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + getPackageName())));
        } catch (Exception e) {
            toast("Не удалось открыть настройки поверх окон");
        }
    }

    private void openBatterySettings() {
        try {
            startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
        } catch (Exception e) {
            toast("Не удалось открыть настройки батареи");
        }
    }

    private String spkStatusSummary() {
        int n = SpeakerAuth.sampleCount(this);
        if (n == 0) return "Голос не записан • открыт для всех";
        boolean lock = prefs.getBoolean("speaker_lock", false);
        return "Образцов: " + n + " • " + (lock ? "фильтр ВКЛ" : "фильтр ВЫКЛ") + "\nПоследняя проверка: " + WakeService.lastSpkInfo;
    }

    private void enrollVoice(boolean merge, TextView spkStatus, Button spkLockBtn) {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 21);
            return;
        }
        if (busy || listening || micPending) {
            toast("Подождите завершения текущей операции");
            return;
        }
        AlertDialog prog = new AlertDialog.Builder(this)
            .setTitle("Запись голоса")
            .setMessage("Подготовка модели, подождите 1–3 сек…")
            .setCancelable(false).show();
        WakeService.pauseMic();
        pool.execute(() -> {
            AudioRecord rec = null; Model mdl = null; SpeakerModel spk = null; Recognizer r = null;
            try {
                File mDir = WakeService.ensureModelDir(this);
                File sDir = WakeService.ensureSpkDir(this);
                mdl = new Model(mDir.getAbsolutePath());
                spk = new SpeakerModel(sDir.getAbsolutePath());
                r = new Recognizer(mdl, 16000f);
                r.setSpeakerModel(spk);
                int minBuf = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
                rec = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, 16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, Math.max(8192, minBuf * 2));
                if (rec.getState() != AudioRecord.STATE_INITIALIZED) throw new Exception("Микрофон не инициализирован");
                rec.startRecording();
                ui(() -> {
                    prog.setTitle("Говорите сейчас (5 сек)");
                    prog.setMessage("Скажите спокойно фразу, например:\n«Астер, открой хром, проверь время и какой заряд»");
                });
                short[] buf = new short[2048];
                long end = SystemClock.uptimeMillis() + 5000;
                while (SystemClock.uptimeMillis() < end && !destroyed) {
                    int n = rec.read(buf, 0, buf.length);
                    if (n > 0) r.acceptWaveForm(buf, n);
                }
                String res = r.getFinalResult();
                double[] vec = SpeakerAuth.extract(res);
                int fr = SpeakerAuth.frames(res);
                if (vec == null || fr < 40) {
                    ui(() -> { prog.dismiss(); toast("Речь не распознана (кадров: " + fr + "). Говорите чуть громче."); });
                } else {
                    SpeakerAuth.save(this, vec, merge);
                    WakeService.reloadSpeaker();
                    ui(() -> {
                        prog.dismiss();
                        spkLockBtn.setText("Только мой голос: ВКЛ");
                        spkStatus.setText(spkStatusSummary());
                        toast("Голос сохранён (кадров: " + fr + ")");
                    });
                }
            } catch (Throwable t) {
                ui(() -> { prog.dismiss(); toast("Ошибка записи: " + t.getMessage()); });
            } finally {
                if (rec != null) { try { rec.stop(); } catch (Exception ignored) {} try { rec.release(); } catch (Exception ignored) {} }
                if (r != null) { try { r.close(); } catch (Exception ignored) {} }
                if (spk != null) { try { spk.close(); } catch (Exception ignored) {} }
                if (mdl != null) { try { mdl.close(); } catch (Exception ignored) {} }
                if (WakeService.running && !inForeground) WakeService.resumeMic();
            }
        });
    }

    private void applyVoice() {
        if (tts == null) return;
        tts.setSpeechRate(prefs.getFloat("rate", 1.0f));
        tts.setPitch(prefs.getFloat("pitch", 0.85f));
    }

    private void finishSpeech(String id) {
        ui(() -> {
            if (id.equals("speech" + speechId) && !busy && !listening) {
                boolean keepOpen = dialogMode && micActive && !micPending && !destroyed
                    && (lastFgReplyWasQuestion || prefs.getBoolean("continuous_dialog", false));
                lastFgReplyWasQuestion = false;
                if (keepOpen) {
                    scheduleMic(300);
                } else {
                    dialogMode = false;
                    state("Готов к работе", CYAN, 0.2f);
                    resumeWakeLater();
                }
            }
        });
    }

    private void resumeWakeLater() {
        if (!WakeService.running || dialogMode || listening || micPending || busy) return;
        micHandler.postDelayed(() -> {
            if (WakeService.running && !dialogMode && !listening && !micPending && !busy) {
                WakeService.resumeMic();
            }
        }, 600);
    }

    private void speak(String text) {
        final int curSpeech = ++speechId;
        if (text != null && text.trim().length() >= 12 && GeminiTtsPlayer.shouldUse(this, vault)) {
            state("Готовлю голос Gemini…", CYAN, 0.45f);
            GeminiTtsPlayer.speakAsync(this, vault, text, new GeminiTtsPlayer.Callback() {
                @Override public void onStarted() {
                    ui(() -> {
                        if (curSpeech == speechId) state("Говорю (Gemini)", CYAN, 0.9f);
                    });
                }
                @Override public void onDone() {
                    finishSpeech("speech" + curSpeech);
                }
                @Override public void onFallback(String reason) {
                    ui(() -> {
                        if (curSpeech == speechId) speakSystem(curSpeech, text);
                    });
                }
            });
            return;
        }
        speakSystem(curSpeech, text);
    }

    private void speakSystem(int curSpeech, String text) {
        if (curSpeech != speechId) return;
        if (!voiceReady || tts == null) {
            state("Ответ готов", GREEN, 0.3f);
            boolean keepOpen = dialogMode && micActive && !micPending && !busy && !destroyed
                && (lastFgReplyWasQuestion || prefs.getBoolean("continuous_dialog", false));
            lastFgReplyWasQuestion = false;
            if (keepOpen) scheduleMic(300);
            else { dialogMode = false; resumeWakeLater(); }
            return;
        }
        int limit = Math.min(3500, TextToSpeech.getMaxSpeechInputLength());
        String spoken = text.length() > limit ? text.substring(0, limit) : text;
        state("Говорю", CYAN, 0.85f);
        int result = tts.speak(spoken, TextToSpeech.QUEUE_FLUSH, null, "speech" + curSpeech);
        if (result == TextToSpeech.ERROR) {
            lastFgReplyWasQuestion = false;
            dialogMode = false;
            state("Не удалось озвучить ответ", ORANGE, 0.2f);
            resumeWakeLater();
        }
    }

    private void silence() {
        dialogMode = false;
        dialogSilentRetries = 0;
        lastFgReplyWasQuestion = false;
        speechId++;
        GeminiTtsPlayer.stop();
        if (tts != null) tts.stop();
        cancelMic();
        if (!busy) {
            state("Готов к работе", CYAN, 0.2f);
            resumeWakeLater();
        }
    }

    private void releaseRecognizer() {
        SpeechRecognizer old = recognizer;
        recognizer = null;
        if (old != null) {
            try { old.cancel(); } catch (Exception ignored) {}
            try { old.destroy(); } catch (Exception ignored) {}
        }
    }

    private void cancelMic() {
        micSession++;
        micPending = false;
        whisperCancel.set(true);
        boolean wasListening = listening;
        listening = false;
        if (wasListening && recognizer != null) {
            try { recognizer.cancel(); } catch (Exception ignored) {}
        }
    }

    private void listen() {
        if (busy) { toast("Сначала дождитесь ответа или нажмите Стоп"); return; }
        if (listening || micPending) return;
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 21);
            return;
        }
        if (!WhisperEngine.useWhisper(this) && !SpeechRecognizer.isRecognitionAvailable(this)) {
            state("Распознавание недоступно", RED, 0.2f);
            toast("Проверьте службу распознавания речи или скачайте Whisper");
            return;
        }
        speechId++;
        if (tts != null) tts.stop();
        WakeService.pauseMic();
        dialogMode = true;
        dialogSilentRetries = 0;
        micRetries = 0;
        input.setText("");
        scheduleMic(250);
    }

    private void scheduleMic(long delay) {
        final int session = ++micSession;
        micPending = true;
        WakeService.pauseMic();
        state(micRetries == 0 ? "Подготовка микрофона" : "Восстанавливаю микрофон", CYAN, 0.5f);
        micHandler.postDelayed(() -> {
            if (session != micSession || destroyed || !micActive || busy) {
                if (session == micSession) micPending = false;
                return;
            }
            micPending = false;
            startMic(session);
        }, delay);
    }

    private void startMic(final int session) {
        if (session != micSession || listening || destroyed) return;
        WakeService.pauseMic();
        if (WhisperEngine.useWhisper(this)) {
            startWhisperMic(session);
            return;
        }
        try {
            if (recognizer == null) recognizer = SpeechRecognizer.createSpeechRecognizer(this);
            final SpeechRecognizer current = recognizer;
            current.setRecognitionListener(new RecognitionListener() {
                private boolean valid() { return session == micSession && current == recognizer && listening && !destroyed; }
                @Override public void onReadyForSpeech(Bundle b) { if (valid()) state("Слушаю команду…", CYAN, 0.9f); }
                @Override public void onBeginningOfSpeech() { if (valid()) state("Слушаю…", CYAN, 1.1f); }
                @Override public void onRmsChanged(float rms) { if (valid()) core.state(CYAN, Math.max(0.25f, Math.min(1.5f, rms / 6f))); }
                @Override public void onBufferReceived(byte[] buffer) {}
                @Override public void onEndOfSpeech() { if (valid()) state("Распознаю…", PURPLE, 0.75f); }
                @Override public void onError(int error) { if (valid()) microphoneError(session, error); }
                @Override public void onPartialResults(Bundle b) {
                    if (!valid()) return;
                    ArrayList<String> results = b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                    if (results != null && !results.isEmpty()) input.setText(results.get(0));
                }
                @Override public void onResults(Bundle b) {
                    if (!valid()) return;
                    listening = false; micPending = false; micSession++; micRetries = 0; dialogSilentRetries = 0;
                    ArrayList<String> results = b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                    if (results == null || results.isEmpty()) {
                        state("Не расслышал", ORANGE, 0.2f);
                        if (dialogMode && micActive) scheduleMic(500);
                        else resumeWakeLater();
                        return;
                    }
                    String text = results.get(0);
                    input.setText("");
                    processInput(text);
                }
                @Override public void onEvent(int eventType, Bundle params) {}
            });
            Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
            intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
            intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ru-RU");
            intent.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
            intent.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3);
            listening = true;
            state("Подключаю микрофон", CYAN, 0.6f);
            current.startListening(intent);
            micHandler.postDelayed(() -> {
                if (session == micSession && listening && current == recognizer && !destroyed) {
                    cancelMic(); releaseRecognizer(); dialogMode = false;
                    state("Готов к работе", ORANGE, 0.2f);
                    resumeWakeLater();
                }
            }, 30000);
        } catch (Exception e) {
            microphoneError(session, 5);
        }
    }

    private void startWhisperMic(final int session) {
        final AtomicBoolean cancelFlag = new AtomicBoolean(false);
        whisperCancel = cancelFlag;
        listening = true;
        input.setText("");
        state("Слушаю (Whisper)", CYAN, 0.85f);
        pool.execute(() -> {
            try {
                WhisperRecorder.Result rec = WhisperRecorder.capture(cancelFlag, new WhisperRecorder.Callback() {
                    @Override public void onRms(float rms) {
                        ui(() -> {
                            if (session == micSession && listening && !cancelFlag.get()) {
                                core.state(CYAN, Math.max(0.25f, Math.min(1.5f, rms)));
                            }
                        });
                    }
                    @Override public void onSpeechStart() {
                        ui(() -> {
                            if (session == micSession && listening && !cancelFlag.get()) state("Слушаю речь", CYAN, 1.1f);
                        });
                    }
                });
                if (cancelFlag.get() || session != micSession || destroyed) return;
                if (!rec.heardSpeech || rec.pcm == null) {
                    ui(() -> {
                        if (session != micSession || destroyed) return;
                        listening = false; micPending = false; micSession++;
                        if (dialogMode && micActive && !busy) {
                            if (dialogSilentRetries < 1) { dialogSilentRetries++; scheduleMic(500); return; }
                            dialogMode = false; dialogSilentRetries = 0;
                        }
                        state("Готов к работе", CYAN, 0.2f);
                        resumeWakeLater();
                    });
                    return;
                }
                ui(() -> { if (session == micSession && !destroyed) state("Распознаю (Whisper)…", PURPLE, 0.8f); });
                String text = WhisperEngine.transcribe(this, rec.pcm, rec.length);
                if (cancelFlag.get() || session != micSession || destroyed) return;
                final String finalText = text == null ? "" : text.trim();
                ui(() -> {
                    if (session != micSession || destroyed) return;
                    listening = false; micPending = false; micSession++; micRetries = 0; dialogSilentRetries = 0;
                    if (finalText.isEmpty()) {
                        state("Повторите команду", ORANGE, 0.2f);
                        if (dialogMode && micActive) scheduleMic(550);
                        else resumeWakeLater();
                        return;
                    }
                    input.setText("");
                    processInput(finalText);
                });
            } catch (Throwable t) {
                ui(() -> {
                    if (session != micSession || destroyed) return;
                    listening = false; micPending = false; micSession++; dialogMode = false;
                    state("Ошибка Whisper", RED, 0.2f);
                    toast("Ошибка Whisper: " + t.getMessage());
                    resumeWakeLater();
                });
            }
        });
    }

    private void microphoneError(int session, int error) {
        if (session != micSession || destroyed) return;
        listening = false; micPending = false; micSession++;
        if ((error == 6 || error == 7) && dialogMode && micActive && !busy) {
            if (dialogSilentRetries < 1) { dialogSilentRetries++; scheduleMic(600); return; }
            dialogMode = false; dialogSilentRetries = 0;
            state("Готов к работе", CYAN, 0.2f);
            resumeWakeLater();
            return;
        }
        if (error == 11 || error == 8 || error == 5) {
            releaseRecognizer();
            if (micRetries < 1 && micActive && !busy) { micRetries++; scheduleMic(1200); return; }
        }
        dialogMode = false;
        state("Ошибка микрофона: " + error, ORANGE, 0.2f);
        resumeWakeLater();
    }

    @Override
    public void onRequestPermissionsResult(int request, String[] permissions, int[] grants) {
        super.onRequestPermissionsResult(request, permissions, grants);
        if (request == 21 && grants.length > 0 && grants[0] == PackageManager.PERMISSION_GRANTED) listen();
        else if (request == 22 && grants.length > 0 && grants[0] == PackageManager.PERMISSION_GRANTED) toggleBackgroundWake();
        else if (request == 23) { if (!WakeService.running) startWakeServiceNow(); }
        else if (request == 24) toast("Разрешения обновлены");
        else if (request == 21 || request == 22) toast("Разрешите доступ к микрофону");
    }

    private void processInput(String raw) {
        if (busy || listening || micPending) return;
        if (raw == null || raw.trim().isEmpty()) { toast("Введите или скажите команду"); return; }
        raw = raw.trim();
        input.setText("");

        boolean bridge = DirectAiClient.PROV_ASTERDROID.equals(DirectAiClient.getProvider(this));
        String displayRaw = bridge ? CommandRouter.stripWakePreserveCase(raw) : raw;
        if (displayRaw.isEmpty()) displayRaw = raw;

        ChatMemory.add(true, displayRaw);
        renderChat();

        CommandRouter.Action act = bridge
            ? CommandRouter.routeVoiceBridge(this, raw, false)
            : CommandRouter.route(this, raw, null);
        switch (act.type) {
            case END_DIALOG:
                silence();
                ChatMemory.add(false, "Диалог на паузе.");
                renderChat();
                break;
            case STOP:
                dialogMode = false;
                dialogSilentRetries = 0;
                addBotMessageAndSpeak(act.arg);
                break;
            case SPEAK:
                if (act.arg.isEmpty()) silence();
                else addBotMessageAndSpeak(act.arg);
                break;
            case CHECK_LINK:
                check();
                break;
            case MEDIA_NEXT:
                CommandRouter.dispatchMediaKey(this, KeyEvent.KEYCODE_MEDIA_NEXT);
                addBotMessageAndSpeak("Следующий трек.");
                break;
            case MEDIA_PREV:
                CommandRouter.dispatchMediaKey(this, KeyEvent.KEYCODE_MEDIA_PREVIOUS);
                addBotMessageAndSpeak("Предыдущий трек.");
                break;
            case MEDIA_PAUSE:
                CommandRouter.dispatchMediaKey(this, KeyEvent.KEYCODE_MEDIA_PAUSE);
                addBotMessageAndSpeak("Пауза.");
                break;
            case MEDIA_PLAY:
                CommandRouter.dispatchMediaKey(this, KeyEvent.KEYCODE_MEDIA_PLAY);
                addBotMessageAndSpeak("Включаю.");
                break;
            case OPEN_SETTINGS:
                if (CommandRouter.openSettings(this)) addBotMessageAndSpeak("Открываю настройки.");
                else addBotMessageAndSpeak("Не удалось открыть настройки.");
                break;
            case OPEN_FULL_APP:
                addBotMessageAndSpeak("Пульт уже открыт.");
                break;
            case OPEN_APP:
                CommandRouter.openAppUi(this, act.arg,
                    () -> addBotMessageAndSpeak("Открываю."),
                    () -> addBotMessageAndSpeak("Не нашёл приложение " + act.arg + "."));
                break;
            case YOUTUBE_SEARCH:
                if (CommandRouter.searchYouTube(this, act.arg)) addBotMessageAndSpeak("Ищу в Ютубе: " + act.arg);
                else addBotMessageAndSpeak("Не удалось открыть поиск в Ютубе.");
                break;
            case WEB_SEARCH:
                if (CommandRouter.searchWeb(this, act.arg)) addBotMessageAndSpeak("Ищу: " + act.arg);
                else addBotMessageAndSpeak("Не удалось открыть поиск.");
                break;
            case ACC_BACK:
                if (!AsterAccessibilityService.isEnabled()) addBotMessageAndSpeak("Включите спец. возможности для Aster в ⚙ Настройках.");
                else { AsterAccessibilityService.goBack(); addBotMessageAndSpeak("Назад."); }
                break;
            case ACC_HOME:
                if (!AsterAccessibilityService.isEnabled()) addBotMessageAndSpeak("Включите спец. возможности для Aster в ⚙ Настройках.");
                else { AsterAccessibilityService.goHome(); addBotMessageAndSpeak("На главный экран."); }
                break;
            case ACC_RECENTS:
                if (!AsterAccessibilityService.isEnabled()) addBotMessageAndSpeak("Включите спец. возможности для Aster в ⚙ Настройках.");
                else { AsterAccessibilityService.openRecents(); addBotMessageAndSpeak("Открываю недавние."); }
                break;
            case ACC_NOTIFICATIONS:
                if (!AsterAccessibilityService.isEnabled()) addBotMessageAndSpeak("Включите спец. возможности для Aster в ⚙ Настройках.");
                else { AsterAccessibilityService.openNotifications(); addBotMessageAndSpeak("Открываю шторку."); }
                break;
            case ACC_SCROLL_DOWN:
                if (!AsterAccessibilityService.isEnabled()) addBotMessageAndSpeak("Включите спец. возможности для Aster в ⚙ Настройках.");
                else { AsterAccessibilityService.scroll(true); addBotMessageAndSpeak("Листаю вниз."); }
                break;
            case ACC_SCROLL_UP:
                if (!AsterAccessibilityService.isEnabled()) addBotMessageAndSpeak("Включите спец. возможности для Aster в ⚙ Настройках.");
                else { AsterAccessibilityService.scroll(false); addBotMessageAndSpeak("Листаю вверх."); }
                break;
            case ACC_TAP:
                if (!AsterAccessibilityService.isEnabled()) addBotMessageAndSpeak("Включите спец. возможности для Aster в ⚙ Настройках.");
                else if (AsterAccessibilityService.tapText(act.arg)) addBotMessageAndSpeak("Нажал: " + act.arg);
                else addBotMessageAndSpeak("Не нашёл на экране кнопку " + act.arg);
                break;
            case ACC_TYPE:
                if (!AsterAccessibilityService.isEnabled()) addBotMessageAndSpeak("Включите спец. возможности для Aster в ⚙ Настройках.");
                else if (AsterAccessibilityService.typeText(act.arg)) addBotMessageAndSpeak("Вписал текст.");
                else addBotMessageAndSpeak("Не нашёл поле ввода на экране.");
                break;
            case ACC_READ_AND_ASK:
                if (!AsterAccessibilityService.isEnabled()) {
                    addBotMessageAndSpeak("Сначала включите спец. возможности для Aster в ⚙ Настройках.");
                } else {
                    String screen = AsterAccessibilityService.readScreenSummary();
                    if (screen.isEmpty()) addBotMessageAndSpeak("Не удалось прочитать текст с экрана.");
                    else askAI("Вот текст с экрана телефона:\n" + screen + "\n\nПросьба пользователя: " + act.arg);
                }
                break;
            case ACC_LOCK_SCREEN:
                if (!AsterAccessibilityService.isEnabled()) addBotMessageAndSpeak("Включите спец. возможности для Aster в ⚙ Настройках.");
                else if (AsterAccessibilityService.lockScreen()) addBotMessageAndSpeak("Выключаю экран.");
                else addBotMessageAndSpeak("Не удалось выключить экран.");
                break;
            case AGENT_TASK:
                runAgentUi(act.arg);
                break;
            case UNLOCK_SCREEN:
                addBotMessageAndSpeak("Экран уже разблокирован.");
                break;
            case ASK_AI:
                askAI(displayRaw);
                break;
        }
    }

    private void check() {
        String provider = DirectAiClient.getProvider(this);
        if (!DirectAiClient.PROV_ASTERDROID.equals(provider)) {
            boolean hasKey = vault.hasSecret(DirectAiClient.secretKeyName(provider));
            String model = DirectAiClient.getModel(this, provider);
            if (hasKey) {
                link(DirectAiClient.providerTitle(provider) + " • " + model, GREEN);
            } else {
                link(DirectAiClient.providerTitle(provider) + " • Нужен API-ключ", ORANGE);
            }
            return;
        }
        link("Проверяю подключение", ORANGE);
        pool.execute(() -> {
            try {
                JSONObject h = Bridge.health();
                if (!Bridge.compatibleMode(h)) { ui(() -> link("Проверьте режим сервера (не yolo)", ORANGE)); return; }
                String token = vault.read();
                if (token.isEmpty()) { ui(() -> link("Сервер доступен • Нужно сопряжение", ORANGE)); return; }
                boolean ok = Bridge.auth(token);
                String lbl = Bridge.modeLabel(h);
                ui(() -> link(ok ? lbl : "Нужно повторное сопряжение", ok ? GREEN : ORANGE));
            } catch (Exception e) {
                ui(() -> link("Нет связи с AsterDroid", RED));
            }
        });
    }

    private void pair(String code) {
        if (!code.matches("[0-9]{6}")) { toast("Введите ровно 6 цифр"); return; }
        link("Выполняю сопряжение", ORANGE);
        pool.execute(() -> {
            try {
                JSONObject h = Bridge.health();
                JSONObject pairing = h.optJSONObject("pairing");
                if (!Bridge.compatibleMode(h) || pairing == null || !pairing.optBoolean("supported", false)) {
                    ui(() -> link("Несовместимый режим сервера", RED));
                    return;
                }
                JSONObject body = new JSONObject();
                body.put("code", code);
                body.put("name", "ASTER.apk");
                Bridge.Reply r = Bridge.request("POST", "/pair", "", body.toString(), true);
                if (r.code == 401) {
                    ui(() -> { link("Код не принят", RED); toast("Код неверный или истёк"); });
                    return;
                }
                if (r.code != 200) throw new Exception();
                JSONObject result = new JSONObject(r.body);
                String token = result.optString("token", "");
                if (!result.optBoolean("ok", false) || !token.matches("[A-Za-z0-9_-]{32,128}")) throw new Exception();
                vault.save(token);
                if (!Bridge.auth(token)) throw new Exception();
                String lbl = Bridge.modeLabel(h);
                ui(() -> { link(lbl, GREEN); addBotMessageAndSpeak("Связь с AsterDroid установлена."); });
            } catch (Exception e) {
                ui(() -> { link("Ошибка сопряжения", RED); toast("Проверьте сервер и авторизацию"); });
            }
        });
    }

    private void askAI(String raw) {
        if (busy || listening || micPending) { toast("Система занята"); return; }
        if (raw.getBytes(StandardCharsets.UTF_8).length > 16384) { toast("Слишком длинный запрос"); return; }
        KeyguardManager km = (KeyguardManager) getSystemService(KEYGUARD_SERVICE);
        if (km != null && km.isDeviceLocked()) { toast("Разблокируйте телефон"); return; }

        String provider = DirectAiClient.getProvider(this);
        if (!DirectAiClient.PROV_ASTERDROID.equals(provider)) {
            runAgentUi(raw);
            return;
        }

        String payload = ChatMemory.buildVoicePrompt(raw);
        if (payload.getBytes(StandardCharsets.UTF_8).length > 15500) payload = raw;
        final String toSend = payload;

        boolean keepDialog = dialogMode;
        silence();
        dialogMode = keepDialog;

        busy = true;
        stopRequested = false;
        cancelSent = false;
        job = "";
        final int current = ++generation;
        state("AsterDroid выполняет…", PURPLE, 1f);

        pool.execute(() -> {
            boolean posted = false;
            try {
                String token = vault.read();
                if (token.isEmpty()) { finish(current, "Сначала подключите AsterDroid в ⚙ Настройках.", false); return; }
                JSONObject h = Bridge.health();
                if (!Bridge.compatibleMode(h)) { finish(current, "Режим сервера не поддерживается (ожидается plan или auto).", false); return; }
                if (!Bridge.auth(token)) { finish(current, "Авторизация отклонена. Проверьте сопряжение.", false); return; }
                if (h.optBoolean("busy", false)) { finish(current, "AsterDroid сейчас занят прошлой задачей.", false); return; }
                if (stopRequested) { finish(current, "Запрос не отправлен.", false); return; }
                posted = true;

                // Fast single-request /voice endpoint (falls back to /cmd + /result on 404/405)
                Bridge.Reply vr = Bridge.voice(token, toSend);
                if (current != generation || stopRequested) return;
                if (vr.code == 401) { finish(current, "Сервер отклонил авторизацию.", false); return; }
                if (vr.code == 413) { finish(current, "Запрос слишком длинный.", false); return; }
                if (vr.code == 200 && !vr.body.trim().isEmpty()) {
                    if ("cancelled".equals(vr.status)) { finish(current, "Задание отменено.", true); return; }
                    if ("error".equals(vr.status)) { finish(current, "Ошибка AsterDroid. Проверьте модель и лимиты.", false); return; }
                    finish(current, ChatMemory.cleanAiReply(vr.body), true);
                    return;
                }

                String id;
                if (vr.code == 202 && vr.job.matches("[A-Za-z0-9_-]{1,128}")) {
                    id = vr.job;
                } else if (vr.code == 404 || vr.code == 405) {
                    Bridge.Reply accepted = Bridge.request("POST", "/cmd", token, toSend, false);
                    if (accepted.code == 401) { finish(current, "Сервер отклонил авторизацию.", false); return; }
                    if (accepted.code == 413) { finish(current, "Запрос слишком длинный.", false); return; }
                    if (accepted.code != 200 || !accepted.job.matches("[A-Za-z0-9_-]{1,128}")) {
                        finish(current, "Сервер занят или не выдал номер задания.", false);
                        return;
                    }
                    id = accepted.job;
                } else {
                    finish(current, "Сервер занят или вернул HTTP " + vr.code, false);
                    return;
                }

                job = id;
                if (stopRequested) sendCancel(current, id);

                long deadline = SystemClock.elapsedRealtime() + 330000L;
                while (current == generation && SystemClock.elapsedRealtime() < deadline) {
                    Bridge.Reply r = Bridge.request("GET", "/result?id=" + id + "&wait=8", token, null, false);
                    if (r.code == 202 || r.code == 204) { Thread.sleep(300); continue; }
                    if (r.code == 401) { finish(current, "Авторизация отклонена.", false); return; }
                    if (r.code != 200) { finish(current, "Не удалось получить результат. HTTP " + r.code, false); return; }
                    if ("cancelled".equals(r.status)) { finish(current, "Задание отменено.", true); return; }
                    if ("error".equals(r.status)) { finish(current, "Ошибка AsterDroid. Проверьте модель и лимиты.", false); return; }
                    if ("done".equals(r.status) && !r.body.trim().isEmpty()) {
                        finish(current, ChatMemory.cleanAiReply(r.body), true);
                        return;
                    }
                    finish(current, "Получен неподтверждённый результат.", false);
                    return;
                }
                finish(current, "Истекло время ожидания.", false);
            } catch (Exception e) {
                if (stopRequested || current != generation) return;
                finish(current, posted ? "Связь прервалась. Задание могло быть принято." : "Не удалось подключиться к AsterDroid.", false);
            }
        });
    }

    private void runAgentUi(String goal) {
        if (busy || listening || micPending) { toast("Система занята"); return; }
        boolean keepDialog = dialogMode;
        silence();
        dialogMode = keepDialog;
        busy = true;
        stopRequested = false;
        cancelSent = false;
        job = "";
        final int current = ++generation;
        final AtomicBoolean cancelFlag = new AtomicBoolean(false);
        agentCancel = cancelFlag;
        state("Агент работает…", PURPLE, 1f);
        pool.execute(() -> PhoneAgent.run(this, vault, goal, cancelFlag, new PhoneAgent.Listener() {
            @Override public void onStep(String stepStatus) {
                ui(() -> {
                    if (current == generation) state(stepStatus, PURPLE, 0.9f);
                });
            }
            @Override public void onFinished(String message, boolean needsConfirm) {
                finish(current, message, true);
            }
        }));
    }

    private void finish(int current, String text, boolean success) {
        ui(() -> {
            if (current != generation) return;
            busy = false;
            job = "";
            generation++;
            lastFgReplyWasQuestion = success && text != null && text.trim().endsWith("?");
            ChatMemory.add(false, text);
            renderChat();
            if (success) speak(text);
            else {
                dialogMode = false;
                state("Проверьте состояние", ORANGE, 0.3f);
                resumeWakeLater();
            }
        });
    }

    private void cancelJob() {
        silence();
        agentCancel.set(true);
        if (!busy) { toast("Нет активного задания"); return; }
        stopRequested = true;
        Bridge.abortActive();
        String id = job;
        if (!id.isEmpty()) {
            state("Запрашиваю отмену", ORANGE, 0.6f);
            sendCancel(generation, id);
        } else {
            busy = false;
            job = "";
            generation++;
            state("Остановлено", ORANGE, 0.2f);
            resumeWakeLater();
        }
    }

    private synchronized void sendCancel(int current, String id) {
        if (cancelSent) return;
        cancelSent = true;
        pool.execute(() -> {
            try {
                String token = vault.read();
                if (token.isEmpty()) throw new Exception();
                Bridge.Reply r = Bridge.request("POST", "/cancel?id=" + id, token, "", false);
                ui(() -> {
                    if (current != generation) return;
                    if (r.code == 200) state("Проверяю отмену", ORANGE, 0.4f);
                    else if (r.code == 409) state("Задание уже завершено", CYAN, 0.3f);
                    else { cancelSent = false; toast("Отмена не подтверждена"); }
                });
            } catch (Exception e) {
                ui(() -> {
                    if (current != generation) return;
                    cancelSent = false;
                    toast("Нет подтверждения отмены");
                });
            }
        });
    }

    private void downloadWhisperUi(String tier, TextView wStatus, Button wModeBtn) {
        if (!WhisperEngine.nativeLoaded) { toast("Движок Whisper не встроен в сборку"); return; }
        boolean isSmall = WhisperEngine.TIER_SMALL.equals(tier);
        AlertDialog prog = new AlertDialog.Builder(this)
            .setTitle(isSmall ? "Загрузка Whisper small (точный)" : "Загрузка Whisper base")
            .setMessage(isSmall ? "Подключаюсь к HuggingFace (~190 МБ)…" : "Подключаюсь к HuggingFace (~60 МБ)…")
            .setCancelable(false).show();
        pool.execute(() -> WhisperEngine.downloadTier(this, tier, new WhisperEngine.ProgressListener() {
            @Override public void onProgress(int pct, String status) { ui(() -> prog.setMessage(status)); }
            @Override public void onDone(boolean ok, String message) {
                ui(() -> {
                    prog.dismiss();
                    wStatus.setText(WhisperEngine.statusText(MainActivity.this));
                    if (ok) wModeBtn.setText("Движок речи: Whisper");
                    toast(message);
                });
            }
        }));
    }

    private void toast(String text) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show();
    }

    private void settings() {
        if (busy || listening || micPending) { toast("Сначала завершите текущую операцию"); return; }

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(10), dp(18), dp(18));
        box.setBackgroundColor(BG);

        // Direct AI Provider & encrypted API key settings
        add(box, label("МОЗГ ИИ (ПРЯМОЙ API / ASTERDROID)", 15, CYAN), -1, 0);
        String[] providers = new String[]{
            DirectAiClient.PROV_ASTERDROID,
            DirectAiClient.PROV_GEMINI,
            DirectAiClient.PROV_GROQ,
            DirectAiClient.PROV_OPENROUTER
        };
        String curProv = DirectAiClient.getProvider(this);
        TextView aiStatus = label(
            DirectAiClient.PROV_ASTERDROID.equals(curProv)
                ? "Активен: AsterDroid (локальный сервер)"
                : (vault.hasSecret(DirectAiClient.secretKeyName(curProv))
                    ? "Ключ сохранён в Keystore • модель: " + DirectAiClient.getModel(this, curProv)
                    : "Ключ не задан для " + DirectAiClient.providerTitle(curProv)),
            12, MUTED
        );
        add(box, aiStatus, -1, 2);

        EditText apiKeyInput = new EditText(this);
        apiKeyInput.setHint("Вставьте API-ключ (хранится зашифрованно)");
        apiKeyInput.setHintTextColor(MUTED);
        apiKeyInput.setTextColor(Color.WHITE);
        apiKeyInput.setTextSize(13);
        apiKeyInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        apiKeyInput.setSaveEnabled(false);
        apiKeyInput.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        apiKeyInput.setBackground(shape(SURFACE, BORDER, 12));
        apiKeyInput.setPadding(dp(10), dp(8), dp(10), dp(8));

        EditText modelInput = new EditText(this);
        modelInput.setHint("Имя модели");
        modelInput.setHintTextColor(MUTED);
        modelInput.setTextColor(Color.WHITE);
        modelInput.setTextSize(13);
        modelInput.setText(DirectAiClient.getModel(this, curProv));
        modelInput.setBackground(shape(SURFACE, BORDER, 12));
        modelInput.setPadding(dp(10), dp(8), dp(10), dp(8));

        Button provBtn = button("Провайдер: " + DirectAiClient.providerTitle(curProv), null);
        provBtn.setOnClickListener(v -> {
            String active = DirectAiClient.getProvider(this);
            int idx = 0;
            for (int i = 0; i < providers.length; i++) if (providers[i].equals(active)) { idx = i; break; }
            String next = providers[(idx + 1) % providers.length];
            DirectAiClient.setProvider(this, next);
            provBtn.setText("Провайдер: " + DirectAiClient.providerTitle(next));
            modelInput.setText(DirectAiClient.getModel(this, next));
            apiKeyInput.setText("");
            aiStatus.setText(
                DirectAiClient.PROV_ASTERDROID.equals(next)
                    ? "Активен: AsterDroid (локальный сервер)"
                    : (vault.hasSecret(DirectAiClient.secretKeyName(next))
                        ? "Ключ сохранён в Keystore • модель: " + DirectAiClient.getModel(this, next)
                        : "Ключ не задан для " + DirectAiClient.providerTitle(next))
            );
            check();
        });
        add(box, provBtn, -1, 6);
        add(box, apiKeyInput, -1, 6);
        add(box, modelInput, -1, 6);
        add(box, button("Сохранить ключ и модель", v -> {
            String active = DirectAiClient.getProvider(this);
            if (DirectAiClient.PROV_ASTERDROID.equals(active)) {
                toast("Сначала выберите Gemini, Groq или OpenRouter");
                return;
            }
            String mName = modelInput.getText().toString().trim();
            DirectAiClient.setModel(this, active, mName);
            String keyVal = apiKeyInput.getText().toString().trim();
            if (!keyVal.isEmpty()) {
                try {
                    vault.saveSecret(DirectAiClient.secretKeyName(active), keyVal);
                    apiKeyInput.setText("");
                    toast("Ключ зашифрован и сохранён");
                } catch (Exception e) {
                    toast("Не удалось сохранить ключ");
                }
            } else {
                toast("Модель сохранена");
            }
            aiStatus.setText(
                vault.hasSecret(DirectAiClient.secretKeyName(active))
                    ? "Ключ сохранён в Keystore • модель: " + DirectAiClient.getModel(this, active)
                    : "Ключ не задан для " + DirectAiClient.providerTitle(active)
            );
            check();
        }), -1, 6);
        add(box, button("Удалить API-ключ провайдера", v -> {
            String active = DirectAiClient.getProvider(this);
            if (DirectAiClient.PROV_ASTERDROID.equals(active)) return;
            vault.clearSecret(DirectAiClient.secretKeyName(active));
            apiKeyInput.setText("");
            aiStatus.setText("Ключ не задан для " + DirectAiClient.providerTitle(active));
            check();
            toast("Ключ удалён");
        }), -1, 6);

        add(box, label("ASTERDROID (127.0.0.1:8766)", 15, CYAN), -1, 16);
        EditText code = new EditText(this);
        code.setHint("Одноразовый код (6 цифр)");
        code.setHintTextColor(MUTED);
        code.setTextColor(Color.WHITE);
        code.setGravity(Gravity.CENTER);
        code.setTextSize(20);
        code.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        code.setFilters(new InputFilter[]{new InputFilter.LengthFilter(6)});
        code.setSaveEnabled(false);
        code.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        add(box, code, -1, 8);
        Button connect = button("Подключить AsterDroid", null);
        add(box, connect, -1, 6);
        add(box, button("Проверить связь", v -> check()), -1, 6);

        add(box, label("ФОНОВЫЙ РЕЖИМ (ВНЕ ПРИЛОЖЕНИЙ)", 15, CYAN), -1, 16);
        add(box, button("Разрешить поверх окон", v -> openOverlaySettings()), -1, 6);
        add(box, button("Настройки батареи (без ограничений)", v -> openBatterySettings()), -1, 6);
        Button wakeGreetBtn = button(
            prefs.getBoolean("speak_wake_greeting", false)
                ? "Отзыв «Слушаю»: ВКЛ"
                : "Отзыв «Слушаю»: ВЫКЛ (сразу слушает)",
            null
        );
        wakeGreetBtn.setOnClickListener(v -> {
            boolean next = !prefs.getBoolean("speak_wake_greeting", false);
            prefs.edit().putBoolean("speak_wake_greeting", next).apply();
            wakeGreetBtn.setText(next ? "Отзыв «Слушаю»: ВКЛ" : "Отзыв «Слушаю»: ВЫКЛ (сразу слушает)");
        });
        add(box, wakeGreetBtn, -1, 6);
        Button contDialogBtn = button(
            prefs.getBoolean("continuous_dialog", false)
                ? "Слушать дальше после ответа: всегда"
                : "Слушать дальше после ответа: только на вопрос",
            null
        );
        contDialogBtn.setOnClickListener(v -> {
            boolean next = !prefs.getBoolean("continuous_dialog", false);
            prefs.edit().putBoolean("continuous_dialog", next).apply();
            contDialogBtn.setText(next ? "Слушать дальше после ответа: всегда" : "Слушать дальше после ответа: только на вопрос");
        });
        add(box, contDialogBtn, -1, 6);

        add(box, label("УПРАВЛЕНИЕ ЭКРАНОМ (Accessibility)", 15, CYAN), -1, 16);
        boolean accOn = AsterAccessibilityService.isEnabled();
        add(box, label(
            accOn ? "● Спец. возможности: ВКЛЮЧЕНЫ" : "● Спец. возможности: выключены",
            12, accOn ? GREEN : ORANGE
        ), -1, 2);
        add(box, button("Открыть спец. возможности", v -> AsterAccessibilityService.openSettings(this)), -1, 6);
        add(box, button("Доступ к контактам и файлам", v -> {
            java.util.List<String> perms = new java.util.ArrayList<>();
            perms.add(Manifest.permission.READ_CONTACTS);
            if (Build.VERSION.SDK_INT >= 33) {
                perms.add(Manifest.permission.READ_MEDIA_IMAGES);
                perms.add(Manifest.permission.READ_MEDIA_VIDEO);
                perms.add(Manifest.permission.READ_MEDIA_AUDIO);
            } else {
                perms.add(Manifest.permission.READ_EXTERNAL_STORAGE);
            }
            requestPermissions(perms.toArray(new String[0]), 24);
        }), -1, 6);
        add(box, label("Нужно для действий агента: экран, нажатия, ввод текста, выключение экрана, поиск файлов и контактов", 11, MUTED), -1, 2);

        add(box, label("РАЗБЛОКИРОВКА ЭКРАНА (PIN, эксперимент)", 15, CYAN), -1, 16);
        boolean pinSaved = vault.hasSecret("unlock_pin");
        boolean pinEnabled = prefs.getBoolean("pin_unlock_enabled", false);
        TextView pinStatus = label(
            (pinSaved ? "PIN сохранён в Keystore" : "PIN не сохранён")
                + " • " + (pinEnabled ? "ВКЛ" : "ВЫКЛ"),
            12, pinEnabled && pinSaved ? GREEN : ORANGE
        );
        add(box, pinStatus, -1, 2);
        add(box, label("Хранится только на телефоне (не уходит в ИИ и логи). Ослабляет защиту экрана — рекомендуется включить «Только мой голос». На Android 16 система может блокировать нажатия на экране блокировки.", 11, MUTED), -1, 2);

        EditText pinInput = new EditText(this);
        pinInput.setHint("PIN (только цифры)");
        pinInput.setHintTextColor(MUTED);
        pinInput.setTextColor(Color.WHITE);
        pinInput.setGravity(Gravity.CENTER);
        pinInput.setTextSize(18);
        pinInput.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        pinInput.setFilters(new InputFilter[]{new InputFilter.LengthFilter(12)});
        pinInput.setSaveEnabled(false);
        pinInput.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        pinInput.setBackground(shape(SURFACE, BORDER, 12));
        pinInput.setPadding(dp(10), dp(8), dp(10), dp(8));
        add(box, pinInput, -1, 6);

        Button pinToggleBtn = button(pinEnabled ? "Разблокировка голосом: ВКЛ" : "Разблокировка голосом: ВЫКЛ", null);
        pinToggleBtn.setOnClickListener(v -> {
            if (!vault.hasSecret("unlock_pin")) { toast("Сначала сохраните PIN"); return; }
            boolean next = !prefs.getBoolean("pin_unlock_enabled", false);
            prefs.edit().putBoolean("pin_unlock_enabled", next).apply();
            pinToggleBtn.setText(next ? "Разблокировка голосом: ВКЛ" : "Разблокировка голосом: ВЫКЛ");
            pinStatus.setText("PIN сохранён в Keystore • " + (next ? "ВКЛ" : "ВЫКЛ"));
            pinStatus.setTextColor(next ? GREEN : ORANGE);
        });
        add(box, button("Сохранить PIN локально", v -> {
            String p = pinInput.getText().toString().trim();
            if (!p.matches("[0-9]{4,12}")) { toast("Введите от 4 до 12 цифр"); return; }
            try {
                vault.saveSecret("unlock_pin", p);
                pinInput.setText("");
                boolean on = prefs.getBoolean("pin_unlock_enabled", false);
                pinStatus.setText("PIN сохранён в Keystore • " + (on ? "ВКЛ" : "ВЫКЛ"));
                toast("PIN зашифрован и сохранён локально");
            } catch (Exception e) {
                toast("Не удалось сохранить PIN");
            }
        }), -1, 6);
        add(box, pinToggleBtn, -1, 6);
        add(box, button("Удалить PIN", v -> {
            vault.clearSecret("unlock_pin");
            prefs.edit().putBoolean("pin_unlock_enabled", false).apply();
            pinInput.setText("");
            pinToggleBtn.setText("Разблокировка голосом: ВЫКЛ");
            pinStatus.setText("PIN не сохранён • ВЫКЛ");
            pinStatus.setTextColor(ORANGE);
            toast("PIN удалён");
        }), -1, 6);

        add(box, label("РАСПОЗНАВАНИЕ РЕЧИ", 15, CYAN), -1, 16);
        TextView wStatus = label(WhisperEngine.statusText(this), 12, MUTED);
        add(box, wStatus, -1, 2);
        Button wModeBtn = button(
            "whisper".equals(prefs.getString("stt_engine", "system")) ? "Движок речи: Whisper" : "Движок речи: Системный",
            null
        );
        wModeBtn.setOnClickListener(v -> {
            String cur = prefs.getString("stt_engine", "system");
            String next = "whisper".equals(cur) ? "system" : "whisper";
            if ("whisper".equals(next) && !WhisperEngine.isModelReady(this)) {
                toast("Сначала скачайте модель Whisper base");
                return;
            }
            prefs.edit().putString("stt_engine", next).apply();
            wModeBtn.setText("whisper".equals(next) ? "Движок речи: Whisper" : "Движок речи: Системный");
            wStatus.setText(WhisperEngine.statusText(this));
        });
        add(box, wModeBtn, -1, 6);
        add(box, button("Скачать Whisper small (точный, ~190 МБ)", v -> downloadWhisperUi(WhisperEngine.TIER_SMALL, wStatus, wModeBtn)), -1, 6);
        add(box, button("Скачать Whisper base (лёгкий, ~60 МБ)", v -> downloadWhisperUi(WhisperEngine.TIER_BASE, wStatus, wModeBtn)), -1, 6);
        add(box, button("Удалить модели Whisper", v -> {
            WhisperEngine.deleteModel(this);
            prefs.edit().putString("stt_engine", "system").apply();
            wModeBtn.setText("Движок речи: Системный");
            wStatus.setText(WhisperEngine.statusText(this));
            toast("Модель Whisper удалена");
        }), -1, 6);

        add(box, label("МОЙ ГОЛОС (Vosk SPK)", 15, CYAN), -1, 16);
        TextView spkStatus = label(spkStatusSummary(), 12, MUTED);
        add(box, spkStatus, -1, 2);
        Button spkLockBtn = button(prefs.getBoolean("speaker_lock", false) ? "Только мой голос: ВКЛ" : "Только мой голос: ВЫКЛ", null);
        spkLockBtn.setOnClickListener(v -> {
            if (SpeakerAuth.load(this) == null) { toast("Сначала запишите свой голос"); return; }
            boolean next = !prefs.getBoolean("speaker_lock", false);
            prefs.edit().putBoolean("speaker_lock", next).apply();
            spkLockBtn.setText(next ? "Только мой голос: ВКЛ" : "Только мой голос: ВЫКЛ");
            spkStatus.setText(spkStatusSummary());
            WakeService.reloadSpeaker();
        });
        add(box, spkLockBtn, -1, 6);
        add(box, button("Записать мой голос (5 сек)", v -> enrollVoice(false, spkStatus, spkLockBtn)), -1, 6);
        add(box, button("Добавить ещё образец (5 сек)", v -> enrollVoice(true, spkStatus, spkLockBtn)), -1, 6);
        add(box, button("Сбросить голос", v -> {
            SpeakerAuth.clear(this);
            WakeService.reloadSpeaker();
            spkLockBtn.setText("Только мой голос: ВЫКЛ");
            spkStatus.setText(spkStatusSummary());
            toast("Голос удалён");
        }), -1, 6);
        TextView simLbl = label(String.format(Locale.US, "Порог похожести: %.2f", prefs.getFloat("speaker_min_sim", 0.55f)), 13, MUTED);
        add(box, simLbl, -1, 6);
        SeekBar simBar = new SeekBar(this);
        simBar.setMax(55);
        simBar.setProgress(Math.round((prefs.getFloat("speaker_min_sim", 0.55f) - 0.30f) * 100));
        simBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar sb, int p, boolean fromUser) {
                float val = 0.30f + p / 100f;
                simLbl.setText(String.format(Locale.US, "Порог похожести: %.2f", val));
                if (fromUser) prefs.edit().putFloat("speaker_min_sim", val).apply();
            }
            @Override public void onStartTrackingTouch(SeekBar sb) {}
            @Override public void onStopTrackingTouch(SeekBar sb) {}
        });
        add(box, simBar, -1, 4);
        Button muteMediaBtn = button(
            prefs.getBoolean("mute_on_media", false)
                ? "Пауза активации при видео/музыке: ВКЛ"
                : "Пауза активации при видео/музыке: ВЫКЛ",
            null
        );
        muteMediaBtn.setOnClickListener(v -> {
            boolean next = !prefs.getBoolean("mute_on_media", false);
            prefs.edit().putBoolean("mute_on_media", next).apply();
            muteMediaBtn.setText(next ? "Пауза активации при видео/музыке: ВКЛ" : "Пауза активации при видео/музыке: ВЫКЛ");
        });
        add(box, muteMediaBtn, -1, 6);
        add(box, label("Чтобы чужие голоса из роликов не будили пульт — запишите голос выше или включите паузу при видео.", 11, MUTED), -1, 2);

        add(box, label("ГОЛОС ОТВЕТА (TTS)", 15, CYAN), -1, 16);
        Button gemTtsToggle = button(
            GeminiTtsPlayer.isEnabled(this) ? "Живой голос Gemini: ВКЛ" : "Живой голос Gemini: ВЫКЛ",
            null
        );
        gemTtsToggle.setOnClickListener(v -> {
            boolean next = !GeminiTtsPlayer.isEnabled(this);
            GeminiTtsPlayer.setEnabled(this, next);
            gemTtsToggle.setText(next ? "Живой голос Gemini: ВКЛ" : "Живой голос Gemini: ВЫКЛ");
            if (!next) GeminiTtsPlayer.stop();
        });
        add(box, gemTtsToggle, -1, 6);
        Button gemVoiceBtn = button("Голос Gemini: " + GeminiTtsPlayer.getVoice(this), null);
        gemVoiceBtn.setOnClickListener(v -> {
            String nextVoice = GeminiTtsPlayer.cycleVoice(this);
            gemVoiceBtn.setText("Голос Gemini: " + nextVoice);
        });
        add(box, gemVoiceBtn, -1, 6);
        add(box, label("Использует ваш ключ Gemini. При ошибке сети или лимита автоматически переключается на системный голос.", 11, MUTED), -1, 2);
        add(box, label("Скорость речи (системный TTS)", 13, MUTED), -1, 4);
        SeekBar speed = new SeekBar(this);
        speed.setMax(100);
        speed.setProgress(Math.round((prefs.getFloat("rate", 1.0f) - 0.5f) * 100));
        add(box, speed, -1, 4);
        add(box, label("Высота голоса", 13, MUTED), -1, 6);
        SeekBar pitch = new SeekBar(this);
        pitch.setMax(100);
        pitch.setProgress(Math.round((prefs.getFloat("pitch", 0.85f) - 0.5f) * 100));
        add(box, pitch, -1, 4);
        add(box, button("Сохранить и проверить голос", v -> {
            prefs.edit()
                .putFloat("rate", 0.5f + speed.getProgress() / 100f)
                .putFloat("pitch", 0.5f + pitch.getProgress() / 100f)
                .apply();
            applyVoice();
            speak("Привет. Голосовой пульт AsterDroid готов к работе.");
        }), -1, 8);

        add(box, button("Забыть подключение", v ->
            new AlertDialog.Builder(this)
                .setTitle("Удалить данные подключения?")
                .setMessage("Токен будет удалён из памяти приложения.")
                .setPositiveButton("Удалить", (d, w) -> { vault.clear(); check(); })
                .setNegativeButton("Назад", null).show()
        ), -1, 10);

        add(box, label("Голосовой мост • AsterDroid (127.0.0.1:8766)", 11, MUTED), -1, 10);

        ScrollView sv = new ScrollView(this);
        sv.addView(box);
        AlertDialog dialog = new AlertDialog.Builder(this)
            .setTitle("Настройки AsterDroid Voice")
            .setView(sv)
            .setNegativeButton("Закрыть", null)
            .create();

        connect.setOnClickListener(v -> {
            String value = code.getText().toString().trim();
            if (!value.matches("[0-9]{6}")) { toast("Введите 6 цифр"); return; }
            code.setText("");
            dialog.dismiss();
            pair(value);
        });
        dialog.setOnDismissListener(d -> code.setText(""));
        if (dialog.getWindow() != null) dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        dialog.show();
    }

    @Override
    protected void onResume() {
        super.onResume();
        inForeground = true;
        micActive = true;
        WakeService.stopOverlayDialog();
        if (core != null) core.animateCore(true);
        refreshBgUi();
        renderChat();
        if (wakePending) micHandler.postDelayed(this::triggerWakeGreeting, 180);
    }

    @Override
    protected void onPause() {
        inForeground = false;
        micActive = false;
        dialogMode = false;
        dialogSilentRetries = 0;
        if (listening || micPending) {
            cancelMic();
            state("Готов к работе", CYAN, 0.2f);
        }
        if (core != null) core.animateCore(false);
        if (WakeService.running) {
            micHandler.postDelayed(() -> {
                if (!micActive && WakeService.running) WakeService.resumeMic();
            }, 400);
        }
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        generation++;
        whisperCancel.set(true);
        agentCancel.set(true);
        Bridge.abortActive();
        try {
            unregisterReceiver(wakeStatusReceiver);
            unregisterReceiver(wakeUiReceiver);
            unregisterReceiver(chatUpdatedReceiver);
        } catch (Exception ignored) {}
        micHandler.removeCallbacksAndMessages(null);
        cancelMic();
        releaseRecognizer();
        GeminiTtsPlayer.stop();
        if (tts != null) { tts.stop(); tts.shutdown(); }
        pool.shutdownNow();
        super.onDestroy();
    }
}
