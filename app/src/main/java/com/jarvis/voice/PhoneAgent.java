package com.jarvis.voice;

import android.content.Context;
import android.content.pm.ResolveInfo;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Bounded multi-step on-device phone agent driven by the selected direct AI
 * (Gemini / Groq / OpenRouter) and executed through AsterAccessibilityService.
 */
public class PhoneAgent {
    public interface Listener {
        void onStep(String status);
        void onFinished(String message, boolean needsConfirm);
    }

    private static final int MAX_STEPS = 8;

    private static final String SYSTEM_PROMPT =
        "Ты — пошаговый Android-агент Астер. Тебе даётся цель пользователя, текущий текст экрана и список прошлых шагов.\n" +
        "Верни СТРОГО один JSON-объект (без пояснений и markdown) со следующим ОДНИМ действием:\n" +
        "- {\"action\":\"open_app\",\"target\":\"telegram\"} (открыть приложение)\n" +
        "- {\"action\":\"tap\",\"target\":\"текст кнопки или имени\"}\n" +
        "- {\"action\":\"type\",\"target\":\"текст для ввода в поле\"}\n" +
        "- {\"action\":\"scroll_down\"}\n" +
        "- {\"action\":\"scroll_up\"}\n" +
        "- {\"action\":\"back\"}\n" +
        "- {\"action\":\"home\"}\n" +
        "- {\"action\":\"lock_screen\"}\n" +
        "- {\"action\":\"unlock_screen\"}\n" +
        "- {\"action\":\"ask_confirm\",\"message\":\"Короткий вопрос подтверждения пользователю\"}\n" +
        "- {\"action\":\"done\",\"message\":\"Короткий итог по-русски\"}\n\n" +
        "ПРАВИЛА БЕЗОПАСНОСТИ:\n" +
        "1) НИКОГДА не нажимай сам кнопки отправки сообщений, звонка, удаления, покупки или оплаты! " +
        "Когда текст уже вписан или всё готово к отправке/звонку — верни ask_confirm.\n" +
        "2) Если экран заблокирован и цель требует действий — верни unlock_screen.\n" +
        "3) Не повторяй одно и то же действие бесконечно. Если не получается — верни done с честной причиной.";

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
        if (!AsterAccessibilityService.isEnabled()) {
            listener.onFinished("Сначала включите «Aster — управление экраном» в ⚙ Настройках → Спец. возможности.", false);
            return;
        }
        if (DirectAiClient.PROV_ASTERDROID.equals(DirectAiClient.getProvider(ctx))) {
            listener.onFinished("Для пошаговых действий выберите Gemini, Groq или OpenRouter (с API-ключом) в ⚙ Настройках.", false);
            return;
        }

        List<String> history = new ArrayList<>();
        for (int step = 1; step <= MAX_STEPS; step++) {
            if (cancelled.get()) {
                listener.onFinished("Остановлено, сэр.", false);
                return;
            }
            String screen = AsterAccessibilityService.readScreenSummary();
            if (screen.isEmpty()) screen = "(текст экрана пуст или недоступен)";

            StringBuilder prompt = new StringBuilder();
            prompt.append("Цель пользователя: ").append(goal).append("\n");
            prompt.append("Шаг ").append(step).append(" из ").append(MAX_STEPS).append(".\n");
            if (!history.isEmpty()) {
                prompt.append("Прошлые шаги:\n");
                for (String h : history) prompt.append("- ").append(h).append("\n");
            }
            prompt.append("\nТекущий экран:\n").append(screen);

            listener.onStep("Думаю (шаг " + step + "/" + MAX_STEPS + ")…");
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
                listener.onFinished("Модель не вернула понятное действие: " + snippet(raw), false);
                return;
            }

            String action = cmd.optString("action", "").trim().toLowerCase(Locale.US);
            String target = cmd.optString("target", "").trim();
            String msg = cmd.optString("message", "").trim();

            if ("done".equals(action)) {
                listener.onFinished(msg.isEmpty() ? "Готово, сэр." : msg, false);
                return;
            }
            if ("ask_confirm".equals(action)) {
                listener.onFinished(msg.isEmpty() ? "Подтвердите действие на экране." : msg, true);
                return;
            }

            boolean ok = false;
            switch (action) {
                case "open_app": {
                    listener.onStep("Открываю " + target + "…");
                    List<ResolveInfo> apps = CommandRouter.findApps(ctx, target);
                    ok = !apps.isEmpty() && CommandRouter.launchInfo(ctx, apps.get(0));
                    history.add("open_app(" + target + ") -> " + (ok ? "ok" : "не найдено"));
                    break;
                }
                case "tap": {
                    String low = target.toLowerCase(CommandRouter.RU);
                    for (String bad : DANGEROUS_TAP_WORDS) {
                        if (low.contains(bad)) {
                            listener.onFinished("Остановился перед кнопкой «" + target + "». Нажмите её сами для подтверждения.", true);
                            return;
                        }
                    }
                    listener.onStep("Нажимаю «" + target + "»…");
                    ok = AsterAccessibilityService.tapText(target);
                    history.add("tap(" + target + ") -> " + (ok ? "ok" : "не найдено"));
                    break;
                }
                case "type": {
                    listener.onStep("Вписываю текст…");
                    ok = AsterAccessibilityService.typeText(target);
                    history.add("type(len=" + target.length() + ") -> " + (ok ? "ok" : "нет поля"));
                    break;
                }
                case "scroll_down":
                    listener.onStep("Листаю вниз…");
                    ok = AsterAccessibilityService.scroll(true);
                    history.add("scroll_down -> " + (ok ? "ok" : "fail"));
                    break;
                case "scroll_up":
                    listener.onStep("Листаю вверх…");
                    ok = AsterAccessibilityService.scroll(false);
                    history.add("scroll_up -> " + (ok ? "ok" : "fail"));
                    break;
                case "back":
                    listener.onStep("Назад…");
                    ok = AsterAccessibilityService.goBack();
                    history.add("back -> " + (ok ? "ok" : "fail"));
                    break;
                case "home":
                    listener.onStep("Домой…");
                    ok = AsterAccessibilityService.goHome();
                    history.add("home -> " + (ok ? "ok" : "fail"));
                    break;
                case "lock_screen":
                    listener.onStep("Выключаю экран…");
                    ok = AsterAccessibilityService.lockScreen();
                    history.add("lock_screen -> " + (ok ? "ok" : "fail"));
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
                    history.add("unlock_screen -> " + res);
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

            try { Thread.sleep(ok ? 900L : 500L); } catch (InterruptedException ignored) { return; }
        }
        listener.onFinished("Выполнил максимум шагов (" + MAX_STEPS + "). Проверьте экран.", false);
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

    private static String snippet(String s) {
        if (s == null) return "";
        String t = s.trim();
        return t.length() > 140 ? t.substring(0, 140) + "…" : t;
    }
}
