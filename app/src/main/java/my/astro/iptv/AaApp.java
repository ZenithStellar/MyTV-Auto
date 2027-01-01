package my.astro.iptv;

import android.app.Application;

/**
 * Installs a process-wide crash handler that writes the stack trace to
 * files/aa_crash.txt, so crashes that happen while Android Auto binds the
 * MediaLibraryService (no Activity on screen) are still visible later in
 * the "MyTV AA Status" screen.
 */
public class AaApp extends Application {

    static final String CRASH_FILE = "aa_crash.txt";

    @Override
    public void onCreate() {
        super.onCreate();
        final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            try {
                java.io.StringWriter sw = new java.io.StringWriter();
                e.printStackTrace(new java.io.PrintWriter(sw));
                java.io.FileWriter w = new java.io.FileWriter(new java.io.File(getFilesDir(), CRASH_FILE), false);
                w.write(sw.toString());
                w.close();
            } catch (Throwable ignored) { }
            if (prev != null) prev.uncaughtException(t, e);
        });
    }
}
