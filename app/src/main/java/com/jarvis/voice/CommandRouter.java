package com.jarvis.voice;

import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.media.AudioManager;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.KeyEvent;

import java.text.SimpleDateFormat;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class CommandRouter {
    public enum Type {
        SPEAK,
        END_DIALOG,
        STOP,
        OPEN_FULL_APP,
        OPEN_SETTINGS,
        OPEN_APP,
        YOUTUBE_SEARCH,
        WEB_SEARCH,
        MEDIA_NEXT,
        MEDIA_PREV,
        MEDIA_PAUSE,
        MEDIA_PLAY,
        CHECK_LINK,
        ACC_BACK,
        ACC_HOME,
        ACC_RECENTS,
        ACC_NOTIFICATIONS,
        ACC_SCROLL_DOWN,
        ACC_SCROLL_UP,
        ACC_TAP,
        ACC_TYPE,
        ACC_READ_AND_ASK,
        ACC_LOCK_SCREEN,
        UNLOCK_SCREEN,
        AGENT_TASK,
        ASK_AI
    }

    public static class Action {
        public final Type type;
        public final String arg;
        public final boolean allowedWhenLocked;

        public Action(Type type, String arg, boolean allowedWhenLocked) {
            this.type = type;
            this.arg = arg == null ? "" : arg;
            this.allowedWhenLocked = allowedWhenLocked;
        }
    }

    public static class PartialHit {
        public final String key;
        public final String prefix;
        public PartialHit(String key, String prefix) {
            this.key = key;
            this.prefix = prefix;
        }
    }

    public static final Locale RU = new Locale("ru", "RU");

    private static final String WAKE_PREFIX = "^(?:астер|астор|астр|aster|арвис|джарвис|джорвис)(?:\\s+|$)";
    private static final String OPEN_VERBS =
        "открой|открою|откроешь|открывай|открыть|запусти|запущу|запускай|включи|включу|зайди в|заходи в";

    private static final Pattern YT_SEARCH_FULL = Pattern.compile(
        "^(?:(?:зайди|заходи|открой|открою|перейди|про|в)\\s+(?:в\\s+|на\\s+)?)?" +
        "(?:ютуб|ютюб|ютубчик|youtube)\\s+(?:и\\s+)?" +
        "(?:найди|поищи|напиши в поисковике|введи в поиске|вбей в поиске|напиши в поиске|поиск|включи)\\s+" +
        "(?:(?:мне|видео|ролик)\\s+)?(.+)$"
    );
    private static final Pattern YT_SEARCH_IN = Pattern.compile(
        "^(?:найди|поищи|поиск|включи|напиши в поисковике|введи в поиске|напиши в поиске)\\s+" +
        "(?:в\\s+|на\\s+)(?:ютубе|ютуб|ютюбе|ютюб|youtube)\\s+(?:(?:мне|видео|ролик)\\s+)?(.+)$"
    );
    private static final Pattern YT_SEARCH_END = Pattern.compile(
        "^(?:найди|поищи)\\s+(?:(?:мне|видео|ролик)\\s+)?(.+?)\\s+(?:в\\s+|на\\s+)(?:ютубе|ютуб|ютюбе|ютюб|youtube)$"
    );
    private static final Pattern WEB_SEARCH = Pattern.compile(
        "^(?:погугли|найди в гугле|поищи в гугле|найди в интернете|поищи в интернете|найди в браузере|в гугле найди)\\s+(.+)$"
    );
    private static final Pattern SEARCH_BOX = Pattern.compile(
        "^(?:напиши|вбей|введи|впиши|поищи|найди)\\s+в\\s+(?:поисковике|поиске|строке поиска)\\s+(.+)$"
    );
    private static final Pattern OPEN_CMD = Pattern.compile(
        "^(?:" + OPEN_VERBS + ")\\s+(?:(?:приложение|программу)\\s+)?(.+)$"
    );

    private static final Map<String, String> ALIASES = new HashMap<>();
    private static final Map<String, String[]> KNOWN_PACKAGES = new HashMap<>();
    private static final Set<String> PARTIAL_KEYS = new HashSet<>();

    static {
        ALIASES.put("телеграм", "telegram");
        ALIASES.put("телеграмм", "telegram");
        ALIASES.put("телега", "telegram");
        ALIASES.put("тг", "telegram");
        ALIASES.put("вконтакте", "vk");
        ALIASES.put("вк", "vk");
        ALIASES.put("ютуб", "youtube");
        ALIASES.put("ютюб", "youtube");
        ALIASES.put("ютубчик", "youtube");
        ALIASES.put("ватсап", "whatsapp");
        ALIASES.put("ватсапп", "whatsapp");
        ALIASES.put("инстаграм", "instagram");
        ALIASES.put("инста", "instagram");
        ALIASES.put("тикток", "tiktok");
        ALIASES.put("тик ток", "tiktok");
        ALIASES.put("хром", "chrome");
        ALIASES.put("chrom", "chrome");
        ALIASES.put("chrome", "chrome");
        ALIASES.put("гугл хром", "chrome");
        ALIASES.put("google chrome", "chrome");
        ALIASES.put("браузер", "chrome");
        ALIASES.put("твиттер", "twitter");
        ALIASES.put("твитер", "twitter");
        ALIASES.put("twitter", "twitter");
        ALIASES.put("икс", "twitter");
        ALIASES.put("калькулятор", "calculator");
        ALIASES.put("кальк", "calculator");
        ALIASES.put("спотифай", "spotify");
        ALIASES.put("spotify", "spotify");
        ALIASES.put("яндекс музыка", "yandexmusic");

        KNOWN_PACKAGES.put("telegram", new String[]{"org.telegram.messenger"});
        KNOWN_PACKAGES.put("vk", new String[]{"com.vkontakte.android"});
        KNOWN_PACKAGES.put("youtube", new String[]{"com.google.android.youtube"});
        KNOWN_PACKAGES.put("chrome", new String[]{"com.android.chrome"});
        KNOWN_PACKAGES.put("twitter", new String[]{"com.twitter.android"});
        KNOWN_PACKAGES.put("whatsapp", new String[]{"com.whatsapp"});
        KNOWN_PACKAGES.put("instagram", new String[]{"com.instagram.android"});
        KNOWN_PACKAGES.put("tiktok", new String[]{"com.zhiliaoapp.musically", "com.ss.android.ugc.trill"});
        KNOWN_PACKAGES.put("spotify", new String[]{"com.spotify.music"});
        KNOWN_PACKAGES.put("yandexmusic", new String[]{"ru.yandex.music"});
        KNOWN_PACKAGES.put("calculator", new String[]{
            "com.oneplus.calculator",
            "com.coloros.calculator",
            "com.google.android.calculator",
            "com.android.calculator2"
        });

        PARTIAL_KEYS.addAll(ALIASES.keySet());
        PARTIAL_KEYS.add("настройки");
        PARTIAL_KEYS.remove("х");
        PARTIAL_KEYS.remove("тик ток");
        PARTIAL_KEYS.remove("гугл хром");
        PARTIAL_KEYS.remove("google chrome");
        PARTIAL_KEYS.remove("яндекс музыка");
    }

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

    public static PartialHit findPartialApp(String partialRaw) {
        String text = stripWake(partialRaw);
        // If user is already phrasing a search query, wait for full query instead of bare app open
        if (text.contains("найди") || text.contains("поищи") || text.contains("поиск")) return null;

        Matcher m = OPEN_CMD.matcher(text);
        if (!m.matches()) return null;
        String body = m.group(1);
        if (body == null || body.isEmpty()) return null;
        // Skip music-play commands like "включи музыку"
        if (body.startsWith("музык") || body.startsWith("трек") || body.startsWith("песн")) return null;

        String[] parts = body.split("\\s+");
        String first = parts[0];
        String two = parts.length >= 2 ? parts[0] + " " + parts[1] : "";

        String hit = null;
        if ("гугл хром".equals(two) || "google chrome".equals(two) || "яндекс музыка".equals(two) || "тик ток".equals(two)) {
            hit = two;
        } else if (PARTIAL_KEYS.contains(first)) {
            hit = first;
        }
        if (hit == null) return null;

        int idx = text.indexOf(hit);
        String prefix = idx >= 0 ? text.substring(0, idx + hit.length()) : text;
        return new PartialHit(hit, prefix);
    }

    /**
     * Pure voice-bridge routing for AsterDroid (127.0.0.1:8766):
     * When unlocked, forwards EVERY command straight to AsterDroid without local Jarvis
     * hijacks (except stop/cancel/link/open-remote). When locked, allows safe clock/battery/media
     * queries or optional experimental PIN unlock.
     */
    public static Action routeVoiceBridge(Context c, String raw, boolean locked) {
        String text = stripWake(raw);
        if (text.isEmpty()) return new Action(Type.SPEAK, "", true);

        if (text.matches("хватит|достаточно|хватит слушать|выключись|отбой|остановись|стоп|замолчи|тишина|отмена|отмени")) {
            return new Action(Type.END_DIALOG, "", true);
        }
        if (text.matches("проверь связь|проверь подключение")) {
            return new Action(Type.CHECK_LINK, "", true);
        }
        if (text.matches("открой пульт|открой приложение астер|открой астер|покажи астер|разверни астер")) {
            return new Action(Type.OPEN_FULL_APP, "", false);
        }

        if (locked) {
            if (text.matches("сколько времени|который час|время|сколько сейчас времени|назови время")) {
                String time = new SimpleDateFormat("HH:mm", RU).format(new Date());
                return new Action(Type.SPEAK, "Сейчас " + time + ".", true);
            }
            if (text.matches("какая сегодня дата|какое сегодня число|сегодняшняя дата|дата|какой сегодня день|какой сегодня день недели")) {
                String date = new SimpleDateFormat("EEEE, d MMMM yyyy", RU).format(new Date());
                return new Action(Type.SPEAK, "Сегодня " + date + " года.", true);
            }
            if (text.matches("заряд|какой заряд|сколько заряда|уровень заряда|сколько процентов|какой заряд батареи|сколько осталось заряда")) {
                BatteryManager bm = (BatteryManager) c.getSystemService(Context.BATTERY_SERVICE);
                int p = bm != null ? bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) : -1;
                return new Action(Type.SPEAK,
                    p >= 0 && p <= 100 ? "Заряд батареи " + p + " процентов." : "Не удалось определить заряд.",
                    true);
            }
            if (text.matches("другую музыку|следующую музыку|следующая музыка|следующий трек|следующую песню|следующая песня|перелистни музыку|перелистни песню|перелистни трек|переключи музыку|переключи трек|переключи песню|дальше музыку|дальше трек|скипни|пропусти песню|пропусти трек|следующий")) {
                return new Action(Type.MEDIA_NEXT, "", true);
            }
            if (text.matches("прошлую музыку|предыдущую музыку|предыдущий трек|предыдущую песню|прошлую песню|прошлый трек|верни прошлую|верни песню|верни трек|предыдущий|прошлую|назад музыку|прошлый")) {
                return new Action(Type.MEDIA_PREV, "", true);
            }
            if (text.matches("пауза|поставь на паузу|останови музыку|выключи музыку|музыка пауза|приостанови музыку")) {
                return new Action(Type.MEDIA_PAUSE, "", true);
            }
            if (text.matches(".*(?:разблокир|разбакир|разблоч)\\p{L}*.*")
                || text.matches(".*(?:открой|включи)\\s+(?:мне\\s+)?(?:экран|телефон).*")
                || text.matches(".*сними\\s+блок\\p{L}*.*")) {
                return new Action(Type.UNLOCK_SCREEN, "", true);
            }
        }

        return new Action(Type.ASK_AI, raw, false);
    }

    public static Action route(Context c, String raw, String lastPartialApp) {
        String text = stripWake(raw);
        if (text.isEmpty()) return new Action(Type.SPEAK, "Слушаю, сэр.", true);

        // If user continued speaking right after streaming-opening YouTube: "найди ..."
        if (lastPartialApp != null && isYouTubeKey(lastPartialApp)) {
            Matcher ym = Pattern.compile("^(?:найди|поищи|напиши в поисковике|введи в поиске|вбей в поиске)\\s+(?:(?:мне|видео|ролик)\\s+)?(.+)$").matcher(text);
            if (ym.matches()) {
                return new Action(Type.YOUTUBE_SEARCH, ym.group(1).trim(), false);
            }
        }

        if (text.matches("хватит|достаточно|хватит слушать|выключись|отбой|остановись|стоп|замолчи|тишина")) {
            return new Action(Type.END_DIALOG, "", true);
        }
        if (text.matches("пока|до свидания|спокойной ночи")) {
            return new Action(Type.STOP, "До встречи, сэр.", true);
        }
        if (text.matches("привет|здравствуй|здравствуйте|добрый день|доброе утро|добрый вечер")) {
            return new Action(Type.SPEAK, "Здравствуйте, сэр. Чем помочь?", true);
        }
        if (text.matches("как ты|как дела|как у тебя дела|как жизнь")) {
            return new Action(Type.SPEAK, "Все системы работают штатно, сэр.", true);
        }
        if (text.matches("кто ты|как тебя зовут|представься")) {
            return new Action(Type.SPEAK, "Я Астер, ваш голосовой помощник.", true);
        }
        if (text.matches("спасибо|благодарю|спасибо тебе")) {
            return new Action(Type.SPEAK, "Всегда к вашим услугам, сэр.", true);
        }
        if (text.matches("сколько времени|который час|время|сколько сейчас времени|назови время")) {
            String time = new SimpleDateFormat("HH:mm", RU).format(new Date());
            return new Action(Type.SPEAK, "Сэр, сейчас " + time + ".", true);
        }
        if (text.matches("какая сегодня дата|какое сегодня число|сегодняшняя дата|дата|какой сегодня день|какой сегодня день недели")) {
            String date = new SimpleDateFormat("EEEE, d MMMM yyyy", RU).format(new Date());
            return new Action(Type.SPEAK, "Сэр, сегодня " + date + " года.", true);
        }
        if (text.matches("заряд|какой заряд|сколько заряда|уровень заряда|сколько процентов|какой заряд батареи|сколько осталось заряда")) {
            BatteryManager bm = (BatteryManager) c.getSystemService(Context.BATTERY_SERVICE);
            int p = bm != null ? bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) : -1;
            return new Action(Type.SPEAK,
                p >= 0 && p <= 100 ? "Сэр, заряд батареи " + p + " процентов." : "Не удалось определить заряд.",
                true);
        }
        if (text.matches("проверь связь|проверь подключение")) {
            return new Action(Type.CHECK_LINK, "", true);
        }
        if (text.matches("открой астер|покажи астер|разверни астер|открой приложение астер")) {
            return new Action(Type.OPEN_FULL_APP, "", false);
        }

        // Media controls (instant, work on locked screen)
        if (text.matches("другую музыку|следующую музыку|следующая музыка|следующий трек|следующую песню|следующая песня|перелистни музыку|перелистни песню|перелистни трек|переключи музыку|переключи трек|переключи песню|дальше музыку|дальше трек|скипни|пропусти песню|пропусти трек|следующий")) {
            return new Action(Type.MEDIA_NEXT, "", true);
        }
        if (text.matches("прошлую музыку|предыдущую музыку|предыдущий трек|предыдущую песню|прошлую песню|прошлый трек|верни прошлую|верни песню|верни трек|предыдущий|прошлую|назад музыку|прошлый")) {
            return new Action(Type.MEDIA_PREV, "", true);
        }
        if (text.matches("пауза|поставь на паузу|останови музыку|выключи музыку|музыка пауза|приостанови музыку")) {
            return new Action(Type.MEDIA_PAUSE, "", true);
        }
        if (text.matches("продолжи музыку|включи музыку|поставь музыку|запусти музыку|играй|продолжи|плей|музыка играй")) {
            return new Action(Type.MEDIA_PLAY, "", true);
        }

        // YouTube search (must run before generic open-app)
        Matcher yt1 = YT_SEARCH_FULL.matcher(text);
        if (yt1.matches()) {
            return new Action(Type.YOUTUBE_SEARCH, cleanQuery(yt1.group(1)), false);
        }
        Matcher yt2 = YT_SEARCH_IN.matcher(text);
        if (yt2.matches()) {
            return new Action(Type.YOUTUBE_SEARCH, cleanQuery(yt2.group(1)), false);
        }
        Matcher yt3 = YT_SEARCH_END.matcher(text);
        if (yt3.matches()) {
            return new Action(Type.YOUTUBE_SEARCH, cleanQuery(yt3.group(1)), false);
        }

        // Web search
        Matcher wm = WEB_SEARCH.matcher(text);
        if (wm.matches()) {
            return new Action(Type.WEB_SEARCH, cleanQuery(wm.group(1)), false);
        }

        // "напиши в поисковике ..." -> YouTube search if recent chat mentioned YouTube, else web search
        Matcher sbm = SEARCH_BOX.matcher(text);
        if (sbm.matches()) {
            String q = cleanQuery(sbm.group(1));
            if (recentMentionsYouTube()) {
                return new Action(Type.YOUTUBE_SEARCH, q, false);
            }
            return new Action(Type.WEB_SEARCH, q, false);
        }

        // Lock / turn off screen (tolerates polite/extra words)
        if (text.matches(".*(?:выключи|заблокируй|закрой|погаси|выруби)\\s+(?:мне\\s+)?(?:экран|телефон).*")
            || text.matches("блокировка экрана|усыпи телефон")) {
            return new Action(Type.ACC_LOCK_SCREEN, "", false);
        }

        // Experimental local-only PIN unlock (tolerates STT typos like "разбакируй" and extra words)
        if (text.matches(".*(?:разблокир|разбакир|разблоч)\\p{L}*.*")
            || text.matches(".*(?:открой|включи)\\s+(?:мне\\s+)?(?:экран|телефон).*")
            || text.matches(".*сними\\s+блок\\p{L}*.*")) {
            return new Action(Type.UNLOCK_SCREEN, "", true);
        }

        // Multi-step phone agent task (e.g. "зайди в телеграм и напиши...", "напиши ... в ...")
        if (text.matches("^(?:агент|выполни|сделай)\\s+.+")
            || text.matches("^(?:зайди|заходи|открой|открою)\\s+(?:в\\s+|на\\s+)?.+\\s+и\\s+(?:напиши|отправь|найди|нажми|впиши|введи|открой|зайди|прочитай|выключи|включи|поставь).*")
            || text.matches("^(?:напиши|отправь сообщение)\\s+.+\\s+(?:в|через)\\s+.+")) {
            return new Action(Type.AGENT_TASK, raw, false);
        }

        // Accessibility screen-control commands (requires AsterAccessibilityService enabled)
        if (text.matches("назад|вернись|вернись назад|кнопка назад")) {
            return new Action(Type.ACC_BACK, "", false);
        }
        if (text.matches("домой|на главный экран|на главную|сверни|сверни приложение")) {
            return new Action(Type.ACC_HOME, "", false);
        }
        if (text.matches("недавние|недавние приложения|открой недавние|список приложений")) {
            return new Action(Type.ACC_RECENTS, "", false);
        }
        if (text.matches("шторка|открой шторку|уведомления|покажи уведомления|открой уведомления")) {
            return new Action(Type.ACC_NOTIFICATIONS, "", false);
        }
        if (text.matches("листай вниз|прокрути вниз|скролль вниз|пролистай вниз|вниз|ниже")) {
            return new Action(Type.ACC_SCROLL_DOWN, "", false);
        }
        if (text.matches("листай вверх|прокрути вверх|скролль вверх|пролистай вверх|вверх|выше")) {
            return new Action(Type.ACC_SCROLL_UP, "", false);
        }
        if (text.matches("что на экране|прочитай экран|опиши экран|посмотри на экран|что тут написано|реши задачу на экране|реши что на экране|помоги с тем что на экране|помоги с экраном|объясни что на экране")) {
            return new Action(Type.ACC_READ_AND_ASK, raw, false);
        }
        Matcher tapM = Pattern.compile("^(?:нажми|кликни|тапни|выбери|нажать)\\s+(?:на\\s+)?(?:кнопку\\s+)?(.+)$").matcher(text);
        if (tapM.matches()) {
            return new Action(Type.ACC_TAP, cleanQuery(tapM.group(1)), false);
        }
        String rawNoWake = raw.trim().replaceFirst("^(?i)(?:астер|астор|астр|aster|арвис|джарвис)[\\s,!.:;]*", "").trim();
        Matcher typeM = Pattern.compile("^(?i)(?:напечатай|впиши|введи|напиши в поле|вставь)\\s+(.+)$").matcher(rawNoWake);
        if (typeM.matches()) {
            return new Action(Type.ACC_TYPE, typeM.group(1).trim(), false);
        }

        // Open app / settings (if text looks like a compound phrase without search, still open app)
        Matcher om = OPEN_CMD.matcher(text);
        if (om.matches()) {
            String name = om.group(1).replaceFirst("\\s+пожалуйста$", "").trim();
            // Do not hijack complex natural requests like "открой дверь в космос" -> wait, try known apps or exact title!
            if (name.equals("настройки") || name.equals("настройки телефона")) {
                return new Action(Type.OPEN_SETTINGS, "", false);
            }
            if (!name.isEmpty()) {
                return new Action(Type.OPEN_APP, name, false);
            }
        }

        return new Action(Type.ASK_AI, raw, false);
    }

    private static boolean isYouTubeKey(String key) {
        String k = norm(key);
        return "youtube".equals(k) || "ютуб".equals(k) || "ютюб".equals(k) || "ютубчик".equals(k);
    }

    private static boolean recentMentionsYouTube() {
        List<ChatMemory.Message> hist = ChatMemory.snapshot();
        int start = Math.max(0, hist.size() - 4);
        for (int i = hist.size() - 1; i >= start; i--) {
            String t = hist.get(i).text == null ? "" : hist.get(i).text.toLowerCase(RU);
            if (t.contains("youtube") || t.contains("ютуб") || t.contains("ютюб")) {
                return true;
            }
        }
        return false;
    }

    private static String cleanQuery(String q) {
        if (q == null) return "";
        return q.replaceFirst("\\s+пожалуйста$", "").trim();
    }

    public static void dispatchMediaKey(Context c, int keyCode) {
        AudioManager am = (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) return;
        long now = SystemClock.uptimeMillis();
        am.dispatchMediaKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0));
        am.dispatchMediaKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0));
    }

    public static boolean openSettings(Context c) {
        try {
            Intent i = new Intent(Settings.ACTION_SETTINGS);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            c.startActivity(i);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    public static boolean searchYouTube(Context c, String query) {
        if (query == null || query.trim().isEmpty()) return false;
        try {
            Intent i = new Intent(Intent.ACTION_SEARCH);
            i.setPackage("com.google.android.youtube");
            i.putExtra("query", query.trim());
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            c.startActivity(i);
            return true;
        } catch (Exception ignored) {}
        Uri uri = Uri.parse("https://www.youtube.com/results?search_query=" + Uri.encode(query.trim()));
        try {
            Intent i = new Intent(Intent.ACTION_VIEW, uri);
            i.setPackage("com.google.android.youtube");
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            c.startActivity(i);
            return true;
        } catch (Exception ignored) {}
        try {
            Intent i = new Intent(Intent.ACTION_VIEW, uri);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            c.startActivity(i);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    public static boolean searchWeb(Context c, String query) {
        if (query == null || query.trim().isEmpty()) return false;
        try {
            Uri uri = Uri.parse("https://www.google.com/search?q=" + Uri.encode(query.trim()));
            Intent i = new Intent(Intent.ACTION_VIEW, uri);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            c.startActivity(i);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    public static List<ResolveInfo> findApps(Context c, String rawName) {
        String name = norm(rawName);
        String target = ALIASES.getOrDefault(name, name);
        Intent q = new Intent(Intent.ACTION_MAIN);
        q.addCategory(Intent.CATEGORY_LAUNCHER);
        PackageManager pm = c.getPackageManager();
        List<ResolveInfo> pkgM = new ArrayList<>();
        List<ResolveInfo> titleM = new ArrayList<>();
        String[] pref = KNOWN_PACKAGES.get(target);
        for (ResolveInfo info : pm.queryIntentActivities(q, 0)) {
            String pkg = info.activityInfo.packageName;
            if (pkg.equals(c.getPackageName())) continue;
            if (pref != null) {
                for (String p : pref) {
                    if (pkg.equals(p)) {
                        pkgM.add(info);
                        break;
                    }
                }
            }
            String title = norm(info.loadLabel(pm).toString());
            if (title.equals(target) || title.equals(name)) {
                titleM.add(info);
            }
        }
        return !pkgM.isEmpty() ? pkgM : titleM;
    }

    public static boolean launchInfo(Context c, ResolveInfo info) {
        try {
            Intent i = new Intent(Intent.ACTION_MAIN);
            i.addCategory(Intent.CATEGORY_LAUNCHER);
            i.setComponent(new ComponentName(info.activityInfo.packageName, info.activityInfo.name));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            c.startActivity(i);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    public static boolean openAppUi(Context c, String name, Runnable onLaunched, Runnable onMissing) {
        List<ResolveInfo> m = findApps(c, name);
        if (m.isEmpty()) {
            onMissing.run();
            return false;
        }
        if (m.size() == 1) {
            if (launchInfo(c, m.get(0))) {
                onLaunched.run();
                return true;
            }
            onMissing.run();
            return false;
        }
        PackageManager pm = c.getPackageManager();
        String[] names = new String[m.size()];
        for (int i = 0; i < m.size(); i++) {
            names[i] = m.get(i).loadLabel(pm).toString() + "\n" + m.get(i).activityInfo.packageName;
        }
        new AlertDialog.Builder(c)
            .setTitle("Выберите приложение")
            .setItems(names, (d, idx) -> {
                if (launchInfo(c, m.get(idx))) onLaunched.run();
                else onMissing.run();
            })
            .show();
        return true;
    }
}
