package my.astro.iptv.auto;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.view.Gravity;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * Phone-side launcher screen. The real UI lives in the car (Android Auto
 * media source); this screen just proves the app is installed, fetches the
 * playlist and shows the browse-tree counts.
 */
public class LauncherActivity extends Activity {

    private TextView status;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setTheme(android.R.style.Theme_Material_Light_NoActionBar);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(24), dp(48), dp(24), dp(24));
        root.setBackgroundColor(Color.WHITE);

        TextView title = new TextView(this);
        title.setText("MyTV Auto");
        title.setTextSize(26);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextColor(Color.rgb(17, 24, 41));
        root.addView(title);

        TextView sub = new TextView(this);
        sub.setText("Android Auto media source — buka Android Auto dalam kereta, pilih \"MyTV Auto\".\n\nMain dalam kereta adalah AUDIO sahaja (polisi Android Auto). Radio/SYOK main penuh; channel TV dapat bunyi.");
        sub.setTextSize(14);
        sub.setTextColor(Color.rgb(75, 85, 99));
        sub.setPadding(0, dp(12), 0, dp(12));
        root.addView(sub);

        status = new TextView(this);
        status.setTextSize(14);
        status.setTypeface(Typeface.MONOSPACE);
        status.setTextColor(Color.rgb(17, 24, 41));
        root.addView(status);

        ScrollView scroll = new ScrollView(this);
        scroll.addView(root);
        setContentView(scroll);

        checkPlaylist();
    }

    private void checkPlaylist() {
        status.setText("Loading playlist…\n" + MyTvAutoService.DEFAULT_PLAYLIST_URL);
        new Thread(() -> {
            String msg;
            try {
                String text = MyTvAutoService.fetch(MyTvAutoService.DEFAULT_PLAYLIST_URL);
                PlaylistParser p = PlaylistParser.parse(text);
                int channels = 0;
                for (PlaylistParser.Group g : p.groups) channels += g.channels.size();
                StringBuilder sb = new StringBuilder();
                sb.append("Playlist OK — ").append(p.groups.size())
                        .append(" group, ").append(channels).append(" channel\n\n");
                int shown = 0;
                for (PlaylistParser.Group g : p.groups) {
                    if (g.channels.isEmpty()) continue;
                    sb.append("• ").append(g.name).append(" (").append(g.channels.size()).append(")\n");
                    if (++shown >= 20) {
                        sb.append("…\n");
                        break;
                    }
                }
                sb.append("\nSambung telefon ke Android Auto dan buka \"MyTV Auto\".");
                msg = sb.toString();
            } catch (Throwable t) {
                msg = "Gagal load playlist:\n" + t.getMessage();
            }
            String m = msg;
            runOnUiThread(() -> status.setText(m));
        }, "playlist-check").start();
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
