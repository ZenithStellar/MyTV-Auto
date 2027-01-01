package my.astro.iptv;

import android.app.Activity;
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

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setTheme(android.R.style.Theme_Material_Light_NoActionBar);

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

    private void check() {
        PlaylistCache cache = new PlaylistCache(this);
        java.util.List<MainActivity.Channel> dbCh = cache.loadAllAny();
        StringBuilder sb = new StringBuilder();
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
        synchronized (AutoMediaService.DIAG) {
            if (AutoMediaService.DIAG.isEmpty()) {
                sb.append("(tiada panggilan AA lagi — buka Android Auto dalam kereta/emulator, pilih app ni, pastu balik sini)\n");
            } else {
                for (String d : AutoMediaService.DIAG) sb.append(d).append("\n");
            }
        }
        status.setText(sb.toString());
    }
}
