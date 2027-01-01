package my.astro.iptv;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.os.Build;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.Deque;
import java.util.List;
import java.util.Locale;

/**
 * v3.24 — in-app diagnostics log.
 *
 * Playback problems ("it lags", "it loops", "it stops") are almost impossible to diagnose
 * from a description alone, and the user cannot run adb. This keeps a small ring buffer of
 * the events that actually matter — channel opens, buffer profiles, stalls, errors — and
 * exposes it as copyable text from Settings.
 *
 * Design rules:
 *  - Bounded (500 lines). A runaway logger must never grow without limit on a phone.
 *  - Cheap. Called on the player's listener thread; appends a formatted string and returns.
 *  - Never throws. A logging failure must not break playback.
 *  - Survives the session in memory only; the user copies it while the app is open.
 */
public final class DiagLog {

    private static final int MAX_LINES = 500;
    private static final Deque<String> LINES = new ArrayDeque<>();
    private static final SimpleDateFormat TS =
            new SimpleDateFormat("HH:mm:ss.SSS", Locale.US);

    /** Events that happened before the log existed (e.g. app start) get a marker. */
    private static final long START_MS = System.currentTimeMillis();

    private DiagLog() { }

    private static String stamp() {
        return TS.format(new Date());
    }

    private static synchronized void add(String level, String tag, String msg) {
        try {
            String line = stamp() + " " + level + "/" + tag + ": " + msg;
            LINES.addLast(line);
            while (LINES.size() > MAX_LINES) LINES.removeFirst();
        } catch (Throwable ignored) { }
    }

    public static void i(String tag, String msg) { add("I", tag, msg); }
    public static void w(String tag, String msg) { add("W", tag, msg); }
    public static void e(String tag, String msg) { add("E", tag, msg); }

    public static void e(String tag, String msg, Throwable t) {
        String detail = msg;
        if (t != null) {
            detail += " | " + t.getClass().getSimpleName()
                    + (t.getMessage() == null ? "" : ": " + t.getMessage());
            // One frame of context is enough to point at the code path; a full stack
            // trace would eat the ring buffer.
            StackTraceElement[] st = t.getStackTrace();
            if (st != null && st.length > 0) detail += " @ " + st[0];
        }
        add("E", tag, detail);
    }

    /** Everything in the ring buffer, oldest first. */
    public static synchronized List<String> lines() {
        return new ArrayList<>(LINES);
    }

    public static synchronized int size() {
        return LINES.size();
    }

    public static synchronized void clear() {
        LINES.clear();
    }

    /** Filename used when the log is shared as a file, e.g. mytv-diagnostics-20261214-0041.txt */
    public static String fileName() {
        return "mytv-diagnostics-"
                + new SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(new Date())
                + ".txt";
    }

    /**
     * v3.27 - write the report to a real .txt file and return it, or null on failure.
     *
     * Sharing as EXTRA_TEXT loses long logs: Telegram truncates a message and some
     * targets refuse anything past a few KB, so the useful part (the actual errors)
     * gets cut off. A file has no such limit and arrives intact.
     *
     * Written into the app's own cache dir and exposed through FileProvider, so no
     * storage permission is needed on any API level.
     */
    public static java.io.File writeFile(Context ctx) {
        if (ctx == null) return null;
        try {
            java.io.File dir = new java.io.File(ctx.getCacheDir(), "diagnostics");
            if (!dir.exists() && !dir.mkdirs()) return null;
            java.io.File f = new java.io.File(dir, fileName());
            java.io.BufferedWriter w = new java.io.BufferedWriter(
                    new java.io.OutputStreamWriter(
                            new java.io.FileOutputStream(f), "UTF-8"));
            try {
                w.write(report(ctx));
            } finally {
                w.close();
            }
            return f;
        } catch (Throwable t) {
            return null;
        }
    }

    /** Report text, for the copy-to-clipboard path. */
    public static String report(Context ctx) {
        StringBuilder sb = new StringBuilder(8192);
        sb.append("=== MyTV IPTV diagnostics ===\n");
        try {
            sb.append("time    : ").append(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
                    .format(new Date())).append('\n');
            sb.append("device  : ").append(Build.MANUFACTURER).append(' ')
                    .append(Build.MODEL).append(" (Android ")
                    .append(Build.VERSION.RELEASE).append(" / API ")
                    .append(Build.VERSION.SDK_INT).append(")\n");
            if (ctx != null) {
                android.content.pm.PackageInfo pi =
                        ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
                sb.append("app     : ").append(pi.versionName)
                        .append(" (build ").append(pi.versionCode).append(")\n");
            }
            sb.append("uptime  : ").append((System.currentTimeMillis() - START_MS) / 1000)
                    .append("s of logging\n");
            if (ctx != null) {
                android.util.DisplayMetrics m = ctx.getResources().getDisplayMetrics();
                sb.append("screen  : ").append(m.widthPixels).append('x')
                        .append(m.heightPixels).append("px - density ")
                        .append(String.format(java.util.Locale.US, "%.1f", m.density)).append("x - ")
                        .append(m.widthPixels >= m.heightPixels ? "landscape" : "portrait")
                        .append(" (now)\n");
            }
        } catch (Throwable t) {
            sb.append("header  : unavailable (").append(t.getClass().getSimpleName()).append(")\n");
        }
        sb.append("--------------------------------\n");
        List<String> ls;
        synchronized (DiagLog.class) { ls = new ArrayList<>(LINES); }
        if (ls.isEmpty()) {
            sb.append("(no events yet — play a channel first)\n");
        } else {
            for (String l : ls) sb.append(l).append('\n');
        }
        sb.append("=== end ===\n");
        return sb.toString();
    }

    /** Copy the report to the clipboard. Returns the text that was copied. */
    public static String copyToClipboard(Context ctx) {
        String text = report(ctx);
        try {
            ClipboardManager cm = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("MyTV diagnostics", text));
        } catch (Throwable ignored) { }
        return text;
    }
}
