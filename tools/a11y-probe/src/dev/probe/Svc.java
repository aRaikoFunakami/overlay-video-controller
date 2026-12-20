package dev.probe;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.*;
import android.graphics.Path;
import android.graphics.Rect;
import android.media.*;
import android.os.*;
import android.util.Log;
import android.view.accessibility.*;
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction;
import java.util.*;

// ponytail: test-only probe driven by `am broadcast -a probe.CMD` from adb shell (DUMP permission required); uninstall after testing.
public class Svc extends AccessibilityService {
    static final String T = "A11yProbe";
    AudioManager am;
    AudioFocusRequest focus;
    long t0;

    @Override protected void onServiceConnected() {
        am = getSystemService(AudioManager.class);
        registerReceiver(new BroadcastReceiver() {
            public void onReceive(Context c, Intent i) { handle(i.getStringExtra("cmd"), i.getStringExtra("arg")); }
        }, new IntentFilter("probe.CMD"), "android.permission.DUMP", null, RECEIVER_EXPORTED); // only senders holding DUMP (adb shell) can drive it
        am.registerAudioPlaybackCallback(new AudioManager.AudioPlaybackCallback() {
            @Override public void onPlaybackConfigChanged(List<AudioPlaybackConfiguration> l) {
                log("playbackChanged active=" + l.size() + " t+" + (SystemClock.uptimeMillis() - t0) + "ms musicActive=" + am.isMusicActive());
            }
        }, null);
        log("connected");
    }

