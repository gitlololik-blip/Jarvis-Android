package com.jarvis.voice;

import android.content.Context;
import android.media.AudioManager;
import android.os.BatteryManager;
import android.os.SystemClock;
import android.view.KeyEvent;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Pure AsterDroid Voice command router.
 * Zero-token instant local shortcuts handle media playback, volume, clock/battery,
 * screen lock/unlock, stop/cancel, and link checks. Everything else goes straight
 * to AsterDroid (127.0.0.1:8766) with zero artificial lockscreen blocks.
 */
public class CommandRouter {
    public enum Type {
        SPEAK,
        END_DIALOG,
        OPEN_FULL_APP,
        CHECK_LINK,
        MEDIA_NEXT,
        MEDIA_PREV,
        MEDIA_PAUSE,
        MEDIA_PLAY,
        VOLUME_UP,
        VOLUME_DOWN,
        LOCK_SCREEN,
        UNLOCK_SCREEN,
        ASK_ASTERDROID
    }

    public static class Action {
        public final Type type;
        public final String arg;

        public Action(Type type, String arg) {
            this.type = type;
            this.arg = arg == null ? "" : arg;
        }
    }

    public static final Locale RU = new Locale("ru", "RU");

    private static final String WAKE_PREFIX =
        "^(?:астер|астор|астра|астр|aster|арвис|джарвис|джорвис)(?:\\s+|$)";

    public static String norm(String s) {
        if (s == null) return "";
        return s.toLowerCase(RU)
            .replace('ё', 'е')
            .replaceAll("[^\\p{L}\\p{N} ]", " ")
            .replaceAll("\\s+", " ")
            .trim();
    }

    public static String stripWake(String raw) {
        return norm(raw).replaceFirst(WAKE_PREFIX, "").trim();
    }

    public static String stripWakePreserveCase(String raw) {
        if (raw == null) return "";
        String cleaned = raw.trim().replaceFirst(
            "^(?iu)(?:астер|астор|астра|астр|aster|арвис|джарвис|джорвис)[\\s,!.:;\\-]+",
            ""
        ).trim();
        return cleaned.isEmpty() ? raw.trim() : cleaned;
    }

    public static Action routeAsterDroid(Context c, String raw) {
        String text = stripWake(raw);
        if (text.isEmpty()) return new Action(Type.SPEAK, "");

        if (text.matches("хватит|достаточно|хватит слушать|выключись|отбой|остановись|стоп|замолчи|тишина|отмена|отмени")) {
            return new Action(Type.END_DIALOG, "");
        }
        if (text.matches("проверь связь|проверь подключение")) {
            return new Action(Type.CHECK_LINK, "");
        }
        if (text.matches("открой пульт|открой приложение астер|открой астер|покажи астер|разверни астер")) {
            return new Action(Type.OPEN_FULL_APP, "");
        }

        // Zero-token clock / date / battery
        if (text.matches("сколько времени|который час|время|сколько сейчас времени|назови время")) {
            String time = new SimpleDateFormat("HH:mm", RU).format(new Date());
            return new Action(Type.SPEAK, "Сейчас " + time + ".");
        }
        if (text.matches("какая сегодня дата|какое сегодня число|сегодняшняя дата|дата|какой сегодня день|какой сегодня день недели")) {
            String date = new SimpleDateFormat("EEEE, d MMMM yyyy", RU).format(new Date());
            return new Action(Type.SPEAK, "Сегодня " + date + " года.");
        }
        if (text.matches("заряд|какой заряд|сколько заряда|уровень заряда|сколько процентов|какой заряд батареи|сколько осталось заряда")) {
            BatteryManager bm = (BatteryManager) c.getSystemService(Context.BATTERY_SERVICE);
            int p = bm != null ? bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) : -1;
            return new Action(
                Type.SPEAK,
                p >= 0 && p <= 100 ? "Заряд батареи " + p + " процентов." : "Не удалось определить заряд."
            );
        }

