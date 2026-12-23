package com.jarvis.voice;

import android.content.Context;
import android.content.pm.ResolveInfo;
import android.view.KeyEvent;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Unified multi-step on-device phone agent driven by the selected direct AI
 * (Gemini / Groq / OpenRouter) with real Android tools (apps, YouTube/web search,
 * media, files, contacts, dialer, and Accessibility screen control).
 */
public class PhoneAgent {
    public interface Listener {
        void onStep(String status);
        void onFinished(String message, boolean needsConfirm);
    }

    private static final int MAX_STEPS = 8;
    private static final int MAX_HISTORY_MSGS = 6;

    private static final String SYSTEM_PROMPT =
        "Ты — Астер, живой и умный Android-агент с доступом к инструментам телефона.\n" +
        "Тебе даётся сообщение пользователя, недавний контекст чата, состояние экрана (если доступно) и прошлые шаги.\n" +
        "Верни СТРОГО один JSON-объект (без пояснений и markdown) с ОДНИМ действием:\n\n" +
        "ОТВЕТ БЕЗ ДЕЙСТВИЙ (для обычного разговора, советов, учёбы):\n" +
        "- {\"action\":\"reply\",\"message\":\"Краткий естественный ответ по-русски (1–4 предложения для обычных вопросов)\"}\n\n" +
        "ИНСТРУМЕНТЫ ТЕЛЕФОНА:\n" +
        "- {\"action\":\"open_app\",\"target\":\"telegram\"} (открыть приложение)\n" +
        "- {\"action\":\"search_youtube\",\"target\":\"запрос\"} (открыть поиск в YouTube)\n" +
        "- {\"action\":\"search_web\",\"target\":\"запрос\"} (открыть поиск в Google)\n" +
        "- {\"action\":\"media\",\"target\":\"next|prev|pause|play\"} (управление музыкой)\n" +
        "- {\"action\":\"find_files\",\"target\":\"часть имени файла\"} (поиск файлов на телефоне)\n" +
        "- {\"action\":\"find_contact\",\"target\":\"имя\"} (поиск контакта и номера)\n" +
        "- {\"action\":\"dial_number\",\"target\":\"+7999...\"} (открыть звонилку с номером — без автовызова)\n\n" +
        "УПРАВЛЕНИЕ ЭКРАНОМ (нужны спец. возможности):\n" +
        "- {\"action\":\"tap\",\"target\":\"текст кнопки или имени\"}\n" +
        "- {\"action\":\"type\",\"target\":\"текст для ввода в активное поле\"}\n" +
        "- {\"action\":\"scroll_down\"}\n" +
        "- {\"action\":\"scroll_up\"}\n" +
        "- {\"action\":\"back\"}\n" +
        "- {\"action\":\"home\"}\n" +
        "- {\"action\":\"recents\"}\n" +
        "- {\"action\":\"notifications\"}\n" +
        "- {\"action\":\"lock_screen\"}\n" +
        "- {\"action\":\"unlock_screen\"}\n\n" +
        "ЗАВЕРШЕНИЕ / ПОДТВЕРЖДЕНИЕ:\n" +
        "- {\"action\":\"ask_confirm\",\"message\":\"Короткий вопрос подтверждения пользователю\"}\n" +
        "- {\"action\":\"done\",\"message\":\"Короткий итог по-русски\"}\n\n" +
        "ПРАВИЛА:\n" +
        "1) НИКОГДА не говори «я не умею искать в YouTube / открывать приложения / вводить текст» — используй инструменты!\n" +
        "2) Если пользователь просто общается или спрашивает теорию — сразу верни reply.\n" +
        "3) НИКОГДА не нажимай сам кнопки отправки сообщений, звонка, удаления, покупки или оплаты. " +
        "Когда текст вписан или номер открыт — верни ask_confirm или done.\n" +
        "4) Для поиска в YouTube используй search_youtube; для поиска в Google — search_web; для ввода в уже открытое поле — type.\n" +
        "5) Не повторяй одно и то же действие бесконечно. Если не получается — верни done с честной причиной.";

    private static final String[] DANGEROUS_TAP_WORDS = new String[]{
        "отправить", "отправка", "send", "позвонить", "вызов", "call",
        "удалить", "удаление", "delete", "remove", "оплатить", "купить",
        "покупка", "pay", "buy", "перевести", "transfer"
    };