    void handle(String cmd, String arg) {
        try {
            switch (cmd) {
                case "click": {
                    AccessibilityNodeInfo n = clickable(find(arg));
                    log("click '" + arg + "' node=" + brief(n) + (n == null ? "" : " result=" + n.performAction(AccessibilityNodeInfo.ACTION_CLICK)));
                    break;
                }
                case "clickat": {
                    String[] p = arg.split(",");
                    AccessibilityNodeInfo n = at(Integer.parseInt(p[0]), Integer.parseInt(p[1]));
                    log("clickat " + arg + " node=" + brief(n) + (n == null ? "" : " result=" + n.performAction(AccessibilityNodeInfo.ACTION_CLICK)));
                    break;
                }
                case "info": {
                    AccessibilityNodeInfo n = arg.equals("seek") ? seek() : find(arg);
                    log("info " + brief(n) + " actions=" + actions(n) + " range=" + range(n));
                    break;
                }
                case "progress": {
                    AccessibilityNodeInfo n = seek();
                    Bundle b = new Bundle();
                    b.putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, Float.parseFloat(arg));
                    boolean r = n != null && n.performAction(AccessibilityAction.ACTION_SET_PROGRESS.getId(), b);
                    log("progress " + arg + " before=" + range(n) + " result=" + r);
                    new Handler(Looper.getMainLooper()).postDelayed(() -> log("progress after=" + range(seek())), 1500);
                    break;
                }
                case "tap": { // gesture tap, e.g. to reveal hidden player controls
                    String[] p = arg.split(",");
                    Path path = new Path();
                    path.moveTo(Float.parseFloat(p[0]), Float.parseFloat(p[1]));
                    boolean r = dispatchGesture(new GestureDescription.Builder()
                            .addStroke(new GestureDescription.StrokeDescription(path, 0, 50)).build(), null, null);
                    log("tap " + arg + " dispatched=" + r);
                    break;
                }
                case "focus": { // arg: gain | transient
                    t0 = SystemClock.uptimeMillis();
                    focus = new AudioFocusRequest.Builder(arg.equals("gain") ? AudioManager.AUDIOFOCUS_GAIN : AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                            .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build())
                            .setOnAudioFocusChangeListener(f -> log("focusChange " + f)).build();
                    int r = am.requestAudioFocus(focus);
                    log("focus " + arg + " result=" + r + " (1=granted) musicActive=" + am.isMusicActive());
                    new Thread(() -> { // poll until other app's music stops
                        long s = SystemClock.uptimeMillis();
                        while (am.isMusicActive() && SystemClock.uptimeMillis() - s < 5000) SystemClock.sleep(5);
                        log("musicInactive after " + (SystemClock.uptimeMillis() - s) + "ms (5000=timeout)");
                    }).start();
                    break;
                }
                case "release": {
                    t0 = SystemClock.uptimeMillis();
                    log("release result=" + am.abandonAudioFocusRequest(focus));
                    break;
                }
                case "list": { // nodes whose top is above y=arg
                    Rect r = new Rect();
                    for (AccessibilityNodeInfo n : all()) { n.getBoundsInScreen(r); if (r.top < Integer.parseInt(arg)) log("  " + brief(n) + (n.isClickable() ? " clickable" : "") + (n.isVisibleToUser() ? "" : " invisible")); }
                    break;
                }
                case "action": { // arg: target,hexActionId  (target "seek" = seek bar)
                    String[] p = arg.split(",");
                    AccessibilityNodeInfo n = p[0].equals("seek") ? seek() : find(p[0]);
                    log("action " + arg + " before='" + (n == null ? null : n.getContentDescription()) + "' result=" + (n != null && n.performAction(Integer.parseInt(p[1], 16))));
                    final AccessibilityNodeInfo m = n;
                    new Handler(Looper.getMainLooper()).postDelayed(() -> { if (m != null) { m.refresh(); log("action after='" + m.getContentDescription() + "'"); } }, 800);
                    break;
                }
                default: log("unknown " + cmd);
            }
        } catch (Exception e) { Log.e(T, "cmd failed", e); }
    }

    List<AccessibilityNodeInfo> all() {
        List<AccessibilityNodeInfo> out = new ArrayList<>();
        for (AccessibilityWindowInfo w : getWindows()) {
            AccessibilityNodeInfo r = w.getRoot();
            if (r == null || "dev.probe".contentEquals(String.valueOf(r.getPackageName()))) continue;
            Deque<AccessibilityNodeInfo> q = new ArrayDeque<>(List.of(r));
            while (!q.isEmpty()) {
                AccessibilityNodeInfo n = q.poll();
                out.add(n);
                for (int i = 0; i < n.getChildCount(); i++) if (n.getChild(i) != null) q.add(n.getChild(i));
            }
        }
        return out;
    }

    AccessibilityNodeInfo find(String label) {
        for (AccessibilityNodeInfo n : all())
            if (label.contentEquals(String.valueOf(n.getContentDescription())) || label.contentEquals(String.valueOf(n.getText())) || String.valueOf(n.getViewIdResourceName()).endsWith("/" + label)) return n;
        return null;
    }

    AccessibilityNodeInfo seek() {
        for (AccessibilityNodeInfo n : all()) if (n.getRangeInfo() != null || String.valueOf(n.getClassName()).endsWith("SeekBar")) return n;
        return null;
    }

    AccessibilityNodeInfo at(int x, int y) { // smallest clickable node containing the point
        AccessibilityNodeInfo best = null; Rect r = new Rect(), br = new Rect();
        for (AccessibilityNodeInfo n : all()) {
            n.getBoundsInScreen(r);
            if (n.isClickable() && r.contains(x, y) && (best == null || r.width() * r.height() < br.width() * br.height())) { best = n; br.set(r); }
        }
        return best;
    }

    static AccessibilityNodeInfo clickable(AccessibilityNodeInfo n) {
        while (n != null && !n.isClickable()) n = n.getParent();
        return n;
    }

    static String brief(AccessibilityNodeInfo n) {
        if (n == null) return "null";
        Rect r = new Rect(); n.getBoundsInScreen(r);
        return n.getClassName() + " " + n.getViewIdResourceName() + " " + r.toShortString() + " '" + n.getContentDescription() + "/" + n.getText() + "'";
    }

    static String actions(AccessibilityNodeInfo n) {
        if (n == null) return "-";
        StringBuilder s = new StringBuilder();
        for (AccessibilityAction a : n.getActionList()) s.append((a.getLabel() != null ? a.getLabel() : "0x" + Integer.toHexString(a.getId()))).append(' ');
        return s.toString();
    }

    static String range(AccessibilityNodeInfo n) {
        if (n == null) return "-";
        n.refresh();
        AccessibilityNodeInfo.RangeInfo r = n.getRangeInfo();
        return r == null ? "none" : r.getMin() + ".." + r.getMax() + " cur=" + r.getCurrent() + " type=" + r.getType() + " desc='" + n.getContentDescription() + "'";
    }

    static void log(String s) { Log.i(T, s); }
    @Override public void onAccessibilityEvent(AccessibilityEvent e) {}
    @Override public void onInterrupt() {}
}