        // Zero-token media playback shortcuts (without hijacking specific song/app queries)
        if (text.matches("^(?:поменяй|смени|переключи|перелистни|пропусти|скипни|включи|поставь|дай)?\\s*(?:пожалуйста\\s+)?(?:следующ\\p{L}*|друг\\p{L}*)\\s*(?:музык\\p{L}*|трек\\p{L}*|песн\\p{L}*|аудио)?$")
            || text.matches("^(?:поменяй|смени|переключи|перелистни)\\s+(?:пожалуйста\\s+)?(?:музык\\p{L}*|трек\\p{L}*|песн\\p{L}*)$")
            || text.matches("^(?:дальше|скип|скипни|пропусти|следующий|следующую|следующая)(?:\\s+(?:трек|песню|музыку))?$")) {
            return new Action(Type.MEDIA_NEXT, "");
        }
        if (text.matches("^(?:верни|включи|поставь|переключи|перелистни)?\\s*(?:пожалуйста\\s+)?(?:прошл\\p{L}*|предыдущ\\p{L}*|прежн\\p{L}*)\\s*(?:музык\\p{L}*|трек\\p{L}*|песн\\p{L}*)?$")
            || text.matches("^(?:верни|назад)\\s+(?:музык\\p{L}*|трек\\p{L}*|песн\\p{L}*)$")) {
            return new Action(Type.MEDIA_PREV, "");
        }
        if (text.matches("^(?:поставь\\s+(?:музыку\\s+)?на\\s+паузу|пауза|останови\\s+(?:музыку|трек|песню)|выключи\\s+(?:музыку|трек|песню)|приостанови\\s+(?:музыку|трек|песню)|музыка\\s+пауза)$")) {
            return new Action(Type.MEDIA_PAUSE, "");
        }
        if (text.matches("^(?:продолжи|возобнови|включи|поставь|запусти)\\s+(?:пожалуйста\\s+)?(?:музык\\p{L}*|трек|песню|воспроизведение)$")
            || text.matches("^(?:играй|плей|продолжи|возобнови|музыка\\s+играй)$")) {
            return new Action(Type.MEDIA_PLAY, "");
        }

        // Zero-token media volume
        if (text.matches("^(?:громче|погромче|сделай\\s+громче|прибавь\\s+(?:звук|громкость)|увеличь\\s+(?:звук|громкость))$")) {
            return new Action(Type.VOLUME_UP, "");
        }
        if (text.matches("^(?:тише|потише|сделай\\s+тише|убавь\\s+(?:звук|громкость)|уменьши\\s+(?:звук|громкость))$")) {
            return new Action(Type.VOLUME_DOWN, "");
        }

        // Lock & unlock shortcuts (checked regardless of current lock state; compound queries go to AsterDroid)
        if (text.matches("^(?:пожалуйста\\s+)?(?:выключи|заблокируй|закрой|погаси|выруби)\\s+(?:мне\\s+)?(?:экран|телефон)(?:\\s+пожалуйста)?$")
            || text.matches("блокировка экрана|усыпи телефон")) {
            return new Action(Type.LOCK_SCREEN, raw);
        }
        if (text.matches("^(?:пожалуйста\\s+)?(?:(?:включи|открой|разбуди)\\s+и\\s+)?(?:разблокир\\p{L}*|разбакир\\p{L}*|разблоч\\p{L}*|отблокир\\p{L}*)(?:\\s+(?:мне\\s+)?(?:экран|телефон))?(?:\\s+пожалуйста)?$")
            || text.matches("^(?:пожалуйста\\s+)?(?:открой|включи|разбуди)\\s+(?:мне\\s+)?(?:экран|телефон)(?:\\s+пожалуйста)?$")
            || text.matches("^(?:пожалуйста\\s+)?сними\\s+блокиров\\p{L}*(?:\\s+(?:экрана|телефона))?(?:\\s+пожалуйста)?$")) {
            return new Action(Type.UNLOCK_SCREEN, raw);
        }

        // Everything else goes straight to AsterDroid (127.0.0.1:8766)
        return new Action(Type.ASK_ASTERDROID, raw);
    }

    public static void dispatchMediaKey(Context c, int keyCode) {
        AudioManager am = (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) return;
        long now = SystemClock.uptimeMillis();
        am.dispatchMediaKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0));
        am.dispatchMediaKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0));
    }

    public static void adjustVolume(Context c, boolean up) {
        AudioManager am = (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) return;
        int dir = up ? AudioManager.ADJUST_RAISE : AudioManager.ADJUST_LOWER;
        am.adjustStreamVolume(AudioManager.STREAM_MUSIC, dir, AudioManager.FLAG_SHOW_UI);
        am.adjustStreamVolume(AudioManager.STREAM_MUSIC, dir, 0);
    }
}