    public static void run(
        Context ctx,
        Vault vault,
        String goal,
        AtomicBoolean cancelled,
        Listener listener
    ) {
        if (DirectAiClient.PROV_ASTERDROID.equals(DirectAiClient.getProvider(ctx))) {
            listener.onFinished("Для пошаговых действий выберите Gemini, Groq или OpenRouter (с API-ключом) в ⚙ Настройках.", false);
            return;
        }

        List<String> stepHistory = new ArrayList<>();
        String chatCtx = buildChatContext(goal);

        for (int step = 1; step <= MAX_STEPS; step++) {
            if (cancelled.get()) {
                listener.onFinished("Остановлено, сэр.", false);
                return;
            }

            boolean accOn = AsterAccessibilityService.isEnabled();
            String screen = accOn ? AsterAccessibilityService.readScreenSummary() : "";
            if (!accOn) {
                screen = "(Спец. возможности выключены: доступны reply, open_app, search_youtube, search_web, media, find_files, find_contact, dial_number; действия по экрану недоступны.)";
            } else if (screen.isEmpty()) {
                screen = "(текст экрана пуст или недоступен)";
            }

            StringBuilder prompt = new StringBuilder();
            if (!chatCtx.isEmpty()) {
                prompt.append("Недавний контекст чата:\n").append(chatCtx).append("\n\n");
            }
            prompt.append("Текущий запрос пользователя: ").append(goal).append("\n");
            prompt.append("Шаг ").append(step).append(" из ").append(MAX_STEPS).append(".\n");
            if (!stepHistory.isEmpty()) {
                prompt.append("Результаты прошлых шагов:\n");
                for (String h : stepHistory) prompt.append("- ").append(h).append("\n");
            }
            prompt.append("\nТекущий экран:\n").append(screen);

            listener.onStep(step == 1 ? "Думаю…" : ("Думаю (шаг " + step + "/" + MAX_STEPS + ")…"));
            String raw;
            try {
                raw = DirectAiClient.askWithSystem(ctx, vault, SYSTEM_PROMPT, prompt.toString());
            } catch (Exception e) {
                listener.onFinished(e.getMessage() == null ? "Ошибка запроса к ИИ." : e.getMessage(), false);
                return;
            }

            if (cancelled.get()) {
                listener.onFinished("Остановлено, сэр.", false);
                return;
            }

            JSONObject cmd = parseJson(raw);
            if (cmd == null) {
                // If model answered with plain text instead of JSON, show it cleanly
                String cleaned = ChatMemory.cleanAiReply(raw);
                listener.onFinished(cleaned.isEmpty() ? "Не удалось понять ответ модели." : cleaned, false);
                return;
            }

            String action = cmd.optString("action", "").trim().toLowerCase(Locale.US);
            String target = cmd.optString("target", "").trim();
            String msg = cmd.optString("message", "").trim();

            if ("reply".equals(action) || "done".equals(action)) {
                listener.onFinished(msg.isEmpty() ? "Готово, сэр." : msg, false);
                return;
            }
            if ("ask_confirm".equals(action)) {
                listener.onFinished(msg.isEmpty() ? "Подтвердите действие на экране." : msg, true);
                return;
            }

            boolean ok = false;
            boolean waitLong = true;
            switch (action) {
                case "open_app": {
                    listener.onStep("Открываю " + target + "…");
                    List<ResolveInfo> apps = CommandRouter.findApps(ctx, target);
                    ok = !apps.isEmpty() && CommandRouter.launchInfo(ctx, apps.get(0));
                    stepHistory.add("open_app(" + target + ") -> " + (ok ? "открыто" : "не найдено"));
                    break;
                }
                case "search_youtube": {
                    listener.onStep("Ищу в YouTube: " + target);
                    ok = CommandRouter.searchYouTube(ctx, target);
                    stepHistory.add("search_youtube(" + target + ") -> " + (ok ? "открыто" : "ошибка"));
                    listener.onFinished(ok ? "Ищу в Ютубе: " + target : "Не удалось открыть поиск в Ютубе.", false);
                    return;
                }
                case "search_web": {
                    listener.onStep("Ищу в Google: " + target);
                    ok = CommandRouter.searchWeb(ctx, target);
                    stepHistory.add("search_web(" + target + ") -> " + (ok ? "открыто" : "ошибка"));
                    listener.onFinished(ok ? "Ищу: " + target : "Не удалось открыть поиск.", false);
                    return;
                }
                case "media": {
                    String m = target.toLowerCase(Locale.US);
                    if ("next".equals(m)) CommandRouter.dispatchMediaKey(ctx, KeyEvent.KEYCODE_MEDIA_NEXT);
                    else if ("prev".equals(m) || "previous".equals(m)) CommandRouter.dispatchMediaKey(ctx, KeyEvent.KEYCODE_MEDIA_PREVIOUS);
                    else if ("pause".equals(m)) CommandRouter.dispatchMediaKey(ctx, KeyEvent.KEYCODE_MEDIA_PAUSE);
                    else if ("play".equals(m)) CommandRouter.dispatchMediaKey(ctx, KeyEvent.KEYCODE_MEDIA_PLAY);
                    else {
                        stepHistory.add("media(" + target + ") -> неизвестная команда");
                        waitLong = false;
                        break;
                    }
                    listener.onFinished("Готово, сэр.", false);
                    return;
                }
                case "find_files": {
                    listener.onStep("Ищу файлы: " + target + "…");
                    String found = PhoneTools.findFiles(ctx, target);
                    stepHistory.add("find_files(" + target + ") -> " + found);
                    ok = true;
                    waitLong = false;
                    break;
                }
                case "find_contact": {
                    listener.onStep("Ищу контакт: " + target + "…");
                    String found = PhoneTools.findContacts(ctx, target);
                    stepHistory.add("find_contact(" + target + ") -> " + found);
                    ok = true;
                    waitLong = false;
                    break;
                }
                case "dial_number": {
                    listener.onStep("Открываю звонилку…");
                    ok = PhoneTools.openDialer(ctx, target);
                    if (ok) {
                        listener.onFinished("Открыл набор номера " + target + ". Нажмите вызов сами для подтверждения.", true);
                        return;
                    }
                    stepHistory.add("dial_number(" + target + ") -> не удалось");
                    waitLong = false;
                    break;
                }
                case "tap": {
                    if (!accOn) {
                        listener.onFinished("Чтобы нажимать на экран, включите «Aster — управление экраном» в ⚙ Настройках → Спец. возможности.", false);
                        return;
                    }
                    String low = target.toLowerCase(CommandRouter.RU);
                    for (String bad : DANGEROUS_TAP_WORDS) {
                        if (low.contains(bad)) {
                            listener.onFinished("Остановился перед кнопкой «" + target + "». Нажмите её сами для подтверждения.", true);
                            return;
                        }
                    }
                    listener.onStep("Нажимаю «" + target + "»…");
                    ok = AsterAccessibilityService.tapText(target);
                    stepHistory.add("tap(" + target + ") -> " + (ok ? "ok" : "не найдено"));
                    break;
                }
                case "type": {
                    if (!accOn) {
                        listener.onFinished("Чтобы вписывать текст, включите «Aster — управление экраном» в ⚙ Настройках → Спец. возможности.", false);
                        return;
                    }
                    listener.onStep("Вписываю текст…");
                    ok = AsterAccessibilityService.typeText(target);
                    stepHistory.add("type(len=" + target.length() + ") -> " + (ok ? "ok" : "нет поля"));
                    break;
                }
                case "scroll_down":
                    if (!accOn) {
                        listener.onFinished("Включите «Aster — управление экраном» в ⚙ Настройках → Спец. возможности.", false);
                        return;
                    }
                    listener.onStep("Листаю вниз…");
                    ok = AsterAccessibilityService.scroll(true);
                    stepHistory.add("scroll_down -> " + (ok ? "ok" : "fail"));
                    break;
                case "scroll_up":
                    if (!accOn) {
                        listener.onFinished("Включите «Aster — управление экраном» в ⚙ Настройках → Спец. возможности.", false);
                        return;
                    }
                    listener.onStep("Листаю вверх…");
                    ok = AsterAccessibilityService.scroll(false);
                    stepHistory.add("scroll_up -> " + (ok ? "ok" : "fail"));
                    break;
                case "back":
                    if (!accOn) {
                        listener.onFinished("Включите «Aster — управление экраном» в ⚙ Настройках → Спец. возможности.", false);
                        return;
                    }
                    listener.onStep("Назад…");
                    ok = AsterAccessibilityService.goBack();
                    stepHistory.add("back -> " + (ok ? "ok" : "fail"));
                    break;
                case "home":
                    if (!accOn) {
                        listener.onFinished("Включите «Aster — управление экраном» в ⚙ Настройках → Спец. возможности.", false);
                        return;
                    }
                    listener.onStep("Домой…");
                    ok = AsterAccessibilityService.goHome();
                    stepHistory.add("home -> " + (ok ? "ok" : "fail"));
                    break;
                case "recents":
                    if (!accOn) {
                        listener.onFinished("Включите «Aster — управление экраном» в ⚙ Настройках → Спец. возможности.", false);
                        return;
                    }
                    listener.onStep("Недавние приложения…");
                    ok = AsterAccessibilityService.openRecents();
                    stepHistory.add("recents -> " + (ok ? "ok" : "fail"));
                    break;
                case "notifications":
                    if (!accOn) {
                        listener.onFinished("Включите «Aster — управление экраном» в ⚙ Настройках → Спец. возможности.", false);
                        return;
                    }
                    listener.onStep("Открываю шторку…");
                    ok = AsterAccessibilityService.openNotifications();
                    stepHistory.add("notifications -> " + (ok ? "ok" : "fail"));
                    break;
                case "lock_screen":
                    if (!accOn) {
                        listener.onFinished("Включите «Aster — управление экраном» в ⚙ Настройках → Спец. возможности.", false);
                        return;
                    }
                    listener.onStep("Выключаю экран…");
                    ok = AsterAccessibilityService.lockScreen();
                    listener.onFinished(ok ? "Экран выключен." : "Не удалось выключить экран.", false);
                    return;
                case "unlock_screen": {
                    if (!ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
                        .getBoolean("pin_unlock_enabled", false) || !vault.hasSecret("unlock_pin")) {
                        listener.onFinished("Разблокировка по PIN выключена или PIN не сохранён в ⚙ Настройках.", false);
                        return;
                    }
                    listener.onStep("Пробую разблокировать…");
                    char[] pin = null;
                    String res;
                    try {
                        pin = vault.readSecret("unlock_pin").toCharArray();
                        res = AsterAccessibilityService.tryUnlockWithPin(ctx, pin);
                    } catch (Exception e) {
                        res = "error";
                    } finally {
                        if (pin != null) java.util.Arrays.fill(pin, '\0');
                    }
                    stepHistory.add("unlock_screen -> " + res);
                    if (!"unlocked".equals(res)) {
                        listener.onFinished("Не удалось разблокировать экран автоматически (" + res + ").", false);
                        return;
                    }
                    break;
                }
                default:
                    listener.onFinished("Неизвестное действие агента: " + action, false);
                    return;
            }

            if (waitLong) {
                try { Thread.sleep(ok ? 900L : 450L); } catch (InterruptedException ignored) { return; }
            }
        }
        listener.onFinished("Выполнил максимум шагов (" + MAX_STEPS + "). Проверьте экран.", false);
    }

    private static String buildChatContext(String currentGoal) {
        List<ChatMemory.Message> hist = ChatMemory.snapshot();
        int end = hist.size();
        if (end > 0 && hist.get(end - 1).fromUser && hist.get(end - 1).text.equals(currentGoal.trim())) {
            end--;
        }
        int start = Math.max(0, end - MAX_HISTORY_MSGS);
        StringBuilder sb = new StringBuilder();
        for (int i = start; i < end; i++) {
            ChatMemory.Message m = hist.get(i);
            String t = m.text == null ? "" : m.text.trim();
            if (t.length() > 350) t = t.substring(0, 350) + "…";
            sb.append(m.fromUser ? "Пользователь: " : "Астер: ").append(t).append("\n");
        }
        return sb.toString().trim();
    }

    private static JSONObject parseJson(String raw) {
        if (raw == null) return null;
        int start = raw.indexOf('{');
        int end = raw.lastIndexOf('}');
        if (start < 0 || end <= start) return null;
        try {
            return new JSONObject(raw.substring(start, end + 1));
        } catch (Exception e) {
            return null;
        }
    }
}
