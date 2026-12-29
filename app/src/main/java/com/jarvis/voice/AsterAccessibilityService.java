package com.jarvis.voice;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.Context;
import android.content.Intent;
import android.graphics.Path;
import android.graphics.Rect;
import android.os.Bundle;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * On-device "eyes & hands" AccessibilityService for Aster.
 * Reads non-password visible screen text, taps buttons by label, scrolls,
 * runs global navigation actions, and sets text in editable inputs.
 */
public class AsterAccessibilityService extends AccessibilityService {
    private static volatile AsterAccessibilityService instance;
    private static final int MAX_SUMMARY_CHARS = 2800;

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // On-demand reads only — no background event logging or scraping
    }

    @Override
    public void onInterrupt() {}

    @Override
    public boolean onUnbind(Intent intent) {
        if (instance == this) instance = null;
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        if (instance == this) instance = null;
        super.onDestroy();
    }

    public static boolean isEnabled() {
        return instance != null;
    }

    public static void openSettings(Context c) {
        try {
            Intent i = new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            c.startActivity(i);
        } catch (Exception ignored) {}
    }

    public static boolean goBack() {
        AsterAccessibilityService s = instance;
        return s != null && s.performGlobalAction(GLOBAL_ACTION_BACK);
    }

    public static boolean goHome() {
        AsterAccessibilityService s = instance;
        return s != null && s.performGlobalAction(GLOBAL_ACTION_HOME);
    }

    public static boolean openRecents() {
        AsterAccessibilityService s = instance;
        return s != null && s.performGlobalAction(GLOBAL_ACTION_RECENTS);
    }

    public static boolean openNotifications() {
        AsterAccessibilityService s = instance;
        return s != null && s.performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS);
    }

    public static boolean lockScreen() {
        AsterAccessibilityService s = instance;
        if (s == null || android.os.Build.VERSION.SDK_INT < 28) return false;
        return s.performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN);
    }

    public static boolean scroll(boolean down) {
        AsterAccessibilityService s = instance;
        if (s == null) return false;
        try {
            DisplayMetrics dm = s.getResources().getDisplayMetrics();
            float x = dm.widthPixels * 0.5f;
            float yStart = dm.heightPixels * (down ? 0.72f : 0.28f);
            float yEnd = dm.heightPixels * (down ? 0.28f : 0.72f);
            Path path = new Path();
            path.moveTo(x, yStart);
            path.lineTo(x, yEnd);
            GestureDescription.StrokeDescription stroke =
                new GestureDescription.StrokeDescription(path, 0, 260);
            GestureDescription gesture = new GestureDescription.Builder()
                .addStroke(stroke).build();
            return s.dispatchGesture(gesture, null, null);
        } catch (Exception e) {
            return false;
        }
    }

    public static boolean tapText(String rawQuery) {
        AsterAccessibilityService s = instance;
        if (s == null || rawQuery == null) return false;
        String target = CommandRouter.norm(rawQuery);
        if (target.isEmpty()) return false;
        AccessibilityNodeInfo root = s.getRootInActiveWindow();
        if (root == null) return false;
        try {
            AccessibilityNodeInfo match = findTextNode(root, target, true);
            if (match == null) match = findTextNode(root, target, false);
            if (match == null) return false;
            try {
                // First try clicking the node or its nearest clickable ancestor
                AccessibilityNodeInfo cur = AccessibilityNodeInfo.obtain(match);
                try {
                    while (cur != null) {
                        if (cur.isClickable()) {
                            return cur.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                        }
                        AccessibilityNodeInfo parent = cur.getParent();
                        cur.recycle();
                        cur = parent;
                    }
                } finally {
                    if (cur != null) cur.recycle();
                }
                // Fallback: tap center coordinates via gesture
                Rect r = new Rect();
                match.getBoundsInScreen(r);
                if (!r.isEmpty()) {
                    Path path = new Path();
                    path.moveTo(r.exactCenterX(), r.exactCenterY());
                    GestureDescription gesture = new GestureDescription.Builder()
                        .addStroke(new GestureDescription.StrokeDescription(path, 0, 60))
                        .build();
                    return s.dispatchGesture(gesture, null, null);
                }
                return false;
            } finally {
                match.recycle();
            }
        } finally {
            root.recycle();
        }
    }

    private static AccessibilityNodeInfo findTextNode(AccessibilityNodeInfo node, String target, boolean exact) {
        if (node == null || node.isPassword()) return null;
        CharSequence txt = node.getText();
        CharSequence desc = node.getContentDescription();
        String tNorm = txt != null ? CommandRouter.norm(txt.toString()) : "";
        String dNorm = desc != null ? CommandRouter.norm(desc.toString()) : "";
        boolean hit = exact
            ? (target.equals(tNorm) || target.equals(dNorm))
            : ((!tNorm.isEmpty() && tNorm.contains(target)) || (!dNorm.isEmpty() && dNorm.contains(target)));
        if (hit) {
            return AccessibilityNodeInfo.obtain(node);
        }
        int count = node.getChildCount();
        for (int i = 0; i < count; i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child == null) continue;
            try {
                AccessibilityNodeInfo res = findTextNode(child, target, exact);
                if (res != null) return res;
            } finally {
                child.recycle();
            }
        }
        return null;
    }

    public static boolean typeText(String text) {
        AsterAccessibilityService s = instance;
        if (s == null || text == null || text.isEmpty()) return false;
        AccessibilityNodeInfo root = s.getRootInActiveWindow();
        if (root == null) return false;
        try {
            AccessibilityNodeInfo target = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
            if (target == null || !target.isEditable() || target.isPassword()) {
                if (target != null) target.recycle();
                target = findEditable(root);
            }
            if (target == null || target.isPassword()) return false;
            try {
                Bundle args = new Bundle();
                args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
                return target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
            } finally {
                target.recycle();
            }
        } finally {
            root.recycle();
        }
    }

    private static AccessibilityNodeInfo findEditable(AccessibilityNodeInfo node) {
        if (node == null || node.isPassword()) return null;
        if (node.isEditable()) return AccessibilityNodeInfo.obtain(node);
        int count = node.getChildCount();
        for (int i = 0; i < count; i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child == null) continue;
            try {
                AccessibilityNodeInfo res = findEditable(child);
                if (res != null) return res;
            } finally {
                child.recycle();
            }
        }
        return null;
    }

    public static String readScreenSummary() {
        AsterAccessibilityService s = instance;
        if (s == null) return "";
        AccessibilityNodeInfo root = s.getRootInActiveWindow();
        if (root == null) return "";
        try {
            Set<String> items = new LinkedHashSet<>();
            collectText(root, items, 0);
            StringBuilder sb = new StringBuilder();
            CharSequence pkg = root.getPackageName();
            if (pkg != null) sb.append("Приложение: ").append(pkg).append("\n");
            for (String line : items) {
                if (sb.length() + line.length() + 1 > MAX_SUMMARY_CHARS) break;
                sb.append(line).append("\n");
            }
            return sb.toString().trim();
        } finally {
            root.recycle();
        }
    }

    private static void collectText(AccessibilityNodeInfo node, Set<String> out, int depth) {
        if (node == null || depth > 25 || out.size() > 140 || node.isPassword()) return;
        CharSequence t = node.getText();
        CharSequence d = node.getContentDescription();
        if (t != null) {
            String s = t.toString().trim();
            if (!s.isEmpty() && s.length() <= 300) out.add(s);
        } else if (d != null) {
            String s = d.toString().trim();
            if (!s.isEmpty() && s.length() <= 160) out.add("[" + s + "]");
        }
        int count = node.getChildCount();
        for (int i = 0; i < count; i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child == null) continue;
            try {
                collectText(child, out, depth + 1);
            } finally {
                child.recycle();
            }
        }
    }

    private static final String[] KEYGUARD_PACKAGES = new String[]{
        "com.android.systemui",
        "com.oplus.keyguard",
        "com.coloros.lockscreen",
        "com.oneplus.keyguard"
    };

    private static boolean isKeyguardPkg(CharSequence pkg) {
        if (pkg == null) return false;
        String p = pkg.toString();
        for (String allow : KEYGUARD_PACKAGES) {
            if (allow.equals(p)) return true;
        }
        return p.contains("systemui") || p.contains("keyguard") || p.contains("lockscreen");
    }

    private static boolean swipeUpKeyguard(AsterAccessibilityService s) {
        try {
            DisplayMetrics dm = s.getResources().getDisplayMetrics();
            float x = dm.widthPixels * 0.5f;
            float yStart = dm.heightPixels * 0.88f;
            float yEnd = dm.heightPixels * 0.18f;
            Path path = new Path();
            path.moveTo(x, yStart);
            path.lineTo(x, yEnd);
            GestureDescription g = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(path, 0, 280))
                .build();
            return s.dispatchGesture(g, null, null);
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Experimental one-shot PIN unlock using AccessibilityService on keyguard packages.
     * Never reads password fields, never logs the PIN, never retries PIN submission on failure.
     * Returns status: "unlocked", "no_service", "pad_not_found|...", or "still_locked|...".
     */
    public static String tryUnlockWithPin(Context ctx, char[] pin) {
        AsterAccessibilityService s = instance;
        if (s == null) return "no_service";
        if (pin == null || pin.length == 0) return "no_pin";

        android.app.KeyguardManager km =
            (android.app.KeyguardManager) ctx.getSystemService(Context.KEYGUARD_SERVICE);
        if (km != null && !km.isDeviceLocked()) return "unlocked";

        android.os.PowerManager.WakeLock wl = null;
        try {
            android.os.PowerManager pm =
                (android.os.PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                @SuppressWarnings("deprecation")
                int flags = android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK
                    | android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP
                    | android.os.PowerManager.ON_AFTER_RELEASE;
                wl = pm.newWakeLock(flags, "aster:unlock");
                wl.acquire(9000L);
            }
            sleepMs(500);

            // Try revealing the PIN pad with up to 2 strong upward swipes
            for (int attempt = 0; attempt < 2 && !isDigitPadVisible(s); attempt++) {
                swipeUpKeyguard(s);
                sleepMs(750);
            }

            if (!isDigitPadVisible(s)) {
                return "pad_not_found|" + diagnoseKeyguard(s);
            }

            for (char ch : pin) {
                if (ch < '0' || ch > '9') return "pad_not_found|bad_pin_char";
                boolean tapped = tapSystemUiKey(s, String.valueOf(ch), digitViewIds(ch));
                if (!tapped) return "pad_not_found|miss_digit=" + ch + "|" + diagnoseKeyguard(s);
                sleepMs(140);
            }
            sleepMs(300);

            if (km != null && km.isDeviceLocked()) {
                String[] enterIds = new String[]{
                    "key_enter", "ok", "enter", "key_confirm", "btn_ok", "confirm"
                };
                String[] enterLabels = new String[]{"enter", "ok", "ок", "готово", "ввод", "подтвердить", "done", "✓"};
                boolean hitEnter = false;
                for (String lbl : enterLabels) {
                    if (tapSystemUiKey(s, lbl, enterIds)) {
                        hitEnter = true;
                        break;
                    }
                }
                if (hitEnter) sleepMs(500);
            }

            if (km != null && !km.isDeviceLocked()) {
                return "unlocked";
            }
            return "still_locked|" + diagnoseKeyguard(s);
        } catch (Exception e) {
            return "still_locked|err=" + (e.getClass().getSimpleName());
        } finally {
            if (wl != null && wl.isHeld()) {
                try { wl.release(); } catch (Exception ignored) {}
            }
        }
    }

    private static String[] digitViewIds(char d) {
        return new String[]{
            "key" + d, "digit_" + d, "digit" + d, "num_" + d, "num" + d, "button" + d, "key_" + d
        };
    }

    private static boolean isDigitPadVisible(AsterAccessibilityService s) {
        AccessibilityNodeInfo root = s.getRootInActiveWindow();
        if (root == null) return false;
        try {
            int found = 0;
            for (char d = '1'; d <= '9'; d++) {
                AccessibilityNodeInfo n = findSystemUiNode(root, String.valueOf(d), digitViewIds(d));
                if (n != null) {
                    n.recycle();
                    found++;
                    if (found >= 3) return true;
                }
            }
            return false;
        } finally {
            root.recycle();
        }
    }

    private static String diagnoseKeyguard(AsterAccessibilityService s) {
        AccessibilityNodeInfo root = s.getRootInActiveWindow();
        if (root == null) return "root=null";
        try {
            String pkg = root.getPackageName() == null ? "null" : root.getPackageName().toString();
            int[] stats = new int[2]; // [0]=nodes, [1]=digitsFound
            collectDiagStats(root, stats, 0);
            return "pkg=" + pkg + ",nodes=" + stats[0] + ",digits=" + stats[1];
        } finally {
            root.recycle();
        }
    }

    private static void collectDiagStats(AccessibilityNodeInfo node, int[] stats, int depth) {
        if (node == null || depth > 20 || stats[0] > 300 || node.isPassword()) return;
        stats[0]++;
        CharSequence t = node.getText();
        CharSequence d = node.getContentDescription();
        if (isDigitLabel(t) || isDigitLabel(d)) stats[1]++;
        int count = node.getChildCount();
        for (int i = 0; i < count; i++) {
            AccessibilityNodeInfo ch = node.getChild(i);
            if (ch == null) continue;
            try {
                collectDiagStats(ch, stats, depth + 1);
            } finally {
                ch.recycle();
            }
        }
    }

    private static boolean isDigitLabel(CharSequence cs) {
        if (cs == null) return false;
        String s = cs.toString().trim();
        if (s.length() == 1 && s.charAt(0) >= '0' && s.charAt(0) <= '9') return true;
        if (s.length() >= 2 && s.charAt(0) >= '0' && s.charAt(0) <= '9') {
            char next = s.charAt(1);
            return next == ' ' || next == ',' || next == '\n' || next == '.';
        }
        return false;
    }

    private static boolean tapSystemUiKey(AsterAccessibilityService s, String label, String[] viewIdSuffixes) {
        AccessibilityNodeInfo root = s.getRootInActiveWindow();
        if (root == null) return false;
        try {
            AccessibilityNodeInfo node = findSystemUiNode(root, label, viewIdSuffixes);
            if (node == null) return false;
            try {
                if (node.isClickable() && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    return true;
                }
                AccessibilityNodeInfo p = node.getParent();
                if (p != null) {
                    try {
                        if (p.isClickable() && p.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                            return true;
                        }
                    } finally {
                        p.recycle();
                    }
                }
                Rect r = new Rect();
                node.getBoundsInScreen(r);
                if (!r.isEmpty()) {
                    Path path = new Path();
                    path.moveTo(r.exactCenterX(), r.exactCenterY());
                    GestureDescription g = new GestureDescription.Builder()
                        .addStroke(new GestureDescription.StrokeDescription(path, 0, 55))
                        .build();
                    return s.dispatchGesture(g, null, null);
                }
                return false;
            } finally {
                node.recycle();
            }
        } finally {
            root.recycle();
        }
    }

    private static AccessibilityNodeInfo findSystemUiNode(AccessibilityNodeInfo node, String label, String[] viewIdSuffixes) {
        if (node == null || node.isPassword()) return null;
        if (!isKeyguardPkg(node.getPackageName())) return null;

        if (viewIdSuffixes != null) {
            String rid = node.getViewIdResourceName();
            if (rid != null) {
                String lowRid = rid.toLowerCase(java.util.Locale.US);
                for (String suffix : viewIdSuffixes) {
                    if (lowRid.endsWith("/" + suffix) || lowRid.endsWith(":id/" + suffix) || lowRid.equals(suffix)) {
                        return AccessibilityNodeInfo.obtain(node);
                    }
                }
            }
        }
        String want = label.toLowerCase(CommandRouter.RU);
        if (matchesKeyLabel(node.getText(), want) || matchesKeyLabel(node.getContentDescription(), want)) {
            return AccessibilityNodeInfo.obtain(node);
        }
        int count = node.getChildCount();
        for (int i = 0; i < count; i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child == null) continue;
            try {
                AccessibilityNodeInfo res = findSystemUiNode(child, label, viewIdSuffixes);
                if (res != null) return res;
            } finally {
                child.recycle();
            }
        }
        return null;
    }

    private static boolean matchesKeyLabel(CharSequence cs, String want) {
        if (cs == null) return false;
        String s = cs.toString().trim().toLowerCase(CommandRouter.RU);
        if (s.equals(want)) return true;
        if (want.length() == 1 && want.charAt(0) >= '0' && want.charAt(0) <= '9') {
            if (s.startsWith(want) && s.length() >= 2) {
                char next = s.charAt(1);
                return next == ' ' || next == ',' || next == '\n' || next == '.';
            }
            if (s.equals("digit " + want) || s.equals("цифра " + want)) return true;
        }
        return false;
    }

    private static void sleepMs(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) {}
    }
}
