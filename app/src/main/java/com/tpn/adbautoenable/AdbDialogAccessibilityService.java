package com.tpn.adbautoenable;

import android.accessibilityservice.AccessibilityService;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Auto-accepts Android's "Allow wireless debugging on this network?" dialog.
 *
 * On Android 11-12L the system forgets "Always allow on this network" on every
 * reboot (AdbDebuggingManager fails to parse adb_temp_keys.xml), so the dialog
 * reappears after each boot and wireless debugging stays off until Allow is
 * tapped. This service watches for that specific dialog, ticks the
 * "Always allow" checkbox, and taps Allow.
 *
 * It only acts when the window text clearly identifies the wireless-debugging
 * network dialog, and it can be turned off with the auto_allow_dialog
 * preference. Every action is logged under the ADBAutoEnable tag.
 */
public class AdbDialogAccessibilityService extends AccessibilityService {
    private static final String TAG = "ADBAutoEnable";
    private static final long DEBOUNCE_MS = 3000;

    private static final Pattern MAC_PATTERN =
            Pattern.compile("(?i)\\b[0-9a-f]{2}(?::[0-9a-f]{2}){5}\\b");

    private final Handler handler = new Handler(Looper.getMainLooper());
    private long lastActionAt = 0;
    private final Runnable scanLoop = new Runnable() {
        @Override
        public void run() {
            scanCurrentWindow("periodic");
            handler.postDelayed(this, 2000);
        }
    };

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        Log.i(TAG, "Auto-allow: accessibility service connected");
        handler.removeCallbacks(scanLoop);
        handler.post(scanLoop);
    }

    @Override
    public boolean onUnbind(android.content.Intent intent) {
        handler.removeCallbacks(scanLoop);
        Log.i(TAG, "Auto-allow: accessibility service unbound");
        return super.onUnbind(intent);
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null) {
            return;
        }
        int type = event.getEventType();
        if (type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                && type != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            return;
        }
        scanCurrentWindow("event:" + event.getPackageName());
    }

    private void scanCurrentWindow(String source) {
        SharedPreferences prefs = NetworkUtils.getDeviceProtectedPrefs(this, "ADBAutoEnablePrefs");
        if (!prefs.getBoolean("auto_allow_dialog", true)) {
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (now - lastActionAt < DEBOUNCE_MS) {
            return;
        }
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) {
            return;
        }
        try {
            List<AccessibilityNodeInfo> nodes = new ArrayList<>();
            collect(root, nodes);
            if (!isWirelessDebuggingDialog(nodes)) {
                promotePendingIfAllowed(prefs);
                return;
            }
            AccessibilityNodeInfo checkbox = findCheckbox(nodes);
            AccessibilityNodeInfo allow = findAllowButton(nodes);
            if (allow == null) {
                Log.w(TAG, "Auto-allow: wireless debugging dialog seen but no Allow button found; texts="
                        + summarize(nodes));
                return;
            }
            String bssid = extractBssid(nodes);
            Set<String> whitelist = prefs.getStringSet("auto_allow_bssids", null);
            if (bssid == null || whitelist == null || !whitelist.contains(bssid)) {
                // First sighting of this network: record it as trusted only
                // after the user allows it manually once. We still log the
                // dialog so a failed match is diagnosable.
                if (bssid != null) {
                    Set<String> pending = prefs.getStringSet("auto_allow_pending_bssids", null);
                    Set<String> updated = pending == null
                            ? new HashSet<>() : new HashSet<>(pending);
                    if (updated.add(bssid)) {
                        prefs.edit().putStringSet("auto_allow_pending_bssids", updated).apply();
                        Log.i(TAG, "Auto-allow: new BSSID " + bssid
                                + "; please tap Allow manually this once and it will be trusted for future boots. texts="
                                + summarize(nodes));
                    }
                } else {
                    Log.w(TAG, "Auto-allow: dialog seen but no BSSID in texts=" + summarize(nodes));
                }
                lastActionAt = now;
                return;
            }
            lastActionAt = now;
            Log.i(TAG, "Auto-allow: wireless debugging dialog detected (source="
                    + source + ", bssid=" + bssid + "), texts=" + summarize(nodes));
            if (checkbox != null && !checkbox.isChecked()) {
                boolean clicked = clickNode(checkbox);
                Log.i(TAG, "Auto-allow: ticked 'Always allow' checkbox, click=" + clicked);
            }
            handler.postDelayed(() -> {
                AccessibilityNodeInfo freshRoot = getRootInActiveWindow();
                AccessibilityNodeInfo target = allow;
                if (freshRoot != null) {
                    List<AccessibilityNodeInfo> fresh = new ArrayList<>();
                    collect(freshRoot, fresh);
                    AccessibilityNodeInfo freshAllow = findAllowButton(fresh);
                    if (freshAllow != null) {
                        target = freshAllow;
                    }
                }
                boolean clicked = clickNode(target);
                Log.i(TAG, "Auto-allow: tapped Allow, click=" + clicked);
            }, 400);
        } catch (Throwable e) {
            Log.e(TAG, "Auto-allow: error handling accessibility event", e);
        }
    }

    @Override
    public void onInterrupt() {
    }

    private void collect(AccessibilityNodeInfo node, List<AccessibilityNodeInfo> out) {
        if (node == null) {
            return;
        }
        out.add(node);
        for (int i = 0; i < node.getChildCount(); i++) {
            collect(node.getChild(i), out);
        }
    }

    private String textOf(AccessibilityNodeInfo node) {
        CharSequence text = node.getText();
        if (text == null) {
            text = node.getContentDescription();
        }
        return text == null ? "" : text.toString().trim();
    }

    private boolean isWirelessDebuggingDialog(List<AccessibilityNodeInfo> nodes) {
        boolean mentionsWirelessDebugging = false;
        boolean mentionsAlwaysAllow = false;
        for (AccessibilityNodeInfo node : nodes) {
            String text = textOf(node).toLowerCase(Locale.ROOT);
            if (text.contains("wireless debugging") || text.contains("無線偵錯")
                    || text.contains("无线调试") || text.contains("wi-fi debugging")) {
                mentionsWirelessDebugging = true;
            }
            if (isAlwaysAllowText(text)) {
                mentionsAlwaysAllow = true;
            }
        }
        return mentionsWirelessDebugging && mentionsAlwaysAllow;
    }

    private boolean isAlwaysAllowText(String lowerText) {
        return lowerText.contains("always allow")
                || lowerText.contains("一律允許")
                || lowerText.contains("總是允許")
                || lowerText.contains("始终允许")
                || lowerText.contains("总是允许");
    }

    private AccessibilityNodeInfo findCheckbox(List<AccessibilityNodeInfo> nodes) {
        for (AccessibilityNodeInfo node : nodes) {
            if (node.isCheckable() && isAlwaysAllowText(textOf(node).toLowerCase(Locale.ROOT))) {
                return node;
            }
        }
        // The label and the checkbox are sometimes separate nodes; fall back to
        // the only checkable node in the dialog.
        AccessibilityNodeInfo only = null;
        for (AccessibilityNodeInfo node : nodes) {
            if (node.isCheckable()) {
                if (only != null) {
                    return null;
                }
                only = node;
            }
        }
        return only;
    }

    private AccessibilityNodeInfo findAllowButton(List<AccessibilityNodeInfo> nodes) {
        for (AccessibilityNodeInfo node : nodes) {
            String text = textOf(node);
            if (text.equalsIgnoreCase("Allow") || text.equals("允許") || text.equals("允许")
                    || text.equalsIgnoreCase("OK") || text.equals("確定") || text.equals("确定")) {
                if (node.isClickable()) {
                    return node;
                }
                AccessibilityNodeInfo parent = node.getParent();
                if (parent != null && parent.isClickable()) {
                    return parent;
                }
                return node;
            }
        }
        return null;
    }

    private boolean clickNode(AccessibilityNodeInfo node) {
        AccessibilityNodeInfo current = node;
        while (current != null) {
            if (current.isClickable()
                    && current.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                return true;
            }
            current = current.getParent();
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_CLICK);
    }

    /** A pending BSSID becomes trusted once its dialog is gone and wireless
     *  debugging is on, i.e. the user allowed that network manually. */
    private void promotePendingIfAllowed(SharedPreferences prefs) {
        Set<String> pending = prefs.getStringSet("auto_allow_pending_bssids", null);
        if (pending == null || pending.isEmpty()) {
            return;
        }
        int wifiEnabled = android.provider.Settings.Global.getInt(
                getContentResolver(), "adb_wifi_enabled", 0);
        if (wifiEnabled != 1) {
            return;
        }
        Set<String> whitelist = prefs.getStringSet("auto_allow_bssids", null);
        Set<String> updated = whitelist == null ? new HashSet<>() : new HashSet<>(whitelist);
        updated.addAll(pending);
        prefs.edit().putStringSet("auto_allow_bssids", updated)
                .remove("auto_allow_pending_bssids").apply();
        Log.i(TAG, "Auto-allow: trusted BSSIDs now " + updated);
    }

    private String extractBssid(List<AccessibilityNodeInfo> nodes) {
        for (AccessibilityNodeInfo node : nodes) {
            Matcher m = MAC_PATTERN.matcher(textOf(node));
            if (m.find()) {
                return m.group().toLowerCase(Locale.ROOT);
            }
        }
        return null;
    }

    private String summarize(List<AccessibilityNodeInfo> nodes) {
        StringBuilder sb = new StringBuilder();
        for (AccessibilityNodeInfo node : nodes) {
            String text = textOf(node);
            if (!text.isEmpty()) {
                if (sb.length() > 0) {
                    sb.append(" | ");
                }
                sb.append(text);
                if (sb.length() > 300) {
                    break;
                }
            }
        }
        return sb.toString();
    }
}
