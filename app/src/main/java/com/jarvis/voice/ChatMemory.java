package com.jarvis.voice;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Lightweight bounded in-memory conversation history sent to AsterDroid
 * so follow-up questions feel natural without changing server.py.
 */
public class ChatMemory {
    public static class Message {
        public final boolean fromUser;
        public final String text;
        public final long timeMs;

        public Message(boolean fromUser, String text) {
            this.fromUser = fromUser;
            this.text = text;
            this.timeMs = System.currentTimeMillis();
        }
    }

    private static final int MAX_STORED = 40;
    private static final int MAX_CONTEXT_TURNS = 8;
    private static final int MAX_CONTEXT_CHARS = 5500;
    private static final List<Message> MESSAGES = new ArrayList<>();

    private static final Pattern DSML_TAG = Pattern.compile(
        "(?is)<\\s*/?\\s*(?:[|｜]?dsml[|｜]?|function_calls|tool_call|invoke|run_command)[^>]*>"
    );

    public static synchronized void add(boolean fromUser, String text) {
        if (text == null) return;
        String clean = text.trim();
        if (clean.isEmpty()) return;
        MESSAGES.add(new Message(fromUser, clean));
        while (MESSAGES.size() > MAX_STORED) {
            MESSAGES.remove(0);
        }
    }

    public static synchronized List<Message> snapshot() {
        return new ArrayList<>(MESSAGES);
    }

    public static synchronized void clear() {
        MESSAGES.clear();
    }

    /**
     * Wraps the user's new prompt with recent turns (if any), keeping payload
     * well under AsterDroid's 16 KB limit.
     */
    public static synchronized String buildPrompt(String userPrompt) {
        String current = userPrompt == null ? "" : userPrompt.trim();
        if (MESSAGES.isEmpty()) return current;

        // Collect recent messages excluding a duplicate of the just-added current prompt
        int end = MESSAGES.size();
        if (end > 0 && MESSAGES.get(end - 1).fromUser && MESSAGES.get(end - 1).text.equals(current)) {
            end--;
        }
        int start = Math.max(0, end - MAX_CONTEXT_TURNS);
        if (start >= end) return current;

        StringBuilder hist = new StringBuilder();
        for (int i = end - 1; i >= start; i--) {
            Message m = MESSAGES.get(i);
            String role = m.fromUser ? "Пользователь: " : "Астер: ";
            String snippet = m.text.length() > 900 ? m.text.substring(0, 900) + "…" : m.text;
            String line = role + snippet + "\n";
            if (hist.length() + line.length() > MAX_CONTEXT_CHARS) break;
            hist.insert(0, line);
        }
        if (hist.length() == 0) return current;

        return "Ты — голосовой помощник Астер. Отвечай живо, понятно и кратко по-русски. "
            + "Инструменты управления телефоном сейчас выключены — не пиши XML/DSML-блоки или команды терминала, "
            + "а просто отвечай текстом (если нужно действие, скажи об этом прямо).\n\n"
            + "Недавний диалог:\n" + hist
            + "\nНовое сообщение пользователя:\n" + current;
    }

    /**
     * Strips stray DSML/tool-call markup emitted when server tools are disabled.
     */
    public static String cleanAiReply(String raw) {
        if (raw == null) return "";
        String t = raw;
        boolean had = DSML_TAG.matcher(t).find() || t.contains("DSML") || t.contains("run_command");
        t = t.replaceAll("(?is)<\\s*[|｜]?dsml[|｜]?\\s*function_calls\\b.*?</\\s*[|｜]?dsml[|｜]?\\s*function_calls\\s*>", "");
        t = t.replaceAll("(?is)<\\s*[|｜]?dsml[|｜]?[^>]*>.*?</\\s*[|｜]?dsml[|｜]?[^>]*>", "");
        t = t.replaceAll("(?is)<\\s*(function_calls|tool_call|run_command)[^>]*>.*?</\\s*\\1\\s*>", "");
        t = t.replaceAll("(?is)<[^>]*dsml[^>]*>", "");
        t = t.replaceAll("(?m)^[ \\t]*\\r?\\n{2,}", "\n").trim();
        if (t.isEmpty() && had) {
            return "Модель попыталась вызвать команду, но инструменты сервера сейчас отключены. Попробуй сказать иначе или задай текстовый вопрос.";
        }
        return t.isEmpty() ? "Получен пустой ответ от модели." : t;
    }
}
