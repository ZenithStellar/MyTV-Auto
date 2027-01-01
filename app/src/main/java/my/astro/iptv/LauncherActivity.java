package my.astro.iptv;

import android.app.Activity;
import android.content.ComponentName;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * Phone-side diagnostics screen for the Android Auto media source.
 * Shows the AA channel-cache state so "loading" in the car can be diagnosed
 * from the phone: cache channel count, the playlist URL that filled it, and
 * the first channels. The real UI in the car is the AA media source itself.
 */
public class LauncherActivity extends Activity {

    private TextView status;

    private static final String CRASH_FILE = "aa_crash.txt";

    private void installCrashHandler() {
        final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            try {
                java.io.StringWriter sw = new java.io.StringWriter();
                e.printStackTrace(new java.io.PrintWriter(sw));
                java.io.File f = new java.io.File(getFilesDir(), CRASH_FILE);
                java.io.FileWriter w = new java.io.FileWriter(f, false);
                w.write(sw.toString());
                w.close();
            } catch (Throwable ignored) { }
            if (prev != null) prev.uncaughtException(t, e);
        });
    }

    private void uninstallCrashHandler() {
        // keep it simple: leave the handler installed for the process
    }

    private String lastCrash() {
        try {
            java.io.File f = new java.io.File(getFilesDir(), CRASH_FILE);
            if (!f.exists()) return null;
            java.io.BufferedReader r = new java.io.BufferedReader(new java.io.FileReader(f));
            StringBuilder sb = new StringBuilder();
            String l;
            while ((l = r.readLine()) != null) {
                sb.append(l).append('\n');
                if (sb.length() > 4000) break;
            }
            r.close();
            return sb.toString();
        } catch (Throwable ignored) { return null; }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        installCrashHandler();
        super.onCreate(savedInstanceState);
        setTheme(android.R.style.Theme_Material_Light_NoActionBar);
        try {
            buildUi();
        } catch (Throwable t) {
            // Never die silently: show the exception on screen so it can be
            // screenshotted and reported.
            TextView err = new TextView(this);
            err.setText("LauncherActivity crash: " + t + "\n\n" + android.util.Log.getStackTraceString(t));
            err.setTextSize(12);
            err.setTypeface(Typeface.MONOSPACE);
            err.setTextColor(Color.rgb(180, 0, 0));
            err.setPadding(24, 24, 24, 24);
            ScrollView sc = new ScrollView(this);
            sc.addView(err);
            setContentView(sc);
        }
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = Math.round(24 * getResources().getDisplayMetrics().density);
        root.setPadding(pad, pad * 2, pad, pad);
        root.setBackgroundColor(Color.WHITE);

        TextView title = new TextView(this);
        title.setText("MyTV IPTV AA");
        title.setTextSize(26);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextColor(Color.rgb(17, 24, 41));
        root.addView(title);

        TextView sub = new TextView(this);
        sub.setText("Android Auto media source. Dalam kereta: buka Android Auto, pilih \"MyTV IPTV AA\". Main dalam kereta = AUDIO sahaja (polisi AA).");
        sub.setTextSize(14);
        sub.setTextColor(Color.rgb(75, 85, 99));
        sub.setPadding(0, Math.round(pad * 0.5f), 0, pad);
        root.addView(sub);

        status = new TextView(this);
        status.setTextSize(13);
        status.setTypeface(Typeface.MONOSPACE);
        status.setTextColor(Color.rgb(17, 24, 41));
        root.addView(status);

        ScrollView scroll = new ScrollView(this);
        scroll.addView(root);
        setContentView(scroll);

        check();
    }

    private final android.os.Handler refreshHandler = new android.os.Handler();
    private final Runnable refreshLoop = this::check;

    @Override
    protected void onResume() {
        super.onResume();
        check();
        refreshHandler.postDelayed(refreshLoop, 3000);
    }

    @Override
    protected void onPause() {
        super.onPause();
        refreshHandler.removeCallbacks(refreshLoop);
    }

    private boolean selfTestStarted = false;

    private void check() {
        try {
            checkInternal();
        } catch (Throwable t) {
            if (status != null) status.setText("Status error: " + t);
        }
    }

    private void checkInternal() {
        PlaylistCache cache = new PlaylistCache(this);
        java.util.List<MainActivity.Channel> dbCh = cache.loadAllAny();
        StringBuilder sb = new StringBuilder();
        String crash = lastCrash();
        if (crash != null) {
            sb.append("=== CRASH LEPAS ===\n").append(crash).append("\n");
        }
        sb.append("Cache DB: ").append(dbCh.size()).append(" channel\n");
        sb.append("Cache url: ").append(cache.savedUrl() == null ? "(kosong)" : cache.savedUrl()).append("\n\n");
        int shown = 0;
        for (MainActivity.Channel ch : dbCh) {
            sb.append("• [").append(ch.group).append("] ").append(ch.name)
              .append(ch.drmKid != null ? " 🔑" : "").append("\n");
            if (++shown >= 20) {
                sb.append("…\n");
                break;
            }
        }
        if (dbCh.isEmpty()) {
            sb.append("\nCache kosong — buka app ni (tekan refresh menu dalam app) atau tunggu, AA akan muat playlist default sendiri.\n");
        }
        sb.append("\n--- Log Android Auto (60 terakhir) ---\n");
        boolean anyDiag = false;
        synchronized (AutoMediaService.DIAG) {
            for (String d : AutoMediaService.DIAG) { sb.append(d).append("\n"); anyDiag = true; }
        }
        if (!anyDiag) {
            // in-memory ring empty (fresh process) -> show the persisted log
            try {
                java.io.File df = new java.io.File(getFilesDir(), "aa_diag.txt");
                if (df.exists()) {
                    java.io.BufferedReader r = new java.io.BufferedReader(new java.io.FileReader(df));
                    java.util.ArrayList<String> tail = new java.util.ArrayList<>();
                    String l;
                    while ((l = r.readLine()) != null) {
                        tail.add(l);
                        if (tail.size() > 60) tail.remove(0);
                    }
                    r.close();
                    for (String t : tail) { sb.append(t).append("\n"); anyDiag = true; }
                }
            } catch (Throwable ignored) { }
        }
        if (!anyDiag) {
            sb.append("(tiada panggilan AA lagi — buka Android Auto dalam kereta/emulator, pilih app ni, pastu balik sini)\n");
        }
        status.setText(sb.toString());
        // Only self-bind once — otherwise the completion callback (check())
        // re-triggers another self-bind in an endless bind/rebind loop.
        if (!selfTestStarted) {
            selfTestStarted = true;
            selfBindTest();
        }
    }

    /**
     * Bind our OWN MediaLibraryService exactly like Android Auto would
     * (session token + browse root) and print the result. If this works on
     * the phone, the service is healthy and the problem is on the AA
     * client/car side; if it fails, the exception is the bug.
     */
    private void selfBindTest() {
        com.google.common.util.concurrent.ListenableFuture<androidx.media3.session.MediaBrowser> fut;
        try {
            androidx.media3.session.SessionToken token = new androidx.media3.session.SessionToken(
                    this, new ComponentName(this, AutoMediaService.class));
            fut = new androidx.media3.session.MediaBrowser.Builder(this, token).buildAsync();
        } catch (Throwable t) {
            AutoMediaService.diag("SELF-BIND FAILED (create): " + t);
            return;
        }
        fut.addListener(() -> {
            try {
                androidx.media3.session.MediaBrowser browser = fut.get();
                AutoMediaService.diag("SELF-BIND OK, browsing root…");
                com.google.common.util.concurrent.ListenableFuture<
                        androidx.media3.session.LibraryResult<com.google.common.collect.ImmutableList<androidx.media3.common.MediaItem>>> kids =
                        browser.getChildren("root", 0, 50, null);
                kids.addListener(() -> {
                    try {
                        androidx.media3.session.LibraryResult<com.google.common.collect.ImmutableList<androidx.media3.common.MediaItem>> r =
                                kids.get(15, java.util.concurrent.TimeUnit.SECONDS);
                        int n = (r.value != null) ? r.value.size() : -1;
                        AutoMediaService.diag("SELF-BIND getChildren(root) -> resultCode=" + r.resultCode + " items=" + n);
                        runOnUiThread(this::check);
                        browser.release();
                    } catch (Throwable t) {
                        AutoMediaService.diag("SELF-BIND getChildren ERROR: " + t);
                        runOnUiThread(this::check);
                    }
                }, getMainExecutor());
            } catch (Throwable t) {
                AutoMediaService.diag("SELF-BIND FAILED: " + t);
                runOnUiThread(this::check);
            }
        }, getMainExecutor());
    }
}
