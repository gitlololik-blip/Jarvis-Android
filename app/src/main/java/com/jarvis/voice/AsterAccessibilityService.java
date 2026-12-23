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
}
