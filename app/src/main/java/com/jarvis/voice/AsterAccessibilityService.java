package com.jarvis.voice;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.app.KeyguardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Path;
import android.graphics.Rect;
import android.os.Build;
import android.os.PowerManager;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Minimal local-only screen lock / PIN unlock Accessibility helper for AsterDroid Voice.
 * Never reads password fields, never logs PINs, never sends screen data anywhere.
 */
public class AsterAccessibilityService extends AccessibilityService {
    private static volatile AsterAccessibilityService instance;

    private static final String[] KEYGUARD_PACKAGES = new String[]{
        "com.android.systemui",
        "com.oplus.keyguard",
        "com.coloros.lockscreen",
        "com.oneplus.keyguard"
    };

    private static final String[] WORD_DIGITS = new String[]{
        "zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine"
    };

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // On-demand unlock/lock only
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

    public static boolean lockScreen() {
        AsterAccessibilityService s = instance;
        if (s == null || Build.VERSION.SDK_INT < 28) return false;
        return s.performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN);
    }

    public static String trySwipeUnlock(Context ctx) {
        AsterAccessibilityService s = instance;
        if (s == null) return "no_service";
        KeyguardManager km = (KeyguardManager) ctx.getSystemService(Context.KEYGUARD_SERVICE);
        if (km != null && !km.isKeyguardLocked()) return "unlocked";
        PowerManager.WakeLock wl = acquireWake(ctx);
        try {
            sleepMs(450);
            for (int i = 0; i < 2; i++) {
                swipeUpKeyguard(s);
                sleepMs(650);
                if (km != null && !km.isKeyguardLocked()) return "unlocked";
            }
            return km != null && !km.isKeyguardLocked() ? "unlocked" : "still_locked";
        } finally {
            releaseWake(wl);
        }
    }

    @SuppressWarnings("deprecation")
    private static PowerManager.WakeLock acquireWake(Context ctx) {
        try {
            PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
            if (pm == null) return null;
            int flags = PowerManager.SCREEN_BRIGHT_WAKE_LOCK
                | PowerManager.ACQUIRE_CAUSES_WAKEUP
                | PowerManager.ON_AFTER_RELEASE;
            PowerManager.WakeLock wl = pm.newWakeLock(flags, "aster:unlock");
            wl.acquire(9000L);
            return wl;
        } catch (Exception e) {
            return null;
        }
    }

    private static void releaseWake(PowerManager.WakeLock wl) {
        if (wl != null && wl.isHeld()) {
            try { wl.release(); } catch (Exception ignored) {}
        }
    }

    private static boolean isKeyguardPkg(CharSequence pkg) {
        if (pkg == null) return false;
        String p = pkg.toString().toLowerCase(Locale.US);
        for (String allow : KEYGUARD_PACKAGES) {
            if (allow.equals(p)) return true;
        }
        return p.contains("systemui")
            || p.contains("keyguard")
            || p.contains("lockscreen")
            || p.contains("oplus")
            || p.contains("coloros");
    }

    private static boolean swipeUpKeyguard(AsterAccessibilityService s) {
        try {
            DisplayMetrics dm = s.getResources().getDisplayMetrics();
            float x = dm.widthPixels * 0.5f;
            float yStart = dm.heightPixels * 0.80f;
            float yEnd = dm.heightPixels * 0.24f;
            Path path = new Path();
            path.moveTo(x, yStart);
            path.lineTo(x, yEnd);
            GestureDescription g = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(path, 0, 240))
                .build();
            return s.dispatchGesture(g, null, null);
        } catch (Exception e) {
            return false;
        }
    }

    private static List<AccessibilityNodeInfo> getCandidateRoots(AsterAccessibilityService s) {
        List<AccessibilityNodeInfo> roots = new ArrayList<>();
        try {
            List<AccessibilityWindowInfo> windows = s.getWindows();
            if (windows != null) {
                for (int i = windows.size() - 1; i >= 0; i--) {
                    AccessibilityWindowInfo w = windows.get(i);
                    if (w == null) continue;
                    AccessibilityNodeInfo r = w.getRoot();
                    if (r != null) roots.add(r);
                }
            }
        } catch (Exception ignored) {}
        AccessibilityNodeInfo active = s.getRootInActiveWindow();
        if (active != null) roots.add(active);
        return roots;
    }

    private static void recycleAll(List<AccessibilityNodeInfo> roots) {
        for (AccessibilityNodeInfo r : roots) {
            if (r != null) {
                try { r.recycle(); } catch (Exception ignored) {}
            }
        }
    }

    /**
     * Local one-shot PIN unlock across all active accessibility windows (supports OxygenOS / AOSP).
     */
    public static String tryUnlockWithPin(Context ctx, char[] pin) {
        AsterAccessibilityService s = instance;
        if (s == null) return "no_service";
        if (pin == null || pin.length == 0) return "no_pin";

        KeyguardManager km = (KeyguardManager) ctx.getSystemService(Context.KEYGUARD_SERVICE);
        if (km != null && !km.isDeviceLocked()) {
            if (km.isKeyguardLocked()) {
                return trySwipeUnlock(ctx);
            }
            return "unlocked";
        }

        PowerManager.WakeLock wl = acquireWake(ctx);
        try {
            sleepMs(600);

            for (int attempt = 0; attempt < 2 && !isDigitPadVisible(s); attempt++) {
                swipeUpKeyguard(s);
                sleepMs(800);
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
            sleepMs(350);

            if (km != null && km.isDeviceLocked()) {
                String[] enterIds = new String[]{
                    "key_enter", "ok", "enter", "key_confirm", "btn_ok", "confirm", "done"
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
            return "still_locked|err=" + e.getClass().getSimpleName();
        } finally {
            releaseWake(wl);
        }
    }

    private static String[] digitViewIds(char d) {
        int idx = d - '0';
        String word = (idx >= 0 && idx < WORD_DIGITS.length) ? WORD_DIGITS[idx] : String.valueOf(d);
        return new String[]{
            "key" + d, "key_" + d, "digit_" + d, "digit" + d, "num_" + d, "num" + d,
            "button" + d, "pin_" + d, word, "key_" + word, "num_" + word
        };
    }

    private static boolean isDigitPadVisible(AsterAccessibilityService s) {
        List<AccessibilityNodeInfo> roots = getCandidateRoots(s);
        try {
            for (AccessibilityNodeInfo root : roots) {
                int found = 0;
                for (char d = '1'; d <= '9'; d++) {
                    AccessibilityNodeInfo n = findSystemUiNode(root, String.valueOf(d), digitViewIds(d));
                    if (n != null) {
                        n.recycle();
                        found++;
                        if (found >= 3) return true;
                    }
                }
            }
            return false;
        } finally {
            recycleAll(roots);
        }
    }

    private static String diagnoseKeyguard(AsterAccessibilityService s) {
        List<AccessibilityNodeInfo> roots = getCandidateRoots(s);
        try {
            if (roots.isEmpty()) return "roots=0";
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < Math.min(3, roots.size()); i++) {
                AccessibilityNodeInfo r = roots.get(i);
                String pkg = r.getPackageName() == null ? "null" : r.getPackageName().toString();
                int[] stats = new int[2];
                collectDiagStats(r, stats, 0);
                if (i > 0) sb.append(';');
                sb.append(pkg).append("(n=").append(stats[0]).append(",d=").append(stats[1]).append(')');
            }
            return sb.toString();
        } finally {
            recycleAll(roots);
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
        List<AccessibilityNodeInfo> roots = getCandidateRoots(s);
        try {
            AccessibilityNodeInfo node = null;
            for (AccessibilityNodeInfo root : roots) {
                node = findSystemUiNode(root, label, viewIdSuffixes);
                if (node != null) break;
            }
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
            recycleAll(roots);
        }
    }

    private static AccessibilityNodeInfo findSystemUiNode(AccessibilityNodeInfo node, String label, String[] viewIdSuffixes) {
        if (node == null || node.isPassword()) return null;
        if (!isKeyguardPkg(node.getPackageName())) return null;

        if (viewIdSuffixes != null) {
            String rid = node.getViewIdResourceName();
            if (rid != null) {
                String lowRid = rid.toLowerCase(Locale.US);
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
            if (s.equals("digit " + want) || s.equals("цифра " + want) || s.equals("key " + want) || s.equals("клавиша " + want)) {
                return true;
            }
        }
        return false;
    }

    private static void sleepMs(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) {}
    }
}
