package my.astro.iptv;

import android.app.Activity;
import android.app.PictureInPictureParams;
import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.text.Editable;
import android.util.Rational;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.text.style.StyleSpan;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DefaultDataSource;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.dash.DashMediaSource;
import androidx.media3.exoplayer.hls.HlsMediaSource;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy;
import androidx.media3.ui.PlayerView;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@UnstableApi
public class MainActivity extends Activity {

    private static final String PLAYLIST_URL =
        "https://raw.githubusercontent.com/ZenithStellar/mytviptv/main/mytviptv.m3u";
    /**
     * v3.33.12 — default User-Agent is OTT Navigator 1.7.7.1, built at runtime with
     * THIS install's own hash (generated once per install, 6-7 chars) and this
     * device's Android release. The real app does the same, so every user looks like
     * a separate OTT Navigator install instead of all sharing one baked-in hash.
     * 1.7.7.1 builds the UA without the space after "Linux;" — see h92.e in its dex.
     * A value the user picks in Settings still wins and is stored in prefs.
     */
    private static final String UA_APP_VERSION = "1.7.7.1";
    private static String UA_HASH = null;

    private static String ensureUaHash(android.content.SharedPreferences p) {
        String h = p.getString(KEY_UA_HASH, "");
        if (h == null || h.length() < 6) {
            java.security.SecureRandom r = new java.security.SecureRandom();
            String abc = "abcdefghijklmnopqrstuvwxyz0123456789";
            int len = 6 + r.nextInt(2);
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < len; i++) sb.append(abc.charAt(r.nextInt(abc.length())));
            h = sb.toString();
            p.edit().putString(KEY_UA_HASH, h).apply();
        }
        UA_HASH = h;
        return h;
    }

    private static String defaultUa() {
        // v3.33.22 — the default UA carries the per-install generated hash again
        // (like the real app). A provider gate that pins a specific hash gets its
        // own UA via that playlist's UA field, not from this default.
        String h = (UA_HASH == null) ? "ckfq9k" : UA_HASH;
        return "OTT Navigator/1.7.5.1 (Linux; Android 11; " + h + ") ExoPlayerLib/2.15.1";
    }

    /** v3.33.14 — label for the Default preset row, showing the generated hash. */
    private static String defaultUaLabel() {
        String h = (UA_HASH == null) ? "ckfq9k" : UA_HASH;
        return "Default (OTT Navigator 1.7.5.1 \u00b7 " + h + ")";
    }

    /** v3.33.11 — default that earlier builds baked in; migrated away on start. */
    private static final String OLD_FALLBACK_UA =
        "OTT Navigator/1.7.5.1 (Linux; Android 11; ckfq9k) ExoPlayerLib/2.15.1";

    private PlayerView playerView;
    private ListView listView;
    private EditText searchBox;
    private android.widget.LinearLayout emptyState;
    private TextView emptyMsg;
    private String lastLoadError = null;
    private PlaylistCache cache;  // v3.6 — SQLite playlist cache
    private LinearLayout updateBanner;  // v3.10 — in-app update notice
    private FrameLayout listWrapRef;    // v3.10.1 — list container (restore after landscape)
    // v3.12 — quality selector (Emperor TV pattern): caps on DefaultTrackSelector.
    // AUTO = no cap → ExoPlayer ABR (DefaultBandwidthMeter) adapts to the network.
    private static final String KEY_QUALITY = "quality_idx";
    private static final String[] Q_NAME = {"Auto", "1080p FHD", "720p HD", "480p SD", "360p Low"};
    private static final String[] Q_DESC = {
        "Adaptive to your internet speed",
        "Highest quality (fast connection)",
        "Sharp & stable (standard)",
        "Saves data & avoids buffering",
        "Slow connection / weak signal"};
    private static final int[] Q_HEIGHT = {Integer.MAX_VALUE, 1080, 720, 480, 360};
    private static final int[] Q_BITRATE = {Integer.MAX_VALUE, 8_000_000, 4_000_000, 1_500_000, 800_000};
    private int qualityIdx = 0;
    private android.widget.FrameLayout qualityBtn;
    // v3.12.3 — live video info (resolution/bitrate) ticker
    private TextView videoInfo;           // landscape bar chip (Speed)
    private androidx.media3.exoplayer.upstream.DefaultBandwidthMeter bandwidthMeter;
    // v3.12.6 — realistic speed: median of the last 12 per-sample throughputs
    // (the raw estimate spikes to 200+ Mbps on tiny fast segments)
    private final java.util.ArrayDeque<Long> speedSamples = new java.util.ArrayDeque<>();
    private final androidx.media3.exoplayer.upstream.BandwidthMeter.EventListener speedListener =
        new androidx.media3.exoplayer.upstream.BandwidthMeter.EventListener() {
            @Override public void onBandwidthSample(int elapsedMs, long bytes, long bitrate) {
                if (elapsedMs > 0 && bytes > 0) {
                    long bps = bytes * 8000L / elapsedMs;
                    synchronized (speedSamples) {
                        speedSamples.addLast(bps);
                        while (speedSamples.size() > 12) speedSamples.removeFirst();
                    }
                }
            }
        };
    private long smoothedSpeedBps() {
        synchronized (speedSamples) {
            if (speedSamples.isEmpty()) return 0;
            java.util.ArrayList<Long> l = new java.util.ArrayList<>(speedSamples);
            java.util.Collections.sort(l);
            return l.get(l.size() / 2);   // median — kills burst spikes
        }
    }
    private String currentTitleName = ""; // for the portrait title bar
    private String currentVideoInfo = "";
    // v3.32 - radio stations have no video track; instead of a dead black box the
    // player area shows a branded station card (note glyph + station name +
    // AUDIO ONLY caption). Detected from the real track list at READY, never from
    // the group name, so a video stream mislabelled "radio" still renders video.
    private FrameLayout radioCard;
    private android.widget.TextView radioStationName;
    private android.widget.TextView radioCaption;
    private android.widget.TextView radioBrand;
    private boolean audioOnlyStream = false;
    private int droppedFrames = 0;             // v3.33.36 - stats overlay
    // v3.33.36 - player tools: display mode, zoom, playback speed, stats overlay
    private static final String KEY_DISPLAY = "display_mode";
    private static final String KEY_ZOOM = "zoom_pct";
    private static final String KEY_SPEED = "playback_speed";
    private static final String KEY_STATS = "stats_overlay";
    private static final String KEY_TIDY_NAMES = "tidy_names";   // v3.33.37
    private static final String KEY_XTREAM_VOD = "xtream_load_vod";   // v3.33.42
    private static final String KEY_SRC_COUNTS = "source_counts";      // v3.33.46
    private static final String[] DISPLAY_NAMES = {
        "Fit (keep ratio)", "Stretch (fill screen)", "Fill (crop)",
        "16:9", "4:3"
    };
    private int displayMode = 0;
    private int zoomPct = 100;                 // 100..200
    private float playbackSpeed = 1f;
    private boolean statsOverlayOn = false;
    private boolean tidyNames = false;            // v3.33.37 - names editor toggle
    private boolean xtreamLoadVod = false;         // v3.33.42 - load Xtream movies/series
    // v3.33.43 - "what is on now" for the channel that is playing, and the last
    // stream id we already asked about (so a re-open does not re-fetch it).
    private String currentEpgInfo = "";
    private String lastEpgStreamId = "";
    private boolean zoomListenerSet = false;    // v3.33.36 - one layout listener only
    private boolean aspectGuardSet = false;     // v3.33.36 - aspect guard installed?
    private android.widget.TextView statsOverlay;
    private final Runnable statsTick = new Runnable() {
        @Override public void run() {
            updateStatsOverlay();
            uiHandler.postDelayed(this, 1000);
        }
    };
    private final Runnable infoTick = new Runnable() {
        @Override public void run() {
            if (player != null && !listShowing) {
                try {
                    // Emperor TV pattern: live bandwidth estimate from the player's
                    // DefaultBandwidthMeter — the same number the ABR engine uses
                    // to pick the representation ("Speed: %.1f Mbps").
                    long bps = smoothedSpeedBps();
                    if (bps > 0) {
                        String info = bps >= 1_000_000
                            ? String.format(java.util.Locale.US, "Speed: %.1f Mbps", bps / 1_000_000.0)
                            : "Speed: " + (bps / 1000) + " kbps";
                        if (!info.equals(currentVideoInfo)) {
                            currentVideoInfo = info;
                            if (videoInfo != null) videoInfo.setText(info);
                            setChannelTitle(currentTitleName);
                        }
                    }
                } catch (Exception ignored) { }
            }
            uiHandler.postDelayed(this, 1000);
        }
    };

    /** v3.13.8 (Emperor pattern) — no blind retries at the load layer; 4xx that
     *  can never heal fail immediately so the app layer can switch source. */
    private static final class FailFastErrorPolicy
            extends androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy {
        @Override
        public int getMinimumLoadableRetryCount(int dataType) {
            // v3.20 — hard-fail URLs (403/404/401/410) are already never-retried in
            // getRetryDelayMsFor below, so a small internal budget here costs nothing
            // on dead links. On an UNSTABLE source it is the difference between a
            // seamless internal retry and surfacing the error to the app, whose
            // recovery rebuilds the player (a black flash on every recovery).
            return 3;
        }
        @Override
        public long getRetryDelayMsFor(LoadErrorHandlingPolicy.LoadErrorInfo info) {
            Throwable t = info.exception;
            if (t instanceof androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException) {
                int code = ((androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException) t).responseCode;
                if (code == 400 || code == 401 || code == 403 || code == 404 || code == 410) {
                    return C.TIME_UNSET;   // never retry these
                }
            }
            return super.getRetryDelayMsFor(info);
        }
    }

    // ---------- v3.33.36 player tools ----------

    /** Apply the display mode + zoom to the live video surface. Called on every
     *  surface rebuild, so the setting survives orientation changes and PiP. */
    private void applyDisplaySettings() {
        if (playerView == null) return;
        try {
            android.view.View cf = playerView.findViewById(
                androidx.media3.ui.R.id.exo_content_frame);
            if (cf instanceof androidx.media3.ui.AspectRatioFrameLayout) {
                androidx.media3.ui.AspectRatioFrameLayout arf =
                    (androidx.media3.ui.AspectRatioFrameLayout) cf;
                switch (displayMode) {
                    case 1: // Stretch: fill the screen, ignore the video ratio
                        arf.setResizeMode(androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FILL);
                        break;
                    case 2: // Fill (crop): cover the screen, crop the overflow
                        arf.setResizeMode(androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_ZOOM);
                        break;
                    case 3: // 16:9
                        arf.setResizeMode(androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT);
                        arf.setAspectRatio(16f / 9f);
                        break;
                    case 4: // 4:3
                        arf.setResizeMode(androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT);
                        arf.setAspectRatio(4f / 3f);
                        break;
                    default: // Fit: keep the source ratio
                        arf.setResizeMode(androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT);
                        break;
                }
            }
            installAspectGuard();
            // Zoom: scale the surface view itself. TextureView/SurfaceView both
            // honour setScaleX/Y, and the scale is a plain view transform, so it
            // works on every surface type without touching the decoder.
            applyZoomToSurface();
            if (!zoomListenerSet) {
                zoomListenerSet = true;
                // The pivot can only be centred once the surface has a size, and
                // every surface rebuild gives it a new one - re-centre on layout.
                playerView.addOnLayoutChangeListener(
                    (v, l, t, r, b, ol, ot, or_, ob) -> applyZoomToSurface());
            }
        } catch (Throwable t) {
            DiagLog.e("Display", "apply failed: " + t.getMessage(), t);
        }
    }

    /** v3.33.36 - the pinned display ratio, or 0 when the source ratio is used. */
    private float pinnedAspect() {
        if (displayMode == 3) return 16f / 9f;
        if (displayMode == 4) return 4f / 3f;
        return 0f;
    }

    /** v3.33.36 - media3 PlayerView re-applies the SOURCE aspect ratio on every
     *  onVideoSizeChanged, which would clobber a pinned 16:9 / 4:3. The content
     *  frame's aspect listener fires right after that overwrite, so re-pin the
     *  ratio from here. setAspectRatio() only re-lays-out when the value really
     *  changes, so this converges instead of looping. */
    private void installAspectGuard() {
        if (aspectGuardSet || playerView == null) return;
        aspectGuardSet = true;
        try {
            playerView.setAspectRatioListener((target, natural, mismatch) -> {
                try {
                    float pinned = pinnedAspect();
                    if (pinned <= 0) return;
                    android.view.View cf = playerView.findViewById(
                        androidx.media3.ui.R.id.exo_content_frame);
                    if (cf instanceof androidx.media3.ui.AspectRatioFrameLayout) {
                        ((androidx.media3.ui.AspectRatioFrameLayout) cf)
                            .setAspectRatio(pinned);
                    }
                } catch (Throwable ignored) { }
            });
        } catch (Throwable ignored) { }
    }

    /** v3.33.36 - scale the video surface for zoom, pivoted at its centre. */
    private void applyZoomToSurface() {
        try {
            if (playerView == null) return;
            android.view.View sv = playerView.getVideoSurfaceView();
            if (sv == null) return;
            float z = zoomPct / 100f;
            sv.setScaleX(z);
            sv.setScaleY(z);
            if (sv.getWidth() > 0 && sv.getHeight() > 0) {
                sv.setPivotX(sv.getWidth() / 2f);
                sv.setPivotY(sv.getHeight() / 2f);
            }
        } catch (Throwable ignored) { }
    }

    /** Playback speed - 0.25x to 2x. Persisted and re-applied on every open. */
    private void applyPlaybackSpeed() {
        if (player == null) return;
        try {
            player.setPlaybackParameters(
                new androidx.media3.common.PlaybackParameters(playbackSpeed));
        } catch (Throwable ignored) { }
    }

    /** Build the stats overlay view (codec, bitrate, buffer, dropped frames). */
    private android.widget.TextView buildStatsOverlay() {
        android.widget.TextView t = new android.widget.TextView(this);
        t.setTextSize(9);
        t.setTextColor(Color.parseColor("#D8E2F0"));
        t.setTypeface(android.graphics.Typeface.MONOSPACE);
        t.setPadding(dp(8), dp(6), dp(8), dp(6));
        android.graphics.drawable.GradientDrawable bg =
            new android.graphics.drawable.GradientDrawable();
        bg.setColor(0x99000000);
        bg.setCornerRadius(dp(6));
        t.setBackground(bg);
        t.setVisibility(View.GONE);
        return t;
    }

    /** Refresh the overlay text once per second while it is visible. */
    private void updateStatsOverlay() {
        if (statsOverlay == null || !statsOverlayOn) return;
        try {
            StringBuilder sb = new StringBuilder();
            androidx.media3.common.Format vf = player == null ? null : player.getVideoFormat();
            androidx.media3.common.Format af = player == null ? null : player.getAudioFormat();
            if (vf != null) {
                sb.append("V ").append(vf.codecs == null ? "?" : vf.codecs)
                    .append(' ').append(vf.width).append('x').append(vf.height);
                if (vf.frameRate > 0) sb.append(" @").append(Math.round(vf.frameRate)).append("fps");
                if (vf.bitrate > 0) sb.append(' ').append(vf.bitrate / 1000).append("kbps");
                sb.append('\n');
            }
            if (af != null) {
                sb.append("A ").append(af.codecs == null ? "?" : af.codecs);
                if (af.sampleRate > 0) sb.append(' ').append(af.sampleRate / 1000).append("kHz");
                if (af.bitrate > 0) sb.append(' ').append(af.bitrate / 1000).append("kbps");
                sb.append('\n');
            }
            long bps = smoothedSpeedBps();
            if (bps > 0) sb.append("Net ").append(bps >= 1_000_000
                ? String.format(java.util.Locale.US, "%.1f Mbps", bps / 1_000_000.0)
                : (bps / 1000) + " kbps").append('\n');
            if (player != null) {
                long buf = player.getBufferedPosition() - player.getCurrentPosition();
                if (buf > 0) sb.append("Buf ").append(buf / 1000).append("s");
                if (droppedFrames > 0) sb.append("  Drop ").append(droppedFrames);
                sb.append('\n');
            }
            if (playbackSpeed != 1f) {
                sb.append("Speed ").append(String.format(java.util.Locale.US,
                    "%.2fx", playbackSpeed)).append('\n');
            }
            statsOverlay.setText(sb.toString().trim());
        } catch (Throwable ignored) { }
    }

    /** Show/hide the stats overlay and start/stop its 1s refresh. */
    private void setStatsOverlay(boolean on) {
        statsOverlayOn = on;
        prefs.edit().putBoolean(KEY_STATS, on).apply();
        if (statsOverlay == null && playerContainer != null) {
            statsOverlay = buildStatsOverlay();
            playerContainer.addView(statsOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.START));
        }
        if (statsOverlay != null) {
            statsOverlay.setVisibility(on ? View.VISIBLE : View.GONE);
            if (on) {
                uiHandler.removeCallbacks(statsTick);
                uiHandler.postDelayed(statsTick, 500);
                updateStatsOverlay();
            } else {
                uiHandler.removeCallbacks(statsTick);
            }
        }
        // v3.33.36 - the surface rebuild drops the overlay (playerContainer is
        // wiped); re-attach it and re-assert the display settings.
        if (on && statsOverlay != null && statsOverlay.getParent() == null
                && playerContainer != null) {
            playerContainer.addView(statsOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.START));
            statsOverlay.setVisibility(View.VISIBLE);
        }
    }

    /** v3.33.36 - turn the stats overlay on or off. */
    private void showStatsDialog() {
        java.util.List<String> keys = java.util.Arrays.asList("STAT", "STAT");
        java.util.List<String> labels = java.util.Arrays.asList(
            statsOverlayOn ? "Turn stats overlay OFF" : "Turn stats overlay ON",
            "Show for 30 seconds");
        java.util.List<String> vals = java.util.Arrays.asList(
            statsOverlayOn ? "ON" : "OFF", null);
        osdPicker("Stats overlay", keys, labels, vals, -1, w -> {
            if (w == 0) {
                setStatsOverlay(!statsOverlayOn);
            } else {
                setStatsOverlay(true);
                uiHandler.removeCallbacks(statsTick);
                uiHandler.postDelayed(() -> {
                    setStatsOverlay(false);
                    Toast.makeText(this, "Stats overlay hidden", Toast.LENGTH_SHORT).show();
                }, 30000);
            }
        });
    }

    private void showDisplayModeDialog() {
        java.util.List<String> keys = new java.util.ArrayList<>();
        java.util.List<String> labels = new java.util.ArrayList<>();
        java.util.List<String> vals = new java.util.ArrayList<>();
        for (int i = 0; i < DISPLAY_NAMES.length; i++) {
            keys.add("DSP");
            labels.add(DISPLAY_NAMES[i]);
            vals.add(i == displayMode ? "\u2713" : null);
        }
        osdPicker("Display mode", keys, labels, vals, displayMode, w -> {
            displayMode = w;
            prefs.edit().putInt(KEY_DISPLAY, w).apply();
            applyDisplaySettings();
            Toast.makeText(this, "Display: " + DISPLAY_NAMES[w], Toast.LENGTH_SHORT).show();
        });
    }

    private void showZoomDialog() {
        final int[] vals = {100, 125, 150, 175, 200};
        int sel = -1;
        java.util.List<String> keys = new java.util.ArrayList<>();
        java.util.List<String> labels = new java.util.ArrayList<>();
        java.util.List<String> vv = new java.util.ArrayList<>();
        for (int i = 0; i < vals.length; i++) {
            if (vals[i] == zoomPct) sel = i;
            keys.add("ZM");
            labels.add(vals[i] + "%");
            vv.add(vals[i] == zoomPct ? "\u2713" : null);
        }
        osdPicker("Zoom", keys, labels, vv, sel, w -> {
            zoomPct = vals[w];
            prefs.edit().putInt(KEY_ZOOM, zoomPct).apply();
            applyDisplaySettings();
            Toast.makeText(this, "Zoom: " + zoomPct + "%", Toast.LENGTH_SHORT).show();
        });
    }

    private void showSpeedDialog() {
        final float[] vals = {0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f};
        int sel = -1;
        java.util.List<String> keys = new java.util.ArrayList<>();
        java.util.List<String> labels = new java.util.ArrayList<>();
        java.util.List<String> vv = new java.util.ArrayList<>();
        for (int i = 0; i < vals.length; i++) {
            if (Math.abs(vals[i] - playbackSpeed) < 0.01f) sel = i;
            keys.add("SPD");
            labels.add(String.format(java.util.Locale.US, "%.2fx", vals[i]));
            vv.add(Math.abs(vals[i] - playbackSpeed) < 0.01f ? "\u2713" : null);
        }
        osdPicker("Playback speed", keys, labels, vv, sel, w -> {
            playbackSpeed = vals[w];
            prefs.edit().putFloat(KEY_SPEED, playbackSpeed).apply();
            applyPlaybackSpeed();
            Toast.makeText(this, "Speed: " + String.format(java.util.Locale.US,
                "%.2fx", playbackSpeed), Toast.LENGTH_SHORT).show();
        });
    }

    // ---------- v3.33.37 names editor ----------

    /** Quality tags that are noise in a list. The source markers the user keeps
     *  ((rasmi) (Vision+) (NITRO) (PPV) (ANTIK)) are NOT in this list on purpose. */
    private static final java.util.regex.Pattern QUALITY_TAG = java.util.regex.Pattern.compile(
        "\\s*[\\(\\[]\\s*(?:4K|UHD|FHD|HD|SD|XSD|HDTV|8K|"
        + "1080[pi]|720[pi]|576[pi]|480[pi]|360[pi]|240[pi]|"
        + "DTV|SAT|IPTV|HEVC|H265|H264|50FPS|60FPS)"
        + "\\s*[\\)\\]]", java.util.regex.Pattern.CASE_INSENSITIVE);

    /** Strip the quality tags from a channel name for display. Returns the input
     *  unchanged when the toggle is off, when the name is null, or when stripping
     *  would empty it (a channel literally named "(HD)" must still show something). */
    private String tidyName(String raw) {
        if (!tidyNames || raw == null) return raw;
        try {
            String out = QUALITY_TAG.matcher(raw).replaceAll("");
            out = out.replaceAll("\\s{2,}", " ").trim();
            // a leading separator left behind by a stripped tag
            out = out.replaceAll("^[\\-–—|:,·]+\\s*", "").trim();
            if (out.isEmpty()) return raw;
            // never strip a name down to just the source marker
            if (out.replaceAll("[\\(\\[][^\\)\\]]*[\\)\\]]", "").trim().isEmpty()) {
                return raw;
            }
            return out;
        } catch (Throwable ignored) {
            return raw;
        }
    }

    /** Display name for a channel (tidy-aware). */
    private String displayName(Channel ch) {
        if (ch == null) return "";
        return tidyName(ch.name);
    }

    /** Open the names-editor page: one toggle + a live preview of the effect. */
    /** v3.33.38 - a dialog height that FITS the screen. A fixed dp height
     *  overflows a landscape phone (~360dp tall) and pushes the bottom rows
     *  (buttons included) out of reach. */
    private int fitDialogHeight(int preferredDp) {
        int screenH = getResources().getDisplayMetrics().heightPixels;
        return Math.min(dp(preferredDp), Math.max(dp(280), screenH - dp(40)));
    }

    private void showNamesEditorPage() {
        final android.app.AlertDialog.Builder builder = new android.app.AlertDialog.Builder(this);
        android.widget.LinearLayout page = new android.widget.LinearLayout(this);
        page.setOrientation(android.widget.LinearLayout.VERTICAL);
        page.setBackgroundColor(Color.parseColor("#0E0F14"));
        page.setPadding(dp(18), dp(16), dp(18), dp(14));

        // v3.33.38 - the page scrolls, the action row stays pinned at the bottom.
        // Without this the Save button was laid out below the visible area on a
        // landscape phone (fixed 520dp dialog on a ~360dp-tall screen) and could
        // not be tapped at all.
        android.widget.ScrollView scroll = new android.widget.ScrollView(this);
        scroll.setVerticalScrollBarEnabled(false);
        android.widget.LinearLayout content = new android.widget.LinearLayout(this);
        content.setOrientation(android.widget.LinearLayout.VERTICAL);
        scroll.addView(content);
        page.addView(scroll, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        TextView head = new TextView(this);
        head.setText("Names editor");
        head.setTextColor(Color.parseColor("#F2F4F8"));
        head.setTextSize(20);
        head.setTypeface(null, Typeface.BOLD);
        content.addView(head, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView sub = new TextView(this);
        sub.setText("Hide quality tags like (1080p) or (720p) in the channel list. "
            + "Source markers such as (rasmi), (Vision+), (NITRO), (PPV) and (ANTIK) are kept.");
        sub.setTextColor(Color.parseColor("#8B93A7"));
        sub.setTextSize(12);
        sub.setPadding(0, dp(6), 0, dp(14));
        content.addView(sub, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // the toggle row
        android.widget.LinearLayout toggleRow = new android.widget.LinearLayout(this);
        toggleRow.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        toggleRow.setGravity(Gravity.CENTER_VERTICAL);
        toggleRow.setPadding(0, 0, 0, 0);
        toggleRow.setMinimumHeight(dp(48));

        TextView toggleLabel = new TextView(this);
        toggleLabel.setText("Tidy channel names");
        toggleLabel.setTextColor(Color.parseColor("#D7DBE3"));
        toggleLabel.setTextSize(14);
        toggleRow.addView(toggleLabel, new LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final android.widget.Switch toggle = new android.widget.Switch(this);
        toggle.setChecked(tidyNames);
        toggleRow.addView(toggle, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        content.addView(toggleRow, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // live preview: the first few channels that actually change
        TextView previewLabel = new TextView(this);
        previewLabel.setText("PREVIEW");
        previewLabel.setTextColor(Color.parseColor("#8B93A7"));
        previewLabel.setTextSize(11);
        previewLabel.setTypeface(null, Typeface.BOLD);
        previewLabel.setLetterSpacing(0.12f);
        previewLabel.setPadding(0, dp(24), 0, dp(8));
        content.addView(previewLabel, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        final android.widget.LinearLayout previewBox = new android.widget.LinearLayout(this);
        previewBox.setOrientation(android.widget.LinearLayout.VERTICAL);
        previewBox.setPadding(dp(14), dp(12), dp(14), dp(12));
        android.graphics.drawable.GradientDrawable prevBg =
            new android.graphics.drawable.GradientDrawable();
        prevBg.setColor(Color.parseColor("#16181F"));
        prevBg.setCornerRadius(dp(12));
        prevBg.setStroke(dp(1), Color.parseColor("#262A36"));
        previewBox.setBackground(prevBg);
        content.addView(previewBox, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        final int[] shown = {0};
        final Runnable fillPreview = new Runnable() {
            @Override public void run() {
                previewBox.removeAllViews();
                shown[0] = 0;
                // temporarily apply the toggle so the preview shows the NEW state
                boolean prev = tidyNames;
                tidyNames = toggle.isChecked();
                try {
                    synchronized (channels) {
                        for (Channel ch : channels) {
                            if (shown[0] >= 6) break;
                            if (ch == null || ch.name == null) continue;
                            String t = tidyName(ch.name);
                            if (t.equals(ch.name)) continue;   // unchanged - not interesting
                            TextView row = new TextView(MainActivity.this);
                            row.setTextSize(15);
                            TextView before = new TextView(MainActivity.this);
                            before.setText(ch.name);
                            // v3.33.44 - the original name has to be legible, it is
                            // the thing the user is comparing against.
                            before.setTextColor(Color.parseColor("#8B93A7"));
                            before.setTextSize(13);
                            row.setText(t);
                            row.setTextColor(Color.parseColor("#EDF0F5"));
                            // 2dp inside a pair, 12dp between pairs: that gap ratio is
                            // what makes the pairs read as one unit.
                            before.setPadding(0, 0, 0, dp(2));
                            row.setPadding(0, 0, 0, dp(12));
                            previewBox.addView(before, new LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT));
                            previewBox.addView(row, new LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT));
                            shown[0]++;
                        }
                    }
                } finally {
                    tidyNames = prev;
                }
                if (shown[0] == 0) {
                    TextView none = new TextView(MainActivity.this);
                    none.setText("No channel names carry a quality tag in this playlist.");
                    none.setTextColor(Color.parseColor("#5F6675"));
                    none.setTextSize(12);
                    previewBox.addView(none, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT));
                }
            }
        };
        fillPreview.run();
        toggle.setOnCheckedChangeListener((b, on) -> {
            fillPreview.run();
        });

        android.widget.LinearLayout actions = new android.widget.LinearLayout(this);
        actions.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        actions.setGravity(Gravity.END);
        actions.setPadding(0, dp(8), 0, 0);
        // v3.33.44 - Save was a text link with no more weight than Cancel, so the
        // primary action was not obvious. It is a filled button now.
        TextView cancel = new TextView(this);
        cancel.setText("Cancel");
        cancel.setTextColor(Color.parseColor("#8B93A7"));
        cancel.setTextSize(15);
        cancel.setGravity(Gravity.CENTER);
        cancel.setPadding(dp(16), 0, dp(16), 0);
        cancel.setMinimumHeight(dp(40));
        actions.addView(cancel, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, dp(40)));
        TextView save = new TextView(this);
        save.setText("Save");
        save.setTextColor(Color.parseColor("#FFFFFF"));
        save.setTextSize(15);
        save.setTypeface(null, Typeface.BOLD);
        save.setGravity(Gravity.CENTER);
        save.setPadding(dp(24), 0, dp(24), 0);
        save.setMinimumHeight(dp(40));
        android.graphics.drawable.GradientDrawable saveBg =
            new android.graphics.drawable.GradientDrawable();
        saveBg.setColor(Color.parseColor("#2E6BD6"));
        saveBg.setCornerRadius(dp(20));
        save.setBackground(saveBg);
        actions.addView(save, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, dp(40)));
        page.addView(actions, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        builder.setView(page);
        final android.app.AlertDialog dlg = builder.create();
        cancel.setOnClickListener(v -> dlg.dismiss());
        save.setOnClickListener(v -> {
            tidyNames = toggle.isChecked();
            prefs.edit().putBoolean(KEY_TIDY_NAMES, tidyNames).apply();
            dlg.dismiss();
            // repaint the list so the change is visible at once
            try { filterList(searchBox == null ? "" : searchBox.getText().toString()); }
            catch (Throwable ignored) { }
            Toast.makeText(this, tidyNames
                ? "Channel names tidied" : "Original channel names restored",
                Toast.LENGTH_SHORT).show();
        });
        dlg.show();
        // v3.33.38 - fit the screen: a fixed 520dp height overflowed a landscape
        // phone and pushed the action row out of reach.
        dlg.getWindow().setLayout(ViewGroup.LayoutParams.MATCH_PARENT, fitDialogHeight(520));
        dlg.getWindow().setBackgroundDrawable(
            new android.graphics.drawable.ColorDrawable(Color.parseColor("#0E0F14")));
    }

    // ---------- v3.33.39: per-channel buffer override ----------

    /** Pick the buffer profile for one channel. "Auto" follows the learned
     *  profile; the other three pin the cushions for THIS channel only. */
    private void showBufferOverrideDialog(final Channel ch) {
        if (ch == null) return;
        final String cur = channelProfile.overrideFor(ch.url);
        // v3.33.39 - the LEARNED class, not profileFor(): that one returns the PINNED
        // profile when the channel is already pinned, which made the "Auto" row lie.
        final String learned = ChannelProfile.LoadProfile.of(
            channelProfile.get(ch.url), (int) LIVE_OFFSET_MS).label;
        final String[] opts = {
            "Auto (learned: " + learned.replace(" (manual)", "") + ")",
            "Fast - 1.2s start, 5s after a stall",
            "Cautious - 4s start, 10s after a stall",
            "Stable - 6s start, 12s after a stall"
        };
        final int[] levels = {-1, 0, 1, 2};   // -1 = auto
        int sel = cur == null || cur.isEmpty() || "auto".equals(cur) ? 0 : -1;
        java.util.List<String> keys = java.util.Arrays.asList("BUF", "BUF", "BUF", "BUF");
        java.util.List<String> labels = java.util.Arrays.asList(opts);
        java.util.List<String> vals = new java.util.ArrayList<>();
        for (int i = 0; i < opts.length; i++) vals.add(i == sel ? "\u2713" : null);
        osdPicker("Buffer - " + displayName(ch), keys, labels, vals, sel, w -> {
                int idx = levels[w];
                String level = idx < 0 ? "auto"
                    : (idx == 0 ? "fast" : idx == 1 ? "cautious" : "stable");
                channelProfile.setOverride(ch.url, level);
                boolean playing = currentChannelIndex >= 0
                    && currentChannelIndex < channels.size()
                    && channels.get(currentChannelIndex) == ch;
                Toast.makeText(this, "auto".equals(level)
                    ? "Buffer: automatic (learned)"
                    : "Buffer: " + level, Toast.LENGTH_SHORT).show();
                if (playing) {
                    Toast.makeText(this,
                        "Applies the next time this channel opens",
                        Toast.LENGTH_LONG).show();
                }
        });
    }

    private void applyQuality() {
        if (player == null) return;
        try {
            // v3.13.8 — the user's pick and the auto-downgrade both cap the tracks;
            // the stricter (lower) of the two wins.
            int h = Math.min(Q_HEIGHT[qualityIdx], autoCapHeight);
            int br = Math.min(Q_BITRATE[qualityIdx], autoCapBitrate);
            androidx.media3.common.TrackSelectionParameters p = player.getTrackSelectionParameters()
                .buildUpon()
                .setMaxVideoSize(Integer.MAX_VALUE, h)
                .setMaxVideoBitrate(br)
                .build();
            player.setTrackSelectionParameters(p);
        } catch (Exception ignored) { }
        // v3.26.1 - the quality tile is a FrameLayout holding a TextView now, so
        // Button.setText() no longer exists on it; update the label child instead.
        if (qualityLabel != null) {
            qualityLabel.setText(qualityIdx == 0 ? "HD" : Q_NAME[qualityIdx].split(" ")[0]);
        }
    }

    /** v3.13.8 (Emperor pattern) — repeated buffering on the same channel means the
     *  connection can't carry the current bitrate: cap it lower step by step
     *  (720p → 480p → 360p) instead of reloading, so playback keeps running. */
    private void onBufferingStarted() {
        long now = System.currentTimeMillis();
        if (now - lastBufferingAt < 30000) autoStep++; else autoStep = 1;
        lastBufferingAt = now;
        if (autoStep < 2) return;                       // first hiccup: leave it alone
        // v3.32.7 — radio has no video track to cap: lowering "quality" on an audio-only
        // stream does nothing except toast "Auto: lowering quality" over the station card.
        if (audioOnlyStream) return;
        int h = autoStep >= 4 ? 360 : autoStep == 3 ? 480 : 720;
        int br = h == 360 ? 800_000 : h == 480 ? 1_500_000 : 3_500_000;
        if (h >= autoCapHeight) return;                 // already capped at this level or lower
        autoCapHeight = h;
        autoCapBitrate = br;
        applyQuality();
        DiagLog.i("Audio", "auto quality cap -> " + h + "p (reselects video tracks)");
        Toast.makeText(this, "Auto: lowering quality to keep the stream smooth",
            Toast.LENGTH_SHORT).show();
    }

    private void showQualityDialog() {
        String[] items = new String[Q_NAME.length];
        for (int i = 0; i < Q_NAME.length; i++) {
            items[i] = Q_NAME[i] + "  —  " + Q_DESC[i] + (i == qualityIdx ? "   ✓" : "");
        }
        new android.app.AlertDialog.Builder(this)
            .setTitle("Video quality")
            .setItems(items, (d, which) -> {
                qualityIdx = which;
                prefs.edit().putInt(KEY_QUALITY, which).apply();
                applyQuality();
                Toast.makeText(this, "Quality: " + Q_NAME[which], Toast.LENGTH_SHORT).show();
            })
            .setNegativeButton("Cancel", null)
            .show();
    }

    // v3.11 — favourites: starred channel URLs, persisted in prefs
    private static final String KEY_FAVS = "fav_urls";
    // v3.33.19 — RECENT: last opened channels, newline-joined entry keys,
    // most recent first (max 5), persisted in prefs
    private static final String KEY_RECENTS = "recent_channels";
    private static final int RECENT_MAX = 10;   // v3.33.55 — was 5; user asked for 10
    // v3.33.20 — auto-skip a playlist source that failed this many loads in a row
    private static final String KEY_SRC_FAILS = "src_fail_counts";
    private static final int SRC_FAIL_SKIP = 3;
    // v3.33.21 — per-provider User-Agent: playlist URL -> UA. Wins over the global
    // default for that playlist's loads and its channels' playback (Tiviate pattern).
    private static final String KEY_URL_UAS = "playlist_uas";
    private final java.util.HashMap<String, String> playlistUas = new java.util.HashMap<>();
    // v3.13.11 — PIN lock for [P] portal channels (their credentials are baked into the URL)
    private static final String KEY_PIN_HASH = "pin_hash";
    // v3.13.12 — built-in PIN so the user never has to set one up
    private static final String DEFAULT_PIN = "741990";
    private String pinUnlockedFor = null;
    // v3.13.13 — session unlock: PIN asked once per app session, re-locked on leave
    private boolean pinSessionUnlocked = false;
    // v3.13.3 — last opened channel, auto-resumed on the next launch
    private static final String KEY_LAST_CH = "last_channel_url";
    private boolean autoOpenDone = false;
    private java.util.Set<String> favUrls = new java.util.HashSet<>();
    /** v3.33.18 — favourites are keyed per ENTRY (name + url), not per URL: two rows
     *  that share a stream (the same URL kept from two sources, or the same channel
     *  name on different feeds) must star/unstar independently. Legacy entries stored
     *  as a bare URL still match, and migrate to the entry key on the next toggle. */
    private static String favKey(Channel ch) {
        return (ch.name == null ? "" : ch.name) + "\u0001" + (ch.url == null ? "" : ch.url);
    }
    private boolean isFav(Channel ch) {
        if (ch == null || ch.url == null) return false;
        return favUrls.contains(favKey(ch)) || favUrls.contains(ch.url);
    }
    private void toggleFav(Channel ch) {
        if (ch == null || ch.url == null) return;
        if (isFav(ch)) {
            favUrls.remove(favKey(ch));
            favUrls.remove(ch.url);      // legacy URL-only star
        } else {
            favUrls.remove(ch.url);      // migrate a legacy star to this entry
            favUrls.add(favKey(ch));
        }
        prefs.edit().putStringSet(KEY_FAVS, favUrls).apply();
        int top = listView.getFirstVisiblePosition();
        filterList(searchBox.getText().toString());
        listView.setSelection(top);
    }

    /** v3.33.19 — remember the channel just opened: most recent first, max 5. */
    private final java.util.ArrayList<String> recentKeys = new java.util.ArrayList<>();
    private void rememberRecent(Channel ch) {
        if (ch == null || ch.url == null) return;
        String key = favKey(ch);
        recentKeys.remove(key);
        recentKeys.add(0, key);
        while (recentKeys.size() > RECENT_MAX) recentKeys.remove(recentKeys.size() - 1);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < recentKeys.size(); i++) {
            if (i > 0) sb.append('\n');
            sb.append(recentKeys.get(i));
        }
        prefs.edit().putString(KEY_RECENTS, sb.toString()).apply();
    }

    /** v3.33.20 — consecutive-failure counter per source URL (auto-skip after 3). */
    private final java.util.HashMap<String, Integer> srcFails = new java.util.HashMap<>();
    private void saveSrcFails() {
        StringBuilder sb = new StringBuilder();
        for (java.util.Map.Entry<String, Integer> e : srcFails.entrySet()) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(e.getValue()).append('|').append(e.getKey());
        }
        prefs.edit().putString(KEY_SRC_FAILS, sb.toString()).apply();
    }

    /** v3.33.21 — this playlist's own User-Agent; null = use the global default. */
    private String uaForSource(String url) {
        if (url == null) return null;
        String u = playlistUas.get(url);
        return (u == null || u.trim().isEmpty()) ? null : u.trim();
    }
    private void savePlaylistUas() {
        org.json.JSONObject o = new org.json.JSONObject();
        for (java.util.Map.Entry<String, String> e : playlistUas.entrySet()) {
            try { o.put(e.getKey(), e.getValue()); } catch (Exception ignored) { }
        }
        prefs.edit().putString(KEY_URL_UAS, o.toString()).apply();
    }

    /** v3.33.21 — RFC 7616 Digest answer (MD5 or SHA-256, qop "auth" or none). */
    public static String digestResponse(String challenge, String method, String uri,
                                        String user, String pass) {
        java.util.HashMap<String, String> p = new java.util.HashMap<>();
        String body = challenge.contains(" ") ? challenge.substring(challenge.indexOf(' ') + 1) : challenge;
        java.util.regex.Matcher m = java.util.regex.Pattern
            .compile("(\\w+)=(?:\"([^\"]*)\"|([^,\\s]*))").matcher(body);
        while (m.find()) {
            p.put(m.group(1).toLowerCase(), m.group(2) != null ? m.group(2) : m.group(3));
        }
        String realm = p.get("realm");
        String nonce = p.get("nonce");
        if (realm == null || nonce == null) return null;
        boolean sha256 = "SHA-256".equalsIgnoreCase(p.get("algorithm"));
        String qop = p.get("qop");
        boolean withAuth = qop != null && qop.contains("auth");
        String cnonce = java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        String nc = "00000001";
        java.security.MessageDigest md;
        try { md = java.security.MessageDigest.getInstance(sha256 ? "SHA-256" : "MD5"); }
        catch (Exception e) { return null; }
        String ha1 = hex(md.digest((user + ":" + realm + ":" + pass).getBytes()));
        String ha2 = hex(md.digest((method + ":" + uri).getBytes()));
        String mid = withAuth ? (":" + nonce + ":" + nc + ":" + cnonce + ":" + qop) : (":" + nonce);
        String response = hex(md.digest((ha1 + mid + ":" + ha2).getBytes()));
        StringBuilder sb = new StringBuilder("Digest username=\"").append(user)
            .append("\", realm=\"").append(realm).append("\", nonce=\"").append(nonce)
            .append("\", uri=\"").append(uri).append("\", response=\"").append(response)
            .append("\", algorithm=").append(sha256 ? "SHA-256" : "MD5");
        if (withAuth) sb.append(", qop=auth, nc=").append(nc).append(", cnonce=\"").append(cnonce).append("\"");
        String opaque = p.get("opaque");
        if (opaque != null) sb.append(", opaque=\"").append(opaque).append("\"");
        return sb.toString();
    }
    private static String hex(byte[] d) {
        StringBuilder sb = new StringBuilder(d.length * 2);
        for (byte x : d) sb.append(String.format("%02x", x));
        return sb.toString();
    }
    private android.widget.FrameLayout refreshBtn;  // one-tap playlist refresh
    private TextView nowPlaying;
    private LinearLayout videoScreen;
    private ExoPlayer player;
    private ClearKeyServer clearKeyServer;
    private boolean listShowing = true;
    private int currentChannelIndex = -1;
    private boolean landscape = false;
    private Button rotBackBtn;
    private android.widget.FrameLayout prevBtn, nextBtn, pipBtn, settingsBtn, rotateBtn;
    /** Text labels sitting on the quality tile (null for icon tiles). */
    private TextView qualityLabel;
    private LinearLayout controlsBarRef;
    private LinearLayout landscapeBar;
    private TextView nowPlayingLandscape;
    private TextView titleBar;
    private FrameLayout playerContainer;
    private android.content.SharedPreferences prefs;

    private static final String PREFS = "mytv_prefs";
    private static final String KEY_URLS = "playlist_urls";   // newline-separated
    private static final String KEY_ACTIVE = "active_playlist";
    private static final String KEY_UA = "playlist_user_agent"; // empty = defaultUa()
    /** v3.33.12 — per-install UA hash (generated once, like the real app). */
    private static final String KEY_UA_HASH = "ua_install_hash";
    private static final String KEY_UPDATE_SEEN = "update_popup_seen_versioncode";
    /** v3.33.52 — compulsory update: the user minimized this update once; the next
     *  launch gates the app behind a full-block update screen until it is applied. */
    private static final String KEY_UPDATE_GATE = "update_gate_minimized_versioncode";
    private static final String KEY_SELECTED = "playlist_selected_indices";   // v3.16 multi-select
    private static final String KEY_MULTI = "playlist_multi_mode";
    private int updateBannerVersion = -1;   // versionCode the banner currently shows

    private java.util.ArrayList<String> playlistUrls = new java.util.ArrayList<>();
    private int activePlaylist = 0;
    /**
     * v3.16.1 — the ticked playlists. No mode switch: one tick loads that source,
     * two or more ticks merge them all into one list, zero ticks loads nothing.
     */
    private final java.util.LinkedHashSet<Integer> selectedPlaylists = new java.util.LinkedHashSet<>();
    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private final Runnable autoHideLandscapeUi = this::hideLandscapeUi;
    private boolean landscapeUiVisible = true;
    // v3.29.4 — landscape channel drawer: a slide-in list over the video, opened from
    // the control bar. Emperor TV keeps the player full-bleed and puts the list on top
    // instead of splitting the screen, which is what this reproduces.
    private LinearLayout landscapeDrawerPanel;
    private View landscapeDrawerScrim;
    private boolean landscapeDrawerExpanded = false;
    private boolean landscapeDrawerOpen = false;

    /** v3.30.2 — collapse the two-column drawer back to the single category column. */
    private void collapseLandscapePane() {
        try {
            landscapeSelectedCat = null;
            landscapeDrawerExpanded = false;
            applySelectedCategory(null);
            final int screenW = getResources().getDisplayMetrics().widthPixels;
            setDrawerWidth(Math.min(dp(330), (int) (screenW * 0.36f)));
        } catch (Throwable t) {
            DiagLog.e("Drawer", "collapse failed: " + t, t);
        }
    }

    /** v3.30.9 — set the drawer overlay width (px). */
    private void setDrawerWidth(int px) {
        if (landscapeDrawerPanel == null) return;
        android.view.ViewGroup.LayoutParams cur = landscapeDrawerPanel.getLayoutParams();
        FrameLayout.LayoutParams lp = (cur instanceof FrameLayout.LayoutParams)
            ? (FrameLayout.LayoutParams) cur
            : new FrameLayout.LayoutParams(px, ViewGroup.LayoutParams.MATCH_PARENT);
        lp.width = px;
        lp.height = ViewGroup.LayoutParams.MATCH_PARENT;
        landscapeDrawerPanel.setLayoutParams(lp);
    }

    /** v3.29.9 — grow/shrink the drawer between one column and two. */
    private void animateDrawerWidth(int from, int to) {
        android.animation.ValueAnimator va =
            android.animation.ValueAnimator.ofInt(from, to);
        va.setDuration(220);
        va.addUpdateListener(a -> setDrawerWidth((int) a.getAnimatedValue()));
        va.start();
    }
    // v3.29.7 — two-pane drawer: category list left, channel list right
    private ListView landscapeCatList;
    private CategoryAdapter landscapeCatAdapter;
    private LinearLayout landscapeRightPane;
    private TextView landscapePaneTitle;
    private ListView landscapeChannelList;
    private GroupChannelsAdapter landscapeChannelAdapter;
    private String landscapeSelectedCat;
    private boolean landscapeRightPaneShown = false;
    private LinearLayout landscapeCatPane;
    private View landscapePaneDivider;
    private TextView landscapePaneEmpty;
    private java.util.LinkedHashMap<String, java.util.ArrayList<Channel>> landscapeGroupCache;

    private void hideLandscapeUi() {
        // v3.29.4 — never hide the control bar out from under an open drawer: the same
        // button closes it, and a vanished bar leaves the user stuck with a panel.
        if (landscapeDrawerOpen) { uiHandler.postDelayed(autoHideLandscapeUi, 4000); return; }
        landscapeUiVisible = false;
        if (landscapeBar != null && landscapeBar.getVisibility() == View.VISIBLE) {
            landscapeBar.animate().alpha(0f).setDuration(180)
                .withEndAction(() -> landscapeBar.setVisibility(View.GONE)).start();
        }
        rotBackBtn.setVisibility(View.GONE);
    }

    private void showLandscapeUiThenAutoHide() {
        if (!landscape || listShowing) return;
        landscapeUiVisible = true;
        landscapeBar.setVisibility(View.VISIBLE);
        landscapeBar.animate().alpha(1f).setDuration(180).start();
        rotBackBtn.setVisibility(View.GONE);  // v3.8 — detached, exit is in the bar
        uiHandler.removeCallbacks(autoHideLandscapeUi);
        uiHandler.postDelayed(autoHideLandscapeUi, 5000);
    }

    /** v3.8 — landscape icon button: translucent tile, glyph, tap action. */
    /**
     * v3.26 - landscape control tile. Takes a vector icon (or a short text label such as
     * "HD") so the landscape bar uses the same iconography as the portrait one; the emoji
     * glyphs it used to carry rendered as tofu on several Android builds.
     */
    /**
     * v3.26.1 - landscape control tile. Rebuilt on the same centred FrameLayout as the
     * portrait bar: a compound drawable is positioned by the text baseline, so even on a
     * TextView it drifts off-centre when font padding is involved.
     */
    private android.widget.FrameLayout lsIcon(VectorIcon.Icon icon, int sizeDp, int iconDp,
                                              Runnable action) {
        return iconTile(icon, sizeDp, iconDp, action);
    }

    /** Text-label variant of the landscape tile (used by the quality selector). */
    private android.widget.FrameLayout lsIconText(String label, int sizeDp, Runnable action) {
        return labelTile(label, sizeDp, action);
    }

    /**
     * v3.26.1 - centred icon tile.
     *
     * A Button under Theme.AppCompat keeps minWidth/minHeight plus 6dp insets and its own
     * background, so a compound drawable is always pushed off-centre inside a 44dp square -
     * the icon looked like it was floating toward one corner. A FrameLayout with the icon as
     * an ordinary child View centres it exactly, with nothing to fight.
     */
    private android.widget.FrameLayout iconTile(VectorIcon.Icon icon, int sizeDp,
                                                int iconDp, Runnable action) {
        android.widget.FrameLayout f = new android.widget.FrameLayout(this);
        int outer = dp(sizeDp);
        f.setLayoutParams(new LinearLayout.LayoutParams(outer, outer));
        f.setBackground(VectorIcon.touchable(this, VectorIcon.tile(this)));
        f.setClickable(true);
        f.setFocusable(true);

        VectorIcon v = new VectorIcon(icon);
        int isz = dp(iconDp);
        android.widget.FrameLayout.LayoutParams lp = new android.widget.FrameLayout.LayoutParams(isz, isz);
        lp.gravity = Gravity.CENTER;
        v.setBounds(0, 0, isz, isz);
        android.view.View iconView = new android.view.View(this);
        iconView.setBackground(v);
        iconView.setLayoutParams(lp);
        iconView.setImportantForAccessibility(android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        f.addView(iconView);

        if (action != null) f.setOnClickListener(v2 -> action.run());
        return f;
    }

    /**
     * The TextView inside a labelTile, so the quality button can be relabelled later
     * (qualityIdx changes to "HD", "720p", ...). Returns the first TextView found.
     */
    private TextView qualityTileLabel() {
        if (qualityBtn == null) return null;
        for (int i = 0; i < qualityBtn.getChildCount(); i++) {
            android.view.View c = qualityBtn.getChildAt(i);
            if (c instanceof TextView) return (TextView) c;
        }
        return null;
    }

    /** Text variant of the same tile (quality selector shows "HD"). */
    private android.widget.FrameLayout labelTile(String label, int sizeDp, Runnable action) {
        android.widget.FrameLayout f = new android.widget.FrameLayout(this);
        int outer = dp(sizeDp);
        f.setLayoutParams(new LinearLayout.LayoutParams(outer, outer));
        f.setBackground(VectorIcon.touchable(this, VectorIcon.tile(this)));
        f.setClickable(true);
        f.setFocusable(true);

        TextView t = new TextView(this);
        t.setText(label);
        t.setTextColor(Color.parseColor("#E6EAF2"));
        t.setTextSize(12);
        t.setTypeface(null, Typeface.BOLD);
        t.setGravity(Gravity.CENTER);
        t.setIncludeFontPadding(false);      // vertical centring without the font's extra top gap
        android.widget.FrameLayout.LayoutParams lp = new android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.CENTER;
        t.setLayoutParams(lp);
        f.addView(t);

        if (action != null) f.setOnClickListener(v2 -> action.run());
        return f;
    }

    /** v3.9 — title bar: red LIVE tag + channel name in one TextView (Spannable). */
    private void setChannelTitle(String name) {
        currentTitleName = name == null ? "" : name;
        // v3.33.43 - the EPG line sits next to the bitrate in the same info span.
        StringBuilder inf = new StringBuilder();
        if (currentEpgInfo != null && !currentEpgInfo.isEmpty()) {
            inf.append(currentEpgInfo);
            if (currentVideoInfo != null && !currentVideoInfo.isEmpty()) inf.append("   ");
        }
        if (currentVideoInfo != null && !currentVideoInfo.isEmpty()) inf.append(currentVideoInfo);
        String info = inf.length() == 0 ? "" : "   " + inf;
        SpannableString s = new SpannableString("LIVE  " + currentTitleName + info);
        s.setSpan(new ForegroundColorSpan(Color.parseColor("#E53935")), 0, 4, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        s.setSpan(new StyleSpan(Typeface.BOLD), 0, 4, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        if (!info.isEmpty()) {
            int st = 4 + 2 + currentTitleName.length();
            s.setSpan(new ForegroundColorSpan(Color.parseColor("#8B93A7")), st, s.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        titleBar.setText(s);
    }

    static class Channel {
        String name;
        String group;
        String url;
        String logo;  // v3.33.4 — tvg-logo (fallback group-logo) for the list-row image
        String userAgent;
        /** v3.33.21 — the source playlist's own UA (per-provider override). */
        String sourceUa;
        String referrer; // v3.3 — per-channel Referer (Emperor TV trick: CDN anti-block)
        String drmKid;
        String drmKey;
        boolean drmAlreadyB64; // JWK format kid/key are already base64url
        String manifestType;
        // v3.13.1 — license-server DRM: license_key=<url> instead of an inline key
        String licenseUrl;
        String drmScheme;   // "widevine" | "clearkey" | "playready" (from license_type)
        String sourceName;  // v3.16 - which playlist this row came from (multi-select)
        // v3.33.42 - Xtream on-demand rows. A movie has a direct stream URL; a series
        // has none until get_series_info is asked for its episodes.
        boolean isVod = false;
        boolean isSeries = false;
        String seriesId = "";      // the provider's series id
        String xtreamBase = "";     // the account base (http://host:port)
        String xtreamUser = "";
        String xtreamPass = "";
        /** v3.33.43 - the provider's stream id (live rows): the EPG lookup needs it. */
        String xtreamStreamId = "";
        boolean fromDefault; // v3.18.3 — came from the default fermata source: pinned cats apply
    }

    private final List<Channel> channels = new ArrayList<>();
    private final List<Integer> visibleIndices = new ArrayList<>();
    private android.widget.BaseAdapter adapter;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        liveInstance = this;   // v3.12.9 — lets the notification Stop action reach us
        // v3.33.21 — IPv4-first: half-working IPv6 networks stall streams and logos
        System.setProperty("java.net.preferIPv4Stack", "true");
        channelProfile = new ChannelProfile(this);   // v3.23 — per-channel buffer profiles
        // v3.12.8 — KEEP_SCREEN_ON removed: with background playback the user
        // must be able to switch the screen off and keep listening to radio.
        getWindow().setStatusBarColor(Color.parseColor("#0E0F14"));  // v3.9
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        ensureUaHash(prefs);   // v3.33.12 — per-install UA hash for defaultUa()
        // v3.12.8 — Android 13+ needs an explicit grant for the playback
        // notification; without it the foreground service still runs, the
        // notification is just hidden.
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            try {
                if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                        != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(
                        new String[]{android.Manifest.permission.POST_NOTIFICATIONS}, 4712);
                }
            } catch (Exception ignored) {
            }
        }
        java.util.Set<String> savedFavs = prefs.getStringSet(KEY_FAVS, null);  // v3.11
        if (savedFavs != null) favUrls.addAll(savedFavs);
        String savedRecents = prefs.getString(KEY_RECENTS, "");               // v3.33.19
        if (savedRecents != null) {
            for (String k : savedRecents.split("\n")) {
                if (!k.trim().isEmpty() && !recentKeys.contains(k)) recentKeys.add(k);
            }
        }
        String savedFails = prefs.getString(KEY_SRC_FAILS, "");               // v3.33.20
        if (savedFails != null) {
            for (String ln : savedFails.split("\n")) {
                int p = ln.indexOf('|');
                if (p > 0) {
                    try { srcFails.put(ln.substring(p + 1), Integer.parseInt(ln.substring(0, p))); }
                    catch (Exception ignored) { }
                }
            }
        }
        String savedUas = prefs.getString(KEY_URL_UAS, "");                   // v3.33.21
        if (savedUas != null) {
            try {
                org.json.JSONObject o = new org.json.JSONObject(savedUas);
                java.util.Iterator<String> it = o.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    String v = o.optString(k);
                    if (!v.trim().isEmpty()) playlistUas.put(k, v.trim());
                }
            } catch (Exception ignored) { }
        }
        qualityIdx = Math.max(0, Math.min(Q_NAME.length - 1, prefs.getInt(KEY_QUALITY, 0)));  // v3.12
        // v3.33.36 - player tools
        displayMode = Math.max(0, Math.min(DISPLAY_NAMES.length - 1,
            prefs.getInt(KEY_DISPLAY, 0)));
        zoomPct = Math.max(100, Math.min(200, prefs.getInt(KEY_ZOOM, 100)));
        playbackSpeed = Math.max(0.25f, Math.min(2f, prefs.getFloat(KEY_SPEED, 1f)));
        statsOverlayOn = prefs.getBoolean(KEY_STATS, false);
        tidyNames = prefs.getBoolean(KEY_TIDY_NAMES, false);       // v3.33.37
        xtreamLoadVod = prefs.getBoolean(KEY_XTREAM_VOD, false);    // v3.33.42
        loadPlaylistSettings();

        FrameLayout root = new FrameLayout(this);
        rootLayout = root;   // v3.33.24 — hosts the non-modal player menu panel

        // ---- main layout: title / player / controls / search / channel list ----
        videoScreen = new LinearLayout(this);
        videoScreen.setOrientation(LinearLayout.VERTICAL);
        videoScreen.setBackgroundColor(Color.parseColor("#0E0F14"));

        // channel title, sits just above the player
        titleBar = new TextView(this);
        titleBar.setTextColor(Color.parseColor("#F2F4F8"));  // v3.9
        titleBar.setTextSize(14);
        titleBar.setTypeface(null, Typeface.BOLD);
        titleBar.setLetterSpacing(0.02f);
        titleBar.setSingleLine(true);
        titleBar.setEllipsize(android.text.TextUtils.TruncateAt.END);
        titleBar.setPadding(dp(16), dp(10), dp(16), dp(6));
        videoScreen.addView(titleBar, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // fixed player portion at the top — never moves while the list scrolls
        playerContainer = new FrameLayout(this);
        playerContainer.setBackgroundColor(Color.BLACK);
        playerView = createPlayerView();
        playerView.setKeepContentOnPlayerReset(true);
        playerView.setUseController(true);
        playerView.setOnTouchListener(new SwipeListener());
        playerContainer.addView(playerView, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        // v3.32 - the radio station card sits on top of the (black) player surface and
        // stays GONE until the track list proves the stream is audio-only.
        radioCard = buildRadioCard();
        radioCard.setVisibility(View.GONE);
        playerContainer.addView(radioCard, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        // fixed height = ~35% of screen; player never resizes, list owns the rest
        int playerH = portraitPlayerHeight();
        LinearLayout.LayoutParams pcParams = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, playerH);
        videoScreen.addView(playerContainer, pcParams);

        // v3.28.7 — search field redesigned. The old version was a bare EditText with a
        // flat fill: no icon, no way to clear, and nothing marking focus, so it read as
        // another input in a form rather than the primary tool of the list. Now it is a
        // single inset surface: magnifier on the left, text, clear button on the right,
        // and the border turns accent blue while focused. 44dp tall so it matches the
        // touch target of the rows underneath.
        final android.widget.LinearLayout searchShell = new android.widget.LinearLayout(this);
        searchShell.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        searchShell.setGravity(Gravity.CENTER_VERTICAL);
        searchShell.setPadding(dp(12), 0, dp(6), 0);

        final android.graphics.drawable.GradientDrawable shellBg =
            new android.graphics.drawable.GradientDrawable();
        shellBg.setCornerRadius(dp(12));
        shellBg.setColor(Color.parseColor("#15171E"));
        shellBg.setStroke(dp(1), Color.parseColor("#242833"));
        searchShell.setBackground(shellBg);

        VectorIcon searchGlyph = new VectorIcon(VectorIcon.Icon.SEARCH);
        searchGlyph.setTint(Color.parseColor("#6B7280"));
        android.widget.ImageView searchIcon = new android.widget.ImageView(this);
        searchIcon.setImageDrawable(searchGlyph);
        android.widget.LinearLayout.LayoutParams iconLp = new android.widget.LinearLayout.LayoutParams(
            dp(18), dp(18));
        iconLp.setMarginEnd(dp(10));
        searchIcon.setLayoutParams(iconLp);
        searchShell.addView(searchIcon);

        searchBox = new EditText(this);
        searchBox.setHint("Search channels, groups or numbers");
        searchBox.setSingleLine(true);
        searchBox.setTextSize(14);
        searchBox.setTextColor(Color.parseColor("#F2F4F8"));
        searchBox.setHintTextColor(Color.parseColor("#6B7280"));
        searchBox.setBackgroundColor(Color.TRANSPARENT);
        searchBox.setPadding(0, dp(11), 0, dp(11));
        searchBox.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH);
        searchBox.setInputType(android.text.InputType.TYPE_CLASS_TEXT);
        searchShell.addView(searchBox, new android.widget.LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        VectorIcon closeGlyph = new VectorIcon(VectorIcon.Icon.CLOSE);
        closeGlyph.setTint(Color.parseColor("#C3CBDA"));
        final android.widget.ImageView clearBtn = new android.widget.ImageView(this);
        clearBtn.setImageDrawable(closeGlyph);
        clearBtn.setVisibility(View.GONE);
        clearBtn.setClickable(true);
        clearBtn.setPadding(dp(8), dp(8), dp(8), dp(8));
        searchShell.addView(clearBtn, new android.widget.LinearLayout.LayoutParams(
            dp(34), dp(34)));
        clearBtn.setOnClickListener(v -> {
            searchBox.setText("");
            filterList("");
        });

        searchBox.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void afterTextChanged(android.text.Editable s) {
                clearBtn.setVisibility(s != null && s.length() > 0 ? View.VISIBLE : View.GONE);
            }
        });

        searchBox.setOnFocusChangeListener((v, focused) -> {
            shellBg.setStroke(dp(1), Color.parseColor(focused ? "#2E6BD6" : "#242833"));
            searchGlyph.setTint(Color.parseColor(focused ? "#8AB4F8" : "#6B7280"));
        });

        android.widget.LinearLayout.LayoutParams shellLp = new android.widget.LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(44));
        shellLp.setMargins(dp(12), dp(6), dp(12), dp(8));
        videoScreen.addView(searchShell, shellLp);

        listView = new ListView(this);
        listView.setDivider(new android.graphics.drawable.ColorDrawable(0x0DFFFFFF));  // v3.9 hairline
        listView.setDividerHeight(1);
        listView.setBackgroundColor(Color.parseColor("#0E0F14"));

        // empty-state overlay: reachable Settings when playlist fails / list empty
        emptyState = new android.widget.LinearLayout(this);
        emptyState.setOrientation(android.widget.LinearLayout.VERTICAL);
        emptyState.setGravity(Gravity.CENTER);
        emptyState.setPadding(dp(24), dp(24), dp(24), dp(24));
        emptyState.setVisibility(View.GONE);

        emptyMsg = new TextView(this);
        emptyMsg.setText("Playlist gagal dimuat.");
        emptyMsg.setTextColor(Color.parseColor("#9AA0A6"));
        emptyMsg.setTextSize(14);
        emptyMsg.setGravity(Gravity.CENTER);
        emptyState.addView(emptyMsg, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView emptySettingsBtn = new TextView(this);
        emptySettingsBtn.setText("  Buka Settings");
        VectorIcon ge = new VectorIcon(VectorIcon.Icon.GEAR);
        ge.setBounds(0, 0, dp(16), dp(16));
        emptySettingsBtn.setCompoundDrawables(ge, null, null, null);
        emptySettingsBtn.setTextColor(Color.WHITE);
        emptySettingsBtn.setTextSize(14);
        emptySettingsBtn.setTypeface(null, Typeface.BOLD);
        emptySettingsBtn.setGravity(Gravity.CENTER);
        emptySettingsBtn.setClickable(true);
        emptySettingsBtn.setPadding(dp(24), dp(12), dp(24), dp(12));
        android.graphics.drawable.GradientDrawable esBg =
            new android.graphics.drawable.GradientDrawable();
        esBg.setCornerRadius(dp(24));
        esBg.setColor(Color.parseColor("#1E88E5"));
        emptySettingsBtn.setBackground(esBg);
        emptySettingsBtn.setOnClickListener(v -> showPlaylistSettings());
        LinearLayout.LayoutParams esLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        esLp.setMargins(0, dp(20), 0, 0);
        emptyState.addView(emptySettingsBtn, esLp);

        TextView emptyRetryBtn = new TextView(this);
        emptyRetryBtn.setText("  Cuba semula");
        VectorIcon re = new VectorIcon(VectorIcon.Icon.REFRESH);
        re.setBounds(0, 0, dp(16), dp(16));
        emptyRetryBtn.setCompoundDrawables(re, null, null, null);
        emptyRetryBtn.setTextColor(Color.parseColor("#8AB4F8"));
        emptyRetryBtn.setTextSize(14);
        emptyRetryBtn.setTypeface(null, Typeface.BOLD);
        emptyRetryBtn.setGravity(Gravity.CENTER);
        emptyRetryBtn.setClickable(true);
        emptyRetryBtn.setPadding(dp(24), dp(12), dp(24), dp(12));
        android.graphics.drawable.GradientDrawable erBg =
            new android.graphics.drawable.GradientDrawable();
        erBg.setCornerRadius(dp(24));
        erBg.setColor(Color.parseColor("#232633"));
        emptyRetryBtn.setBackground(erBg);
        emptyRetryBtn.setOnClickListener(v -> {
            Toast.makeText(this, "Memuatkan semula playlist…", Toast.LENGTH_SHORT).show();
            new Thread(this::loadPlaylist).start();
        });
        LinearLayout.LayoutParams erLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        erLp.setMargins(0, dp(10), 0, 0);
        emptyState.addView(emptyRetryBtn, erLp);

        // list + empty state share one FrameLayout so setEmptyView works
        android.widget.FrameLayout listWrap = new android.widget.FrameLayout(this);
        listWrapRef = listWrap;  // v3.10.1
        listWrap.addView(listView, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        listWrap.addView(emptyState, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        videoScreen.addView(listWrap, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        listView.setEmptyView(emptyState);

        adapter = new ChannelAdapter();
        listView.setAdapter(adapter);
        listView.setOnItemClickListener((parent, view, pos, id) -> {
            Object item = adapter.getItem(pos);
            if (item instanceof Channel) {
                play(channels.indexOf(item));
            }
        });
        // v3.33.39 - long-press a channel to pin its buffer profile
        listView.setOnItemLongClickListener((parent, view, pos, id) -> {
            Object item = adapter.getItem(pos);
            if (item instanceof Channel) {
                showBufferOverrideDialog((Channel) item);
                return true;
            }
            return false;
        });

        // v3.29.7 — landscape CHANNEL DRAWER, now TWO PANES: categories on the left,
        // the selected category's channels on the right (master/detail). The video stays
        // full-bleed; the drawer is an overlay, not a layout split.
        landscapeDrawerScrim = new View(this);
        landscapeDrawerScrim.setBackgroundColor(Color.parseColor("#8C000000"));
        landscapeDrawerScrim.setVisibility(View.GONE);
        landscapeDrawerScrim.setOnClickListener(v -> toggleLandscapeDrawer(false));
        playerContainer.addView(landscapeDrawerScrim, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        landscapeDrawerPanel = new LinearLayout(this);
        landscapeDrawerPanel.setOrientation(LinearLayout.VERTICAL);
        landscapeDrawerPanel.setBackgroundColor(Color.parseColor("#0B0C10"));
        landscapeDrawerPanel.setVisibility(View.GONE);
        landscapeDrawerPanel.setClickable(true);

        LinearLayout drawerHead = new LinearLayout(this);
        drawerHead.setOrientation(LinearLayout.HORIZONTAL);
        drawerHead.setGravity(Gravity.CENTER_VERTICAL);
        drawerHead.setPadding(dp(14), dp(12), dp(8), dp(10));

        VectorIcon drawerGlyph = new VectorIcon(VectorIcon.Icon.LIST);
        drawerGlyph.setTint(Color.parseColor("#8AB4F8"));
        android.widget.ImageView drawerGlyphView = new android.widget.ImageView(this);
        drawerGlyphView.setImageDrawable(drawerGlyph);
        LinearLayout.LayoutParams dglp = new LinearLayout.LayoutParams(dp(16), dp(16));
        dglp.setMarginEnd(dp(9));
        drawerHead.addView(drawerGlyphView, dglp);

        TextView drawerTitle = new TextView(this);
        drawerTitle.setText("CHANNELS");
        drawerTitle.setTextColor(Color.parseColor("#6B7280"));
        drawerTitle.setTextSize(10);
        drawerTitle.setTypeface(null, Typeface.BOLD);
        drawerTitle.setLetterSpacing(0.16f);
        drawerHead.addView(drawerTitle, new LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        VectorIcon drawerCloseGlyph = new VectorIcon(VectorIcon.Icon.CLOSE);
        drawerCloseGlyph.setTint(Color.parseColor("#9FB4D6"));
        android.widget.ImageView drawerClose = new android.widget.ImageView(this);
        drawerClose.setImageDrawable(drawerCloseGlyph);
        drawerClose.setClickable(true);
        drawerClose.setPadding(dp(8), dp(8), dp(8), dp(8));
        drawerClose.setOnClickListener(v -> toggleLandscapeDrawer(false));
        drawerHead.addView(drawerClose, new LinearLayout.LayoutParams(dp(30), dp(30)));
        landscapeDrawerPanel.addView(drawerHead, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // ---------- body: two panes ----------
        LinearLayout drawerBody = new LinearLayout(this);
        drawerBody.setOrientation(LinearLayout.HORIZONTAL);

        // LEFT — categories
        LinearLayout catPane = new LinearLayout(this);
        landscapeCatPane = catPane;
        catPane.setOrientation(LinearLayout.VERTICAL);
        TextView catLabel = new TextView(this);
        catLabel.setText("CATEGORIES");
        catLabel.setTextColor(Color.parseColor("#6B7280"));
        catLabel.setTextSize(9);
        catLabel.setTypeface(null, Typeface.BOLD);
        catLabel.setLetterSpacing(0.16f);
        catLabel.setPadding(dp(12), dp(6), dp(12), dp(6));
        catPane.addView(catLabel, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        landscapeCatList = new ListView(this);
        landscapeCatList.setDivider(new android.graphics.drawable.ColorDrawable(0x0AFFFFFF));
        landscapeCatList.setDividerHeight(1);
        landscapeCatList.setBackgroundColor(Color.parseColor("#0B0C10"));
        landscapeCatAdapter = new CategoryAdapter();
        landscapeCatList.setAdapter(landscapeCatAdapter);
        landscapeCatList.setOnItemClickListener((parent, view, pos, id) -> {
            Object o = landscapeCatAdapter.getItem(pos);
            if (o instanceof String) {
                String picked = (String) o;
                // v3.30.4 — tapping the ALREADY selected category collapses the channel
                // column, so the same tap both opens and closes it (no extra back button
                // needed for the common case).
                if (picked.equals(landscapeSelectedCat)) {
                    collapseLandscapePane();
                } else {
                    landscapeSelectedCat = picked;
                    applySelectedCategory(null);
                }
            }
        });
        catPane.addView(landscapeCatList, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        drawerBody.addView(catPane, new LinearLayout.LayoutParams(0,
            ViewGroup.LayoutParams.MATCH_PARENT, 0.42f));

        View paneDivider = new View(this);
        landscapePaneDivider = paneDivider;
        paneDivider.setBackgroundColor(Color.parseColor("#1A1E27"));
        drawerBody.addView(paneDivider, new LinearLayout.LayoutParams(
            dp(1), ViewGroup.LayoutParams.MATCH_PARENT));

        // RIGHT — channels of the selected category
        landscapeRightPane = new LinearLayout(this);
        landscapeRightPane.setOrientation(LinearLayout.VERTICAL);

        // v3.30.2 — back chevron: collapse the two-column drawer back to the category
        // column, so the user is never stuck in the split view.
        LinearLayout paneHead = new LinearLayout(this);
        paneHead.setOrientation(LinearLayout.HORIZONTAL);
        paneHead.setGravity(Gravity.CENTER_VERTICAL);
        paneHead.setPadding(dp(6), 0, dp(8), 0);
        TextView paneBack = new TextView(this);
        paneBack.setText("\u2039");                       // ‹
        paneBack.setTextSize(19);
        paneBack.setTextColor(Color.parseColor("#9FB4D6"));
        paneBack.setGravity(Gravity.CENTER);
        paneBack.setPadding(dp(8), dp(2), dp(10), dp(4));
        paneBack.setOnClickListener(v -> collapseLandscapePane());
        paneHead.addView(paneBack, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        landscapePaneTitle = new TextView(this);
        landscapePaneTitle.setText("CHANNELS");
        landscapePaneTitle.setTextColor(Color.parseColor("#8AB4F8"));
        landscapePaneTitle.setTextSize(9);
        landscapePaneTitle.setTypeface(null, Typeface.BOLD);
        landscapePaneTitle.setLetterSpacing(0.12f);
        landscapePaneTitle.setSingleLine(true);
        landscapePaneTitle.setEllipsize(android.text.TextUtils.TruncateAt.END);
        landscapePaneTitle.setPadding(0, dp(6), dp(12), dp(6));
        paneHead.addView(landscapePaneTitle, new LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        landscapeRightPane.addView(paneHead, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        landscapeChannelList = new ListView(this);
        // v3.33.39 - long-press a channel to pin its buffer profile (drawer pane)
        landscapeChannelList.setOnItemLongClickListener((parent, view, pos, id) -> {
            try {
                Object item = landscapeChannelAdapter.getItem(pos);
                if (item instanceof Channel) {
                    showBufferOverrideDialog((Channel) item);
                    return true;
                }
            } catch (Throwable ignored) { }
            return false;
        });
        landscapeChannelList.setDivider(new android.graphics.drawable.ColorDrawable(0x0DFFFFFF));
        landscapeChannelList.setDividerHeight(1);
        landscapeChannelList.setBackgroundColor(Color.parseColor("#0B0C10"));
        landscapeChannelAdapter = new GroupChannelsAdapter();
        landscapeChannelList.setAdapter(landscapeChannelAdapter);
        landscapeChannelList.setOnItemClickListener((parent, view, pos, id) -> {
            Object o = landscapeChannelAdapter.getItem(pos);
            if (o instanceof Channel) {
                toggleLandscapeDrawer(false);
                play(channels.indexOf((Channel) o));
            }
        });
        landscapeRightPane.addView(landscapeChannelList, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // v3.29.9 — empty state for the right column: the pane keeps its 58% width from
        // the start, so picking a category never resizes the drawer (that jump was the
        // "first column too big" complaint — the left pane used to take 100% until a
        // category was chosen).
        landscapePaneEmpty = new TextView(this);
        landscapePaneEmpty.setText("Pick a category");
        landscapePaneEmpty.setTextColor(Color.parseColor("#5F6675"));
        landscapePaneEmpty.setTextSize(12);
        landscapePaneEmpty.setGravity(Gravity.CENTER);
        landscapePaneEmpty.setPadding(dp(12), dp(24), dp(12), dp(24));
        landscapeRightPane.addView(landscapePaneEmpty, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        landscapeChannelList.setEmptyView(landscapePaneEmpty);
        drawerBody.addView(landscapeRightPane, new LinearLayout.LayoutParams(0,
            ViewGroup.LayoutParams.MATCH_PARENT, 0.58f));

        landscapeDrawerPanel.addView(drawerBody, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        playerContainer.addView(landscapeDrawerPanel, new FrameLayout.LayoutParams(
            dp(560), ViewGroup.LayoutParams.MATCH_PARENT));

        searchBox.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable s) { filterList(s.toString()); }
        });

        // ---- portrait control bar (Prev / Next / PiP / fullscreen) ----
        LinearLayout controlsBar = new LinearLayout(this);
        controlsBar.setOrientation(LinearLayout.HORIZONTAL);
        controlsBar.setBackgroundColor(Color.parseColor("#16181F"));  // v3.9
        controlsBar.setGravity(Gravity.CENTER_VERTICAL);
        controlsBar.setPadding(dp(6), dp(4), dp(6), dp(4));
        controlsBar.setMinimumHeight(dp(52));

        // compact square icon buttons: fixed size, never squeezed out of view
        int btnSize = dp(44);
        LinearLayout.LayoutParams iconParams = new LinearLayout.LayoutParams(btnSize, btnSize);
        int iconPad = dp(2);

        prevBtn = iconTile(VectorIcon.Icon.PREV, 44, 20, () -> stepChannel(-1));

        nowPlaying = new TextView(this);
        nowPlaying.setTextColor(Color.WHITE);
        nowPlaying.setTextSize(14);
        nowPlaying.setTypeface(null, Typeface.BOLD);
        nowPlaying.setSingleLine(true);
        nowPlaying.setEllipsize(android.text.TextUtils.TruncateAt.END);
        nowPlaying.setPadding(dp(10), 0, dp(10), 0);

        nextBtn = iconTile(VectorIcon.Icon.NEXT, 44, 20, () -> stepChannel(1));

        rotateBtn = iconTile(VectorIcon.Icon.FULLSCREEN, 44, 20, () -> setLandscape(true));

        pipBtn = iconTile(VectorIcon.Icon.PIP, 44, 20, () -> enterPip());

        settingsBtn = iconTile(VectorIcon.Icon.GEAR, 44, 20, () -> showPlaylistSettings());

        // v3.33.24 — Tiviate-style in-player action sheet (phone menu)
        android.widget.FrameLayout menuBtn = iconTile(VectorIcon.Icon.LIST, 44, 20, () -> showPlayerMenu());

        refreshBtn = iconTile(VectorIcon.Icon.REFRESH, 44, 20, () -> {
            Toast.makeText(this, "Refresh playlist…", Toast.LENGTH_SHORT).show();
            new Thread(this::loadPlaylist).start();
        });

        // v3.12 - quality selector; text label instead of an icon, so it gets labelTile
        qualityBtn = labelTile(qualityIdx == 0 ? "HD" : Q_NAME[qualityIdx].split(" ")[0],
                44, () -> showQualityDialog());
        qualityLabel = qualityTileLabel();

        // channel name lives in the titleBar above the player — bar is icons only
        TextView spacer = new TextView(this);
        // order: prev | title(flex) | next | pip | refresh | settings | fullscreen
        // v3.26.1 - each tile already carries 44x44 LayoutParams; adding with explicit
        // params would re-wrap and lose the gravity the tile needs.
        controlsBar.addView(prevBtn);
        controlsBar.addView(spacer, new LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
        controlsBar.addView(nextBtn);
        controlsBar.addView(pipBtn);
        controlsBar.addView(refreshBtn);
        controlsBar.addView(qualityBtn);
        controlsBar.addView(settingsBtn);
        controlsBar.addView(menuBtn);
        controlsBar.addView(rotateBtn);

        controlsBarRef = controlsBar;

        // insert controls directly under the player (index 2: title=0, player=1)
        videoScreen.addView(controlsBar, 2, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // ---- landscape control bar v3.8: professional overlay ----
        // bottom gradient scrim + translucent icon buttons + LIVE chip + title.
        // Exit-portrait lives IN the bar (floating button removed).
        landscapeBar = new LinearLayout(this);
        landscapeBar.setOrientation(LinearLayout.HORIZONTAL);
        android.graphics.drawable.GradientDrawable scrim = new android.graphics.drawable.GradientDrawable(
            android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM,
            new int[]{0x00000000, 0xB3000000, 0xE6000000});
        landscapeBar.setBackground(scrim);
        landscapeBar.setGravity(Gravity.CENTER_VERTICAL);
        landscapeBar.setPadding(dp(14), dp(10), dp(14), dp(12));

        android.widget.FrameLayout lsPrev = lsIcon(VectorIcon.Icon.PREV, 44, 20, () -> stepChannel(-1));
        android.widget.FrameLayout lsNext = lsIcon(VectorIcon.Icon.NEXT, 44, 20, () -> stepChannel(1));
        // v3.29.4 — channels button: full-bleed video stays, the list slides in over it.
        android.widget.FrameLayout lsChannels = lsIcon(VectorIcon.Icon.LIST, 44, 20,
            () -> toggleLandscapeDrawer(!landscapeDrawerOpen));
        android.widget.FrameLayout lsRefresh = lsIcon(VectorIcon.Icon.REFRESH, 44, 20, () -> {
            Toast.makeText(this, "Refresh playlist…", Toast.LENGTH_SHORT).show();
            new Thread(this::loadPlaylist).start();
        });
        android.widget.FrameLayout lsQuality = lsIconText(
            qualityIdx == 0 ? "HD" : Q_NAME[qualityIdx].split(" ")[0],
            44, this::showQualityDialog);
        android.widget.FrameLayout lsSettings = lsIcon(VectorIcon.Icon.GEAR, 44, 20, this::showPlaylistSettings);
        android.widget.FrameLayout lsPip = lsIcon(VectorIcon.Icon.PIP, 44, 20, this::enterPip);
        android.widget.FrameLayout lsPortrait = lsIcon(VectorIcon.Icon.COLLAPSE, 44, 20, () -> setLandscape(false));

        // LIVE chip — red tag before the channel title
        TextView lsLive = new TextView(this);
        lsLive.setText("LIVE");
        lsLive.setTextColor(Color.WHITE);
        lsLive.setTextSize(9);
        lsLive.setTypeface(null, Typeface.BOLD);
        lsLive.setLetterSpacing(0.1f);
        lsLive.setGravity(Gravity.CENTER);
        lsLive.setPadding(dp(6), dp(2), dp(6), dp(2));
        android.graphics.drawable.GradientDrawable liveBg = new android.graphics.drawable.GradientDrawable();
        liveBg.setColor(Color.parseColor("#E53935"));
        liveBg.setCornerRadius(dp(4));
        lsLive.setBackground(liveBg);

        TextView lsTitle = new TextView(this);
        lsTitle.setTextColor(Color.WHITE);
        lsTitle.setTextSize(15);
        lsTitle.setTypeface(null, Typeface.BOLD);
        lsTitle.setSingleLine(true);
        lsTitle.setEllipsize(android.text.TextUtils.TruncateAt.END);
        lsTitle.setPadding(dp(10), 0, dp(10), 0);
        nowPlayingLandscape = lsTitle;

        // v3.26.1 - tiles are square 44dp and carry their own LayoutParams; adding them
        // with a 42x36 override made each tile 6dp shorter than it is wide, which is why
        // the icon sat high inside a squat box instead of centred in a square.
        landscapeBar.addView(lsPrev);
        ((LinearLayout.LayoutParams) lsPrev.getLayoutParams()).setMargins(dp(3), 0, dp(3), 0);
        landscapeBar.addView(lsNext);
        ((LinearLayout.LayoutParams) lsNext.getLayoutParams()).setMargins(dp(3), 0, dp(3), 0);
        landscapeBar.addView(lsChannels);
        ((LinearLayout.LayoutParams) lsChannels.getLayoutParams()).setMargins(dp(3), 0, dp(3), 0);
        landscapeBar.addView(lsLive, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        // v3.12.3 — live resolution/bitrate chip
        videoInfo = new TextView(this);
        videoInfo.setTextColor(Color.parseColor("#8B93A7"));
        videoInfo.setTextSize(11);
        videoInfo.setTypeface(null, Typeface.BOLD);
        videoInfo.setPadding(dp(8), 0, dp(4), 0);
        landscapeBar.addView(videoInfo, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        landscapeBar.addView(lsTitle, new LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        landscapeBar.addView(lsRefresh);
        ((LinearLayout.LayoutParams) lsRefresh.getLayoutParams()).setMargins(dp(3), 0, dp(3), 0);
        landscapeBar.addView(lsQuality);
        ((LinearLayout.LayoutParams) lsQuality.getLayoutParams()).setMargins(dp(3), 0, dp(3), 0);
        landscapeBar.addView(lsSettings);
        ((LinearLayout.LayoutParams) lsSettings.getLayoutParams()).setMargins(dp(3), 0, dp(3), 0);
        landscapeBar.addView(lsPip);
        ((LinearLayout.LayoutParams) lsPip.getLayoutParams()).setMargins(dp(3), 0, dp(3), 0);
        landscapeBar.addView(lsPortrait);
        ((LinearLayout.LayoutParams) lsPortrait.getLayoutParams()).setMargins(dp(3), 0, dp(3), 0);

        FrameLayout.LayoutParams lsBarParams = new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM);
        root.addView(landscapeBar, lsBarParams);
        landscapeBar.setVisibility(View.GONE);

        // v3.8 — floating "Portrait" button removed: exit-fullscreen lives in the
        // landscape bar (⛶). rotBackBtn kept as a DETACHED button so legacy
        // setVisibility calls stay harmless (it is never added to the hierarchy).
        rotBackBtn = new Button(this);
        rotBackBtn.setVisibility(View.GONE);

        root.addView(videoScreen, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        // landscape bar must sit ON TOP of videoScreen (re-parent to root's top)
        ((android.view.ViewGroup) landscapeBar.getParent()).removeView(landscapeBar);
        root.addView(landscapeBar, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM));
        // v3.8 — rotBackBtn is intentionally DETACHED (exit lives in the bar);
        // never touch its parent here (was a crash: getParent() == null).
        rotBackBtn.setVisibility(View.GONE);
        landscapeBar.setVisibility(View.GONE);
        rotBackBtn.setVisibility(View.GONE);
        setContentView(root);

        // videoScreen is now ALWAYS visible (title+player+controls+search+list).
        // listShowing only tracks whether a channel has been played yet.
        listShowing = true;
        titleBar.setVisibility(View.GONE);
        playerContainer.setVisibility(View.GONE);
        controlsBarRef.setVisibility(View.GONE);
        rotBackBtn.setVisibility(View.GONE);
        // v3.6 — show cached channels INSTANTLY (Emperor TV pattern), then let the
        // network load refresh them. A failed fetch never empties the list.
        cache = new PlaylistCache(this);
        new Thread(() -> {
            // v3.16 — in merge mode the cache key is the first selected source
            java.util.ArrayList<Integer> effIdx = effectivePlaylistIndices();
            int cacheIdx = effIdx.isEmpty() ? activePlaylist : effIdx.get(0);
            List<MainActivity.Channel> cached = cache.loadAll(playlistUrls.get(cacheIdx));
            if (!cached.isEmpty()) {
                synchronized (channels) {
                    channels.clear();
                    channels.addAll(cached);
                }
                runOnUiThread(() -> filterList(searchBox.getText().toString()));
            }
            loadPlaylist();  // refresh (or fill) from network
        }).start();

        // v3.10 — in-app update check (GitHub version.json) shortly after startup
        uiHandler.postDelayed(() -> checkForUpdate(false), 6000);
        uiHandler.postDelayed(infoTick, 3000);  // v3.12.3 live video info
    }

    // ---------- in-app update (v3.10) ----------

    private static final String VERSION_JSON_URL =
        "https://raw.githubusercontent.com/ZenithStellar/mytviptv/main/version.json";
    private static final String APK_URL =
        "https://raw.githubusercontent.com/ZenithStellar/mytviptv/main/MyTV-IPTV.apk";
    /**
     * v3.15.3 — the raw/jsDelivr CDNs cache a large APK for a long time and kept
     * serving the PREVIOUS build, so an "update" installed the old version and the
     * notice returned forever. The Contents API is always the current blob, so it
     * is the primary download; the CDN stays as a fallback for API rate limits.
     */
    private static final String APK_API_URL =
        "https://api.github.com/repos/ZenithStellar/mytviptv/contents/MyTV-IPTV.apk";

    private int installedVersionCode() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionCode;
        } catch (Exception e) {
            return 0;
        }
    }

    /** Background: fetch version.json; if remote is newer, show the banner. */
    private void checkForUpdate(boolean manual) {
        // v3.30.6 - single flight. An auto check at launch and a manual tap could run at
        // the same time and each raise their own sheet/banner for the same version; the
        // user saw the same update "naik banyak kali". One check at a time, and a
        // notification is announced at most once per version per process.
        if (updateCheckRunning) return;
        updateCheckRunning = true;
        if (manual) {
            Toast.makeText(this, "Checking for updates…", Toast.LENGTH_SHORT).show();
        }
        new Thread(() -> {
            int remote = -1;
            String name = "", notes = "";
            // v3.12.2 — raw.githubusercontent can serve a STALE version.json at
            // some CDN edges (seen on MY networks), which hid real updates.
            // Order: GitHub Contents API (always fresh, Accept: raw) → raw with
            // a cache-busting query → jsDelivr mirror.
            String[] sources = {
                "https://api.github.com/repos/ZenithStellar/mytviptv/contents/version.json",
                VERSION_JSON_URL + "?t=" + System.currentTimeMillis(),
                "https://cdn.jsdelivr.net/gh/ZenithStellar/mytviptv@main/version.json?t=" + System.currentTimeMillis()
            };
            for (String src : sources) {
                try {
                    java.net.HttpURLConnection c = (java.net.HttpURLConnection)
                        new java.net.URL(src).openConnection();
                    c.setConnectTimeout(10000);
                    c.setReadTimeout(15000);
                    c.setRequestProperty("User-Agent", "MyTV-IPTV-Update/" + installedVersionCode());
                    if (src.startsWith("https://api.github.com/")) {
                        c.setRequestProperty("Accept", "application/vnd.github.raw");
                    }
                    if (c.getResponseCode() != 200) continue;
                    java.io.BufferedReader r = new java.io.BufferedReader(
                        new java.io.InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8));
                    StringBuilder sb = new StringBuilder();
                    String line;
                    while ((line = r.readLine()) != null) sb.append(line);
                    r.close();
                    org.json.JSONObject j = new org.json.JSONObject(sb.toString());
                    remote = j.optInt("versionCode", -1);
                    name = j.optString("versionName", "");
                    notes = j.optString("notes", "");
                    if (remote > 0) break;
                } catch (Exception ignored) { }
            }
            final int rem = remote;
            final String fname = name, fnotes = notes;
            final int inst = installedVersionCode();
            if (rem > inst) {
                // v3.15.6 — the changelog popup returns, but ONCE per new version:
                // it is keyed on a "seen" versionCode, not shown on every launch.
                // A dismissed version stays silent until a newer one appears.
                final boolean popupSeen = prefs.getInt(KEY_UPDATE_SEEN, -1) == rem;
                runOnUiThread(() -> {
                    updateCheckRunning = false;
                    // The banner is passive: show it once per version per process, so the
                    // update stays reachable after the sheet was dismissed.
                    // v3.33.50 - a version the user DISMISSED stays dismissed across
                    // restarts: the banner used to ignore the seen flag and reappear
                    // on every launch for the same version, which read as "padahal
                    // dah update". It only returns when a newer version lands.
                    if (bannerShownVersion != rem) {
                        bannerShownVersion = rem;
                        if (prefs.getInt(KEY_UPDATE_SEEN, -1) != rem) {
                            showUpdateBanner(rem, fname, fnotes);
                        }
                    }
                    // v3.33.52 — compulsory update flow: the popup (with Minimize)
                    // shows on the FIRST launch that detects the new version; once the
                    // user minimized it (SEEN == rem), every later launch is gated
                    // behind a full-block screen until the update is applied.
                    if (updateNotifiedVersion == rem) return;
                    updateNotifiedVersion = rem;
                    if (popupSeen) {
                        showUpdateGate(rem, fname, fnotes);
                    } else {
                        showUpdatePopup("Update available",
                            (fname == null || fname.isEmpty()) ? String.valueOf(rem) : fname,
                            fnotes, rem);
                    }
                });
            } else if (manual) {
                final String cur = versionLabel();
                runOnUiThread(() -> {
                    updateCheckRunning = false;
                    if (rem < 0) {
                        showUpdatePopup("Couldn't check for updates", cur,
                            "GitHub could not be reached. Check your connection and try again.", -1);
                    } else {
                        showUpdatePopup("You're up to date", cur,
                            "You're running the latest version of MyTV IPTV.", -1);
                    }
                });
            } else {
                runOnUiThread(() -> updateCheckRunning = false);
            }
        }).start();
    }

    private void showUpdateBanner(int versionCode, String name, String notes) {
        if (updateBanner == null) {
            updateBanner = new LinearLayout(this);

            updateBanner.setTag("updateBanner");
            updateBanner.setOrientation(LinearLayout.HORIZONTAL);
            updateBanner.setGravity(Gravity.CENTER_VERTICAL);
            updateBanner.setPadding(dp(14), dp(8), dp(8), dp(8));
            android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
            bg.setColor(Color.parseColor("#16181F"));
            bg.setStroke(dp(1), Color.parseColor("#3B6FCF"));
            bg.setCornerRadius(dp(8));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMargins(dp(10), dp(8), dp(10), 0);
            updateBanner.setLayoutParams(lp);
            TextView dot = new TextView(this);
            dot.setText("●");
            dot.setTextColor(Color.parseColor("#7FB3F0"));
            dot.setTextSize(12);
            dot.setPadding(0, 0, dp(8), 0);
            updateBanner.addView(dot);
            TextView txt = new TextView(this);
            txt.setTag("uptext");
            txt.setTextColor(Color.parseColor("#F2F4F8"));
            txt.setTextSize(13);
            txt.setSingleLine(true);
            txt.setEllipsize(android.text.TextUtils.TruncateAt.END);
            updateBanner.addView(txt, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            TextView dl = new TextView(this);
            dl.setText("Download");
            dl.setTextColor(Color.parseColor("#0E0F14"));
            dl.setTextSize(12);
            dl.setTypeface(null, Typeface.BOLD);
            dl.setGravity(Gravity.CENTER);
            dl.setPadding(dp(12), dp(6), dp(12), dp(6));
            android.graphics.drawable.GradientDrawable dlBg = new android.graphics.drawable.GradientDrawable();
            dlBg.setColor(Color.parseColor("#7FB3F0"));
            dlBg.setCornerRadius(dp(6));
            dl.setBackground(dlBg);
            dl.setClickable(true);
            dl.setOnClickListener(v -> startUpdateDownload());
            updateBanner.addView(dl, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            TextView x = new TextView(this);
            x.setText("×");
            x.setTextColor(Color.parseColor("#8B93A7"));
            x.setTextSize(18);
            x.setPadding(dp(10), 0, dp(6), 0);
            x.setClickable(true);
            x.setOnClickListener(v -> {
                updateBanner.setVisibility(View.GONE);
                // v3.15.2 — remember this version so the same notice stops reappearing
                prefs.edit().putInt(KEY_UPDATE_SEEN, updateBannerVersion).apply();
            });
            updateBanner.addView(x);
            videoScreen.addView(updateBanner, 0);  // above the title bar
        }
        updateBannerVersion = versionCode;

        TextView t = updateBanner.findViewWithTag("uptext");
        String label = "Update available — v" + (name == null || name.isEmpty() ? String.valueOf(versionCode) : name);
        if (notes != null && !notes.isEmpty()) label += "  ·  " + notes;
        t.setText(label);
        t.setOnClickListener(v -> startUpdateDownload());
        updateBanner.setVisibility(View.VISIBLE);
        // v3.15.2 — no modal popup on the automatic startup check: it nagged the user
        // on every launch even after the update was already installed. The banner is
        // the passive notice; the popup belongs to the manual "Check for update" tap.
    }

    /**
     * v3.17 — About page: who built the app, which build is installed, and the
     * disclaimer that the player ships with no content of its own. Styled like the
     * other full pages (header, scrolling body, pinned action).
     */
    private void showAboutPage() {
        if (settingsDialog != null) settingsDialog.dismiss();
        if (aboutDialog != null && aboutDialog.isShowing()) aboutDialog.dismiss();

        String vName = "";
        int vCode = 0;
        try {
            android.content.pm.PackageInfo pi =
                getPackageManager().getPackageInfo(getPackageName(), 0);
            vName = pi.versionName;
            vCode = pi.versionCode;
        } catch (Exception ignored) { }

        android.widget.LinearLayout page = new android.widget.LinearLayout(this);
        page.setOrientation(android.widget.LinearLayout.VERTICAL);
        page.setBackgroundColor(Color.parseColor("#0E0F14"));
        page.setPadding(dp(18), dp(16), dp(18), dp(14));

        // header
        android.widget.LinearLayout head = new android.widget.LinearLayout(this);
        head.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(0, 0, 0, dp(14));

        TextView back = new TextView(this);
        back.setText("\u2039");
        back.setTextColor(Color.parseColor("#8AB4F8"));
        back.setTextSize(26);
        back.setGravity(Gravity.CENTER);
        back.setPadding(0, 0, dp(12), dp(3));
        back.setOnClickListener(v -> {
            if (aboutDialog != null) aboutDialog.dismiss();
            showPlaylistSettings();
        });
        head.addView(back, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        android.widget.LinearLayout titleCol = new android.widget.LinearLayout(this);
        titleCol.setOrientation(android.widget.LinearLayout.VERTICAL);
        TextView title = new TextView(this);
        title.setText("About");
        title.setTextColor(Color.parseColor("#F2F4F8"));
        title.setTextSize(20);
        title.setTypeface(null, Typeface.BOLD);
        title.setLetterSpacing(-0.02f);
        titleCol.addView(title, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        TextView subT = new TextView(this);
        subT.setText("MyTV IPTV \u00b7 media player");
        subT.setTextColor(Color.parseColor("#767E92"));
        subT.setTextSize(11);
        subT.setPadding(0, dp(2), 0, 0);
        titleCol.addView(subT, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        head.addView(titleCol, new LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView verChip = new TextView(this);
        verChip.setText("v" + vName);
        verChip.setTextColor(Color.parseColor("#9FB4D6"));
        verChip.setTextSize(11);
        verChip.setTypeface(Typeface.MONOSPACE);
        verChip.setPadding(dp(9), dp(4), dp(9), dp(4));
        android.graphics.drawable.GradientDrawable chipBg =
            new android.graphics.drawable.GradientDrawable();
        chipBg.setCornerRadius(dp(20));
        chipBg.setColor(Color.parseColor("#171A22"));
        chipBg.setStroke(dp(1), Color.parseColor("#262A36"));
        verChip.setBackground(chipBg);
        head.addView(verChip, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        page.addView(head, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // scrollable body
        android.widget.ScrollView scroll = new android.widget.ScrollView(this);
        scroll.setVerticalScrollBarEnabled(true);
        scroll.setBackgroundColor(Color.parseColor("#0E0F14"));
        android.widget.LinearLayout body = new android.widget.LinearLayout(this);
        body.setOrientation(android.widget.LinearLayout.VERTICAL);
        body.setPadding(0, 0, dp(4), 0);
        scroll.addView(body);

        // app card
        android.widget.LinearLayout appCard = new android.widget.LinearLayout(this);
        appCard.setOrientation(android.widget.LinearLayout.VERTICAL);
        appCard.setPadding(dp(16), dp(16), dp(16), dp(15));
        android.graphics.drawable.GradientDrawable appBg =
            new android.graphics.drawable.GradientDrawable();
        appBg.setCornerRadius(dp(12));
        appBg.setColor(Color.parseColor("#15171E"));
        appBg.setStroke(dp(1), Color.parseColor("#20242F"));
        appCard.setBackground(appBg);
        LinearLayout.LayoutParams appLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        appLp.setMargins(0, 0, 0, dp(10));
        appCard.setLayoutParams(appLp);

        TextView appName = new TextView(this);
        appName.setText("MyTV IPTV");
        appName.setTextColor(Color.parseColor("#F2F4F8"));
        appName.setTextSize(17);
        appName.setTypeface(null, Typeface.BOLD);
        appCard.addView(appName);

        TextView appMeta = new TextView(this);
        appMeta.setText("Version " + vName + "  \u00b7  build " + vCode);
        appMeta.setTextColor(Color.parseColor("#8B93A7"));
        appMeta.setTextSize(12);
        appMeta.setPadding(0, dp(4), 0, 0);
        appCard.addView(appMeta);

        body.addView(appCard);

        // creator
        body.addView(settingsSectionLabel("CREATED BY"));
        android.widget.LinearLayout devCard = new android.widget.LinearLayout(this);
        devCard.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        devCard.setGravity(Gravity.CENTER_VERTICAL);
        devCard.setPadding(dp(14), dp(14), dp(14), dp(14));
        android.graphics.drawable.GradientDrawable devBg =
            new android.graphics.drawable.GradientDrawable();
        devBg.setCornerRadius(dp(12));
        devBg.setColor(Color.parseColor("#15171E"));
        devBg.setStroke(dp(1), Color.parseColor("#20242F"));
        devCard.setBackground(devBg);
        LinearLayout.LayoutParams devLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        devLp.setMargins(0, 0, 0, dp(10));
        devCard.setLayoutParams(devLp);

        TextView avatar = new TextView(this);
        avatar.setText("D");
        avatar.setTextColor(Color.WHITE);
        avatar.setTextSize(16);
        avatar.setTypeface(null, Typeface.BOLD);
        avatar.setGravity(Gravity.CENTER);
        android.graphics.drawable.GradientDrawable avBg =
            new android.graphics.drawable.GradientDrawable();
        avBg.setCornerRadius(dp(22));
        avBg.setColor(Color.parseColor("#2E6BD6"));
        avatar.setBackground(avBg);
        LinearLayout.LayoutParams avLp = new LinearLayout.LayoutParams(dp(44), dp(44));
        avLp.setMargins(0, 0, dp(12), 0);
        devCard.addView(avatar, avLp);

        android.widget.LinearLayout devCol = new android.widget.LinearLayout(this);
        devCol.setOrientation(android.widget.LinearLayout.VERTICAL);
        TextView devName = new TextView(this);
        devName.setText("Danil Carl Midone");
        devName.setTextColor(Color.parseColor("#EDF0F5"));
        devName.setTextSize(14);
        devName.setTypeface(null, Typeface.BOLD);
        devCol.addView(devName);
        TextView devRole = new TextView(this);
        devRole.setText("Developer");
        devRole.setTextColor(Color.parseColor("#767E92"));
        devRole.setTextSize(11);
        devRole.setPadding(0, dp(2), 0, 0);
        devCol.addView(devRole);
        devCard.addView(devCol, new LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        body.addView(devCard);

        // disclaimer
        body.addView(settingsSectionLabel("DISCLAIMER"));

        android.widget.LinearLayout disCard = new android.widget.LinearLayout(this);
        disCard.setOrientation(android.widget.LinearLayout.VERTICAL);
        disCard.setPadding(dp(16), dp(15), dp(16), dp(15));
        android.graphics.drawable.GradientDrawable disBg =
            new android.graphics.drawable.GradientDrawable();
        disBg.setCornerRadius(dp(12));
        disBg.setColor(Color.parseColor("#1A1712"));
        disBg.setStroke(dp(1), Color.parseColor("#3A3020"));
        disCard.setBackground(disBg);
        LinearLayout.LayoutParams disLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        disLp.setMargins(0, 0, 0, dp(10));
        disCard.setLayoutParams(disLp);

        TextView disHead = new TextView(this);
        disHead.setText("\u26a0  No content is provided");
        disHead.setTextColor(Color.parseColor("#E5B36A"));
        disHead.setTextSize(13);
        disHead.setTypeface(null, Typeface.BOLD);
        disCard.addView(disHead);

        TextView disclaimer = new TextView(this);
        disclaimer.setText(
            "MyTV IPTV is a media player only. This app ships with no channels, "
            + "streams, playlists or media of any kind, and none of the playlists "
            + "loaded in it belong to or are distributed by the app.\n\n"
            + "Every playlist is supplied and hosted by you or by a third party. "
            + "The developer does not host, mirror, verify, endorse or take "
            + "responsibility for any content reached through a playlist URL, "
            + "including its legality, availability or quality.\n\n"
            + "You are solely responsible for the sources you add and for "
            + "complying with the laws and the terms of service that apply where "
            + "you are. If you do not own the rights to a stream, do not add it.\n\n"
            + "All trademarks, logos and channel names are the property of their "
            + "respective owners.");
        disclaimer.setTextColor(Color.parseColor("#B4A88F"));
        disclaimer.setTextSize(12);
        disclaimer.setLineSpacing(dp(3), 1f);
        disclaimer.setPadding(0, dp(9), 0, 0);
        disCard.addView(disclaimer);
        body.addView(disCard);

        page.addView(scroll, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // pinned close
        TextView closeBtn = new TextView(this);
        closeBtn.setText("CLOSE");
        closeBtn.setTextColor(Color.WHITE);
        closeBtn.setTextSize(14);
        closeBtn.setTypeface(null, Typeface.BOLD);
        closeBtn.setLetterSpacing(0.12f);
        closeBtn.setGravity(Gravity.CENTER);
        closeBtn.setClickable(true);
        android.graphics.drawable.GradientDrawable closeBg =
            new android.graphics.drawable.GradientDrawable();
        closeBg.setCornerRadius(dp(12));
        closeBg.setColor(Color.parseColor("#1E2129"));
        closeBtn.setBackground(closeBg);
        closeBtn.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(46)));
        closeBtn.setOnClickListener(v -> {
            if (aboutDialog != null) aboutDialog.dismiss();
            showPlaylistSettings();
        });
        page.addView(closeBtn);

        android.app.AlertDialog.Builder builder = new android.app.AlertDialog.Builder(this);
        builder.setView(page);
        aboutDialog = builder.create();
        aboutDialog.show();
        aboutDialog.getWindow().setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(640));
        aboutDialog.getWindow().setBackgroundDrawable(
            new android.graphics.drawable.ColorDrawable(Color.parseColor("#0E0F14")));
    }

    /**
     * v3.15.6 — "What's new": fetch version.json and show the changelog that belongs
     * to the INSTALLED build, so the notes are readable any time, not only in the
     * one-shot update popup.
     */
    private void showChangelog() {
        final int inst = installedVersionCode();
        new Thread(() -> {
            String notes = null, name = null;
            String[] sources = {
                "https://api.github.com/repos/ZenithStellar/mytviptv/contents/version.json",
                VERSION_JSON_URL + "?t=" + System.currentTimeMillis(),
                "https://cdn.jsdelivr.net/gh/ZenithStellar/mytviptv@main/version.json?t=" + System.currentTimeMillis()
            };
            for (String src : sources) {
                try {
                    java.net.HttpURLConnection c = (java.net.HttpURLConnection)
                        new java.net.URL(src).openConnection();
                    c.setConnectTimeout(10000);
                    c.setReadTimeout(15000);
                    c.setRequestProperty("User-Agent", "MyTV-IPTV-Update/" + inst);
                    if (src.startsWith("https://api.github.com/")) {
                        c.setRequestProperty("Accept", "application/vnd.github.raw");
                    }
                    if (c.getResponseCode() != 200) continue;
                    java.io.BufferedReader r = new java.io.BufferedReader(
                        new java.io.InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8));
                    StringBuilder sb = new StringBuilder();
                    String line;
                    while ((line = r.readLine()) != null) sb.append(line);
                    r.close();
                    org.json.JSONObject j = new org.json.JSONObject(sb.toString());
                    notes = j.optString("notes", "");
                    name = j.optString("versionName", "");
                    break;
                } catch (Exception ignored) { }
            }
            final String fNotes = notes, fName = name;
            runOnUiThread(() -> {
                String cur = "";
                try { cur = getPackageManager().getPackageInfo(getPackageName(), 0).versionName; }
                catch (Exception ignored) { }
                if (fNotes == null) {
                    showUpdatePopup("Couldn't load changelog", cur,
                        "GitHub could not be reached. Please try again.", -1);
                } else {
                    String body = fNotes;
                    if (fName != null && !fName.isEmpty() && !fName.equals(cur)) {
                        body = body + "\n\nLatest on GitHub: v" + fName;
                    }
                    showUpdatePopup("What's new", cur, body, -1);
                }
            });
        }).start();
    }

    /** v3.10.2 — centered popup for the new-version notice (replaces the toast). */
    /** v3.29.1 — the update / "up to date" sheet, rebuilt as a card instead of two lines
     *  of plain text. Three defects went with it:
     *   1. `"MyTV IPTV v" + version` printed **vv133** in the up-to-date case, because the
     *      caller passed the version CODE with a "v" already on it. `versionLabel()` now
     *      owns the prefix and the build number lives in its own chip.
     *   2. the outcome was text only. A tick (nothing to do) or an up-arrow (action
     *      required) is read at a glance.
     *   3. "OK" told the user nothing — the up-to-date state now offers "Check again". */
    /** v3.33.52 — compulsory-update gate: full-screen block shown on every launch
     *  once the user minimized the update popup for this version. No dismiss path:
     *  only Update now or Exit. Shown ONLY from a successful version.json fetch
     *  with remote > installed, so an offline user is never locked out. */
    private void showUpdateGate(int versionCode, String name, String notes) {
        if (gateDialog != null && gateDialog.isShowing()) return;
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        box.setPadding(dp(26), dp(30), dp(26), dp(24));

        VectorIcon glyph = new VectorIcon(VectorIcon.Icon.ARROW_UP);
        glyph.setTint(Color.parseColor("#8AB4F8"));
        android.widget.ImageView gv = new android.widget.ImageView(this);
        gv.setImageDrawable(glyph);
        box.addView(gv, new LinearLayout.LayoutParams(dp(34), dp(34)));

        TextView title = new TextView(this);
        title.setText("Update required");
        title.setTextColor(Color.parseColor("#F2F4F8"));
        title.setTextSize(18);
        title.setTypeface(null, Typeface.BOLD);
        title.setPadding(0, dp(14), 0, 0);
        box.addView(title);

        String clean = name == null ? "" : name.trim().replaceFirst("(?i)^v", "");
        TextView chip = new TextView(this);
        chip.setText(clean.isEmpty() ? ("build " + versionCode)
            : ("v" + clean + "  \u00b7  build " + versionCode));
        chip.setTextColor(Color.parseColor("#8AB4F8"));
        chip.setTextSize(12);
        chip.setTypeface(Typeface.MONOSPACE);
        android.graphics.drawable.GradientDrawable chipBg =
            new android.graphics.drawable.GradientDrawable();
        chipBg.setCornerRadius(dp(7));
        chipBg.setColor(Color.parseColor("#1A2436"));
        chipBg.setStroke(dp(1), Color.parseColor("#243049"));
        chip.setBackground(chipBg);
        chip.setPadding(dp(10), dp(5), dp(10), dp(5));
        LinearLayout.LayoutParams chipLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        chipLp.setMargins(0, dp(12), 0, 0);
        box.addView(chip, chipLp);

        TextView sub = new TextView(this);
        sub.setText("This version must be updated before you can continue.");
        sub.setTextColor(Color.parseColor("#9AA3B2"));
        sub.setTextSize(13);
        sub.setLineSpacing(dp(3), 1f);
        sub.setGravity(Gravity.CENTER);
        sub.setPadding(0, dp(14), 0, 0);
        box.addView(sub);

        if (notes != null && !notes.isEmpty()) {
            TextView n = new TextView(this);
            n.setText(notes);
            n.setTextColor(Color.parseColor("#9AA3B2"));
            n.setTextSize(13);
            n.setLineSpacing(dp(3), 1f);
            n.setGravity(Gravity.CENTER);
            n.setPadding(0, dp(12), 0, 0);
            box.addView(n);
        }

        TextView primary = updateActionButton("Update now", true);
        LinearLayout.LayoutParams pLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pLp.setMargins(0, dp(22), 0, 0);
        box.addView(primary, pLp);

        TextView exit = updateActionButton("Exit app", false);
        LinearLayout.LayoutParams eLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        eLp.setMargins(0, dp(10), 0, 0);
        box.addView(exit, eLp);

        android.app.AlertDialog d = new android.app.AlertDialog.Builder(this)
            .setView(box).setCancelable(false).create();
        primary.setOnClickListener(v -> startUpdateDownload());
        exit.setOnClickListener(v -> {
            try { d.dismiss(); } catch (Exception ignored) { }
            finishAffinity();
        });
        d.getWindow().setBackgroundDrawable(makeDialogBg());
        gateDialog = d;
        d.show();
    }

    private void showUpdatePopup(String titleText, String version, String notes, int shownVersionCode) {
        final boolean isUpdate = "Update available".equals(titleText);

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(22), dp(20), dp(22), dp(16));

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);

        VectorIcon glyph = new VectorIcon(isUpdate
            ? VectorIcon.Icon.ARROW_UP : VectorIcon.Icon.CHECK);
        glyph.setTint(Color.parseColor(isUpdate ? "#8AB4F8" : "#6FCF97"));
        android.widget.ImageView gv = new android.widget.ImageView(this);
        gv.setImageDrawable(glyph);
        LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(dp(26), dp(26));
        glp.setMarginEnd(dp(12));
        gv.setLayoutParams(glp);
        head.addView(gv);

        TextView title = new TextView(this);
        title.setText(titleText);
        title.setTextColor(Color.parseColor("#F2F4F8"));
        title.setTextSize(17);
        title.setTypeface(null, Typeface.BOLD);
        title.setLetterSpacing(-0.01f);
        head.addView(title);
        box.addView(head);

        // version chip: "v3.29.1 · build 134" — prefix applied once, never doubled
        String clean = version == null ? "" : version.trim().replaceFirst("(?i)^v", "");
        int buildNo = (isUpdate && shownVersionCode > 0) ? shownVersionCode : installedVersionCode();
        TextView chip = new TextView(this);
        chip.setText(clean.isEmpty() ? ("build " + buildNo) : ("v" + clean + "  \u00b7  build " + buildNo));
        chip.setTextColor(Color.parseColor("#8AB4F8"));
        chip.setTextSize(12);
        chip.setTypeface(Typeface.MONOSPACE);
        android.graphics.drawable.GradientDrawable chipBg =
            new android.graphics.drawable.GradientDrawable();
        chipBg.setCornerRadius(dp(7));
        chipBg.setColor(Color.parseColor("#1A2436"));
        chipBg.setStroke(dp(1), Color.parseColor("#243049"));
        chip.setBackground(chipBg);
        chip.setPadding(dp(10), dp(5), dp(10), dp(5));
        LinearLayout.LayoutParams chipLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        chipLp.setMargins(0, dp(14), 0, 0);
        box.addView(chip, chipLp);

        if (notes != null && !notes.isEmpty()) {
            TextView n = new TextView(this);
            n.setText(notes);
            n.setTextColor(Color.parseColor("#9AA3B2"));
            n.setTextSize(13);
            n.setLineSpacing(dp(3), 1f);
            n.setPadding(0, dp(14), 0, 0);
            box.addView(n);
        }

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.END);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLp.setMargins(0, dp(20), 0, 0);
        row.setLayoutParams(rowLp);

        // v3.30.5 — when the app is already on the latest version there is nothing to do:
        // one Close button instead of "Close + Check again". The What's-new / changelog
        // sheet goes through this same path, so it loses the redundant button too.
        // v3.33.52 — minimizing defers to the next launch, which is then gated.
        final TextView secondary = updateActionButton(isUpdate ? "Minimize" : "Close", false);
        final TextView primary = isUpdate ? updateActionButton("Download", true) : null;
        if (primary != null) {
            LinearLayout.LayoutParams secLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            secLp.setMargins(0, 0, dp(10), 0);
            row.addView(secondary, secLp);
            row.addView(primary);
        } else {
            row.addView(secondary);
        }
        box.addView(row);

        android.app.AlertDialog d = new android.app.AlertDialog.Builder(this)
            .setView(box).setCancelable(true).create();
        // v3.30.6 - never stack two update sheets (auto check plus a manual tap).
        if (updateDialog != null && updateDialog.isShowing()) {
            try { updateDialog.dismiss(); } catch (Exception ignored) { }
        }
        updateDialog = d;
        // v3.15.6 — remember that this changelog was shown, so it appears once per version
        if (shownVersionCode > 0) {
            d.setOnDismissListener(dd ->
                prefs.edit().putInt(KEY_UPDATE_SEEN, shownVersionCode).apply());
        }
        secondary.setOnClickListener(v -> d.dismiss());
        if (primary != null) {
            primary.setOnClickListener(v -> { d.dismiss(); startUpdateDownload(); });
        }
        d.getWindow().setBackgroundDrawable(makeDialogBg());
        d.show();
    }

    /** v3.29.1 — one button shape for the update sheet: filled for the action we want
     *  the user to take, outlined for the way out. */
    private TextView updateActionButton(String label, boolean primary) {
        TextView b = new TextView(this);
        b.setText(label);
        b.setTextSize(14);
        b.setTypeface(null, Typeface.BOLD);
        b.setGravity(Gravity.CENTER);
        b.setPadding(dp(18), dp(11), dp(18), dp(11));
        b.setClickable(true);
        android.graphics.drawable.GradientDrawable bg =
            new android.graphics.drawable.GradientDrawable();
        bg.setCornerRadius(dp(10));
        if (primary) {
            bg.setColor(Color.parseColor("#2E6BD6"));
            b.setTextColor(Color.WHITE);
        } else {
            bg.setColor(Color.parseColor("#15171E"));
            bg.setStroke(dp(1), Color.parseColor("#242833"));
            b.setTextColor(Color.parseColor("#9FB4D6"));
        }
        b.setBackground(bg);
        return b;
    }

    /** Installed versionName, e.g. "3.29.1" (empty on failure). */
    private String installedVersionName() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "";
        }
    }

    /** v3.29.1 — the ONE place that adds the "v": callers used to prepend it themselves,
     *  which is how the sheet ended up printing "vv133". */
    private String versionLabel() {
        String n = installedVersionName();
        n = n == null ? "" : n.trim().replaceFirst("(?i)^v", "");
        return n.isEmpty() ? String.valueOf(installedVersionCode()) : "v" + n;
    }

    /** v3.11.3 — re-apply the player container size + rebuild the surface once
     *  the post-PiP-expand window animation has settled. */
    private void relayoutAfterPipExit() {
        if (isInPictureInPictureMode() || playerContainer == null) return;
        logUiAction("PiP settle tick");                          // v3.33.35
        // v3.11.4 — if the restored height is suspiciously small (PiP-window px),
        // reset it to the real portrait size.
        LinearLayout.LayoutParams pc = (LinearLayout.LayoutParams) playerContainer.getLayoutParams();
        int proper = portraitPlayerHeight();
        if (pc.height > 0 && pc.height < proper / 2) {
            // v3.33.35 — a stale small px height is only "wrong" in portrait; in
            // landscape fullscreen the right answer is MATCH_PARENT, not portrait's px.
            pc.height = landscape
                ? ViewGroup.LayoutParams.MATCH_PARENT : proper;
            pc.weight = 0;
        }
        playerContainer.setLayoutParams(pc);
        recreatePlayerView();
        if (player != null) playerView.setPlayer(player);
        // v3.32.3 - every surface rebuild re-attaches the card GONE; a radio channel
        // must keep its station card after each settle tick, not only the first one.
        showRadioCard(audioOnlyStream);
    }

    /** v3.11 — thin section divider for the settings page */
    private View settingsDivider() {
        View d = new View(this);
        d.setBackgroundColor(Color.parseColor("#1FFFFFFF"));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 1);
        lp.setMargins(0, dp(10), 0, dp(10));
        d.setLayoutParams(lp);
        return d;
    }

    /** v3.14 — small caps section label used across the settings page */
    private TextView settingsSectionLabel(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(Color.parseColor("#6B7280"));
        tv.setTextSize(10);
        // v3.33.49 - the OSD language: section headers in mono small caps.
        tv.setTypeface(android.graphics.Typeface.MONOSPACE, Typeface.BOLD);
        tv.setLetterSpacing(0.14f);
        tv.setPadding(dp(2), dp(6), 0, dp(8));
        tv.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return tv;
    }

    /**
     * v3.14 — a settings row: leading glyph, title, optional subtitle, trailing chevron.
     * Same visual language everywhere so the page reads as one surface, not a pile of widgets.
     */
    /** One pick out of an osdPicker list. */
    private interface OsdPick { void onPick(int index); }

    /**
     * v3.33.49 - the broadcast-OSD choice list that replaced the stock light dialog.
     *
     * keys/labels/values are parallel lists; values[i] is the row's right-hand
     * column - pass "\u2713" for the selected option, "\u25b8" (or null) for the
     * rest. selected is the highlighted row (-1 for none). onPick runs with the
     * index; the dialog closes itself before the callback.
     */
    private void osdPicker(String title, java.util.List<String> keys,
            java.util.List<String> labels, java.util.List<String> values,
            int selected, OsdPick onPick) {
        android.widget.LinearLayout page = new android.widget.LinearLayout(this);
        page.setOrientation(android.widget.LinearLayout.VERTICAL);
        page.setBackgroundColor(Color.parseColor("#0E0F14"));

        android.widget.LinearLayout bar = new android.widget.LinearLayout(this);
        bar.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        android.graphics.drawable.GradientDrawable barBg =
            new android.graphics.drawable.GradientDrawable();
        barBg.setColor(Color.parseColor("#7FB3F0"));
        bar.setPadding(dp(12), dp(7), dp(12), dp(7));
        bar.setBackground(barBg);
        android.widget.TextView bt = new android.widget.TextView(this);
        bt.setText(title == null ? "" : title.toUpperCase(java.util.Locale.US));
        bt.setTextColor(Color.parseColor("#04101F"));
        bt.setTextSize(12);
        bt.setTypeface(android.graphics.Typeface.MONOSPACE, Typeface.BOLD);
        bt.setSingleLine(true);
        bt.setEllipsize(android.text.TextUtils.TruncateAt.END);
        bar.addView(bt, new android.widget.LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        page.addView(bar, new android.widget.LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        android.widget.ScrollView scroll = new android.widget.ScrollView(this);
        scroll.setVerticalScrollBarEnabled(false);
        android.widget.LinearLayout body = new android.widget.LinearLayout(this);
        body.setOrientation(android.widget.LinearLayout.VERTICAL);
        scroll.addView(body);
        page.addView(scroll, new android.widget.LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        for (int i = 0; i < labels.size(); i++) {
            final int idx = i;
            android.widget.LinearLayout row = new android.widget.LinearLayout(this);
            row.setOrientation(android.widget.LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setMinimumHeight(dp(46));
            row.setPadding(dp(12), 0, dp(12), 0);
            row.setClickable(true);

            android.widget.TextView k = new android.widget.TextView(this);
            k.setText(keys.get(i));
            k.setTextColor(Color.parseColor("#6B7280"));
            k.setTextSize(10);
            k.setTypeface(android.graphics.Typeface.MONOSPACE);
            k.setLetterSpacing(0.08f);
            row.addView(k, new android.widget.LinearLayout.LayoutParams(
                dp(52), ViewGroup.LayoutParams.WRAP_CONTENT));

            android.widget.TextView t = new android.widget.TextView(this);
            t.setText(labels.get(i));
            t.setTextColor(idx == selected
                ? Color.parseColor("#F2F4F8") : Color.parseColor("#E7ECF4"));
            t.setTextSize(13);
            t.setTypeface(android.graphics.Typeface.MONOSPACE);
            t.setSingleLine(true);
            t.setEllipsize(android.text.TextUtils.TruncateAt.END);
            row.addView(t, new android.widget.LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            String val = values.get(i);
            if (val == null) val = "\u25b8";
            android.widget.TextView v = new android.widget.TextView(this);
            v.setText(val);
            v.setTextColor(Color.parseColor(idx == selected
                ? "#7FB3F0" : (val.equals("\u2713") ? "#7FB3F0" : "#767E92")));
            v.setTextSize(10);
            v.setTypeface(android.graphics.Typeface.MONOSPACE);
            v.setSingleLine(true);
            row.addView(v, new android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            if (idx == selected) {
                android.graphics.drawable.GradientDrawable sel =
                    new android.graphics.drawable.GradientDrawable();
                sel.setColor(Color.parseColor("#12161F"));
                row.setBackground(sel);
            } else {
                android.graphics.drawable.StateListDrawable sl =
                    new android.graphics.drawable.StateListDrawable();
                android.graphics.drawable.GradientDrawable pressed =
                    new android.graphics.drawable.GradientDrawable();
                pressed.setColor(Color.parseColor("#12161F"));
                android.graphics.drawable.GradientDrawable idle =
                    new android.graphics.drawable.GradientDrawable();
                idle.setColor(Color.TRANSPARENT);
                sl.addState(new int[]{android.R.attr.state_pressed}, pressed);
                sl.addState(new int[]{}, idle);
                row.setBackground(sl);
            }

            row.setOnClickListener(act -> {
                dlg.dismiss();
                onPick.onPick(idx);
            });
            body.addView(row, new android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            android.view.View div = new android.view.View(this);
            div.setBackgroundColor(Color.parseColor("#16181F"));
            body.addView(div, new android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));
        }

        // the cancel row doubles as the sheet's close affordance
        android.widget.TextView esc = new android.widget.TextView(this);
        esc.setText("ESC   Cancel");
        esc.setTextColor(Color.parseColor("#8B93A7"));
        esc.setTextSize(13);
        esc.setTypeface(android.graphics.Typeface.MONOSPACE);
        esc.setGravity(Gravity.CENTER);
        esc.setClickable(true);
        esc.setMinimumHeight(dp(46));
        page.addView(esc, new android.widget.LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        android.app.AlertDialog d = new android.app.AlertDialog.Builder(this)
            .setView(page).create();
        dlg = d;
        dlgShow(page, d);
        esc.setOnClickListener(v -> d.dismiss());
    }

    /** dialog handle + common show styling for the OSD pages */
    private android.app.AlertDialog dlg;

    private void dlgShow(android.widget.LinearLayout page, android.app.AlertDialog d) {
        d.show();
        d.getWindow().setBackgroundDrawable(
            new android.graphics.drawable.ColorDrawable(Color.parseColor("#0E0F14")));
        d.getWindow().setLayout(ViewGroup.LayoutParams.MATCH_PARENT, fitDialogHeight(420));
    }

    private View settingsActionRow(String glyph, String title, String subtitle,
                                   int glyphColor, Runnable onClick) {
        android.widget.LinearLayout row = new android.widget.LinearLayout(this);
        row.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        // v3.33.49 - OSD grammar: full-width row, hairline divider, no card.
        row.setMinimumHeight(dp(48));
        row.setPadding(dp(14), dp(6), dp(14), dp(6));
        row.setClickable(true);
        row.setFocusable(true);
        android.graphics.drawable.StateListDrawable sl =
            new android.graphics.drawable.StateListDrawable();
        android.graphics.drawable.GradientDrawable pressed =
            new android.graphics.drawable.GradientDrawable();
        pressed.setColor(Color.parseColor("#12161F"));
        android.graphics.drawable.GradientDrawable idle =
            new android.graphics.drawable.GradientDrawable();
        idle.setColor(Color.TRANSPARENT);
        sl.addState(new int[]{android.R.attr.state_pressed}, pressed);
        sl.addState(new int[]{}, idle);
        row.setBackground(sl);
        LinearLayout.LayoutParams rowLp = new android.widget.LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        row.setLayoutParams(rowLp);

        TextView g = new TextView(this);
        g.setText(glyph);
        g.setTextColor(glyphColor);
        g.setTextSize(15);
        g.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(dp(24), dp(24));
        glp.setMargins(0, 0, dp(12), 0);
        row.addView(g, glp);

        android.widget.LinearLayout col = new android.widget.LinearLayout(this);
        col.setOrientation(android.widget.LinearLayout.VERTICAL);

        TextView t = new TextView(this);
        t.setText(title);
        t.setTextColor(Color.parseColor("#EDF0F5"));
        t.setTextSize(14);
        t.setTypeface(null, Typeface.BOLD);
        t.setSingleLine(true);
        t.setEllipsize(android.text.TextUtils.TruncateAt.END);
        col.addView(t, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        if (subtitle != null && !subtitle.isEmpty()) {
            TextView s = new TextView(this);
            s.setText(subtitle);
            s.setTextColor(Color.parseColor("#767E92"));
            s.setTextSize(11);
            s.setSingleLine(true);
            s.setEllipsize(android.text.TextUtils.TruncateAt.END);
            s.setPadding(0, dp(2), 0, 0);
            col.addView(s, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        row.addView(col, new LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView chev = new TextView(this);
        chev.setText("›");
        chev.setTextColor(Color.parseColor("#4A5162"));
        chev.setTextSize(18);
        chev.setPadding(dp(8), 0, 0, 0);
        row.addView(chev, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        row.setOnClickListener(v -> onClick.run());
        return row;
    }

    /**
     * Add an action row to a container. Wraps {@link #settingsActionRow} so callers stay readable.
     */
    private void addActionRow(android.widget.LinearLayout parent, String glyph, String title,
                              String subtitle, int glyphColor, Runnable onClick) {
        View row = settingsActionRow(glyph, title, subtitle, glyphColor, onClick);
        parent.addView(row, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    /** rounded dark dialog surface */
    private android.graphics.drawable.GradientDrawable makeDialogBg() {
        android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
        bg.setColor(Color.parseColor("#16181F"));
        bg.setCornerRadius(dp(12));
        bg.setStroke(dp(1), Color.parseColor("#1FFFFFFF"));
        return bg;
    }

    /** DownloadManager → poll → prompt install (unknown-sources prompt on 26+). */
    private void startUpdateDownload() {
        if (updateBanner != null) updateBanner.setVisibility(View.GONE);
        Toast.makeText(this, "Downloading update…", Toast.LENGTH_SHORT).show();
        android.app.DownloadManager dm = (android.app.DownloadManager) getSystemService(DOWNLOAD_SERVICE);
        // v3.15.3 — the raw and jsDelivr CDNs keep serving the PREVIOUS APK for a long
        // time after a publish (measured: both returned the old build while the
        // Contents API already had the new one). An "update" therefore installed the
        // old version and the notice came back forever. Download through the Contents
        // API with Accept: raw — DownloadManager supports per-request headers, so the
        // bytes are always the current blob. The CDN URL stays as a fallback.
        android.app.DownloadManager.Request req =
            new android.app.DownloadManager.Request(android.net.Uri.parse(APK_API_URL));
        req.addRequestHeader("Accept", "application/vnd.github.raw");
        req.addRequestHeader("User-Agent", "MyTV-IPTV-Update/" + installedVersionCode());
        req.setTitle("MyTV IPTV update");
        req.setDescription("Downloading latest APK");
        req.setMimeType("application/vnd.android.package-archive");
        req.setNotificationVisibility(android.app.DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
        req.setDestinationInExternalFilesDir(this, null, "MyTV-IPTV-update.apk");
        final long id;
        try {
            id = dm.enqueue(req);
        } catch (Exception e) {
            // API unreachable (offline / rate limit) — fall back to the CDN copy.
            android.app.DownloadManager.Request fb =
                new android.app.DownloadManager.Request(android.net.Uri.parse(APK_URL));
            fb.setTitle("MyTV IPTV update");
            fb.setDescription("Downloading latest APK");
            fb.setMimeType("application/vnd.android.package-archive");
            fb.setNotificationVisibility(android.app.DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            fb.setDestinationInExternalFilesDir(this, null, "MyTV-IPTV-update.apk");
            enqueueAndPoll(dm, fb);
            return;
        }
        pollDownload(dm, id);
    }

    /** Enqueue a request and poll it to completion. */
    private void enqueueAndPoll(android.app.DownloadManager dm,
                                android.app.DownloadManager.Request req) {
        try {
            pollDownload(dm, dm.enqueue(req));
        } catch (Exception e) {
            Toast.makeText(this, "Could not start the download", Toast.LENGTH_LONG).show();
        }
    }

    /** Poll DownloadManager until the file completes, then offer to install it. */
    private void pollDownload(android.app.DownloadManager dm, final long id) {
        new Thread(() -> {
            android.app.DownloadManager.Query q = new android.app.DownloadManager.Query();
            q.setFilterById(id);
            boolean done = false;
            for (int i = 0; i < 600 && !done; i++) {   // up to 10 min
                try { Thread.sleep(1000); } catch (InterruptedException ignored) { }
                try (android.database.Cursor c = dm.query(q)) {
                    if (c != null && c.moveToFirst()) {
                        int st = c.getInt(c.getColumnIndex(android.app.DownloadManager.COLUMN_STATUS));
                        if (st == android.app.DownloadManager.STATUS_SUCCESSFUL) {
                            final android.net.Uri uri = dm.getUriForDownloadedFile(id);
                            runOnUiThread(() -> promptInstall(uri));
                            done = true;
                        } else if (st == android.app.DownloadManager.STATUS_FAILED) {
                            runOnUiThread(() -> Toast.makeText(this,
                                "Download failed — please try again", Toast.LENGTH_LONG).show());
                            done = true;
                        }
                    }
                } catch (Exception ignored) { }
            }
        }).start();
    }

    private void promptInstall(android.net.Uri uri) {
        if (uri == null) {
            Toast.makeText(this, "Update file not found", Toast.LENGTH_LONG).show();
            return;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
            && !getPackageManager().canRequestPackageInstalls()) {
            try {
                startActivity(new android.content.Intent(
                    android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    android.net.Uri.parse("package:" + getPackageName())));
            } catch (Exception ignored) { }
            Toast.makeText(this, "Allow \"Install unknown apps\", then open the update file from Downloads",
                Toast.LENGTH_LONG).show();
            return;
        }
        android.content.Intent intent = new android.content.Intent(android.content.Intent.ACTION_VIEW);
        intent.setDataAndType(uri, "application/vnd.android.package-archive");
        intent.addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
            | android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            startActivity(intent);
        } catch (Exception e) {
            Toast.makeText(this, "Couldn't open the installer: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    // ---------- orientation toggle ----------

    /** v3.29.4 — open/close the landscape channel drawer with a slide, Emperor-style:
     *  the video stays full-bleed and the list arrives on top of it. The drawer shares
     *  the portrait adapter, so a filter typed in portrait is already applied here. */
    private void toggleLandscapeDrawer(boolean show) {
        if (landscapeDrawerPanel == null) return;
        if (show && !landscape) return;                 // portrait uses the normal list
        // v3.29.5 — if the surface was rebuilt, the panel may have lost its parent; the
        // button must still work (this is what made the first tap do nothing at all).
        if (landscapeDrawerPanel.getParent() == null) attachLandscapeDrawerOverlay();
        if (show == landscapeDrawerOpen
                && landscapeDrawerPanel.getVisibility() == (show ? View.VISIBLE : View.GONE)) return;
        landscapeDrawerOpen = show;
        logUiAction(show ? "channel drawer OPEN" : "channel drawer CLOSE");  // v3.33.33
        if (show) closePlayerMenu();   // v3.33.24 — menu and drawer must not stack
        final int screenW = getResources().getDisplayMetrics().widthPixels;
        final int wSingle = Math.min(dp(330), (int) (screenW * 0.36f));
        final int wFull = Math.min(dp(560), (int) (screenW * 0.78f));
        final int w = landscapeDrawerExpanded ? wFull : wSingle;
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
            w, ViewGroup.LayoutParams.MATCH_PARENT);
        landscapeDrawerPanel.setLayoutParams(lp);
        if (show) {
            landscapeSelectedCat = null;                // v3.29.8 — start on categories only
            landscapeDrawerExpanded = false;            // v3.29.9 — one narrow column first
            setDrawerWidth(wSingle);
            if (landscapeRightPane != null) landscapeRightPane.setVisibility(View.GONE);
            if (landscapePaneDivider != null) landscapePaneDivider.setVisibility(View.GONE);
            if (landscapeCatPane != null
                    && landscapeCatPane.getLayoutParams() instanceof LinearLayout.LayoutParams) {
                LinearLayout.LayoutParams clp =
                    (LinearLayout.LayoutParams) landscapeCatPane.getLayoutParams();
                clp.weight = 1f;
                landscapeCatPane.setLayoutParams(clp);
            }
            refreshLandscapeDrawer();
            landscapeDrawerPanel.setVisibility(View.VISIBLE);
            landscapeDrawerPanel.setTranslationX(-w);
            landscapeDrawerPanel.animate().translationX(0f).setDuration(220).start();
            landscapeDrawerScrim.setVisibility(View.VISIBLE);
            landscapeDrawerScrim.setAlpha(0f);
            landscapeDrawerScrim.animate().alpha(1f).setDuration(220).start();
            // the bar owns the toggle button — it must stay on screen while browsing
            landscapeUiVisible = true;
            uiHandler.removeCallbacks(autoHideLandscapeUi);
            if (landscapeBar != null) {
                landscapeBar.setVisibility(View.VISIBLE);
                landscapeBar.animate().alpha(1f).setDuration(120).start();
            }
        } else {
            landscapeDrawerPanel.animate().translationX(-w).setDuration(180)
                .withEndAction(() -> {
                    if (!landscapeDrawerOpen) landscapeDrawerPanel.setVisibility(View.GONE);
                }).start();
            landscapeDrawerScrim.animate().alpha(0f).setDuration(180)
                .withEndAction(() -> {
                    if (!landscapeDrawerOpen) landscapeDrawerScrim.setVisibility(View.GONE);
                }).start();
            if (landscape) uiHandler.postDelayed(autoHideLandscapeUi, 3000);
        }
    }

    // ---------- v3.29.7 landscape two-pane helpers ----------

    /** LEFT pane adapter: one row per channel group. */
    private class CategoryAdapter extends android.widget.BaseAdapter {
        final java.util.ArrayList<String> items = new java.util.ArrayList<>();
        final java.util.ArrayList<Integer> counts = new java.util.ArrayList<>();

        void setAll(java.util.LinkedHashMap<String, Integer> map) {
            items.clear();
            counts.clear();
            for (java.util.Map.Entry<String, Integer> e : map.entrySet()) {
                items.add(e.getKey());
                counts.add(e.getValue());
            }
            notifyDataSetChanged();
        }

        @Override public int getCount() { return items.size(); }
        @Override public Object getItem(int i) { return items.get(i); }
        @Override public long getItemId(int i) { return i; }

        @Override public View getView(int pos, View convertView, ViewGroup parent) {
            // v3.30.0 — recycled rows. The previous version allocated a fresh LinearLayout
            // + two TextViews per row on EVERY layout pass, and the width animation forced
            // dozens of passes in 220 ms — that allocation storm was the "so slow" opening.
            LinearLayout row;
            TextView t;
            TextView c;
            if (convertView instanceof LinearLayout && "cat".equals(convertView.getTag())) {
                row = (LinearLayout) convertView;
                t = (TextView) row.getChildAt(0);
                c = (TextView) row.getChildAt(1);
            } else {
                row = new LinearLayout(MainActivity.this);
                row.setTag("cat");
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(dp(12), dp(11), dp(8), dp(11));

                t = new TextView(MainActivity.this);
                t.setTextSize(12.5f);
                t.setSingleLine(true);
                t.setEllipsize(android.text.TextUtils.TruncateAt.END);
                row.addView(t, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

                c = new TextView(MainActivity.this);
                c.setTextSize(10.5f);
                c.setPadding(dp(6), 0, dp(4), 0);
                row.addView(c, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            }

            String name = items.get(pos);
            boolean sel = name.equals(landscapeSelectedCat);
            row.setBackgroundColor(Color.parseColor(sel ? "#1A2333" : "#00000000"));
            t.setText(name);
            t.setTextColor(Color.parseColor(sel ? "#8AB4F8" : "#D7DBE3"));
            t.setTypeface(null, sel ? Typeface.BOLD : Typeface.NORMAL);
            c.setText(String.valueOf(counts.get(pos)));
            c.setTextColor(Color.parseColor(sel ? "#7FB3F0" : "#5F6675"));
            return row;
        }
    }

    /** RIGHT pane adapter: channels of the selected group, rendered by the portrait
     *  list's own row builder so the two surfaces can never drift apart. */
    private class GroupChannelsAdapter extends android.widget.BaseAdapter {
        final java.util.ArrayList<Channel> items = new java.util.ArrayList<>();

        void setAll(java.util.List<Channel> src) {
            items.clear();
            if (src != null) items.addAll(src);
            notifyDataSetChanged();
        }

        @Override public int getCount() { return items.size(); }
        @Override public Object getItem(int i) { return items.get(i); }
        @Override public long getItemId(int i) { return i; }

        @Override public View getView(int pos, View convertView, ViewGroup parent) {
            Channel ch = items.get(pos);
            ChannelAdapter ca = (ChannelAdapter) adapter;
            LinearLayout row = (convertView instanceof LinearLayout
                    && "chan".equals(convertView.getTag()))
                ? (LinearLayout) convertView : ca.createChannelRow();
            ca.bindChannelRow(row, ch);
            return row;
        }
    }

    /** Real channel groups (and their channels) for the drawer panes, honouring the
     *  current search filter. Pinned categories and favourites are deliberately NOT
     *  mirrored here: the drawer is a browse aid, and duplicating the pinned remap would
     *  create a second source of truth that silently disagrees with the portrait list. */
    private java.util.LinkedHashMap<String, java.util.ArrayList<Channel>> landscapeGroups() {
        // v3.30.0 — CACHED. Building this over 11.5k channels took long enough on the UI
        // thread to be felt as "slow" every time the drawer opened; the cache is dropped
        // by filterList() (playlist reload, search change, favourites toggle) so it can
        // never go stale in a way the user can see. The build is also timed and logged so
        // a future slowdown is diagnosable from a diagnostics dump.
        if (landscapeGroupCache != null) return landscapeGroupCache;
        long t0 = android.os.SystemClock.elapsedRealtime();
        String q = searchBox == null ? "" : searchBox.getText().toString().trim().toLowerCase();
        java.util.LinkedHashMap<String, java.util.ArrayList<Channel>> map =
            new java.util.LinkedHashMap<>();
        try {
            synchronized (channels) {
                for (Channel ch : channels) {
                    if (ch == null || ch.name == null) continue;
                    if (!q.isEmpty() && !ch.name.toLowerCase().contains(q)) continue;
                    String g = (ch.group == null || ch.group.trim().isEmpty())
                        ? "Other" : ch.group.trim();
                    java.util.ArrayList<Channel> bucket = map.get(g);
                    if (bucket == null) {
                        bucket = new java.util.ArrayList<>();
                        map.put(g, bucket);
                    }
                    bucket.add(ch);
                }
            }
        } catch (Exception ex) {
            DiagLog.e("Drawer", "group build failed: " + ex, ex);
        }
        landscapeGroupCache = map;
        DiagLog.i("Drawer", "groups built in "
            + (android.os.SystemClock.elapsedRealtime() - t0) + "ms · " + map.size()
            + " categories · " + channels.size() + " channels");
        return map;
    }

    /** Rebuild both panes for the current playlist + filter.
     *  v3.29.8 — the category is NOT auto-picked any more: opening the drawer shows the
     *  category list at full width, and the channel pane only appears after the user
     *  actually chooses one. */
    private void refreshLandscapeDrawer() {
        try {
            refreshLandscapeDrawerInner();
        } catch (Throwable t) {   // v3.30.0 — a drawer build must never take the app down
            DiagLog.e("Drawer", "refresh failed: " + t, t);
        }
    }

    private void refreshLandscapeDrawerInner() {
        java.util.LinkedHashMap<String, java.util.ArrayList<Channel>> map = landscapeGroups();
        java.util.LinkedHashMap<String, Integer> counts = new java.util.LinkedHashMap<>();
        for (java.util.Map.Entry<String, java.util.ArrayList<Channel>> e : map.entrySet()) {
            counts.put(e.getKey(), e.getValue().size());
        }
        landscapeCatAdapter.setAll(counts);
        if (landscapeSelectedCat != null && !map.containsKey(landscapeSelectedCat)) {
            landscapeSelectedCat = null;      // filter removed it — collapse back
        }
        landscapeRightPaneShown = false;
        applySelectedCategory(map);
    }

    /** Fill the right pane from the selected category and slide it in on first use.
     *  With nothing selected the drawer is a single full-width category list. */
    private void applySelectedCategory(java.util.LinkedHashMap<String, java.util.ArrayList<Channel>> map) {
        try {
            applySelectedCategoryInner(map);
        } catch (Throwable t) {
            DiagLog.e("Drawer", "apply failed: " + t, t);
        }
    }

    private void applySelectedCategoryInner(java.util.LinkedHashMap<String, java.util.ArrayList<Channel>> map) {
        if (map == null) map = landscapeGroups();
        final boolean picked = landscapeSelectedCat != null;
        if (!picked) {
            landscapeChannelAdapter.setAll(new java.util.ArrayList<Channel>());
            landscapePaneTitle.setText("CHANNELS");
        } else {
            java.util.ArrayList<Channel> chs = map.get(landscapeSelectedCat);
            landscapeChannelAdapter.setAll(chs == null
                ? new java.util.ArrayList<Channel>() : chs);
            landscapePaneTitle.setText(landscapeSelectedCat
                + "  \u00b7  " + (chs == null ? 0 : chs.size()));
        }
        if (landscapeRightPane != null) {
            landscapeRightPane.setVisibility(picked ? View.VISIBLE : View.GONE);
        }
        if (landscapePaneDivider != null) {
            landscapePaneDivider.setVisibility(picked ? View.VISIBLE : View.GONE);
        }
        if (landscapeCatPane != null
                && landscapeCatPane.getLayoutParams() instanceof LinearLayout.LayoutParams) {
            LinearLayout.LayoutParams lp =
                (LinearLayout.LayoutParams) landscapeCatPane.getLayoutParams();
            lp.weight = picked ? 0.42f : 1f;                  // single column until picked
            landscapeCatPane.setLayoutParams(lp);
        }
        // v3.29.9 — the drawer itself GROWS when a category is picked: one narrow column
        // of categories, then two columns. A single column stretched to 78% of the screen
        // is what made the first list look oversized.
        if (picked && !landscapeDrawerExpanded) {
            landscapeDrawerExpanded = true;
            final int screenW = getResources().getDisplayMetrics().widthPixels;
            final int wSingle = Math.min(dp(330), (int) (screenW * 0.36f));
            final int wFull = Math.min(dp(560), (int) (screenW * 0.78f));
            if (landscapeRightPane != null) {
                landscapeRightPane.setAlpha(0f);
                landscapeRightPane.setTranslationX(dp(16));
                landscapeRightPane.animate().alpha(1f).translationX(0f)
                    .setDuration(220).start();
            }
            setDrawerWidth(wFull);   // v3.30.0 — instant, no relayout storm
        } else if (!picked && landscapeDrawerExpanded) {
            landscapeDrawerExpanded = false;
            final int screenW = getResources().getDisplayMetrics().widthPixels;
            final int wSingle = Math.min(dp(330), (int) (screenW * 0.36f));
            final int wFull = Math.min(dp(560), (int) (screenW * 0.78f));
            setDrawerWidth(wSingle);
        }
        if (landscapeCatAdapter != null) landscapeCatAdapter.notifyDataSetChanged();
        if (picked && !landscapeRightPaneShown && landscapeRightPane != null) {
            landscapeRightPaneShown = true;
            landscapeRightPane.setAlpha(0f);
            landscapeRightPane.setTranslationX(dp(18));
            landscapeRightPane.animate().alpha(1f).translationX(0f).setDuration(180).start();
        }
    }

    /** v3.33.33 — one diagnostics line per user UI action, with the screen size at that
     *  moment (px + density + orientation), so a screen-size report carries its own
     *  evidence instead of a verbal description. */
    private void logUiAction(String what) {
        try {
            android.util.DisplayMetrics m = getResources().getDisplayMetrics();
            int w = m.widthPixels, h = m.heightPixels;
            // v3.33.35 — the player's OWN geometry, not just the screen: a small-video
            // bug lives in the container/view measure, so every UI line carries it.
            String geo = "";
            if (playerContainer != null) {
                android.view.ViewGroup.LayoutParams clp = playerContainer.getLayoutParams();
                int ch = clp == null ? -2 : clp.height;
                geo = " · pcH=" + (ch == -1 ? "MATCH_PARENT"
                        : ch == -2 ? "null" : String.valueOf(ch))
                    + " view=" + playerView.getMeasuredWidth() + "x"
                    + playerView.getMeasuredHeight();
            }
            DiagLog.i("UI", what + " · screen " + w + "x" + h + "px · "
                + String.format(java.util.Locale.US, "%.1f", m.density) + "x · "
                + (w >= h ? "landscape" : "portrait") + geo);
        } catch (Throwable ignored) { }
    }

    private void setLandscape(boolean on) {
        logUiAction(on ? "fullscreen ON" : "fullscreen OFF");   // v3.33.33
        if (!on) closePlayerMenu();   // v3.33.24 — no floating menu in portrait
        landscape = on;
        setRequestedOrientation(on
            ? ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            : ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT);
        boolean videoVisible = !listShowing;
        uiHandler.removeCallbacks(autoHideLandscapeUi);
        LinearLayout.LayoutParams pc = (LinearLayout.LayoutParams) playerContainer.getLayoutParams();
        if (on && videoVisible) {
            // remember the portrait size so exit restores it EXACTLY
            preLandscapePlayerHeight = pc.height;
            landscapeUiVisible = true;
            rotBackBtn.setVisibility(View.GONE);  // v3.8 — detached
            if (landscapeBar != null) {
                landscapeBar.setVisibility(View.VISIBLE);
                landscapeBar.animate().alpha(1f).setDuration(180).start();
            }
            uiHandler.postDelayed(autoHideLandscapeUi, 5000);
            pc.height = ViewGroup.LayoutParams.MATCH_PARENT; // fullscreen video
            searchBox.setVisibility(View.GONE);
            listView.setVisibility(View.GONE);   // landscape: video only, no playlist
            titleBar.setVisibility(View.GONE);
        } else {
            landscapeUiVisible = false;
            if (landscapeDrawerOpen) toggleLandscapeDrawer(false);   // v3.29.4
            rotBackBtn.setVisibility(View.GONE);
            if (landscapeBar != null) landscapeBar.setVisibility(View.GONE);
            // restore EXACTLY the size the player had before entering landscape
            int restore = (preLandscapePlayerHeight > 0
                && preLandscapePlayerHeight != ViewGroup.LayoutParams.MATCH_PARENT)
                ? preLandscapePlayerHeight : portraitPlayerHeight();
            pc.height = restore;
            pc.weight = 0;
            searchBox.setVisibility(View.VISIBLE);
            listView.setVisibility(View.VISIBLE);
            titleBar.setVisibility(listShowing ? View.GONE : View.VISIBLE);
            preLandscapePlayerHeight = -1;
        }
        playerContainer.setLayoutParams(pc);
        // rebuild the player surface so it measures fresh at the new size
        recreatePlayerView();
        if (player != null) playerView.setPlayer(player);
        if (controlsBarRef != null) {
            controlsBarRef.setVisibility(on ? View.GONE : View.VISIBLE);
        }
        if (!on) {
            // v3.10.1 — deterministic list restore after landscape: wait for the
            // portrait layout pass, then force a full re-bind (adapter re-set +
            // notify + selection) and make sure every container in the chain is
            // VISIBLE. Diagnostic toast reports what the list actually holds.
            listView.post(() -> {
                filterList(searchBox.getText().toString());
                if (listWrapRef != null) listWrapRef.setVisibility(View.VISIBLE);
                listView.setVisibility(View.VISIBLE);
                listView.setAdapter(adapter);
                adapter.notifyDataSetChanged();
                listView.setSelection(0);
                if (!listItems.isEmpty()) emptyState.setVisibility(View.GONE);
            });
        }
    }

    // ---------- Picture-in-Picture ----------

    private void enterPip() {
        logUiAction("PiP open (user)");                          // v3.33.33
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            Toast.makeText(this, "PiP needs Android 8+", Toast.LENGTH_SHORT).show();
            return;
        }
        if (player == null) {
            Toast.makeText(this, "Nothing playing", Toast.LENGTH_SHORT).show();
            return;
        }
        closePlayerMenu();                                   // v3.33.32 — no sheet over PiP
        try {
            // remember exactly how big the player was before PiP
            prePipPlayerHeight = playerContainer != null
                ? playerContainer.getLayoutParams().height : -1;
            // hide chrome NOW so the first PiP frame shows video only
            titleBar.setVisibility(View.GONE);
            searchBox.setVisibility(View.GONE);
            listView.setVisibility(View.GONE);
            if (controlsBarRef != null) controlsBarRef.setVisibility(View.GONE);
            if (landscapeBar != null) landscapeBar.setVisibility(View.GONE);
            rotBackBtn.setVisibility(View.GONE);
            for (int i = 0; i < videoScreen.getChildCount(); i++) {
                View child = videoScreen.getChildAt(i);
                if (child != playerContainer) child.setVisibility(View.GONE);
            }
            PictureInPictureParams.Builder b = new PictureInPictureParams.Builder()
                .setAspectRatio(new Rational(16, 9));
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                b.setSeamlessResizeEnabled(true);
            }
            enterPictureInPictureMode(b.build());
        } catch (Exception e) {
            Toast.makeText(this, "PiP failed: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    // ---------- swipe left/right on video = next/prev channel ----------

    private class SwipeListener implements View.OnTouchListener {
        private float downX, downY;
        @Override
        public boolean onTouch(View v, android.view.MotionEvent event) {
            switch (event.getAction()) {
                case android.view.MotionEvent.ACTION_DOWN:
                    downX = event.getX();
                    downY = event.getY();
                    return false;
                case android.view.MotionEvent.ACTION_UP:
                    float dx = event.getX() - downX;
                    float dy = event.getY() - downY;
                    if (Math.abs(dx) > dp(80) && Math.abs(dx) > Math.abs(dy) * 2) {
                        stepChannel(dx < 0 ? 1 : -1);
                        // channel zapped: bring the controls back for 5s
                        showLandscapeUiThenAutoHide();
                        return true;
                    }
                    // plain tap in landscape: toggle the landscape controls.
                    // The menu opens via long-press on the video or the ☰ button.
                    if (landscape && !listShowing
                        && Math.abs(dx) < dp(20) && Math.abs(dy) < dp(20)) {
                        if (landscapeUiVisible) {
                            uiHandler.removeCallbacks(autoHideLandscapeUi);
                            hideLandscapeUi();
                        } else {
                            showLandscapeUiThenAutoHide();
                        }
                        return true;
                    }
                    return false;
            }
            return false;
        }
    }

    private void stepChannel(int delta) {
        if (channels.isEmpty()) return;
        int next = (currentChannelIndex + delta + channels.size()) % channels.size();
        play(next);
    }

    // ---------- list filtering ----------

    // section model: either a Group header or a Channel row
    private final java.util.ArrayList<Object> listItems = new java.util.ArrayList<>();
    private final java.util.HashMap<String, Boolean> collapsedGroups = new java.util.HashMap<>();
    // v3.7.3 — pinned virtual categories, in display order. {groupPattern, label,
    // namePattern|null}: group names matching groupPattern merge into ONE section
    // with the label; namePattern (if set) overrides PER-CHANNEL — channels whose
    // NAME matches land in that category even if their group matched another one
    // (used for Astro channels scattered outside the Astro group → "Malaysia").
    // First matching group pattern wins; name overrides skip Xtro/Malaysia slots.
    private static final String[][] PINNED_CATS = {
        {"(?i)radio", "📻 RADIO", null},
        {"(?i)astro", "Xtro", "(?i)astro"},
        {"(?i)sport|sukan|bein", "SPORT", null},
        {"(?i)movie|film|cinema", "MOVIE", null},
        {"(?i)news|berita", "NEWS", null},
        {"(?i)malaysia", "Malaysia", null},
    };
    private static final int SLOT_RADIO = 0, SLOT_XTRO = 1, SLOT_MY = 5;
    private static final java.util.regex.Pattern[] PINNED_PATTERNS = {
        java.util.regex.Pattern.compile(PINNED_CATS[0][0]),
        java.util.regex.Pattern.compile(PINNED_CATS[1][0]),
        java.util.regex.Pattern.compile(PINNED_CATS[2][0]),
        java.util.regex.Pattern.compile(PINNED_CATS[3][0]),
        java.util.regex.Pattern.compile(PINNED_CATS[4][0]),
        java.util.regex.Pattern.compile(PINNED_CATS[5][0]),
    };
    private static final java.util.regex.Pattern[] PINNED_NAME_PATTERNS = {
        null,
        java.util.regex.Pattern.compile(PINNED_CATS[1][2]),
        null, null, null, null,
    };

    private void filterList(String query) {
        // v3.30.1 — the drawer's categories are DERIVED FROM THIS METHOD's own mapping
        // (FAVOURITES, pinned Astro/Malaysia/Xtro slots, name-override, then raw groups),
        // so the drawer and the portrait list can never disagree about what a category is.
        java.util.LinkedHashMap<String, java.util.ArrayList<Channel>> drawerMap =
            new java.util.LinkedHashMap<>();
        visibleIndices.clear();
        listItems.clear();
        // v3.33.3 — CRASH FIX (IndexOutOfBoundsException: Index 1 out of bounds
        // for length 0). The playlist loader thread clears + refills `channels`
        // while the UI thread is rebuilding the list; reading the live list
        // after a synchronized block released the lock let another thread empty
        // it in between. Take one snapshot under the lock and use it throughout.
        final java.util.ArrayList<Channel> snap;
        synchronized (channels) { snap = new java.util.ArrayList<>(channels); }
        String q = query.toLowerCase();
        java.util.LinkedHashMap<String, java.util.ArrayList<Integer>> sections =
            new java.util.LinkedHashMap<>();
        for (int i = 0; i < snap.size(); i++) {
            Channel ch = snap.get(i);
            if (q.isEmpty()
                || ch.name.toLowerCase().contains(q)
                || ch.group.toLowerCase().contains(q)) {
                visibleIndices.add(i);
                String g = ch.group.isEmpty() ? "Lain-lain" : ch.group;
                java.util.ArrayList<Integer> list = sections.get(g);
                if (list == null) {
                    list = new java.util.ArrayList<>();
                    sections.put(g, list);
                }
                list.add(i);
            }
        }
        // v3.7.3 — per-channel classification: group slot first, then Malaysia's
        // name-override (astro-named channels outside Xtro → Malaysia). Pinned
        // sections render first in PINNED_CATS order; empty sections skipped.
        java.util.ArrayList<java.util.ArrayList<Integer>> pinnedIdx = new java.util.ArrayList<>();
        for (int p = 0; p < PINNED_CATS.length; p++) pinnedIdx.add(new java.util.ArrayList<>());
        java.util.LinkedHashMap<String, java.util.ArrayList<Integer>> normal =
            new java.util.LinkedHashMap<>();
        {
            for (java.util.Map.Entry<String, java.util.ArrayList<Integer>> e : sections.entrySet()) {
                String g = e.getKey();
                int gslot = -1;
                for (int p = 0; p < PINNED_PATTERNS.length; p++) {
                    if (PINNED_PATTERNS[p].matcher(g).find()) { gslot = p; break; }
                }
                java.util.ArrayList<Integer> rest = new java.util.ArrayList<>();
                for (Integer idx : e.getValue()) {
                    Channel ch = snap.get(idx);
                    // v3.18.3 — pinned categories belong to the default fermata
                    // playlist. Any other source keeps the groups it ships with.
                    if (!ch.fromDefault) {
                        rest.add(idx);
                        continue;
                    }
                    int slot = gslot;
                    // v3.32.8 — the "Expired" group is a deliberate mask for the [P] portal
                    // channels: its members keep their "Astro ..." names but must NOT be
                    // pulled into the pinned Xtro category by the name override, otherwise
                    // the group shows almost empty and the mask leaks into Xtro.
                    // v3.33.2 — the Astro name override applies ONLY when the group matched
                    // no pinned category: a sport group's Astro channels (801 Astro Arena,
                    // Astro SuperSport, ...) must stay in SPORT instead of being pulled into
                    // Xtro by their name. "Expired" still keeps its members in place.
                    boolean nameOverride = gslot < 0
                        && !"expired".equalsIgnoreCase(g)
                        && PINNED_NAME_PATTERNS.length > 0;
                    if (nameOverride) {
                        for (int p = 0; p < PINNED_NAME_PATTERNS.length; p++) {
                            java.util.regex.Pattern np = PINNED_NAME_PATTERNS[p];
                            if (np != null && np.matcher(ch.name).find()) {
                                slot = p;
                                break;
                            }
                        }
                    }
                    if (slot >= 0) pinnedIdx.get(slot).add(idx);
                    else rest.add(idx);
                }
                if (!rest.isEmpty()) normal.put(g, rest);
            }
        }
        // v3.11 — ★ FAVOURITES pinned above everything (only when non-empty)
        if (!favUrls.isEmpty()) {
            java.util.ArrayList<Integer> favIdx = new java.util.ArrayList<>();
            synchronized (channels) {
                for (Integer idx : visibleIndices) {
                    if (isFav(snap.get(idx))) favIdx.add(idx);
                }
            }
            if (!favIdx.isEmpty()) {
                String label = "★ FAVOURITES";
                boolean collapsed = q.isEmpty()
                    ? (!collapsedGroups.containsKey(label) || collapsedGroups.get(label))
                    : false;
                listItems.add(new GroupHeader(label, favIdx.size(), collapsed, label));
                java.util.ArrayList<Channel> favChs = new java.util.ArrayList<>();
                for (Integer idx : favIdx) favChs.add(snap.get(idx));
                drawerMap.put(label, favChs);
                if (!collapsed) {
                    for (Integer idx : favIdx) listItems.add(snap.get(idx));
                }
            }
        }
        // v3.33.19 — \u27f3 RECENT pinned under FAVOURITES: the last channels opened,
        // in most-recent-first order, limited to the current search filter.
        if (!recentKeys.isEmpty()) {
            java.util.ArrayList<Integer> recIdx = new java.util.ArrayList<>();
            synchronized (channels) {
                java.util.HashMap<String, Integer> byKey = new java.util.HashMap<>();
                for (int i = 0; i < snap.size(); i++) {
                    String k = favKey(snap.get(i));
                    if (!byKey.containsKey(k)) byKey.put(k, i);
                }
                java.util.HashSet<Integer> vis = new java.util.HashSet<>(visibleIndices);
                for (String k : recentKeys) {
                    Integer idx = byKey.get(k);
                    if (idx != null && vis.contains(idx)) recIdx.add(idx);
                }
            }
            if (!recIdx.isEmpty()) {
                String label = "\u27f3 RECENT";
                boolean collapsed = q.isEmpty()
                    ? (!collapsedGroups.containsKey(label) || collapsedGroups.get(label))
                    : false;
                listItems.add(new GroupHeader(label, recIdx.size(), collapsed, label));
                java.util.ArrayList<Channel> recChs = new java.util.ArrayList<>();
                for (Integer idx : recIdx) recChs.add(snap.get(idx));
                drawerMap.put(label, recChs);
                if (!collapsed) {
                    for (Integer idx : recIdx) listItems.add(snap.get(idx));
                }
            }
        }
        for (int p = 0; p < PINNED_CATS.length; p++) {
            java.util.ArrayList<Integer> idxs = pinnedIdx.get(p);
            if (idxs.isEmpty()) continue;
            String label = PINNED_CATS[p][1];
            boolean collapsed = q.isEmpty()
                ? (!collapsedGroups.containsKey(label) || collapsedGroups.get(label))
                : false;
            listItems.add(new GroupHeader(label, idxs.size(), collapsed, label));
            java.util.ArrayList<Channel> pinChs = new java.util.ArrayList<>();
            for (Integer idx : idxs) pinChs.add(snap.get(idx));
            drawerMap.put(label, pinChs);
            if (!collapsed) {
                for (Integer idx : idxs) {
                    listItems.add(snap.get(idx));
                }
            }
        }
        for (java.util.Map.Entry<String, java.util.ArrayList<Integer>> e : normal.entrySet()) {
            boolean collapsed = q.isEmpty()
                ? (!collapsedGroups.containsKey(e.getKey()) || collapsedGroups.get(e.getKey()))
                : false; // search: always show matches
            listItems.add(new GroupHeader(e.getKey(), e.getValue().size(), collapsed, e.getKey()));
            java.util.ArrayList<Channel> grpChs = new java.util.ArrayList<>();
            for (Integer idx : e.getValue()) grpChs.add(snap.get(idx));
            drawerMap.put(e.getKey(), grpChs);
            if (!collapsed) {
                for (Integer idx : e.getValue()) {
                    listItems.add(snap.get(idx));
                }
            }
        }
        landscapeGroupCache = drawerMap;   // v3.30.1 — same mapping as the portrait list
        adapter.notifyDataSetChanged();
        // contextual empty-state text: total failure vs no search match
        if (snap.isEmpty()) {
            emptyMsg.setText(lastLoadError == null
                ? "Playlist gagal dimuat / kosong.\n\nBuka Settings untuk tukar playlist atau User-Agent, kemudian Cuba Semula."
                : "Playlist gagal dimuat:\n" + noUrls(lastLoadError) + "\n\nBuka Settings untuk tukar playlist atau User-Agent, kemudian Cuba Semula.");
        } else {
            emptyMsg.setText("Tiada padanan carian.");
        }
    }

    static class GroupHeader {
        final String title;
        final int count;
        final boolean collapsed;
        final String key;
        GroupHeader(String t, int c, boolean col, String k) {
            title = t; count = c; collapsed = col; key = k;
        }
    }

    private class ChannelAdapter extends android.widget.BaseAdapter {
        @Override
        public int getCount() { return listItems.size(); }
        @Override
        public Object getItem(int position) { return listItems.get(position); }
        @Override
        public long getItemId(int position) { return position; }

        @Override
        public int getViewTypeCount() { return 2; }
        @Override
        public int getItemViewType(int position) {
            return listItems.get(position) instanceof GroupHeader ? 0 : 1;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            Object item = listItems.get(position);
            if (item instanceof GroupHeader) {
                GroupHeader gh = (GroupHeader) item;
                LinearLayout row = (convertView instanceof LinearLayout && "hdr".equals(convertView.getTag()))
                    ? (LinearLayout) convertView : createGroupRow();
                TextView title = row.findViewWithTag("gtitle");
                TextView count = row.findViewWithTag("gcount");
                TextView chevron = row.findViewWithTag("gchev");
                title.setText(gh.title);
                if (count != null) count.setText(String.valueOf(gh.count));
                chevron.setText(gh.collapsed ? "▸" : "▾");
                int tc = Color.parseColor(gh.collapsed ? "#8B93A7" : "#F2F4F8");
                title.setTextColor(tc);
                chevron.setTextColor(tc);
                row.setBackgroundColor(Color.parseColor(gh.collapsed ? "#15171E" : "#1A1D26"));
                return row;
            }
            Channel ch = (Channel) item;
            LinearLayout row = (convertView instanceof LinearLayout && "chan".equals(convertView.getTag()))
                ? (LinearLayout) convertView : createChannelRow();
            bindChannelRow(row, ch);
            return row;
        }

        /** v3.29.7 — channel-row binding extracted from getView so the landscape drawer's
         *  second pane renders rows with the SAME code as the portrait list (playing
         *  highlight, favourite star and its tap handler all included). */
        void bindChannelRow(LinearLayout row, Channel ch) {
            TextView v = row.findViewWithTag("cname");
            TextView star = row.findViewWithTag("cstar");
            boolean playing;
            synchronized (channels) {
                playing = currentChannelIndex >= 0 && currentChannelIndex < channels.size()
                    && channels.get(currentChannelIndex) == ch;
            }
            String disp = displayName(ch);                        // v3.33.37
            v.setText(playing ? "\u25b6  " + disp : disp);
            v.setTextColor(Color.parseColor(playing ? "#7FB3F0" : "#D7DBE3"));
            v.setTypeface(null, playing ? Typeface.BOLD : Typeface.NORMAL);
            // v3.11 — favourite star
            boolean fav = isFav(ch);
            star.setText(fav ? "\u2605" : "\u2606");
            star.setTextColor(Color.parseColor(fav ? "#F2B84B" : "#5F6675"));
            star.setOnClickListener(x -> toggleFav(ch));
            // v3.33.4 — channel logo (recycle-safe: tag match discards stale replies)
            // v3.33.6 — the ImageView's tag now holds the CACHE KEY, so findViewWithTag
            // ("clogo") returned null on every recycled row and loadLogo was skipped —
            // rows kept the PREVIOUS channel's logo (TV3 got Astro's, Bernama TV3's).
            // The logo view is always the row's first child; look it up by position.
            android.widget.ImageView logoIv = row.getChildCount() > 0
                && row.getChildAt(0) instanceof android.widget.ImageView
                ? (android.widget.ImageView) row.getChildAt(0) : null;
            if (logoIv != null) loadLogo(logoIv, ch);
        }

        // ---------- v3.33.4 — channel logo loading ----------
        private static final int LOGO_PX = 96;
        private android.util.LruCache<String, android.graphics.Bitmap> logoMem;
        private MyTvLogoDrawable logoPlaceholder;   // v3.33.7 — shared brand placeholder
        private final java.util.concurrent.ExecutorService logoPool =
            java.util.concurrent.Executors.newFixedThreadPool(2, r -> {
                Thread t = new Thread(r, "logo-loader");
                t.setDaemon(true);
                t.setPriority(Thread.MIN_PRIORITY + 1);
                return t;
            });
        private java.io.File logoDir;

        /** Lazily-built memory cache (~1/8 of the heap, min 4 MB). */
        private android.util.LruCache<String, android.graphics.Bitmap> logoMem() {
            if (logoMem == null) {
                int maxKb = (int) (Runtime.getRuntime().maxMemory() / 1024 / 8);
                logoMem = new android.util.LruCache<String, android.graphics.Bitmap>(
                    Math.max(4 * 1024, maxKb)) {
                    @Override protected int sizeOf(String k, android.graphics.Bitmap b) {
                        return Math.max(1, b.getByteCount() / 1024);
                    }
                };
                logoDir = new java.io.File(getCacheDir(), "logos");
                logoDir.mkdirs();
            }
            return logoMem;
        }

        /** Stable cache filename for a logo URL (md5 hex; hashcode fallback). */
        private static String logoKey(String url) {
            try {
                java.security.MessageDigest md =
                    java.security.MessageDigest.getInstance("MD5");
                byte[] d = md.digest(url.getBytes("UTF-8"));
                StringBuilder sb = new StringBuilder(d.length * 2);
                for (byte b : d) sb.append(String.format("%02x", b));
                return sb.toString();
            } catch (Exception e) {
                return Integer.toHexString(url.hashCode());
            }
        }

        /**
         * v3.33.4 — bind a channel's logo into a recycled row's ImageView.
         * Order: memory cache → disk cache → network (both caches filled on hit).
         * The ImageView carries the cache key as its tag; a reply that arrives after
         * the row was rebound to another channel is discarded, so fast scrolling can
         * never paste one channel's logo onto another row.
         */
        private void loadLogo(android.widget.ImageView iv, Channel ch) {
            String url = ch.logo;
            if (url == null || url.trim().isEmpty()) {
                // v3.33.7 — empty logo slots show the MyTV IPTV brand mark instead of blank space
                if (logoPlaceholder == null) logoPlaceholder = new MyTvLogoDrawable();
                iv.setImageDrawable(logoPlaceholder);
                iv.setTag(null);
                return;
            }
            String key = logoKey(url.trim());
            iv.setTag(key);
            iv.setImageBitmap(null);   // v3.33.6 — recycled rows must not show the previous channel's logo while loading
            android.graphics.Bitmap mem = logoMem().get(key);
            if (mem != null) { iv.setImageBitmap(mem); return; }
            final String u = url.trim();
            try {
                logoPool.execute(() -> {
                    java.io.File f = new java.io.File(logoDir, key);
                    android.graphics.Bitmap bmp = null;
                    if (f.isFile() && f.length() > 0) {
                        bmp = android.graphics.BitmapFactory.decodeFile(f.getAbsolutePath());
                        if (bmp == null) f.delete();   // corrupt cache entry
                    }
                    if (bmp == null) bmp = fetchLogo(u, f);
                    android.graphics.Bitmap fb = bmp;
                    if (fb != null) logoMem().put(key, fb);
                    runOnUiThread(() -> {
                        if (key.equals(iv.getTag())) {
                            android.graphics.Bitmap m2 = fb != null ? fb : logoMem().get(key);
                            if (m2 != null) iv.setImageBitmap(m2);
                        }
                    });
                });
            } catch (Exception ignored) { }
        }

        /** Download + decode a logo, downsampled to LOGO_PX; raw bytes are written to
         *  the disk cache so future launches don't re-fetch. Null on any failure. */
        private android.graphics.Bitmap fetchLogo(String u, java.io.File cacheFile) {
            java.net.HttpURLConnection c = null;
            try {
                c = (java.net.HttpURLConnection) new java.net.URL(u).openConnection();
                c.setConnectTimeout(8000);
                c.setReadTimeout(8000);
                c.setInstanceFollowRedirects(true);
                c.setRequestProperty("User-Agent",
                    "Mozilla/5.0 (Linux; Android) MyTV-IPTV/3.33.7");
                if (c.getResponseCode() != 200) { c.disconnect(); return null; }
                java.io.InputStream in = new java.io.BufferedInputStream(c.getInputStream());
                java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) {
                    bo.write(buf, 0, n);
                    if (bo.size() > 2_000_000) break;   // logos are small; stop early
                }
                in.close();
                c.disconnect();
                byte[] raw = bo.toByteArray();
                try {
                    java.io.FileOutputStream fo = new java.io.FileOutputStream(cacheFile);
                    fo.write(raw);
                    fo.close();
                } catch (Exception ignored) { }
                android.graphics.BitmapFactory.Options b =
                    new android.graphics.BitmapFactory.Options();
                b.inJustDecodeBounds = true;
                android.graphics.BitmapFactory.decodeByteArray(raw, 0, raw.length, b);
                int sample = 1;
                while (b.outWidth / (sample * 2) >= LOGO_PX
                    && b.outHeight / (sample * 2) >= LOGO_PX) sample *= 2;
                android.graphics.BitmapFactory.Options o =
                    new android.graphics.BitmapFactory.Options();
                o.inSampleSize = sample;
                return android.graphics.BitmapFactory.decodeByteArray(raw, 0, raw.length, o);
            } catch (Exception e) {
                if (c != null) try { c.disconnect(); } catch (Exception ignored) { }
                return null;
            }
        }

        private LinearLayout createGroupRow() {
            LinearLayout row = new LinearLayout(MainActivity.this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(14), dp(10), dp(14), dp(10));
            row.setClickable(true);
            row.setTag("hdr");
            TextView title = new TextView(MainActivity.this);
            title.setTag("gtitle");
            title.setTextColor(Color.parseColor("#F2F4F8"));
            title.setTextSize(12);
            // v3.33.48 - the OSD language: group headers read in mono small caps.
            title.setTypeface(android.graphics.Typeface.MONOSPACE, Typeface.BOLD);
            title.setLetterSpacing(0.14f);
            title.setSingleLine(true);
            title.setEllipsize(android.text.TextUtils.TruncateAt.END);
            LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            row.addView(title, tp);
            TextView count = new TextView(MainActivity.this);
            count.setTag("gcount");
            count.setTextColor(Color.parseColor("#5F6675"));
            count.setTextSize(12);
            count.setPadding(dp(10), 0, dp(2), 0);
            row.addView(count, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            TextView chevron = new TextView(MainActivity.this);
            chevron.setTag("gchev");
            chevron.setTextColor(Color.parseColor("#8AB4F8"));
            chevron.setTextSize(14);
            chevron.setPadding(dp(8), 0, 0, 0);
            row.addView(chevron, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            row.setOnClickListener(v -> {
                // v3.29.6 — resolve the row's position from ITS OWN ListView. The old
                // code always asked the portrait listView, so a tap on a group header
                // inside the landscape drawer resolved to -1 and the category never
                // expanded (the drawer looked like a list of dead headers).
                android.view.ViewParent p = v.getParent();
                android.widget.ListView owner = null;
                while (p != null) {
                    if (p instanceof android.widget.ListView) { owner = (android.widget.ListView) p; break; }
                    p = p.getParent();
                }
                int pos = owner != null ? owner.getPositionForView(v) : listView.getPositionForView(v);
                if (pos >= 0 && pos < listItems.size()
                    && listItems.get(pos) instanceof GroupHeader) {
                    GroupHeader gh = (GroupHeader) listItems.get(pos);
                    collapsedGroups.put(gh.key, !gh.collapsed);
                    filterList(searchBox.getText().toString());
                }
            });
            return row;
        }

        private LinearLayout createChannelRow() {
            LinearLayout row = new LinearLayout(MainActivity.this);
            row.setTag("chan");
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            // v3.33.4 — channel logo column at the left of every row
            android.widget.ImageView logo = new android.widget.ImageView(MainActivity.this);
            logo.setTag("clogo");
            logo.setScaleType(android.widget.ImageView.ScaleType.FIT_CENTER);
            LinearLayout.LayoutParams lglp = new LinearLayout.LayoutParams(dp(34), dp(34));
            lglp.leftMargin = dp(14);
            lglp.rightMargin = dp(2);
            logo.setLayoutParams(lglp);
            row.addView(logo);
            TextView v = new TextView(MainActivity.this);
            v.setTag("cname");
            v.setTextColor(Color.parseColor("#D7DBE3"));
            v.setTextSize(15);
            v.setSingleLine(true);
            v.setEllipsize(android.text.TextUtils.TruncateAt.END);
            // v3.33.48 - a 48dp touch target (was ~37dp).
            v.setPadding(dp(6), dp(14), dp(8), dp(14));
            row.addView(v, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            // v3.11 — star toggle (consumes its own tap; row tap still plays)
            TextView star = new TextView(MainActivity.this);
            star.setTag("cstar");
            star.setTextSize(20);
            star.setGravity(Gravity.CENTER);
            star.setPadding(dp(6), dp(8), dp(14), dp(8));
            star.setClickable(true);
            row.addView(star, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            return row;
        }
    }

    // ---------- playlist settings ----------

    private static final String DEFAULT_URL =
        "https://raw.githubusercontent.com/ZenithStellar/mytviptv/main/mytviptv.m3u";
    /** v3.33.1 — the pre-rename default (repo + playlist file). Saved copies in prefs
     *  are swapped for DEFAULT_URL on start so an upgraded install never keeps hitting
     *  the old 404 path. */
    private static final String OLD_DEFAULT_URL =
        "https://raw.githubusercontent.com/ZenithStellar/mytv-playlist/main/fermata.m3u";

    /** v3.28.5 — the two extra sources shipped in v3.28.4 are gone: their verified
     *  channels now live inside fermata.m3u itself, so a second row is dead weight.
     *  Listed here only so the cleanup can find and remove them from installs that
     *  already received them (see DEFAULTS_VERSION below). */
    private static final String[] REMOVED_SOURCES = {
        "https://bit.ly/extsharesport",
        "https://bit.ly/anterogbox",
    };
    private static final int DEFAULTS_VERSION = 3;
    private static final String KEY_DEFAULTS_V = "defaults_version";

    /** live offset: main N saat di belakang live edge. Prefetch auto ikut
     *  nilai ni (maxBuffer = offset) — satu constant untuk tuning.
     *
     *  v3.28.9 — 45000 → 25000. The old note called 45 s the "MAX SELAMAT" for a 60 s
     *  DVR window, but the arithmetic says the opposite: a player sitting 45 s behind
     *  only survives a stall of 60-45 = 15 s before the window's old end slides past it,
     *  and that is exactly what ZAYAN (Astro radio, DASH, timeShiftBufferDepth=PT60S,
     *  6 s segments) hit — a 20 s stall at 22:03:21 ended in a burst of EOFException
     *  every ~45 s, each one jumping ~45 s forward. At 25 s the stall margin becomes
     *  35 s while the back buffer stays a usable 25 s. TV build intentionally stays at
     *  45 s. */
    private static final long LIVE_OFFSET_MS = 25000L;

    private void loadPlaylistSettings() {
        playlistUrls.clear();
        String saved = prefs.getString(KEY_URLS, null);
        if (saved == null || saved.trim().isEmpty()) {
            playlistUrls.add(DEFAULT_URL);
        } else {
            for (String u : saved.split("\n")) {
                if (!u.trim().isEmpty()) playlistUrls.add(u.trim());
            }
        }
        activePlaylist = prefs.getInt(KEY_ACTIVE, 0);
        if (activePlaylist < 0 || activePlaylist >= playlistUrls.size()) activePlaylist = 0;

        // v3.33.1 — the repo + playlist were renamed (mytv-playlist/fermata.m3u ->
        // mytviptv/mytviptv.m3u): an upgrade that saved the old default URL would keep
        // 404ing on every refresh and would lose the pinned categories (fromDefault).
        // Swap it in place, once, and persist.
        boolean migratedOldDefault = false;
        for (int i = 0; i < playlistUrls.size(); i++) {
            if (OLD_DEFAULT_URL.equals(playlistUrls.get(i))) {
                playlistUrls.set(i, DEFAULT_URL);
                migratedOldDefault = true;
            }
        }
        if (migratedOldDefault) {
            StringBuilder sb2 = new StringBuilder();
            for (int i = 0; i < playlistUrls.size(); i++) {
                if (i > 0) sb2.append('\n');
                sb2.append(playlistUrls.get(i));
            }
            prefs.edit().putString(KEY_URLS, sb2.toString()).apply();
            DiagLog.i("Playlist", "migrated old default playlist URL");
        }

        // v3.28.5 — one-time removal of the extra sources that v3.28.4 appended. The
        // version key still guards it, so a source the user deliberately re-adds by hand
        // stays put on the next start.
        if (prefs.getInt(KEY_DEFAULTS_V, 1) < DEFAULTS_VERSION) {
            boolean changed = false;
            for (String gone : REMOVED_SOURCES) {
                while (playlistUrls.remove(gone)) changed = true;
            }
            // never leave the page empty
            if (playlistUrls.isEmpty()) { playlistUrls.add(DEFAULT_URL); changed = true; }
            if (changed) {
                StringBuilder sb = new StringBuilder();
                for (String u : playlistUrls) {
                    if (sb.length() > 0) sb.append("\n");
                    sb.append(u);
                }
                prefs.edit().putString(KEY_URLS, sb.toString())
                     .putInt(KEY_DEFAULTS_V, DEFAULTS_VERSION).apply();
                DiagLog.i("Playlist", "removed " + REMOVED_SOURCES.length + " extra sources");
                if (activePlaylist >= playlistUrls.size()) activePlaylist = 0;
            } else {
                prefs.edit().putInt(KEY_DEFAULTS_V, DEFAULTS_VERSION).apply();
            }
        }

        // v3.33.11 — the built-in default User-Agent moved to OTT Navigator 1.7.7.1.
        // A stored copy of the OLD default string is not a user pick: drop it so the
        // new default applies. Any other stored value (a real pick) is left untouched.
        String storedUa = prefs.getString(KEY_UA, "");
        if (storedUa != null && storedUa.trim().startsWith("OTT Navigator/1.7.7.1 (Linux;Android ")) {
            // this device already sent a 1.7.7.1 hash as its default: keep that same
            // hash as its generated installation hash instead of rolling a new one
            String su = storedUa.trim();
            int a = su.indexOf(';', su.indexOf("Android "));
            int b = su.indexOf(')', a);
            String h = (a > 0 && b > a) ? su.substring(a + 1, b).trim() : "";
            if (h.length() >= 6) {
                prefs.edit().putString(KEY_UA_HASH, h).remove(KEY_UA).apply();
                ensureUaHash(prefs);
                DiagLog.i("Settings", "kept install UA hash across the per-install migration");
            } else {
                prefs.edit().remove(KEY_UA).apply();
            }
        } else if (storedUa != null && storedUa.trim().equals(OLD_FALLBACK_UA)) {
            prefs.edit().remove(KEY_UA).apply();
            DiagLog.i("Settings", "migrated default UA -> per-install OTT Navigator 1.7.7.1");
        }

        // v3.16.1 — restore the ticked rows; fall back to the active one on first run
        selectedPlaylists.clear();
        String sel = prefs.getString(KEY_SELECTED, "");
        if (sel != null && !sel.trim().isEmpty()) {
            for (String part : sel.split(",")) {
                try {
                    int idx = Integer.parseInt(part.trim());
                    if (idx >= 0 && idx < playlistUrls.size()) selectedPlaylists.add(idx);
                } catch (NumberFormatException ignored) { }
            }
        }
        if (selectedPlaylists.isEmpty()) selectedPlaylists.add(activePlaylist);
    }

    private void savePlaylistSettings() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < playlistUrls.size(); i++) {
            if (i > 0) sb.append('\n');
            sb.append(playlistUrls.get(i));
        }
        StringBuilder sel = new StringBuilder();
        for (Integer idx : selectedPlaylists) {
            if (sel.length() > 0) sel.append(',');
            sel.append(idx);
        }
        prefs.edit()
            .putString(KEY_URLS, sb.toString())
            .putInt(KEY_ACTIVE, activePlaylist)
            .putString(KEY_SELECTED, sel.toString())
            .apply();
    }

    /**
     * v3.16.3 — stop playback before the channel list is replaced. Safe to call from
     * a background thread: the player is touched on the UI thread, and any exception
     * is swallowed because a released player must never crash a playlist reload.
     */
    private void stopPlaybackQuietly() {
        runOnUiThread(() -> {
            try {
                if (player != null) {
                    player.stop();
                    player.clearMediaItems();
                }
            } catch (Exception ignored) { }
            currentChannelIndex = -1;
        });
    }

    /**
     * v3.16.3 — shift every stored index down when a playlist row is removed.
     * Without this, deleting playlist 0 leaves the tick set pointing at 1 and 2,
     * which are now different sources - the reported "select b but it merges" bug.
     */
    private void remapIndicesAfterRemoval(int removedIdx) {
        java.util.LinkedHashSet<Integer> shifted = new java.util.LinkedHashSet<>();
        for (Integer i : selectedPlaylists) {
            if (i == null) continue;
            if (i == removedIdx) continue;              // the removed row itself
            shifted.add(i > removedIdx ? i - 1 : i);    // everything after it moves up
        }
        selectedPlaylists.clear();
        selectedPlaylists.addAll(shifted);

        if (activePlaylist == removedIdx) {
            activePlaylist = 0;
        } else if (activePlaylist > removedIdx) {
            activePlaylist -= 1;
        }
        if (activePlaylist < 0 || activePlaylist >= playlistUrls.size()) activePlaylist = 0;

        // never leave the selection empty: it would make LOAD do nothing
        if (selectedPlaylists.isEmpty() && !playlistUrls.isEmpty()) {
            selectedPlaylists.add(activePlaylist);
        }
    }

    /**
     * v3.16.3 — the visible channel list belongs to the selected playlists. When that
     * set changes (delete / merge with a different set) the stale rows must go, and
     * playback must stop cleanly instead of being left pointing at a channel from the
     * old source - which crashed the player on the next play().
     */
    private void stopAndClearForPlaylistChange() {
        runOnUiThread(() -> {
            try {
                if (player != null) {
                    player.stop();
                    player.clearMediaItems();
                }
            } catch (Exception ignored) { }
            currentChannelIndex = -1;
            synchronized (channels) { channels.clear(); }
            visibleIndices.clear();
            if (adapter != null) adapter.notifyDataSetChanged();
            if (playerView != null) playerView.setVisibility(View.GONE);
            if (!listShowing) showList();
        });
    }

    /** v3.16 — the indices actually loaded right now (multi-select or the one active). */
    private java.util.ArrayList<Integer> effectivePlaylistIndices() {
        java.util.ArrayList<Integer> out = new java.util.ArrayList<>();
        for (Integer i : selectedPlaylists) {
            if (i != null && i >= 0 && i < playlistUrls.size()) out.add(i);
        }
        if (out.isEmpty()) out.add(activePlaylist);
        return out;
    }

    /** Settings dialog: list of playlist URLs, add / edit / delete / pick active. */
    private void showPlaylistSettings() {
        showPlaylistSettingsInner();
    }

    /**
     * v3.15 — Settings page: a short, scannable menu. The playlist list is no longer
     * crammed in here (it hid behind this chrome on long lists) — it has its own
     * full-height page, {@link #showPlaylistsPage()}.
     */
    private void showPlaylistSettingsInner() {
        final android.app.AlertDialog.Builder builder = new android.app.AlertDialog.Builder(this);

        android.widget.LinearLayout page = new android.widget.LinearLayout(this);
        page.setOrientation(android.widget.LinearLayout.VERTICAL);
        page.setBackgroundColor(Color.parseColor("#0E0F14"));
        page.setPadding(dp(18), dp(16), dp(18), dp(14));

        String vName = "";
        try { vName = getPackageManager().getPackageInfo(getPackageName(), 0).versionName; } catch (Exception ignored) { }

        // ---------- header: title + subtitle + version chip ----------
        android.widget.LinearLayout titleBar = new android.widget.LinearLayout(this);
        titleBar.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        titleBar.setGravity(Gravity.CENTER_VERTICAL);
        titleBar.setPadding(0, 0, 0, dp(18));

        android.widget.LinearLayout titleCol = new android.widget.LinearLayout(this);
        titleCol.setOrientation(android.widget.LinearLayout.VERTICAL);

        TextView header = new TextView(this);
        header.setText("Settings");
        header.setTextColor(Color.parseColor("#F2F4F8"));
        header.setTextSize(22);
        header.setTypeface(null, Typeface.BOLD);
        header.setLetterSpacing(-0.02f);
        titleCol.addView(header, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView sub = new TextView(this);
        sub.setText("Playlist source, playback & maintenance");
        sub.setTextColor(Color.parseColor("#767E92"));
        sub.setTextSize(12);
        sub.setPadding(0, dp(3), 0, 0);
        titleCol.addView(sub, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        titleBar.addView(titleCol, new LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView verChip = new TextView(this);
        verChip.setText("v" + vName);
        verChip.setTextColor(Color.parseColor("#9FB4D6"));
        verChip.setTextSize(11);
        verChip.setTypeface(Typeface.MONOSPACE);
        verChip.setPadding(dp(9), dp(4), dp(9), dp(4));
        android.graphics.drawable.GradientDrawable chipBg =
            new android.graphics.drawable.GradientDrawable();
        chipBg.setCornerRadius(dp(20));
        chipBg.setColor(Color.parseColor("#171A22"));
        chipBg.setStroke(dp(1), Color.parseColor("#262A36"));
        verChip.setBackground(chipBg);
        titleBar.addView(verChip, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        page.addView(titleBar, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // ---------- content: scrollable so it never clips on short screens ----------
        android.widget.ScrollView scroll = new android.widget.ScrollView(this);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setBackgroundColor(Color.parseColor("#0E0F14"));
        android.widget.LinearLayout content = new android.widget.LinearLayout(this);
        content.setOrientation(android.widget.LinearLayout.VERTICAL);
        content.setPadding(0, 0, dp(4), 0);
        scroll.addView(content);
        page.addView(scroll, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // ---------- PLAYLIST section ----------
        content.addView(settingsSectionLabel("PLAYLIST"));

        final String manageSub;
        if (selectedPlaylists.size() >= 2) {
            manageSub = playlistUrls.size() + " sources \u00b7 loading " + selectedPlaylists.size();
        } else {
            String activeName = (activePlaylist >= 0 && activePlaylist < playlistUrls.size())
                ? shortPlaylistName(playlistUrls.get(activePlaylist)) : "none";
            manageSub = playlistUrls.size() + " source" + (playlistUrls.size() == 1 ? "" : "s")
                + " \u00b7 active: " + activeName;
        }
        addActionRow(content, "\u2630", "Manage playlists", manageSub,
            Color.parseColor("#7FB3F0"), this::showPlaylistsPage);

        addActionRow(content, "\uff0b", "Add playlist", "M3U link or Xtream account",
            Color.parseColor("#7FB3F0"), this::promptAddSource);

        // v3.33.57 - portal-list converter entry
        addActionRow(content, "\u21CB", "Paste portal list", "Convert P: portal + MAC text",
            Color.parseColor("#7FB3F0"), this::showPortalPasteDialog);

        // v3.33.42 - Xtream movies and series are opt-in: a big provider returns tens
        // of thousands of titles and the phone list is already 17k rows.
        addActionRow(content, "\u25A0", "Xtream movies & series",
            xtreamLoadVod ? "Loaded on every Xtream source" : "Live channels only",
            Color.parseColor("#7FB3F0"), () -> {
                xtreamLoadVod = !xtreamLoadVod;
                prefs.edit().putBoolean(KEY_XTREAM_VOD, xtreamLoadVod).apply();
                Toast.makeText(this, xtreamLoadVod
                    ? "Xtream movies and series will load next time"
                    : "Xtream movies and series off", Toast.LENGTH_LONG).show();
            });

        addActionRow(content, "\u21c5", "Backup & restore", "Save or restore your playlist list",
            Color.parseColor("#9FB4D6"), this::showBackupRestorePage);

        // v3.33.37 - names editor: hide quality tags in the channel list
        addActionRow(content, "\u270E", "Names editor",
            tidyNames ? "Quality tags hidden" : "Show quality tags as they are",
            Color.parseColor("#7FB3F0"), this::showNamesEditorPage);

        // ---------- PLAYBACK section ----------
        content.addView(settingsSectionLabel("PLAYBACK"));

        // v3.15.5 — show a friendly label instead of a 90-char UA dump in the subtitle
        String curUa = prefs.getString(KEY_UA, "");
        String uaShown = friendlyUaName(curUa);
        addActionRow(content, "\ud83d\udee1", "User agent", uaShown,
            Color.parseColor("#A78BFA"), this::promptForUserAgent);

        addActionRow(content, "\u27f3", "Check for update",
            "v" + vName + " \u00b7 build " + installedVersionCode(),
            Color.parseColor("#7FB3F0"), () -> checkForUpdate(true));

        addActionRow(content, "\ud83d\udcd8", "What's new",
            "Changelog for the installed version",
            Color.parseColor("#9FB4D6"), this::showChangelog);

        // v3.24 — diagnostics: a copyable log of playback events and errors, so the user
        // can paste it back instead of describing "it lags" from memory.
        addActionRow(content, "\ud83e\ude7a", "Diagnostics",
            "Copy the playback log to send for support",
            Color.parseColor("#F0A868"), this::showDiagnosticsPage);

        addActionRow(content, "\u24d8", "About",
            "Creator, version \u00b7 disclaimer",
            Color.parseColor("#7FB3F0"), this::showAboutPage);

        builder.setView(page);
        settingsDialog = builder.create();
        settingsDialog.show();
        settingsDialog.getWindow().setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT, fitDialogHeight(520));
        settingsDialog.getWindow().setBackgroundDrawable(
            new android.graphics.drawable.ColorDrawable(Color.parseColor("#0E0F14")));
    }

    /**
     * v3.24 — Diagnostics page: the whole in-app log, scrollable, with Copy / Share / Clear.
     *
     * Built as a full page (like Settings) rather than a dialog body so the text can be
     * read and scrolled comfortably; the log is monospace and long.
     */
    private void showDiagnosticsPage() {
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setBackgroundColor(Color.parseColor("#0E0F14"));
        page.setPadding(dp(18), dp(18), dp(18), dp(14));

        TextView header = new TextView(this);
        header.setText("Diagnostics");
        header.setTextColor(Color.parseColor("#E8ECF4"));
        header.setTextSize(19);
        header.setTypeface(null, Typeface.BOLD);
        page.addView(header);

        TextView sub = new TextView(this);
        sub.setText(DiagLog.size() + " events \u00b7 copy this and send it when something goes wrong");
        sub.setTextColor(Color.parseColor("#8B93A7"));
        sub.setTextSize(12);
        sub.setPadding(0, dp(4), 0, dp(12));
        page.addView(sub);

        final TextView body = new TextView(this);
        body.setText(DiagLog.report(this));
        body.setTextColor(Color.parseColor("#C8D0DE"));
        body.setTextSize(9.5f);
        body.setTypeface(Typeface.MONOSPACE);
        body.setTextIsSelectable(true);   // long-press to select works too
        body.setPadding(dp(10), dp(10), dp(10), dp(10));

        android.widget.ScrollView scroll = new android.widget.ScrollView(this);
        android.graphics.drawable.GradientDrawable card = new android.graphics.drawable.GradientDrawable();
        card.setCornerRadius(dp(12));
        card.setColor(Color.parseColor("#15171E"));
        card.setStroke(dp(1), Color.parseColor("#20242F"));
        scroll.setBackground(card);
        scroll.addView(body);
        page.addView(scroll, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout buttons = new LinearLayout(this);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        buttons.setPadding(0, dp(12), 0, 0);

        Button copy = new Button(this);
        copy.setText("Copy all");
        copy.setAllCaps(false);
        copy.setTextColor(Color.parseColor("#0E0F14"));
        android.graphics.drawable.GradientDrawable copyBg = new android.graphics.drawable.GradientDrawable();
        copyBg.setCornerRadius(dp(10));
        copyBg.setColor(Color.parseColor("#7FB3F0"));
        copy.setBackground(copyBg);
        LinearLayout.LayoutParams lp1 = new LinearLayout.LayoutParams(0,
            ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp1.setMarginEnd(dp(6));
        copy.setLayoutParams(lp1);
        copy.setOnClickListener(v -> {
            DiagLog.copyToClipboard(this);
            Toast.makeText(this, "Log copied \u2014 paste it in the chat", Toast.LENGTH_SHORT).show();
        });
        buttons.addView(copy);

        Button share = new Button(this);
        share.setText("Share");
        share.setAllCaps(false);
        share.setTextColor(Color.parseColor("#D7DBE3"));
        android.graphics.drawable.GradientDrawable shareBg = new android.graphics.drawable.GradientDrawable();
        shareBg.setCornerRadius(dp(10));
        shareBg.setColor(Color.parseColor("#1B1E27"));
        shareBg.setStroke(dp(1), Color.parseColor("#2A2F3C"));
        share.setBackground(shareBg);
        LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(0,
            ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp2.setMarginStart(dp(6));
        lp2.setMarginEnd(dp(6));
        share.setLayoutParams(lp2);
        share.setOnClickListener(v -> {
            // v3.27 — share as a .txt FILE, not as message text. A diagnostics log runs
            // to hundreds of lines; Telegram truncates a long message and some share
            // targets refuse it outright, so the errors at the end were being lost.
            java.io.File f = DiagLog.writeFile(this);
            if (f == null) {
                Toast.makeText(this, "Could not write the log file", Toast.LENGTH_SHORT).show();
                return;
            }
            try {
                android.net.Uri uri = androidx.core.content.FileProvider.getUriForFile(
                        this, getPackageName() + ".fileprovider", f);
                android.content.Intent i = new android.content.Intent(android.content.Intent.ACTION_SEND);
                i.setType("text/plain");
                i.putExtra(android.content.Intent.EXTRA_SUBJECT, "MyTV IPTV diagnostics");
                i.putExtra(android.content.Intent.EXTRA_STREAM, uri);
                // keep the text as well, for targets that preview a caption
                i.putExtra(android.content.Intent.EXTRA_TEXT,
                        "MyTV IPTV diagnostics (" + DiagLog.size() + " events)");
                i.addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION);
                startActivity(android.content.Intent.createChooser(i, "Share diagnostics"));
            } catch (Exception e) {
                Toast.makeText(this, "No app to share with", Toast.LENGTH_SHORT).show();
            }
        });
        buttons.addView(share);

        Button clear = new Button(this);
        clear.setText("Clear");
        clear.setAllCaps(false);
        clear.setTextColor(Color.parseColor("#D7DBE3"));
        android.graphics.drawable.GradientDrawable clearBg = new android.graphics.drawable.GradientDrawable();
        clearBg.setCornerRadius(dp(10));
        clearBg.setColor(Color.parseColor("#1B1E27"));
        clearBg.setStroke(dp(1), Color.parseColor("#2A2F3C"));
        clear.setBackground(clearBg);
        LinearLayout.LayoutParams lp3 = new LinearLayout.LayoutParams(0,
            ViewGroup.LayoutParams.WRAP_CONTENT, 0.8f);
        lp3.setMarginStart(dp(6));
        clear.setLayoutParams(lp3);
        clear.setOnClickListener(v -> {
            DiagLog.clear();
            body.setText(DiagLog.report(this));
            sub.setText(DiagLog.size() + " events \u00b7 log cleared");
            Toast.makeText(this, "Log cleared", Toast.LENGTH_SHORT).show();
        });
        buttons.addView(clear);

        page.addView(buttons);

        android.app.AlertDialog dlg = new android.app.AlertDialog.Builder(this)
            .setView(page)
            .create();
        dlg.show();
        if (dlg.getWindow() != null) {
            dlg.getWindow().setLayout(ViewGroup.LayoutParams.MATCH_PARENT, fitDialogHeight(600));
            dlg.getWindow().setBackgroundDrawable(
                new android.graphics.drawable.ColorDrawable(Color.parseColor("#0E0F14")));
        }
        DiagLog.i("Diag", "diagnostics page opened");
    }

    /** v3.33.53 — strip any http(s) URL from an error message so toasts and the
     *  empty-state text never leak the playlist address. DiagLog stays raw for
     *  debugging. */
    private static String noUrls(String s) {
        if (s == null) return "";
        return s.replaceAll("(?i)https?://\\S+", "playlist source");
    }

    /** Short label for a playlist URL (default source shows as "Default"). */
    private String shortPlaylistName(String u) {
        if (DEFAULT_URL.equals(u)) return "Default";
        if (isXtream(u)) return xtreamLabel(u);   // v3.18
        String pretty = u.replaceFirst("^https?://(www\\.)?", "");
        String host = pretty.contains("/") ? pretty.substring(0, pretty.indexOf('/')) : pretty;
        return host.length() > 34 ? host.substring(0, 34) + "\u2026" : host;
    }

    /**
     * v3.15 — dedicated Playlists page. The list owns the screen: full-height
     * dialog, scrolling cards, add/load pinned to the bottom bar.
     */
    /**
     * v3.33.41 - ask the provider about an Xtream account and show the answer on the
     * source row: active / expired in N days / slots used. Background, cached 90 s by
     * PortalProbe, and it never blocks the page.
     */
    private void probeXtreamStatus(final String pseudoUrl, final android.widget.TextView out) {
        new Thread(new Runnable() {
            @Override public void run() {
                String base = null, user = null, pass = null;
                try {
                    String[] p = xtreamParts(pseudoUrl);
                    base = xtreamBase(pseudoUrl);
                    user = p[1];
                    pass = p[2];
                } catch (Throwable ignored) { }
                final String b = base, us = user, ps = pass;
                final String text;
                if (b == null) {
                    text = "Cannot read this account";
                } else {
                    PortalProbe.Info info = PortalProbe.probeAccount(b, us, ps);
                    text = (info == null) ? "Cannot reach the server" : info.summary();
                }
                final String t = text;
                uiHandler.post(() -> {
                    try {
                        // v3.33.44 - a dot plus a colour plus the words: the meaning
                        // never depends on the colour alone. Green = healthy.
                        boolean ok = t.startsWith("Active");
                        out.setText("\u25CF  " + t);
                        out.setTextColor(ok ? Color.parseColor("#6FCF97")
                            : Color.parseColor("#E88B84"));
                    } catch (Throwable ignored) { }
                });
            }
        }).start();
    }

    private void showPlaylistsPage() {
        if (settingsDialog != null) settingsDialog.dismiss();
        if (playlistsDialog != null && playlistsDialog.isShowing()) playlistsDialog.dismiss();

        final android.app.AlertDialog.Builder builder = new android.app.AlertDialog.Builder(this);

        android.widget.LinearLayout page = new android.widget.LinearLayout(this);
        page.setOrientation(android.widget.LinearLayout.VERTICAL);
        page.setBackgroundColor(Color.parseColor("#0E0F14"));
        page.setPadding(dp(18), dp(16), dp(18), dp(14));

        // ---------- header: back · title · count chip ----------
        android.widget.LinearLayout head = new android.widget.LinearLayout(this);
        head.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(0, 0, 0, dp(14));

        TextView back = new TextView(this);
        back.setText("\u2039");
        back.setTextColor(Color.parseColor("#8AB4F8"));
        back.setTextSize(26);
        back.setGravity(Gravity.CENTER);
        back.setPadding(0, 0, dp(12), dp(3));
        back.setClickable(true);
        back.setOnClickListener(v -> {
            if (playlistsDialog != null) playlistsDialog.dismiss();
            showPlaylistSettings();
        });
        head.addView(back, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        android.widget.LinearLayout titleCol = new android.widget.LinearLayout(this);
        titleCol.setOrientation(android.widget.LinearLayout.VERTICAL);

        TextView title = new TextView(this);
        title.setText("Playlists");
        title.setTextColor(Color.parseColor("#F2F4F8"));
        title.setTextSize(20);
        title.setTypeface(null, Typeface.BOLD);
        title.setLetterSpacing(-0.02f);
        titleCol.addView(title, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView subT = new TextView(this);
        subT.setText("Tap a source to activate it");
        subT.setTextColor(Color.parseColor("#767E92"));
        subT.setTextSize(11);
        subT.setPadding(0, dp(2), 0, 0);
        titleCol.addView(subT, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        head.addView(titleCol, new LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView countChip = new TextView(this);
        countChip.setText(String.valueOf(playlistUrls.size()));
        countChip.setTextColor(Color.parseColor("#9FB4D6"));
        countChip.setTextSize(11);
        countChip.setTypeface(Typeface.MONOSPACE);
        countChip.setPadding(dp(10), dp(4), dp(10), dp(4));
        android.graphics.drawable.GradientDrawable chipBg =
            new android.graphics.drawable.GradientDrawable();
        chipBg.setCornerRadius(dp(20));
        chipBg.setColor(Color.parseColor("#171A22"));
        chipBg.setStroke(dp(1), Color.parseColor("#262A36"));
        countChip.setBackground(chipBg);
        head.addView(countChip, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        page.addView(head, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // ---------- scrolling list ----------
        android.widget.ScrollView scroll = new android.widget.ScrollView(this);
        scroll.setVerticalScrollBarEnabled(true);
        scroll.setBackgroundColor(Color.parseColor("#0E0F14"));
        android.widget.LinearLayout cardsBox = new android.widget.LinearLayout(this);
        cardsBox.setOrientation(android.widget.LinearLayout.VERTICAL);
        cardsBox.setPadding(0, 0, dp(4), dp(4));
        scroll.addView(cardsBox);
        page.addView(scroll, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        if (playlistUrls.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("No playlist sources yet.\nTap \u201cAdd playlist\u201d below.");
            empty.setTextColor(Color.parseColor("#5F6675"));
            empty.setTextSize(13);
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(0, dp(40), 0, dp(40));
            cardsBox.addView(empty, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }

        for (int i = 0; i < playlistUrls.size(); i++) {
            final int idx = i;
            final boolean active = (i == activePlaylist);
            final boolean ticked = selectedPlaylists.contains(idx);
            final String u = playlistUrls.get(i);
            final boolean isDefault = DEFAULT_URL.equals(u);

            android.widget.LinearLayout card = new android.widget.LinearLayout(this);
            card.setOrientation(android.widget.LinearLayout.VERTICAL);
            card.setPadding(dp(14), dp(13), dp(12), dp(12));
            card.setClickable(true);
            card.setFocusable(true);
            android.graphics.drawable.GradientDrawable bg =
                new android.graphics.drawable.GradientDrawable();
            bg.setCornerRadius(dp(12));
            bg.setColor(Color.parseColor(ticked ? "#16233A" : "#15171E"));
            bg.setStroke(dp(1), Color.parseColor(ticked ? "#2E6BD6" : "#20242F"));
            card.setBackground(bg);
            LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            cardLp.setMargins(0, 0, 0, dp(9));
            card.setLayoutParams(cardLp);

            // row 1 — radio · name/url · ACTIVE badge
            android.widget.LinearLayout row1 = new android.widget.LinearLayout(this);
            row1.setOrientation(android.widget.LinearLayout.HORIZONTAL);
            row1.setGravity(Gravity.CENTER_VERTICAL);
            card.addView(row1, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            // v3.16.1 — one control for every row: ticking 1 loads it, ticking 2+
            // merges them. No separate mode switch to explain.
            android.widget.CheckBox cb = new android.widget.CheckBox(this);
            cb.setChecked(ticked);
            cb.setClickable(false);
            cb.setFocusable(false);
            row1.addView(cb, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            android.widget.LinearLayout nameCol = new android.widget.LinearLayout(this);
            nameCol.setOrientation(android.widget.LinearLayout.VERTICAL);
            nameCol.setPadding(dp(10), 0, 0, 0);

            TextView nameTv = new TextView(this);
            nameTv.setText(isDefault ? "Default" : shortPlaylistName(u));
            nameTv.setTextColor(Color.parseColor("#EDF0F5"));
            nameTv.setTextSize(14);
            nameTv.setTypeface(null, Typeface.BOLD);
            nameTv.setSingleLine(true);
            nameTv.setEllipsize(android.text.TextUtils.TruncateAt.END);
            nameCol.addView(nameTv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            if (!isDefault) {
                TextView urlTv = new TextView(this);
                // v3.33.56 — the address is visible again for non-default sources
                // (easy to check/edit). The DEFAULT source stays hidden above.
                urlTv.setText(u.length() > 46 ? u.substring(0, 46) + "\u2026" : u);
                urlTv.setTextColor(Color.parseColor("#8B93A7"));
                urlTv.setTextSize(11);
                urlTv.setSingleLine(true);
                urlTv.setPadding(0, dp(2), 0, 0);
                urlTv.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
                nameCol.addView(urlTv, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

                // v3.33.44 (repair of v3.33.41) - every source card carries the same
                // three rows, so the list does not look unbalanced. Only an Xtream
                // account can be probed; a plain M3U link gets a neutral line.
                final TextView statusTv = new TextView(this);
                statusTv.setTextSize(12);
                statusTv.setSingleLine(true);
                statusTv.setPadding(0, dp(4), 0, 0);
                nameCol.addView(statusTv, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                if (isXtream(u)) {
                    statusTv.setText("\u25CF  Checking account\u2026");
                    statusTv.setTextColor(Color.parseColor("#6B7280"));
                    probeXtreamStatus(u, statusTv);
                } else {
                    statusTv.setText("\u25CF  M3U playlist");
                    statusTv.setTextColor(Color.parseColor("#767E92"));
                }

                // v3.33.46 - what this source LAST loaded: live / movies / series.
                // Real state from the previous load, so "did VOD load?" needs no
                // button press.
                String counts = sourceCountsLine(shortPlaylistName(u));
                if (!counts.isEmpty()) {
                    TextView countsTv = new TextView(this);
                    countsTv.setText("\u25CB  " + counts);
                    countsTv.setTextColor(Color.parseColor("#767E92"));
                    countsTv.setTextSize(12);
                    countsTv.setSingleLine(true);
                    countsTv.setPadding(0, dp(3), 0, 0);
                    nameCol.addView(countsTv, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                }
            }
            row1.addView(nameCol, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            final boolean mergeSet = selectedPlaylists.size() >= 2;
            if (ticked) {
                TextView badge = new TextView(this);
                badge.setText(mergeSet ? "MERGED" : "ACTIVE");
                badge.setTextColor(Color.parseColor("#8AB4F8"));
                badge.setTextSize(9);
                badge.setTypeface(null, Typeface.BOLD);
                badge.setLetterSpacing(0.12f);
                badge.setPadding(dp(7), dp(3), dp(7), dp(3));
                android.graphics.drawable.GradientDrawable badgeBg =
                    new android.graphics.drawable.GradientDrawable();
                badgeBg.setCornerRadius(dp(20));
                badgeBg.setColor(Color.parseColor("#1B2E4D"));
                badge.setBackground(badgeBg);
                row1.addView(badge, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            }

            card.setOnClickListener(v -> {
                if (selectedPlaylists.contains(idx)) {
                    // never let the last tick disappear — an empty selection cannot load
                    if (selectedPlaylists.size() <= 1) {
                        Toast.makeText(this, "Keep at least one playlist selected",
                            Toast.LENGTH_SHORT).show();
                        return;
                    }
                    selectedPlaylists.remove(idx);
                } else {
                    selectedPlaylists.add(idx);
                }
                // Keep the active pointer honest: with a single tick it IS that row;
                // with several ticks it stays on whichever selected row it already
                // pointed to (or the first one) - never on a deleted/other playlist.
                if (selectedPlaylists.size() == 1) {
                    activePlaylist = selectedPlaylists.iterator().next();
                } else if (!selectedPlaylists.contains(activePlaylist)) {
                    activePlaylist = selectedPlaylists.iterator().next();
                }
                if (activePlaylist < 0 || activePlaylist >= playlistUrls.size()) activePlaylist = 0;
                savePlaylistSettings();
                showPlaylistsPage();
            });

            // row 2 — actions
            android.widget.LinearLayout row2 = new android.widget.LinearLayout(this);
            row2.setOrientation(android.widget.LinearLayout.HORIZONTAL);
            row2.setGravity(Gravity.CENTER_VERTICAL);
            row2.setPadding(dp(34), dp(10), 0, 0);
            card.addView(row2, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            if (!isDefault) {
                TextView editAct = new TextView(this);
                editAct.setText("Edit");
                editAct.setTextColor(Color.parseColor("#8AB4F8"));
                editAct.setTextSize(12);
                editAct.setTypeface(null, Typeface.BOLD);
                editAct.setPadding(dp(10), dp(6), dp(16), dp(6));
                editAct.setClickable(true);
                editAct.setOnClickListener(v -> {
                    final int editIdx = idx;
                    promptForUrl("Edit playlist URL", playlistUrls.get(editIdx), () -> {
                        playlistUrls.set(editIdx, normaliseGetPhp(editedUrl));
                        savePlaylistSettings();
                        showPlaylistsPage();
                    });
                });
                row2.addView(editAct);
            }

            TextView delAct = new TextView(this);
            delAct.setText("Delete");
            delAct.setTextColor(Color.parseColor("#E88B84"));
            delAct.setTextSize(12);
            delAct.setTypeface(null, Typeface.BOLD);
            delAct.setPadding(dp(10), dp(6), dp(10), dp(6));
            delAct.setClickable(true);
            delAct.setOnClickListener(v -> {
                if (playlistUrls.size() <= 1) {
                    Toast.makeText(this, "Keep at least one playlist", Toast.LENGTH_SHORT).show();
                    return;
                }
                new android.app.AlertDialog.Builder(this)
                    .setTitle("Delete playlist?")
                    .setMessage(isDefault ? "Remove the default source from your list?"
                                          : "Remove \u201c" + shortPlaylistName(u) + "\u201d from your list?")
                    .setPositiveButton("Delete", (dd, ww) -> {
                        // v3.16.3 — removing a row shifts every index after it, so the
                        // selection (and the active pointer) must be re-mapped rather
                        // than left pointing at a different playlist or out of range.
                        boolean wasLoaded = selectedPlaylists.contains(idx);
                        playlistUrls.remove(idx);
                        remapIndicesAfterRemoval(idx);
                        savePlaylistSettings();
                        // v3.16.3 — only drop the on-screen list when it came from the
                        // deleted source. Deleting an unrelated playlist must not
                        // interrupt whatever is playing right now.
                        if (wasLoaded) stopAndClearForPlaylistChange();
                        showPlaylistsPage();
                    })
                    .setNegativeButton("Cancel", null)
                    .show();
            });
            // v3.33.21 — per-provider User-Agent (Tiviate pattern): this playlist's
            // loads and its channels' playback use it instead of the global default.
            TextView uaAct = new TextView(this);
            String curUa = playlistUas.get(u);
            uaAct.setText(curUa != null && !curUa.trim().isEmpty() ? "UA \u2713" : "UA");
            uaAct.setTextColor(Color.parseColor("#8AB4F8"));
            uaAct.setTextSize(12);
            uaAct.setTypeface(null, Typeface.BOLD);
            uaAct.setPadding(dp(10), dp(6), dp(16), dp(6));
            uaAct.setClickable(true);
            uaAct.setOnClickListener(v -> {
                android.widget.EditText input = new android.widget.EditText(this);
                input.setText(curUa == null ? "" : curUa);
                input.setTextColor(Color.WHITE);
                input.setTextSize(12);
                input.setTypeface(Typeface.MONOSPACE);
                input.setSingleLine(false);
                input.setMaxLines(3);
                input.setHint("Kosong = guna User-Agent default global");
                new android.app.AlertDialog.Builder(this)
                    .setTitle("User-Agent \u2014 " + shortPlaylistName(u))
                    .setMessage("User-Agent khas untuk playlist ini sahaja (load + playback channel dia). Kosongkan = guna default global.")
                    .setView(input)
                    .setPositiveButton("Simpan", (dd, ww) -> {
                        String v2 = input.getText().toString().trim();
                        if (v2.isEmpty()) playlistUas.remove(u); else playlistUas.put(u, v2);
                        savePlaylistUas();
                        showPlaylistsPage();
                    })
                    .setNeutralButton("Padam", (dd, ww) -> {
                        playlistUas.remove(u);
                        savePlaylistUas();
                        showPlaylistsPage();
                    })
                    .setNegativeButton("Batal", null)
                    .show();
            });
            row2.addView(uaAct);

            row2.addView(delAct);

            cardsBox.addView(card, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }

        // ---------- pinned bottom bar ----------
        android.widget.LinearLayout bar = new android.widget.LinearLayout(this);
        bar.setOrientation(android.widget.LinearLayout.VERTICAL);
        bar.setPadding(0, dp(12), 0, 0);
        page.addView(bar, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView addBtn = new TextView(this);
        addBtn.setText("\uff0b  Add playlist");
        addBtn.setTextColor(Color.parseColor("#8AB4F8"));
        addBtn.setTextSize(13);
        addBtn.setTypeface(null, Typeface.BOLD);
        addBtn.setGravity(Gravity.CENTER);
        addBtn.setPadding(0, dp(11), 0, dp(11));
        addBtn.setClickable(true);
        android.graphics.drawable.GradientDrawable addBg =
            new android.graphics.drawable.GradientDrawable();
        addBg.setCornerRadius(dp(12));
        addBg.setColor(Color.parseColor("#15171E"));
        addBg.setStroke(dp(1), Color.parseColor("#20242F"));
        addBtn.setBackground(addBg);
        LinearLayout.LayoutParams addLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        addLp.setMargins(0, 0, 0, dp(9));
        addBtn.setLayoutParams(addLp);
        addBtn.setOnClickListener(v -> promptAddSource());
        bar.addView(addBtn);

        // v3.33.57 - paste a whole portal list and let the app find the live slots
        TextView portalBtn = new TextView(this);
        portalBtn.setText("\u21CB  Paste portal list");
        portalBtn.setTextColor(Color.parseColor("#8AB4F8"));
        portalBtn.setTextSize(13);
        portalBtn.setTypeface(null, Typeface.BOLD);
        portalBtn.setGravity(Gravity.CENTER);
        portalBtn.setPadding(0, dp(11), 0, dp(11));
        portalBtn.setClickable(true);
        android.graphics.drawable.GradientDrawable portalBg =
            new android.graphics.drawable.GradientDrawable();
        portalBg.setCornerRadius(dp(12));
        portalBg.setColor(Color.parseColor("#15171E"));
        portalBg.setStroke(dp(1), Color.parseColor("#20242F"));
        portalBtn.setBackground(portalBg);
        LinearLayout.LayoutParams portalLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        portalLp.setMargins(0, 0, 0, dp(9));
        portalBtn.setLayoutParams(portalLp);
        portalBtn.setOnClickListener(v -> showPortalPasteDialog());
        bar.addView(portalBtn);

        TextView loadBtn = new TextView(this);
        // v3.16.1 — the tick count alone tells the user what LOAD will do
        final int tickCount = selectedPlaylists.size();
        if (tickCount >= 2) {
            loadBtn.setText("LOAD & MERGE " + tickCount + " PLAYLISTS");
        } else if (tickCount == 1) {
            loadBtn.setText("LOAD SELECTED");
        } else {
            loadBtn.setText("SELECT A PLAYLIST");
        }
        loadBtn.setTextColor(Color.WHITE);
        loadBtn.setTextSize(14);
        loadBtn.setTypeface(null, Typeface.BOLD);
        loadBtn.setLetterSpacing(0.12f);
        loadBtn.setGravity(Gravity.CENTER);
        loadBtn.setClickable(true);
        android.graphics.drawable.GradientDrawable loadBg =
            new android.graphics.drawable.GradientDrawable();
        loadBg.setCornerRadius(dp(12));
        loadBg.setColor(Color.parseColor("#2E6BD6"));
        loadBtn.setBackground(loadBg);
        loadBtn.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(48)));
        loadBtn.setOnClickListener(v -> {
            if (selectedPlaylists.isEmpty()) {
                Toast.makeText(this, "Select at least one playlist", Toast.LENGTH_SHORT).show();
                return;
            }
            savePlaylistSettings();
            if (playlistsDialog != null) playlistsDialog.dismiss();
            // v3.33.53 — never toast the raw playlist URL; show the friendly label
            String what = selectedPlaylists.size() >= 2
                ? selectedPlaylists.size() + " playlists (merged)"
                : shortPlaylistName(playlistUrls.get(activePlaylist));
            Toast.makeText(this, "Loading: " + what, Toast.LENGTH_SHORT).show();
            new Thread(this::loadPlaylist).start();
        });
        bar.addView(loadBtn);

        builder.setView(page);
        playlistsDialog = builder.create();
        playlistsDialog.show();
        playlistsDialog.getWindow().setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(640));
        playlistsDialog.getWindow().setBackgroundDrawable(
            new android.graphics.drawable.ColorDrawable(Color.parseColor("#0E0F14")));
    }

    // ---------- v3.18: Xtream Codes support ----------
    /**
     * Xtream providers are not stored as an m3u link: the account is kept in a
     * compact pseudo-URL and the channel list is built from the Xtream player API
     * (get_live_categories + get_live_streams). Format:
     *   xtream://HOST:PORT/USER/PASS
     */
    private static final String XTREAM_PREFIX = "xtream://";
    /** v3.28.3 — https accounts get their own prefix: the stored pseudo-URL has no room
     *  for a scheme (xtreamMake strips it and xtreamBase re-adds a fixed http://), so a
     *  provider that only serves TLS could never be reached. */
    private static final String XTREAM_SECURE_PREFIX = "xtreams://";

    private static boolean isXtream(String url) {
        if (url == null) return false;
        String u = url.trim().toLowerCase();
        return u.startsWith(XTREAM_PREFIX) || u.startsWith(XTREAM_SECURE_PREFIX);
    }

    /** True when this account is stored with the https prefix. */
    private static boolean isXtreamSecure(String url) {
        return url != null && url.trim().toLowerCase().startsWith(XTREAM_SECURE_PREFIX);
    }

    /** Normalise "tv.example.com:2082" or "http://..." into the stored pseudo-URL. */
    private static String xtreamMake(String server, String user, String pass) throws Exception {
        String hp = server == null ? "" : server.trim();
        // v3.28.3 — keep the TRANSPORT, not just the host: an https provider must be
        // stored with the secure prefix or every API/stream call is rebuilt as http.
        boolean secure = hp.matches("(?i)^https://.*");
        hp = hp.replaceFirst("(?i)^https?://", "");
        while (hp.endsWith("/")) hp = hp.substring(0, hp.length() - 1);
        if (hp.isEmpty()) throw new Exception("Server address is required");
        if (user == null || user.trim().isEmpty()) throw new Exception("Username is required");
        // A bare :443 is the one unambiguous TLS hint in a scheme-less address.
        if (!secure && hp.endsWith(":443")) secure = true;
        return (secure ? XTREAM_SECURE_PREFIX : XTREAM_PREFIX) + hp + "/"
            + java.net.URLEncoder.encode(user.trim(), "UTF-8") + "/"
            + java.net.URLEncoder.encode(pass == null ? "" : pass.trim(), "UTF-8");
    }

    /** v3.28.2 — accept a provider's `get.php?...&type=m3u_plus` link and map it to an
     *  Xtream account. Plenty of panels answer that link with HTTP 200 and
     *  `Content-Length: 0` (M3U export disabled), so pasting it produced
     *  "No channels found" even though `player_api.php` works perfectly. One paste is
     *  all the user should need: the credentials in the query are lifted out and the
     *  exact same account is stored in the xtream:// form the app already understands. */
    private static String normaliseGetPhp(String url) {
        if (url == null) return null;
        String u = url.trim();
        try {
            if (isXtream(u)) return u;
            if (!u.matches("(?i)^https?://.+get\\.php.*")) return u;
            java.net.URI uri = java.net.URI.create(u);
            String host = uri.getHost();
            if (host == null || host.isEmpty()) return u;
            String user = null, pass = null;
            String q = uri.getRawQuery();
            if (q != null) {
                for (String kv : q.split("&")) {
                    int i = kv.indexOf('=');
                    if (i <= 0) continue;
                    String k = kv.substring(0, i);
                    String v = kv.substring(i + 1);
                    if (k.startsWith("username")) {
                        user = java.net.URLDecoder.decode(v, "UTF-8");
                    } else if (k.startsWith("password")) {
                        pass = java.net.URLDecoder.decode(v, "UTF-8");
                    }
                }
            }
            if (user == null || user.isEmpty() || pass == null) return u;
            int port = uri.getPort();
            boolean linkSecure = "https".equalsIgnoreCase(uri.getScheme());
            if (port <= 0) port = linkSecure ? 443 : 80;
            // v3.28.3 — the PORT decides the transport, not the link's scheme: panels
            // hand out `https://host:80/...` links that only answer on plain http, so
            // trusting the scheme would break exactly the link the user pasted.
            // 443 → https, 80 → http, anything else → the link's own scheme.
            boolean secure = (port == 443) || (port != 80 && linkSecure);
            return xtreamMake((secure ? "https://" : "http://") + host + ":" + port,
                              user, pass);
        } catch (Exception ex) {
            return u;
        }
    }

    /** @return {hostPort, user, pass} */
    private static String[] xtreamParts(String url) throws Exception {
        String body = isXtreamSecure(url)
            ? url.substring(XTREAM_SECURE_PREFIX.length())
            : url.substring(XTREAM_PREFIX.length());
        String[] seg = body.split("/");
        if (seg.length < 3) throw new Exception("Malformed Xtream account");
        return new String[]{
            seg[0],
            java.net.URLDecoder.decode(seg[1], "UTF-8"),
            java.net.URLDecoder.decode(seg[2], "UTF-8")
        };
    }

    /** Base URL with scheme, e.g. http://tv.example.com:2082 or https://tv.example.com */
    private static String xtreamBase(String url) throws Exception {
        String hp = xtreamParts(url)[0];
        String scheme = isXtreamSecure(url) ? "https://" : "http://";
        return (hp.contains("://") ? hp : scheme + hp);
    }

    /** Human label for the Playlists page: the provider host. */
    private static String xtreamLabel(String url) {
        try {
            return xtreamParts(url)[0];
        } catch (Exception e) {
            return "Xtream";
        }
    }

    /**
     * Probe an Xtream account. Returns null when the login works, or an error
     * message when the server rejects it / cannot be reached.
     */
    private static String xtreamProbe(String server, String user, String pass) {
        try {
            boolean secure = server.trim().matches("(?i)^https://.*");
            String hp = server.trim().replaceFirst("(?i)^https?://", "");
            while (hp.endsWith("/")) hp = hp.substring(0, hp.length() - 1);
            String base = (hp.contains("://") ? hp
                : (secure ? "https://" : "http://") + hp);
            java.net.URL u = new java.net.URL(base + "/player_api.php?username="
                + java.net.URLEncoder.encode(user.trim(), "UTF-8")
                + "&password=" + java.net.URLEncoder.encode(pass, "UTF-8"));
            java.net.HttpURLConnection c = (java.net.HttpURLConnection) u.openConnection();
            c.setConnectTimeout(15000);
            c.setReadTimeout(20000);
            c.setRequestProperty("User-Agent",
                defaultUa());
            if (c.getResponseCode() != 200) return "Server answered HTTP " + c.getResponseCode();
            java.io.BufferedReader r = new java.io.BufferedReader(
                new java.io.InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            String ln;
            while ((ln = r.readLine()) != null) sb.append(ln);
            r.close();
            org.json.JSONObject j = new org.json.JSONObject(sb.toString());
            org.json.JSONObject info = j.optJSONObject("user_info");
            if (info == null) return "Not an Xtream server";
            if (info.optInt("auth", 0) != 1) return "Wrong username or password";
            String status = info.optString("status", "");
            if (!"Active".equalsIgnoreCase(status)) return "Account status: " + status;
            return null;
        } catch (Exception e) {
            String m = e.getMessage();
            return "Cannot reach server" + (m == null ? "" : " (" + m + ")");
        }
    }

    private interface UrlCallback { void onUrl(); }

    /** v3.18.1 — read the clipboard as text; null when empty or unavailable. */
    private String readClipboard() {
        try {
            android.content.ClipboardManager cm =
                (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (cm == null || !cm.hasPrimaryClip()) return null;
            android.content.ClipData clip = cm.getPrimaryClip();
            if (clip == null || clip.getItemCount() == 0) return null;
            CharSequence text = clip.getItemAt(0).coerceToText(this);
            return text == null ? null : text.toString();
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * v3.18.2 — "Add source" is its own page instead of a two-item list dialog:
     * a header, two described cards (M3U link / Xtream account) and a plain cancel.
     */
    private void promptAddSource() {
        android.widget.LinearLayout page = new android.widget.LinearLayout(this);
        page.setOrientation(android.widget.LinearLayout.VERTICAL);
        page.setBackgroundColor(Color.parseColor("#0E0F14"));
        page.setPadding(dp(18), dp(16), dp(18), dp(14));

        // header
        android.widget.LinearLayout head = new android.widget.LinearLayout(this);
        head.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(0, 0, 0, dp(16));

        android.widget.LinearLayout titleCol = new android.widget.LinearLayout(this);
        titleCol.setOrientation(android.widget.LinearLayout.VERTICAL);
        TextView title = new TextView(this);
        title.setText("Add source");
        title.setTextColor(Color.parseColor("#F2F4F8"));
        title.setTextSize(20);
        title.setTypeface(null, Typeface.BOLD);
        title.setLetterSpacing(-0.02f);
        titleCol.addView(title);
        TextView subT = new TextView(this);
        subT.setText("Choose how your provider gave you access");
        subT.setTextColor(Color.parseColor("#767E92"));
        subT.setTextSize(11);
        subT.setPadding(0, dp(3), 0, 0);
        titleCol.addView(subT);
        head.addView(titleCol, new LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        page.addView(head);

        // the chooser dialog is created up-front so the cards can dismiss it
        final android.app.AlertDialog[] holder = new android.app.AlertDialog[1];

        // card: M3U link
        page.addView(addSourceCard(
            "\ud83d\udcce", "M3U / M3U8 link",
            "A playlist URL that ends in .m3u or .m3u8",
            "#7FB3F0", holder,
            () -> promptForUrl("Add playlist URL", "", () -> {
                String norm = normaliseGetPhp(editedUrl);
                // v3.33.47 - a pasted get.php link IS an Xtream account: test it
                // before it is stored, so a dead account never reaches the list.
                if (isXtream(norm)) {
                    confirmXtreamThenAdd(norm, () -> {
                        playlistUrls.add(norm);
                        savePlaylistSettings();
                        refreshSourcePage();
                        Toast.makeText(this,
                            "Xtream account detected \u2014 added as an Xtream source",
                            Toast.LENGTH_LONG).show();
                    });
                    return;
                }
                playlistUrls.add(norm);
                savePlaylistSettings();
                refreshSourcePage();
            })));

        // card: Xtream account
        page.addView(addSourceCard(
            "\ud83d\udd11", "Xtream Codes account",
            "Server address, username and password",
            "#A78BFA", holder,
            () -> promptForXtream(url -> confirmXtreamThenAdd(url, () -> {
                playlistUrls.add(url);
                savePlaylistSettings();
                refreshSourcePage();
            }))));

        // hint
        TextView note = new TextView(this);
        note.setText("Username and password from your provider? Choose Xtream Codes. Sent a link? Choose M3U.");
        note.setTextColor(Color.parseColor("#5F6675"));
        note.setTextSize(11);
        note.setLineSpacing(dp(2), 1f);
        note.setPadding(dp(2), dp(10), dp(2), 0);
        page.addView(note);

        page.addView(new View(this), new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(16)));

        TextView cancelBtn = new TextView(this);
        cancelBtn.setText("CANCEL");
        cancelBtn.setTextColor(Color.parseColor("#9FB4D6"));
        cancelBtn.setTextSize(13);
        cancelBtn.setTypeface(null, Typeface.BOLD);
        cancelBtn.setLetterSpacing(0.12f);
        cancelBtn.setGravity(Gravity.CENTER);
        cancelBtn.setClickable(true);
        android.graphics.drawable.GradientDrawable cbg = new android.graphics.drawable.GradientDrawable();
        cbg.setCornerRadius(dp(12));
        cbg.setColor(Color.parseColor("#15171E"));
        cbg.setStroke(dp(1), Color.parseColor("#20242F"));
        cancelBtn.setBackground(cbg);
        cancelBtn.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(46)));
        page.addView(cancelBtn);

        final android.app.AlertDialog dlg = new android.app.AlertDialog.Builder(this)
            .setView(page).create();
        holder[0] = dlg;
        dlg.show();
        dlg.getWindow().setBackgroundDrawable(
            new android.graphics.drawable.ColorDrawable(Color.parseColor("#0E0F14")));
        dlg.getWindow().setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cancelBtn.setOnClickListener(v -> dlg.dismiss());
    }

    /**
     * v3.33.47 - test an Xtream account BEFORE it is saved.
     *
     * The probe runs on a background thread and the verdict lands in a dialog: a
     * healthy account shows its status, expiry and free slots with a green dot and
     * an "Add source" button; a dead or unreachable one shows the REASON and only
     * offers "Add anyway". Nothing is stored until the user presses a button.
     */
    private void confirmXtreamThenAdd(final String pseudoUrl, final Runnable onAdd) {
        Toast.makeText(this, "Testing the account\u2026", Toast.LENGTH_SHORT).show();
        final String[] parts;
        final String base;
        try {
            parts = xtreamParts(pseudoUrl);
            base = xtreamBase(pseudoUrl);
        } catch (Exception e) {
            Toast.makeText(this, "Malformed Xtream account", Toast.LENGTH_LONG).show();
            return;
        }
        new Thread(() -> {
            PortalProbe.Info info = PortalProbe.probeAccount(base, parts[1], parts[2]);
            final boolean ok = info != null && info.active;
            final String line = (info == null) ? "Cannot reach the server" : info.summary();
            final String why = (info == null) ? null : info.describe();
            uiHandler.post(() -> {
                android.widget.LinearLayout page = new android.widget.LinearLayout(this);
                page.setOrientation(android.widget.LinearLayout.VERTICAL);
                page.setBackgroundColor(Color.parseColor("#0E0F14"));
                page.setPadding(dp(18), dp(16), dp(18), dp(14));

                TextView head = new TextView(this);
                head.setText(ok ? "Account OK" : "Account problem");
                head.setTextColor(Color.parseColor(ok ? "#F2F4F8" : "#E88B84"));
                head.setTextSize(20);
                head.setTypeface(null, Typeface.BOLD);
                page.addView(head, new android.widget.LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

                TextView host = new TextView(this);
                host.setText("\u25CF  " + parts[0]);
                host.setTextColor(ok ? Color.parseColor("#6FCF97") : Color.parseColor("#E88B84"));
                host.setTextSize(12);
                host.setSingleLine(true);
                host.setPadding(0, dp(6), 0, dp(2));
                page.addView(host, new android.widget.LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

                TextView body = new TextView(this);
                if (ok) {
                    // the summary already says Active · days · slots
                    body.setText(line.substring(line.indexOf("\u00b7") >= 0
                        ? line.indexOf("\u00b7") + 1 : 0).trim());
                } else if (info != null) {
                    body.setText(why);
                } else {
                    body.setText("No answer from the provider. Check the address, or the "
                        + "panel may be down.");
                }
                body.setTextColor(Color.parseColor("#D7DBE3"));
                body.setTextSize(13);
                body.setPadding(0, dp(8), 0, dp(16));
                page.addView(body, new android.widget.LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

                android.widget.LinearLayout actions = new android.widget.LinearLayout(this);
                actions.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
                TextView cancel = new TextView(this);
                cancel.setText("Cancel");
                cancel.setTextColor(Color.parseColor("#8B93A7"));
                cancel.setTextSize(15);
                cancel.setGravity(Gravity.CENTER);
                cancel.setPadding(dp(16), 0, dp(16), 0);
                cancel.setMinimumHeight(dp(40));
                cancel.setClickable(true);
                actions.addView(cancel, new android.widget.LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, dp(40)));
                TextView go = new TextView(this);
                go.setText(ok ? "Add source" : "Add anyway");
                go.setTextColor(Color.parseColor("#FFFFFF"));
                go.setTextSize(15);
                go.setTypeface(null, Typeface.BOLD);
                go.setGravity(Gravity.CENTER);
                go.setPadding(dp(24), 0, dp(24), 0);
                go.setMinimumHeight(dp(40));
                android.graphics.drawable.GradientDrawable goBg =
                    new android.graphics.drawable.GradientDrawable();
                goBg.setCornerRadius(dp(20));
                goBg.setColor(Color.parseColor(ok ? "#2E6BD6" : "#5A3A44"));
                go.setBackground(goBg);
                actions.addView(go, new android.widget.LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, dp(40)));
                page.addView(actions, new android.widget.LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

                android.app.AlertDialog d = new android.app.AlertDialog.Builder(this)
                    .setView(page).create();
                d.show();
                d.getWindow().setBackgroundDrawable(
                    new android.graphics.drawable.ColorDrawable(Color.parseColor("#0E0F14")));
                d.getWindow().setLayout(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                cancel.setOnClickListener(v -> d.dismiss());
                go.setOnClickListener(v -> {
                    d.dismiss();
                    if (onAdd != null) onAdd.run();
                });
            });
        }, "xtream-test").start();
    }

    /** v3.18.2 — a selectable card for the Add source page. */
    private View addSourceCard(String glyph, String title, String subtitle,
                               String accent, final android.app.AlertDialog[] chooser,
                               Runnable onClick) {
        android.widget.LinearLayout card = new android.widget.LinearLayout(this);
        card.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setPadding(dp(16), dp(15), dp(14), dp(15));
        card.setClickable(true);
        card.setFocusable(true);
        android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
        bg.setCornerRadius(dp(12));
        bg.setColor(Color.parseColor("#15171E"));
        bg.setStroke(dp(1), Color.parseColor("#20242F"));
        card.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, dp(9));
        card.setLayoutParams(lp);

        TextView g = new TextView(this);
        g.setText(glyph);
        g.setTextSize(18);
        g.setGravity(Gravity.CENTER);
        g.setTextColor(Color.parseColor(accent));
        LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(dp(38), dp(38));
        glp.setMargins(0, 0, dp(13), 0);
        card.addView(g, glp);

        android.widget.LinearLayout col = new android.widget.LinearLayout(this);
        col.setOrientation(android.widget.LinearLayout.VERTICAL);
        TextView t = new TextView(this);
        t.setText(title);
        t.setTextColor(Color.parseColor("#EDF0F5"));
        t.setTextSize(14);
        t.setTypeface(null, Typeface.BOLD);
        col.addView(t);
        TextView s = new TextView(this);
        s.setText(subtitle);
        s.setTextColor(Color.parseColor("#767E92"));
        s.setTextSize(11);
        s.setPadding(0, dp(3), 0, 0);
        col.addView(s);
        card.addView(col, new LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView chev = new TextView(this);
        chev.setText("\u203a");
        chev.setTextColor(Color.parseColor("#6B7280"));
        chev.setTextSize(22);
        chev.setPadding(dp(8), 0, 0, 0);
        card.addView(chev);

        card.setOnClickListener(v -> {
            if (chooser != null && chooser[0] != null) chooser[0].dismiss();
            onClick.run();
        });
        return card;
    }

    /** Re-open whichever source page is currently visible. */
    private void refreshSourcePage() {
        if (playlistsDialog != null && playlistsDialog.isShowing()) showPlaylistsPage();
        else showPlaylistSettingsInner();
    }

    private interface XtreamCallback { void onAccount(String url); }

    /**
     * v3.18 — Xtream account form: server, username, password. The login is verified
     * against player_api.php before saving, so a wrong password is reported here
     * instead of showing up as an empty playlist later.
     */
    private void promptForXtream(XtreamCallback cb) {
        android.widget.LinearLayout page = new android.widget.LinearLayout(this);
        page.setOrientation(android.widget.LinearLayout.VERTICAL);
        page.setBackgroundColor(Color.parseColor("#0E0F14"));
        page.setPadding(dp(20), dp(18), dp(20), dp(16));

        TextView h = new TextView(this);
        h.setText("Xtream Codes");
        h.setTextColor(Color.parseColor("#F2F4F8"));
        h.setTextSize(20);
        h.setTypeface(null, Typeface.BOLD);
        h.setLetterSpacing(-0.02f);
        page.addView(h);

        TextView helper = new TextView(this);
        helper.setText("Enter the server, username and password from your provider. The account is checked before it is saved.");
        helper.setTextColor(Color.parseColor("#767E92"));
        helper.setTextSize(12);
        helper.setPadding(0, dp(4), 0, dp(12));
        page.addView(helper);

        final android.widget.EditText inServer = xtreamField(page, "SERVER URL", "tv.example.com:2082", false);
        final android.widget.EditText inUser = xtreamField(page, "USERNAME", "username", false);
        final android.widget.EditText inPass = xtreamField(page, "PASSWORD", "password", true);

        // v3.18.1 — paste into whichever field has focus (server by default)
        TextView pasteBtn = new TextView(this);
        pasteBtn.setText("\ud83d\udccb  Paste from clipboard");
        pasteBtn.setTextColor(Color.parseColor("#8AB4F8"));
        pasteBtn.setTextSize(12);
        pasteBtn.setTypeface(null, Typeface.BOLD);
        pasteBtn.setGravity(Gravity.CENTER);
        pasteBtn.setPadding(0, dp(10), 0, dp(10));
        pasteBtn.setClickable(true);
        android.graphics.drawable.GradientDrawable pb =
            new android.graphics.drawable.GradientDrawable();
        pb.setCornerRadius(dp(10));
        pb.setColor(Color.parseColor("#171A22"));
        pb.setStroke(dp(1), Color.parseColor("#262A36"));
        pasteBtn.setBackground(pb);
        LinearLayout.LayoutParams pblp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pblp.setMargins(0, dp(10), 0, 0);
        pasteBtn.setLayoutParams(pblp);
        pasteBtn.setOnClickListener(v -> {
            String clip = readClipboard();
            if (clip == null || clip.trim().isEmpty()) {
                Toast.makeText(this, "Clipboard is empty", Toast.LENGTH_SHORT).show();
                return;
            }
            android.widget.EditText target;
            if (inServer.hasFocus()) target = inServer;
            else if (inUser.hasFocus()) target = inUser;
            else if (inPass.hasFocus()) target = inPass;
            else target = inServer;              // nothing focused: fill the server
            target.setText(clip.trim());
            target.setSelection(target.getText().length());
        });
        page.addView(pasteBtn);

        final TextView hint = new TextView(this);
        hint.setText("");
        hint.setTextSize(11);
        hint.setPadding(dp(4), dp(8), 0, 0);
        page.addView(hint);

        page.addView(new View(this), new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(12)));

        android.widget.LinearLayout actions = new android.widget.LinearLayout(this);
        actions.setOrientation(android.widget.LinearLayout.HORIZONTAL);

        TextView cancelBtn = new TextView(this);
        cancelBtn.setText("Cancel");
        cancelBtn.setTextColor(Color.parseColor("#9FB4D6"));
        cancelBtn.setTextSize(13);
        cancelBtn.setTypeface(null, Typeface.BOLD);
        cancelBtn.setGravity(Gravity.CENTER);
        cancelBtn.setPadding(0, dp(13), 0, dp(13));
        cancelBtn.setClickable(true);
        android.graphics.drawable.GradientDrawable cb1 = new android.graphics.drawable.GradientDrawable();
        cb1.setCornerRadius(dp(12));
        cb1.setColor(Color.parseColor("#15171E"));
        cb1.setStroke(dp(1), Color.parseColor("#20242F"));
        cancelBtn.setBackground(cb1);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        clp.setMargins(0, 0, dp(8), 0);
        cancelBtn.setLayoutParams(clp);
        actions.addView(cancelBtn);

        TextView saveBtn = new TextView(this);
        saveBtn.setText("Add account");
        saveBtn.setTextColor(Color.WHITE);
        saveBtn.setTextSize(13);
        saveBtn.setTypeface(null, Typeface.BOLD);
        saveBtn.setLetterSpacing(0.06f);
        saveBtn.setGravity(Gravity.CENTER);
        saveBtn.setPadding(0, dp(13), 0, dp(13));
        saveBtn.setClickable(true);
        android.graphics.drawable.GradientDrawable sbg = new android.graphics.drawable.GradientDrawable();
        sbg.setCornerRadius(dp(12));
        sbg.setColor(Color.parseColor("#2E6BD6"));
        saveBtn.setBackground(sbg);
        saveBtn.setLayoutParams(new LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        actions.addView(saveBtn);
        page.addView(actions);

        final android.app.AlertDialog dlg = new android.app.AlertDialog.Builder(this)
            .setView(page).create();
        dlg.show();
        dlg.getWindow().setBackgroundDrawable(
            new android.graphics.drawable.ColorDrawable(Color.parseColor("#0E0F14")));
        dlg.getWindow().setSoftInputMode(
            android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE
            | android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);

        cancelBtn.setOnClickListener(v -> dlg.dismiss());
        saveBtn.setOnClickListener(v -> {
            String srv = inServer.getText().toString().trim();
            String usr = inUser.getText().toString().trim();
            String pwd = inPass.getText().toString().trim();
            if (srv.isEmpty() || usr.isEmpty()) {
                hint.setText("Server and username are required.");
                hint.setTextColor(Color.parseColor("#E88B84"));
                return;
            }
            saveBtn.setEnabled(false);
            saveBtn.setText("Checking\u2026");
            hint.setText("Contacting the provider\u2026");
            hint.setTextColor(Color.parseColor("#767E92"));
            new Thread(() -> {
                String err = xtreamProbe(srv, usr, pwd);
                String built = null;
                if (err == null) {
                    try { built = xtreamMake(srv, usr, pwd); }
                    catch (Exception e) { err = e.getMessage(); }
                }
                final String fErr = err, fBuilt = built;
                runOnUiThread(() -> {
                    if (fErr != null) {
                        saveBtn.setEnabled(true);
                        saveBtn.setText("Add account");
                        hint.setText(fErr);
                        hint.setTextColor(Color.parseColor("#E88B84"));
                        return;
                    }
                    dlg.dismiss();
                    cb.onAccount(fBuilt);
                    Toast.makeText(this, "Xtream account added", Toast.LENGTH_SHORT).show();
                });
            }).start();
        });
    }

    /** One labelled field for the Xtream form. */
    private android.widget.EditText xtreamField(android.widget.LinearLayout page,
                                                String label, String hintText, boolean password) {
        TextView lbl = new TextView(this);
        lbl.setText(label);
        lbl.setTextColor(Color.parseColor("#6B7280"));
        lbl.setTextSize(10);
        lbl.setTypeface(null, Typeface.BOLD);
        lbl.setLetterSpacing(0.16f);
        lbl.setPadding(dp(2), dp(8), 0, dp(7));
        page.addView(lbl);

        final android.widget.EditText input = new android.widget.EditText(this);
        input.setSingleLine(true);
        input.setTextColor(Color.parseColor("#F2F4F8"));
        input.setTextSize(13);
        input.setTypeface(Typeface.MONOSPACE);
        input.setHint(hintText);
        input.setHintTextColor(Color.parseColor("#4A5162"));
        input.setBackgroundColor(Color.TRANSPARENT);
        input.setPadding(dp(14), dp(12), dp(14), dp(12));
        if (password) {
            input.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        }

        android.widget.LinearLayout field = new android.widget.LinearLayout(this);
        field.setOrientation(android.widget.LinearLayout.VERTICAL);
        android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
        bg.setCornerRadius(dp(12));
        bg.setColor(Color.parseColor("#15171E"));
        bg.setStroke(dp(1), Color.parseColor("#20242F"));
        field.setBackground(bg);
        field.addView(input);
        page.addView(field);
        return input;
    }

    /**
     * v3.15.1 — playlist URL form, built to match the settings surface: title,
     * helper copy, a bordered input with inline validation, and a live preview of
     * the parsed host. Validation blocks Save rather than silently doing nothing.
     */
    /** v3.33.57 - Paste portal list: parse "P:" portal lines + MAC lines into
     *  get.php?mac= playlist candidates, probe which slots are alive, then let the
     *  user load one with a tap (or add all alive slots as sources). */
    private void showPortalPasteDialog() {
        if (portalDialog != null && portalDialog.isShowing()) {
            try { portalDialog.dismiss(); } catch (Exception ignored) { }
        }
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(22), dp(18), dp(22), dp(16));

        TextView h = new TextView(this);
        h.setText("Paste portal list");
        h.setTextColor(Color.parseColor("#F2F4F8"));
        h.setTextSize(19);
        h.setTypeface(null, Typeface.BOLD);
        h.setLetterSpacing(-0.02f);
        box.addView(h);

        TextView helper = new TextView(this);
        helper.setText("Paste the portal text as-is. Every P: line is a portal, every "
            + "00:1A:79 MAC under it becomes a get.php slot that gets checked.\n\n"
            + "P:http://host:8080/c/\n00:1A:79:AA:BB:CC - 01.01.2028");
        helper.setTextColor(Color.parseColor("#767E92"));
        helper.setTextSize(12);
        helper.setLineSpacing(dp(3), 1f);
        helper.setPadding(0, dp(8), 0, dp(10));
        box.addView(helper, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        final EditText input = new EditText(this);
        input.setHint("P:http://host:8080/c/");
        input.setTextColor(Color.parseColor("#EDF0F5"));
        input.setHintTextColor(Color.parseColor("#4A5060"));
        input.setTextSize(12);
        input.setTypeface(Typeface.MONOSPACE);
        input.setGravity(Gravity.TOP | Gravity.START);
        input.setMinLines(6);
        input.setPadding(dp(10), dp(8), dp(10), dp(8));
        android.graphics.drawable.GradientDrawable inBg =
            new android.graphics.drawable.GradientDrawable();
        inBg.setCornerRadius(dp(8));
        inBg.setColor(Color.parseColor("#15171E"));
        inBg.setStroke(dp(1), Color.parseColor("#242833"));
        input.setBackground(inBg);
        box.addView(input, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(150)));

        final TextView status = new TextView(this);
        status.setTextColor(Color.parseColor("#8AB4F8"));
        status.setTextSize(12);
        status.setPadding(0, dp(10), 0, 0);
        box.addView(status, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.END);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLp.setMargins(0, dp(16), 0, 0);
        row.setLayoutParams(rowLp);
        TextView cancel = updateActionButton("Cancel", false);
        TextView convert = updateActionButton("Convert & check", true);
        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cLp.setMargins(0, 0, dp(10), 0);
        row.addView(cancel, cLp);
        row.addView(convert);
        box.addView(row);

        android.app.AlertDialog d = new android.app.AlertDialog.Builder(this)
            .setView(box).setCancelable(true).create();
        d.getWindow().setBackgroundDrawable(makeDialogBg());
        portalDialog = d;

        cancel.setOnClickListener(v -> d.dismiss());
        convert.setOnClickListener(v -> {
            final java.util.ArrayList<Object[]> slots = parsePortalText(
                input.getText().toString());
            if (slots.isEmpty()) {
                status.setText("No portal slots found. Lines must be P:<portal url> "
                    + "followed by 00:1A:79 MACs.");
                return;
            }
            convert.setEnabled(false);
            convert.setTextColor(Color.parseColor("#4A5060"));
            final int cap = Math.min(slots.size(), 200);
            final java.util.concurrent.atomic.AtomicInteger done =
                new java.util.concurrent.atomic.AtomicInteger(0);
            final java.util.concurrent.atomic.AtomicInteger alive =
                new java.util.concurrent.atomic.AtomicInteger(0);
            status.setText("Checking 0/" + cap + "\u2026");
            java.util.concurrent.ExecutorService pool =
                java.util.concurrent.Executors.newFixedThreadPool(6);
            for (int i = 0; i < cap; i++) {
                final Object[] slot = slots.get(i);
                final String url = (String) slot[2];
                pool.execute(() -> {
                    boolean ok = probePortalSlot(url);
                    if (ok) alive.incrementAndGet();
                    int dn = done.incrementAndGet();
                    runOnUiThread(() -> status.setText("Checking " + dn + "/" + cap
                        + "\u2026  " + alive.get() + " alive"));
                    if (dn == cap) {
                        pool.shutdown();
                        runOnUiThread(() -> showPortalResults(d, box, slots, cap,
                            alive.get()));
                    }
                });
            }
        });
        d.show();
    }

    /** v3.33.57 - results view: every alive slot tappable, dead slots dimmed. */
    private void showPortalResults(android.app.AlertDialog d, LinearLayout box,
                                   java.util.ArrayList<Object[]> slots,
                                   int checked, int aliveCount) {
        box.removeAllViews();
        TextView h = new TextView(this);
        h.setText(aliveCount + " of " + checked + " slots alive");
        h.setTextColor(Color.parseColor("#F2F4F8"));
        h.setTextSize(17);
        h.setTypeface(null, Typeface.BOLD);
        box.addView(h);

        TextView helper = new TextView(this);
        helper.setText("Tap a live slot to add it as a playlist and load it. "
            + "Add all keeps every live slot as a source without loading.");
        helper.setTextColor(Color.parseColor("#767E92"));
        helper.setTextSize(12);
        helper.setPadding(0, dp(6), 0, dp(6));
        box.addView(helper, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        android.widget.ScrollView scroll = new android.widget.ScrollView(this);
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(list, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        box.addView(scroll, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        for (Object[] slot : slots) {
            final String mac = (String) slot[0];
            final String exp = (String) slot[1];
            final String url = (String) slot[2];
            final boolean ok = probePortalSlot(url);
            TextView rowTv = new TextView(this);
            String tail = (exp == null || exp.isEmpty())
                ? "" : ("\u00b7 until " + exp);
            rowTv.setText((ok ? "\u25CF " : "\u25CB ") + mac
                + (tail.isEmpty() ? "" : "  " + tail));
            rowTv.setTextColor(Color.parseColor(ok ? "#6FCF97" : "#5F6675"));
            rowTv.setTextSize(13);
            rowTv.setTypeface(Typeface.MONOSPACE);
            rowTv.setPadding(dp(4), dp(9), dp(4), dp(9));
            rowTv.setClickable(true);
            if (ok) {
                android.graphics.drawable.GradientDrawable rb =
                    new android.graphics.drawable.GradientDrawable();
                rb.setCornerRadius(dp(8));
                rb.setColor(Color.parseColor("#15171E"));
                rb.setStroke(dp(1), Color.parseColor("#20242F"));
                rowTv.setBackground(rb);
                rowTv.setOnClickListener(v -> usePortalSlot(url, mac));
            }
            list.addView(rowTv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }

        if (aliveCount > 0) {
            TextView addAll = updateActionButton("Add all alive (" + aliveCount + ")", true);
            LinearLayout.LayoutParams aLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            aLp.setMargins(0, dp(12), 0, 0);
            box.addView(addAll, aLp);
            addAll.setOnClickListener(v -> {
                int added = 0;
                for (Object[] slot : slots) {
                    String url = (String) slot[2];
                    if (!playlistUrls.contains(url)) {
                        playlistUrls.add(url);
                        added++;
                    }
                }
                savePlaylistSettings();
                Toast.makeText(this, added + " slots added as playlists",
                    Toast.LENGTH_SHORT).show();
                d.dismiss();
            });
        }

        TextView close = updateActionButton("Close", false);
        LinearLayout.LayoutParams clLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clLp.setMargins(0, dp(10), 0, 0);
        box.addView(close, clLp);
        close.setOnClickListener(v -> d.dismiss());
    }

    /** v3.33.57 - add (if new), activate and load one portal slot. */
    private void usePortalSlot(String url, String mac) {
        if (!playlistUrls.contains(url)) playlistUrls.add(url);
        activePlaylist = playlistUrls.size() - 1;
        savePlaylistSettings();
        if (portalDialog != null && portalDialog.isShowing()) {
            try { portalDialog.dismiss(); } catch (Exception ignored) { }
        }
        Toast.makeText(this, "Loading: " + mac, Toast.LENGTH_SHORT).show();
        new Thread(this::loadPlaylist).start();
    }

    /** v3.33.57 - cheap liveness probe for a portal slot: HTTP 200 + m3u-ish body. */
    private static boolean probePortalSlot(String url) {
        try {
            java.net.HttpURLConnection c = (java.net.HttpURLConnection)
                new java.net.URL(url).openConnection();
            c.setConnectTimeout(8000);
            c.setReadTimeout(8000);
            c.setRequestProperty("User-Agent", defaultUa());
            c.setRequestProperty("Accept", "*/*");
            if (c.getResponseCode() != 200) return false;
            java.io.InputStream in = c.getInputStream();
            byte[] buf = new byte[256];
            int n = 0, r;
            while (n < buf.length && (r = in.read(buf, n, buf.length - n)) > 0) n += r;
            in.close();
            String head = new String(buf, 0, Math.max(n, 0), StandardCharsets.UTF_8);
            String ct = c.getContentType() == null ? "" : c.getContentType().toLowerCase();
            return head.contains("#EXTM3U") || ct.contains("mpegurl");
        } catch (Exception e) {
            return false;
        }
    }

    /** v3.33.57 - parse pasted portal text: one entry per MAC. Requires P: lines. */
    private static java.util.ArrayList<Object[]> parsePortalText(String text) {
        java.util.ArrayList<Object[]> out = new java.util.ArrayList<>();
        if (text == null) return out;
        java.util.LinkedHashSet<String> seen = new java.util.LinkedHashSet<>();
        String base = null;
        java.util.regex.Pattern macP = java.util.regex.Pattern.compile(
            "^([0-9A-Fa-f]{2}(?::[0-9A-Fa-f]{2}){5})\\s*(?:\\s*[-–—]\\s*(\\d{2}\\.\\d{2}\\.\\d{4}))?");
        for (String raw : text.split("\r?\n")) {
            String line = raw.trim();
            if (line.isEmpty()) continue;
            if (line.length() >= 2
                && (line.charAt(0) == 'P' || line.charAt(0) == 'p')
                && line.charAt(1) == ':') {
                String u = line.substring(2).trim();
                if (u.startsWith("http")) base = portalBase(u);
                continue;
            }
            java.util.regex.Matcher m = macP.matcher(line);
            if (m.find() && base != null) {
                String mac = m.group(1).toUpperCase();
                String exp = m.group(2);
                String url = base + "/get.php?mac=" + mac + "&type=m3u&output=ts";
                if (seen.add(mac)) out.add(new Object[]{mac, exp, url});
            }
        }
        return out;
    }

    /** v3.33.57 - strip the /c/ portal suffix; the base answers /get.php. */
    private static String portalBase(String u) {
        u = u.trim();
        u = u.replaceFirst("/c/?$", "");
        while (u.endsWith("/")) u = u.substring(0, u.length() - 1);
        return u;
    }

    private void promptForUrl(String title, String initial, UrlCallback cb) {
        final boolean isEdit = initial != null && !initial.isEmpty();

        android.widget.LinearLayout page = new android.widget.LinearLayout(this);
        page.setOrientation(android.widget.LinearLayout.VERTICAL);
        page.setBackgroundColor(Color.parseColor("#0E0F14"));
        page.setPadding(dp(20), dp(18), dp(20), dp(16));

        TextView h = new TextView(this);
        h.setText(isEdit ? "Edit playlist" : "Add playlist");
        h.setTextColor(Color.parseColor("#F2F4F8"));
        h.setTextSize(20);
        h.setTypeface(null, Typeface.BOLD);
        h.setLetterSpacing(-0.02f);
        page.addView(h, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView helper = new TextView(this);
        helper.setText("Paste an M3U / M3U8 playlist link. The source is fetched when you tap Load.");
        helper.setTextColor(Color.parseColor("#767E92"));
        helper.setTextSize(12);
        helper.setPadding(0, dp(4), 0, dp(16));
        page.addView(helper, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView fieldLabel = new TextView(this);
        fieldLabel.setText("PLAYLIST URL");
        fieldLabel.setTextColor(Color.parseColor("#6B7280"));
        fieldLabel.setTextSize(10);
        fieldLabel.setTypeface(null, Typeface.BOLD);
        fieldLabel.setLetterSpacing(0.16f);
        fieldLabel.setPadding(dp(2), 0, 0, dp(7));
        page.addView(fieldLabel, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        final android.widget.EditText input = new android.widget.EditText(this);
        input.setText(initial);
        input.setSingleLine(false);
        input.setMaxLines(3);
        input.setTextColor(Color.parseColor("#F2F4F8"));
        input.setTextSize(13);
        input.setTypeface(Typeface.MONOSPACE);
        input.setHint("https://example.com/playlist.m3u");
        input.setHintTextColor(Color.parseColor("#4A5162"));
        input.setBackgroundColor(Color.TRANSPARENT);
        input.setPadding(dp(14), dp(12), dp(14), dp(12));




        android.widget.LinearLayout field = new android.widget.LinearLayout(this);
        field.setOrientation(android.widget.LinearLayout.VERTICAL);
        android.graphics.drawable.GradientDrawable fieldBg =
            new android.graphics.drawable.GradientDrawable();
        fieldBg.setCornerRadius(dp(12));
        fieldBg.setColor(Color.parseColor("#15171E"));
        fieldBg.setStroke(dp(1), Color.parseColor("#20242F"));
        field.setBackground(fieldBg);
        field.addView(input, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        page.addView(field, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // validation line sits directly under the field, before any action


        // validation / preview line
        final TextView hint = new TextView(this);
        hint.setText("");
        hint.setTextSize(11);
        hint.setPadding(dp(4), dp(8), 0, 0);
        hint.setTextColor(Color.parseColor("#767E92"));
        page.addView(hint, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView pasteBtn = new TextView(this);
        pasteBtn.setText("\ud83d\udccb  Paste from clipboard");
        pasteBtn.setTextColor(Color.parseColor("#8AB4F8"));
        pasteBtn.setTextSize(12);
        pasteBtn.setTypeface(null, Typeface.BOLD);
        pasteBtn.setGravity(Gravity.CENTER);
        pasteBtn.setPadding(0, dp(10), 0, dp(10));
        pasteBtn.setClickable(true);
        android.graphics.drawable.GradientDrawable pasteBg =
            new android.graphics.drawable.GradientDrawable();
        pasteBg.setCornerRadius(dp(10));
        pasteBg.setColor(Color.parseColor("#14171E"));
        pasteBg.setStroke(dp(1), Color.parseColor("#242833"));
        pasteBtn.setBackground(pasteBg);
        LinearLayout.LayoutParams pasteLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pasteLp.setMargins(0, dp(8), 0, 0);
        pasteBtn.setLayoutParams(pasteLp);
        pasteBtn.setOnClickListener(v -> {
            String clip = readClipboard();
            if (clip == null || clip.trim().isEmpty()) {
                Toast.makeText(this, "Clipboard is empty", Toast.LENGTH_SHORT).show();
                return;
            }
            input.setText(clip.trim());
            input.setSelection(input.getText().length());
        });
        page.addView(pasteBtn);

        final String[] error = { null };

        Runnable validate = () -> {
            String u = input.getText().toString().trim();
            if (u.isEmpty()) {
                hint.setText("A playlist link is required.");
                hint.setTextColor(Color.parseColor("#E88B84"));
            } else if (!u.matches("(?i)^https?://.+")) {
                hint.setText("Link must start with http:// or https://");
                hint.setTextColor(Color.parseColor("#E88B84"));
            } else {
                String host = "";
                try { host = android.net.Uri.parse(u).getHost(); } catch (Exception ignored) { }
                if (host == null || host.isEmpty()) {
                    hint.setText("That link has no host name.");
                    hint.setTextColor(Color.parseColor("#E88B84"));
                } else {
                    boolean dupe = false;
                    for (String existing : playlistUrls) {
                        if (existing != null && existing.equalsIgnoreCase(u)
                            && !(isEdit && initial.equalsIgnoreCase(u))) { dupe = true; break; }
                    }
                    if (dupe) {
                        hint.setText("Already in your list \u00b7 " + host);
                        hint.setTextColor(Color.parseColor("#E5B36A"));
                    } else {
                        boolean hasCreds = false;
                        try {
                            String info = android.net.Uri.parse(u).getUserInfo();
                            hasCreds = info != null && !info.isEmpty();
                        } catch (Exception ignored) { }
                        hint.setText(hasCreds
                            ? "\u2713  " + host + "  \u00b7  credentials detected"
                            : "\u2713  " + host);
                        hint.setTextColor(Color.parseColor("#6FCF97"));
                    }
                }
            }
        };
        validate.run();

        input.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void afterTextChanged(android.text.Editable s) { validate.run(); }
        });

        page.addView(new View(this), new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(12)));

        // actions
        android.widget.LinearLayout actions = new android.widget.LinearLayout(this);
        actions.setOrientation(android.widget.LinearLayout.HORIZONTAL);

        TextView cancelBtn = new TextView(this);
        cancelBtn.setText("Cancel");
        cancelBtn.setTextColor(Color.parseColor("#9FB4D6"));
        cancelBtn.setTextSize(13);
        cancelBtn.setTypeface(null, Typeface.BOLD);
        cancelBtn.setGravity(Gravity.CENTER);
        cancelBtn.setPadding(0, dp(13), 0, dp(13));
        cancelBtn.setClickable(true);
        android.graphics.drawable.GradientDrawable cancelBg =
            new android.graphics.drawable.GradientDrawable();
        cancelBg.setCornerRadius(dp(12));
        cancelBg.setColor(Color.parseColor("#15171E"));
        cancelBg.setStroke(dp(1), Color.parseColor("#20242F"));
        cancelBtn.setBackground(cancelBg);
        LinearLayout.LayoutParams cancelLp = new LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        cancelLp.setMargins(0, 0, dp(8), 0);
        cancelBtn.setLayoutParams(cancelLp);
        actions.addView(cancelBtn);

        TextView saveBtn = new TextView(this);
        saveBtn.setText(isEdit ? "Save changes" : "Add source");
        saveBtn.setTextColor(Color.WHITE);
        saveBtn.setTextSize(13);
        saveBtn.setTypeface(null, Typeface.BOLD);
        saveBtn.setLetterSpacing(0.06f);
        saveBtn.setGravity(Gravity.CENTER);
        saveBtn.setPadding(0, dp(13), 0, dp(13));
        saveBtn.setClickable(true);
        android.graphics.drawable.GradientDrawable saveBg =
            new android.graphics.drawable.GradientDrawable();
        saveBg.setCornerRadius(dp(12));
        saveBg.setColor(Color.parseColor("#2E6BD6"));
        saveBtn.setBackground(saveBg);
        saveBtn.setLayoutParams(new LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        actions.addView(saveBtn);

        page.addView(actions, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // v3.28.6 — "Test" lets the user check a link BEFORE it is saved: fetches the
        // playlist, counts channels, shows the verdict in the validation line. Sits
        // between clipboard and the action row so the thumb path is natural.
        TextView testBtn = new TextView(this);
        testBtn.setText("\u26a1  Test playlist");
        testBtn.setTextColor(Color.parseColor("#8AB4F8"));
        testBtn.setTextSize(12);
        testBtn.setTypeface(null, Typeface.BOLD);
        testBtn.setGravity(Gravity.CENTER);
        testBtn.setPadding(0, dp(10), 0, dp(10));
        testBtn.setClickable(true);
        android.graphics.drawable.GradientDrawable testBg =
            new android.graphics.drawable.GradientDrawable();
        testBg.setCornerRadius(dp(10));
        testBg.setColor(Color.parseColor("#14171E"));
        testBg.setStroke(dp(1), Color.parseColor("#242833"));
        testBtn.setBackground(testBg);
        LinearLayout.LayoutParams testLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        testLp.setMargins(0, dp(8), 0, 0);
        testBtn.setLayoutParams(testLp);
        testBtn.setOnClickListener(v -> {
            String u = input.getText().toString().trim();
            if (u.isEmpty() || !u.matches("(?i)^https?://.+")) {
                hint.setText("Enter a valid http(s) link first.");
                hint.setTextColor(Color.parseColor("#E88B84"));
                return;
            }
            probePlaylist(u, hint, testBtn);
        });
        page.addView(testBtn);

        final android.app.AlertDialog dialog = new android.app.AlertDialog.Builder(this)
            .setView(page)
            .create();
        dialog.getWindow();
        dialog.show();
        dialog.getWindow().setBackgroundDrawable(
            new android.graphics.drawable.ColorDrawable(Color.parseColor("#0E0F14")));
        dialog.getWindow().setSoftInputMode(
            android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE
            | android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);

        cancelBtn.setOnClickListener(v -> dialog.dismiss());
        saveBtn.setOnClickListener(v -> {
            String u = input.getText().toString().trim();
            if (u.isEmpty() || !u.matches("(?i)^https?://.+")) {
                hint.setText("Enter a valid http(s) link before saving.");
                hint.setTextColor(Color.parseColor("#E88B84"));
                return;
            }
            dialog.dismiss();
            editedUrl = u;
            cb.onUrl();
        });
    }

    /** v3.28.6 — probe a playlist link WITHOUT saving it: one background fetch, count
     *  the channels, report the verdict in the dialog. Never touches `channels`,
     *  playback or the saved source list. This is the "check availability" the add
     *  flow was missing — pasting a dead link used to be discovered only at Load. */
    private void probePlaylist(String rawUrl, TextView hint, TextView testBtn) {
        final String url = normaliseGetPhp(rawUrl);
        hint.setText("Checking…");
        hint.setTextColor(Color.parseColor("#8AB4F8"));
        testBtn.setAlpha(0.4f);
        testBtn.setClickable(false);
        new Thread(() -> {
            String verdict; boolean ok;
            try {
                HttpURLConnection conn = openWithUa(url);
                int code = conn.getResponseCode();
                if (code != 200) throw new Exception("HTTP " + code);
                BufferedReader r = new BufferedReader(
                    new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8));
                final int[] counts = new int[3];   // extinf, urls, bytes-read marker
                final StringBuilder err = new StringBuilder();
                Thread parse = new Thread(() -> {
                    try {
                        // dry-run parse into a THROWAWAY list: same parser, zero side effects
                        java.util.ArrayList<Channel> tmp = new java.util.ArrayList<>();
                        parseM3UInto(r, tmp, url);
                        counts[0] = tmp.size();
                    } catch (Exception ex) {
                        err.append(ex.getMessage() == null ? ex.toString() : ex.getMessage());
                    }
                });
                parse.start();
                try { parse.join(30000); } catch (InterruptedException ignored) { }
                try { r.close(); } catch (Exception ignored) { }
                if (parse.isAlive()) throw new Exception("timeout after 30s");
                if (err.length() > 0) throw new Exception(err.toString());
                if (counts[0] == 0) throw new Exception("no channels found — not an M3U playlist");
                ok = true;
                verdict = "\u2713  " + counts[0] + " channels available";
                String host = "";
                try { host = android.net.Uri.parse(url).getHost(); } catch (Exception ignored) { }
                if (!host.isEmpty()) verdict += "  \u00b7  " + host;
            } catch (Exception ex) {
                ok = false;
                verdict = "\u2717  " + ex.getMessage();
            }
            final String v = verdict; final boolean okF = ok;
            runOnUiThread(() -> {
                hint.setText(v);
                hint.setTextColor(Color.parseColor(okF ? "#6FCF97" : "#E88B84"));
                testBtn.setAlpha(1f);
                testBtn.setClickable(true);
            });
        }).start();
    }

    /** v3.28.6 — parseM3U variant that fills a CALLER-OWNED list instead of the global
     *  `channels`. The real parser is refactored to delegate here so both paths stay
     *  in lockstep (same ClearKey/UA/referrer attribute handling). */
    private void parseM3UInto(BufferedReader r, java.util.ArrayList<Channel> sink, String sourceUrl) throws Exception {
        // The production parser writes into `channels` + UI counters. Rather than
        // duplicating it (and drifting), the probe parses with the SAME rules but a
        // minimal subset: name + URL pairs. That is enough to count availability.
        String line;
        String meta = null;
        while ((line = r.readLine()) != null) {
            String s = line.trim();
            if (s.isEmpty()) continue;
            if (s.startsWith("#EXTINF")) {
                meta = s;
                continue;
            }
            if (s.startsWith("#")) continue;   // KODIPROP / EXTVLCOPT etc — skip like the real parser
            if (meta == null) continue;        // URL before any EXTINF — ignore like the real parser
            String name = meta.contains(",") ? meta.substring(meta.lastIndexOf(',') + 1).trim() : "";
            if (name.isEmpty()) name = "(no name)";
            Channel c = new Channel();
            c.name = name;
            c.url = s;
            sink.add(c);
            meta = null;
            if (sink.size() >= 50000) break;   // sanity cap
        }
        if (sink.isEmpty()) throw new Exception("no channels found — not an M3U playlist");
    }

    /** Preset User-Agent strings offered in Settings. Custom entry is still available. */
    private static final String[][] UA_PRESETS = {
        // --- verified: version + hash pairs observed in the wild ---
        { "Default (OTT Navigator 1.7.5.1)", "" },   // value filled at runtime by defaultUa()
        { "Emperor TV", "EmperorTV/1.0 (Android; CloudStream-Compatible-Repo-Engine)" },

        // --- OTT Navigator 1.7.7.1 (UA built by h92.e in the official 1.7.7.1 APK: name/version (Linux;Android <rel>; <hash>) ExoPlayerLib/2.15.1;
        //     the hash comes from the per-install default, so only no-hash presets are listed here) ---
        { "OTT Navigator 1.7.7.1 · A11 (no hash)", "OTT Navigator/1.7.7.1 (Linux;Android 11) ExoPlayerLib/2.15.1" },
        { "OTT Navigator 1.7.7.1 (bare)", "OTT Navigator/1.7.7.1" },

        // --- OTT Navigator 1.7.5.1 (hashes verified on real installs) ---
        { "OTT Navigator 1.7.5.1 · A9 (15dquin)", "OTT Navigator/1.7.5.1 (Linux;Android 9; 15dquin) ExoPlayerLib/2.15.1" },
        { "OTT Navigator 1.7.5.1 · A9 (1k1con5)", "OTT Navigator/1.7.5.1 (Linux;Android 9; 1k1con5) ExoPlayerLib/2.15.1" },
        { "OTT Navigator 1.7.5.1 · A9 (1h4hq1q)", "OTT Navigator/1.7.5.1 (Linux;Android 9; 1h4hq1q) ExoPlayerLib/2.15.1" },
        { "OTT Navigator 1.7.5.1 · A11 (ckfq9k)", "OTT Navigator/1.7.5.1 (Linux;Android 11; ckfq9k) ExoPlayerLib/2.15.1" },
        { "OTT Navigator 1.7.5.1 · A11 (uooupr)", "OTT Navigator/1.7.5.1 (Linux;Android 11; uooupr) ExoPlayerLib/2.15.1" },
        { "OTT Navigator 1.7.5.1 · A11 (yflygx)", "OTT Navigator/1.7.5.1 (Linux;Android 11; yflygx) ExoPlayerLib/2.15.1" },
        { "OTT Navigator 1.7.5.1 (no hash)", "OTT Navigator/1.7.5.1 (Linux;Android 11) ExoPlayerLib/2.15.1" },
        // v3.18.4 — the real apps emit "Linux; Android" (with a space) in the UA
        // template: "%s/%s (Linux; Android %s; %s) ". Proven from the 1.7.5.1 APK.
        { "OTT Navigator 1.7.5.1 · spaced (ckfq9k)", "OTT Navigator/1.7.5.1 (Linux; Android 11; ckfq9k) ExoPlayerLib/2.15.1" },
        { "OTT Navigator 1.7.5.1 · spaced (uooupr)", "OTT Navigator/1.7.5.1 (Linux; Android 11; uooupr) ExoPlayerLib/2.15.1" },
        { "OTT Navigator 1.7.5.1 · spaced (15dquin)", "OTT Navigator/1.7.5.1 (Linux; Android 9; 15dquin) ExoPlayerLib/2.15.1" },
        { "OTT Navigator 1.7.5.1 · spaced (no hash)", "OTT Navigator/1.7.5.1 (Linux; Android 11) ExoPlayerLib/2.15.1" },
        { "OTT Navigator 1.7.5.1 (bare)", "OTT Navigator/1.7.5.1" },

        // --- older versions, hashes verified ---
        { "OTT Navigator 1.7.4.1 · A14 (1krm68b)", "OTT Navigator/1.7.4.1 (Linux;Android 14; 1krm68b) ExoPlayerLib/2.15.1" },
        { "OTT Navigator 1.7.3.3 · A11 (dfy0qo)", "OTT Navigator/1.7.3.3 (Linux;Android 11; dfy0qo) ExoPlayerLib/2.15.1" },
        { "OTT Navigator 1.6.9.4 · A14 (5z44r7)", "OTT Navigator/1.6.9.4 (Linux;Android 14; 5z44r7) ExoPlayerLib/2.15.1" },
        { "OTTNavigator 1.7.1.6 · A15", "OTTNavigator/1.7.1.6 (Linux;Android 15.0.0;) ExoPlayerLib/2.19.1" },
        { "OTT Navigator (no space)", "OTTNavigator/1.7.5.1 (Linux;Android 11) ExoPlayerLib/2.15.1" },

        // --- OTT Player 1.7.7.1 (format read from the official 1.7.7.1 APK: name/version (Linux;Android <rel>; <hash>) ExoPlayerLib/2.15.1) ---
        { "OTT Player 1.7.7.1 · A11 (no hash)", "OTT Player/1.7.7.1 (Linux;Android 11) ExoPlayerLib/2.15.1" },
        { "OTT Player 1.7.7.1 (bare)", "OTT Player/1.7.7.1" },

        // --- OTT Player (hashes verified) ---
        { "OTT Player 1.7.3.1 · A14 (mphvxm)", "OTT Player/1.7.3.1 (Linux;Android 14; mphvxm) ExoPlayerLib/2.15.1" },
        { "OTT Player 1.7.3.1 · A11 (ckfq9k)", "OTT Player/1.7.3.1 (Linux;Android 11; ckfq9k) ExoPlayerLib/2.15.1" },
        { "OTT Player 1.7.3.1 (no hash)", "OTT Player/1.7.3.1 (Linux;Android 11) ExoPlayerLib/2.15.1" },
        { "OTT Player 1.7.3.1 (bare)", "OTT Player/1.7.3.1" },

        // --- device presets (from real playlist #EXTVLCOPT values) ---
        { "UltraBox Android TV", "Mozilla/5.0 (Linux; Android 13; UltraBox Build/TP1A.220624.014; wv) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/136.0.7103.61 Mobile Safari/537.36" },
        { "Google TV Streamer", "Mozilla/5.0 (Linux; Android 14; Google TV Streamer Build/UTT3.240625.001.K5; wv) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/130.0.6723.60 Mobile Safari/537.36" },
        { "AndroidTV generic", "Mozilla/5.0 (Linux; Android 13; AndroidTV Build/V3.2025; wv) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/136.0.7103.61 Mobile Safari/537.36" },
        { "Philips Google TV", "Mozilla/5.0 (Linux; Android 11; Philips Google TV TA7 Build/RTM5.220609.199; wv) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/138.0.7204.179 Mobile Safari/537.36" },
        { "MiTV", "Mozilla/5.0 (Linux; Android 10; MiTV-AXSO0 Build/QTZCS200912.005) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/92.0.4515.159 Safari/537.36" },
        { "Huawei (HBP-LX9)", "Mozilla/5.0 (Linux; Android 12; HBP-LX9 Build/HUAWEIHBP-L29; wv) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/99.0.4844.88 Mobile Safari/537.36" },
        { "Android phone (CPH1819)", "Mozilla/5.0 (Linux; Android 10; CPH1819 Build/QP1A.190711.020; wv) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/135.0.7049.99 Mobile Safari/537.36" },
        { "iPhone Safari", "Mozilla/5.0 (iPhone; CPU iPhone OS 13_2_3 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/13.0.3 Mobile/15E148 Safari/604.1" },
        { "Dalvik/2.1.0", "Dalvik/2.1.0" },
        { "android-R+", "android-R+" },
    };

    /**
     * v3.15.5 — map the stored User-Agent to its preset label so the Settings row
     * reads "User agent · OTT Navigator 1.7.5.1 · A11 (ckfq9k)" instead of a wall of text.
     */
    private String friendlyUaName(String stored) {
        String v = (stored == null) ? "" : stored.trim();
        String effective = v.isEmpty() ? defaultUa() : v;
        if (v.isEmpty() || effective.equalsIgnoreCase(defaultUa())) {
            return defaultUaLabel() + "  (default)";
        }
        for (String[] p : UA_PRESETS) {
            if (p[1].equalsIgnoreCase(effective)) {
                return p[0];
            }
        }
        // a custom value the user typed
        String compact = effective.length() > 40 ? effective.substring(0, 40) + "\u2026" : effective;
        return compact;
    }

    /**
     * v3.15.4 — user-agent picker. 30 presets do not fit an AlertDialog item list
     * (it cannot scroll past ~8 rows), so this is a titled ListView with section
     * headers and a scrollbar. The active agent is ticked.
     */
    private void promptForUserAgent() {
        String cur = prefs.getString(KEY_UA, "");
        final String curVal = (cur == null) ? "" : cur.trim();
        String shown = curVal.isEmpty() ? defaultUa() : curVal;

        // rows: headers + presets + actions
        java.util.List<String> rows = new java.util.ArrayList<>();
        java.util.List<String> values = new java.util.ArrayList<>();
        java.util.List<Boolean> isHeader = new java.util.ArrayList<>();

        String lastGroup = "";
        for (String[] p : UA_PRESETS) {
            String name = p[0];
            String group;
            if (name.startsWith("OTT Navigator") || name.startsWith("OTTNavigator")) group = "OTT NAVIGATOR";
            else if (name.startsWith("OTT Player")) group = "OTT PLAYER";
            else if (name.startsWith("Emperor")) group = "EMPEROR";
            else if (name.startsWith("Default")) group = "DEFAULT";
            else group = "DEVICE PRESETS";
            if (!group.equals(lastGroup)) {
                rows.add(group); values.add(null); isHeader.add(true);
                lastGroup = group;
            }
            String pv = name.startsWith("Default") ? defaultUa() : p[1];
            boolean active = pv.equalsIgnoreCase(shown);
            rows.add((active ? "\u2713  " : "     ") + (name.startsWith("Default") ? defaultUaLabel() : name));
            values.add(pv);
            isHeader.add(false);
        }

        rows.add(""); values.add(null); isHeader.add(true);
        rows.add("\u270e  Custom (type your own)\u2026"); values.add(null); isHeader.add(false);
        if (!curVal.isEmpty()) {
            rows.add("\u21ba  Reset to default"); values.add(""); isHeader.add(false);
        }

        final android.widget.ListView list = new android.widget.ListView(this);
        final java.util.List<String> fRows = rows;
        final java.util.List<Boolean> fHeader = isHeader;
        final String fShown = shown;

        android.widget.BaseAdapter adapter = new android.widget.BaseAdapter() {
            @Override public int getCount() { return fRows.size(); }
            @Override public Object getItem(int i) { return fRows.get(i); }
            @Override public long getItemId(int i) { return i; }
            @Override public boolean areAllItemsEnabled() { return false; }
            @Override public boolean isEnabled(int i) { return !fHeader.get(i); }
            @Override public View getView(int i, View convert, ViewGroup parent) {
                TextView tv = convert instanceof TextView ? (TextView) convert : new TextView(MainActivity.this);
                String text = fRows.get(i);
                boolean header = fHeader.get(i);
                tv.setText(text);
                tv.setTextSize(header ? 10 : 13);
                tv.setTypeface(null, header ? Typeface.BOLD : Typeface.NORMAL);
                tv.setLetterSpacing(header ? 0.14f : 0f);
                tv.setTextColor(Color.parseColor(header ? "#5F6675" : "#E4E8F0"));
                tv.setPadding(dp(20), dp(header ? 14 : 12), dp(20), dp(header ? 6 : 12));
                tv.setBackgroundColor(Color.parseColor("#0E0F14"));
                return tv;
            }
        };
        list.setAdapter(adapter);
        list.setBackgroundColor(Color.parseColor("#0E0F14"));
        list.setDivider(null);
        list.setDividerHeight(0);
        list.setPadding(0, dp(4), 0, dp(4));
        list.setVerticalScrollBarEnabled(true);

        final android.app.AlertDialog dlg = new android.app.AlertDialog.Builder(this)
            .setTitle("HTTP User-Agent")
            .setView(list)
            .setNegativeButton("Cancel", null)
            .create();
        dlg.show();
        dlg.getWindow().setBackgroundDrawable(
            new android.graphics.drawable.ColorDrawable(Color.parseColor("#0E0F14")));
        dlg.getWindow().setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(520));

        list.setOnItemClickListener((parent, v, position, id) -> {
            if (fHeader.get(position)) return;
            dlg.dismiss();
            String v2 = values.get(position);
            if (v2 == null) {
                promptForUserAgentManual(curVal);
            } else if (v2.isEmpty() || v2.equals(defaultUa())) {
                prefs.edit().remove(KEY_UA).apply();
                if (settingsDialog != null) settingsDialog.dismiss();
                showPlaylistSettingsInner();
                Toast.makeText(this, "User-Agent reset to default", Toast.LENGTH_SHORT).show();
            } else {
                prefs.edit().putString(KEY_UA, v2).apply();
                if (settingsDialog != null) settingsDialog.dismiss();
                showPlaylistSettingsInner();
                Toast.makeText(this, "User-Agent saved. Reload the playlist.", Toast.LENGTH_SHORT).show();
            }
        });
    }

    /** The original free-text User-Agent dialog, unchanged, reached via "Custom". */
    private void promptForUserAgentManual(String curVal) {
        final android.widget.EditText input = new android.widget.EditText(this);
        input.setText(curVal == null ? "" : curVal);
        input.setTextColor(Color.WHITE);
        input.setTextSize(12);
        input.setTypeface(Typeface.MONOSPACE);
        input.setSingleLine(false);
        input.setMaxLines(3);
        input.setHint("Kosongkan = guna default");
        input.setPadding(dp(16), dp(12), dp(16), dp(12));
        new android.app.AlertDialog.Builder(this)
            .setTitle("HTTP User-Agent — Custom")
            .setView(input)
            .setPositiveButton("Simpan", (d, w) -> {
                prefs.edit().putString(KEY_UA, input.getText().toString().trim()).apply();
                if (settingsDialog != null) settingsDialog.dismiss();
                showPlaylistSettingsInner();
                Toast.makeText(this, "User-Agent disimpan. Load semula playlist.", Toast.LENGTH_SHORT).show();
            })
            .setNeutralButton("Reset default", (d, w) -> {
                prefs.edit().remove(KEY_UA).apply();
                if (settingsDialog != null) settingsDialog.dismiss();
                showPlaylistSettingsInner();
                Toast.makeText(this, "User-Agent reset ke default", Toast.LENGTH_SHORT).show();
            })
            .setNegativeButton("Batal", null)
            .show();
    }

    // ---------- playlist backup / restore ----------

    private String buildBackupJson() {
        try {
            org.json.JSONArray arr = new org.json.JSONArray();
            for (String u : playlistUrls) arr.put(u);
            return new org.json.JSONObject()
                .put("v", 1)
                .put("active", activePlaylist)
                .put("ua", prefs.getString(KEY_UA, "") == null ? "" : prefs.getString(KEY_UA, ""))
                .put("urls", arr)
                .toString(2);
        } catch (Exception e) {
            return "{}";
        }
    }

    /** v3.29.3 — the Backup & restore ENTRY, rebuilt as a page. It used to be a
     *  two-item AlertDialog list: no explanation of what is saved, no way to tell the
     *  two actions apart at a glance. Each action is now a card with its own icon,
     *  tint and one-line description, matching the rest of the settings surface. */
    private void showBackupRestorePage() {
        final android.app.AlertDialog[] holder = new android.app.AlertDialog[1];

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(18), dp(20), dp(16));

        TextView title = new TextView(this);
        title.setText("Backup & restore");
        title.setTextColor(Color.parseColor("#F2F4F8"));
        title.setTextSize(19);
        title.setTypeface(null, Typeface.BOLD);
        title.setLetterSpacing(-0.01f);
        box.addView(title);

        TextView sub = new TextView(this);
        sub.setText("Your sources, the active one and the custom user agent, in a single code.");
        sub.setTextColor(Color.parseColor("#9AA3B2"));
        sub.setTextSize(12);
        sub.setLineSpacing(dp(2), 1f);
        sub.setPadding(0, dp(6), 0, dp(16));
        box.addView(sub);

        box.addView(backupOptionCard(VectorIcon.Icon.ARROW_UP, "#8AB4F8",
            "Backup playlists",
            playlistUrls.size() + " source" + (playlistUrls.size() == 1 ? "" : "s")
                + " · copy or share the code",
            () -> { if (holder[0] != null) holder[0].dismiss(); showBackupSheet(); }));

        View gap = new View(this);
        gap.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(10)));
        box.addView(gap);

        box.addView(backupOptionCard(VectorIcon.Icon.ARROW_DOWN, "#6FCF97",
            "Restore playlists",
            "Replace this device's list from a backup code",
            () -> { if (holder[0] != null) holder[0].dismiss(); showRestoreSheet(); }));

        TextView note = new TextView(this);
        note.setText("Restore replaces the current list. Your channels and learned profiles are not touched.");
        note.setTextColor(Color.parseColor("#6B7280"));
        note.setTextSize(11);
        note.setLineSpacing(dp(2), 1f);
        note.setPadding(0, dp(16), 0, 0);
        box.addView(note);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.END);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLp.setMargins(0, dp(18), 0, 0);
        TextView close = updateActionButton("Close", false);
        row.addView(close, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        box.addView(row, rowLp);

        holder[0] = new android.app.AlertDialog.Builder(this).setView(box).setCancelable(true).create();
        close.setOnClickListener(v -> holder[0].dismiss());
        holder[0].getWindow().setBackgroundDrawable(makeDialogBg());
        holder[0].show();
    }

    /** v3.29.3 — one tappable option in the Backup & restore page. */
    private View backupOptionCard(VectorIcon.Icon icon, String tintHex, String titleText,
                                  String descText, final Runnable onTap) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setPadding(dp(16), dp(14), dp(14), dp(14));
        card.setClickable(true);
        android.graphics.drawable.GradientDrawable bg =
            new android.graphics.drawable.GradientDrawable();
        bg.setCornerRadius(dp(14));
        bg.setColor(Color.parseColor("#15171E"));
        bg.setStroke(dp(1), Color.parseColor("#242833"));
        card.setBackground(bg);

        VectorIcon glyph = new VectorIcon(icon);
        glyph.setTint(Color.parseColor(tintHex));
        android.widget.ImageView iv = new android.widget.ImageView(this);
        iv.setImageDrawable(glyph);
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(dp(24), dp(24));
        ilp.setMarginEnd(dp(14));
        iv.setLayoutParams(ilp);
        card.addView(iv);

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView t = new TextView(this);
        t.setText(titleText);
        t.setTextColor(Color.parseColor("#F2F4F8"));
        t.setTextSize(14);
        t.setTypeface(null, Typeface.BOLD);
        texts.addView(t);
        TextView d = new TextView(this);
        d.setText(descText);
        d.setTextColor(Color.parseColor("#8B93A7"));
        d.setTextSize(11);
        d.setPadding(0, dp(3), 0, 0);
        texts.addView(d);
        card.addView(texts, new LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        card.setOnClickListener(v -> onTap.run());
        return card;
    }

    /** v3.29.3 — backup sheet: the code lives in a bordered mono panel with its size
     *  stated up front, so it is obvious what is being copied before you copy it. */
    private void showBackupSheet() {
        final String json = buildBackupJson();

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(18), dp(20), dp(16));

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        VectorIcon glyph = new VectorIcon(VectorIcon.Icon.ARROW_UP);
        glyph.setTint(Color.parseColor("#8AB4F8"));
        android.widget.ImageView iv = new android.widget.ImageView(this);
        iv.setImageDrawable(glyph);
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(dp(26), dp(26));
        ilp.setMarginEnd(dp(12));
        iv.setLayoutParams(ilp);
        head.addView(iv);
        TextView title = new TextView(this);
        title.setText("Backup playlists");
        title.setTextColor(Color.parseColor("#F2F4F8"));
        title.setTextSize(18);
        title.setTypeface(null, Typeface.BOLD);
        head.addView(title);
        box.addView(head);

        TextView sub = new TextView(this);
        sub.setText(playlistUrls.size() + " source" + (playlistUrls.size() == 1 ? "" : "s")
            + "  ·  " + json.length() + " characters  ·  keep it somewhere safe");
        sub.setTextColor(Color.parseColor("#8B93A7"));
        sub.setTextSize(11);
        sub.setPadding(0, dp(8), 0, dp(12));
        box.addView(sub);

        android.widget.ScrollView sc = new android.widget.ScrollView(this);
        android.graphics.drawable.GradientDrawable cardBg =
            new android.graphics.drawable.GradientDrawable();
        cardBg.setCornerRadius(dp(10));
        cardBg.setColor(Color.parseColor("#101218"));
        cardBg.setStroke(dp(1), Color.parseColor("#1E222C"));
        sc.setBackground(cardBg);
        sc.setPadding(dp(12), dp(10), dp(12), dp(10));

        TextView code = new TextView(this);
        code.setText(json);
        code.setTextColor(Color.parseColor("#8AB4F8"));
        code.setTextSize(10.5f);
        code.setTypeface(Typeface.MONOSPACE);
        code.setTextIsSelectable(true);
        code.setLineSpacing(dp(2), 1f);
        sc.addView(code);
        LinearLayout.LayoutParams scLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(190));
        box.addView(sc, scLp);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.END);
        TextView copy = updateActionButton("Copy code", true);
        TextView share = updateActionButton("Share", false);
        LinearLayout.LayoutParams shareLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        shareLp.setMargins(0, 0, dp(10), 0);
        row.addView(share, shareLp);
        row.addView(copy);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLp.setMargins(0, dp(16), 0, 0);
        box.addView(row, rowLp);

        final android.app.AlertDialog d =
            new android.app.AlertDialog.Builder(this).setView(box).setCancelable(true).create();
        copy.setOnClickListener(v -> {
            try {
                android.content.ClipboardManager cm =
                    (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                cm.setPrimaryClip(android.content.ClipData.newPlainText("mytv_backup", json));
                Toast.makeText(this, "Backup code copied", Toast.LENGTH_SHORT).show();
            } catch (Exception e) {
                Toast.makeText(this, "Could not copy", Toast.LENGTH_SHORT).show();
            }
        });
        share.setOnClickListener(v -> {
            try {
                android.content.Intent it = new android.content.Intent(android.content.Intent.ACTION_SEND);
                it.setType("text/plain");
                it.putExtra(android.content.Intent.EXTRA_TEXT, json);
                startActivity(android.content.Intent.createChooser(it, "Backup MyTV IPTV"));
            } catch (Exception e) {
                Toast.makeText(this, "Could not share", Toast.LENGTH_SHORT).show();
            }
        });
        d.getWindow().setBackgroundDrawable(makeDialogBg());
        d.show();
    }

    /** v3.29.3 — restore sheet: the pasted code is validated as you type (source count
     *  or a specific error), so "Restore" is never a blind tap. */
    private void showRestoreSheet() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(18), dp(20), dp(16));

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        VectorIcon glyph = new VectorIcon(VectorIcon.Icon.ARROW_DOWN);
        glyph.setTint(Color.parseColor("#6FCF97"));
        android.widget.ImageView iv = new android.widget.ImageView(this);
        iv.setImageDrawable(glyph);
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(dp(26), dp(26));
        ilp.setMarginEnd(dp(12));
        iv.setLayoutParams(ilp);
        head.addView(iv);
        TextView title = new TextView(this);
        title.setText("Restore playlists");
        title.setTextColor(Color.parseColor("#F2F4F8"));
        title.setTextSize(18);
        title.setTypeface(null, Typeface.BOLD);
        head.addView(title);
        box.addView(head);

        TextView sub = new TextView(this);
        sub.setText("Paste a backup code. The sources on this device are replaced.");
        sub.setTextColor(Color.parseColor("#8B93A7"));
        sub.setTextSize(11);
        sub.setPadding(0, dp(8), 0, dp(12));
        box.addView(sub);

        final android.widget.EditText input = new android.widget.EditText(this);
        input.setHint("{\"v\":1,\"urls\":[…]      or one URL per line");
        input.setTextColor(Color.parseColor("#F2F4F8"));
        input.setHintTextColor(Color.parseColor("#4A5162"));
        input.setTextSize(11);
        input.setTypeface(Typeface.MONOSPACE);
        input.setMinLines(4);
        input.setGravity(Gravity.TOP);
        input.setPadding(dp(12), dp(10), dp(12), dp(10));
        android.graphics.drawable.GradientDrawable inBg =
            new android.graphics.drawable.GradientDrawable();
        inBg.setCornerRadius(dp(10));
        inBg.setColor(Color.parseColor("#101218"));
        inBg.setStroke(dp(1), Color.parseColor("#1E222C"));
        input.setBackground(inBg);
        box.addView(input, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(120)));

        final TextView status = new TextView(this);
        status.setText("Waiting for a backup code");
        status.setTextColor(Color.parseColor("#6B7280"));
        status.setTextSize(11);
        status.setPadding(0, dp(10), 0, 0);
        box.addView(status);

        final TextView paste = updateActionButton("Paste from clipboard", false);
        LinearLayout.LayoutParams pasteLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pasteLp.setMargins(0, dp(12), 0, 0);
        box.addView(paste, pasteLp);
        paste.setOnClickListener(v -> {
            try {
                android.content.ClipboardManager cm =
                    (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                android.content.ClipData clip = cm.getPrimaryClip();
                if (clip != null && clip.getItemCount() > 0) {
                    CharSequence t = clip.getItemAt(0).getText();
                    if (t != null) input.setText(t);
                }
            } catch (Exception e) {
                Toast.makeText(this, "Clipboard is empty", Toast.LENGTH_SHORT).show();
            }
        });

        input.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void afterTextChanged(android.text.Editable s) {
                String raw = s == null ? "" : s.toString();
                if (raw.trim().isEmpty()) {
                    status.setText("Waiting for a backup code");
                    status.setTextColor(Color.parseColor("#6B7280"));
                    return;
                }
                java.util.ArrayList<String> got = parseBackupSources(raw);
                if (got.isEmpty()) {
                    status.setText("\u2717  Not a valid backup code");
                    status.setTextColor(Color.parseColor("#E88B84"));
                } else {
                    status.setText("\u2713  " + got.size() + " source"
                        + (got.size() == 1 ? "" : "s") + " ready to restore");
                    status.setTextColor(Color.parseColor("#6FCF97"));
                }
            }
        });

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.END);
        final TextView cancel = updateActionButton("Cancel", false);
        final TextView restore = updateActionButton("Restore", true);
        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cLp.setMargins(0, 0, dp(10), 0);
        row.addView(cancel, cLp);
        row.addView(restore);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLp.setMargins(0, dp(16), 0, 0);
        box.addView(row, rowLp);

        final android.app.AlertDialog d =
            new android.app.AlertDialog.Builder(this).setView(box).setCancelable(true).create();
        cancel.setOnClickListener(v -> d.dismiss());
        restore.setOnClickListener(v -> {
            String raw = input.getText().toString();
            if (parseBackupSources(raw).isEmpty()) {
                status.setText("\u2717  Nothing to restore — paste a valid code first");
                status.setTextColor(Color.parseColor("#E88B84"));
                return;
            }
            d.dismiss();
            applyRestore(raw);
        });
        d.getWindow().setBackgroundDrawable(makeDialogBg());
        d.show();
    }

    /** v3.29.3 — parse a backup code into the list of source URLs it contains, using the
     *  same rules as applyRestore (JSON first, newline list as fallback). Shared by the
     *  live validation in the restore sheet so the preview can never disagree with the
     *  result. Xtream accounts (xtream://) are kept — the old filter dropped them. */
    private java.util.ArrayList<String> parseBackupSources(String raw) {
        java.util.ArrayList<String> urls = new java.util.ArrayList<>();
        if (raw == null) return urls;
        try {
            org.json.JSONObject obj = new org.json.JSONObject(raw.trim());
            org.json.JSONArray arr = obj.getJSONArray("urls");
            for (int i = 0; i < arr.length(); i++) {
                String u = arr.getString(i).trim();
                if (!u.isEmpty()) urls.add(u);
            }
        } catch (Exception notJson) {
            for (String u : raw.split("\n")) {
                u = u.trim();
                if (!u.isEmpty()) urls.add(u);
            }
        }
        java.util.LinkedHashSet<String> clean = new java.util.LinkedHashSet<>();
        for (String u : urls) {
            if (u.startsWith("http://") || u.startsWith("https://") || u.startsWith("xtream://")
                || u.startsWith("xtreams://")) clean.add(u);
        }
        return new java.util.ArrayList<>(clean);
    }

    private void applyRestore(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            Toast.makeText(this, "Backup code kosong", Toast.LENGTH_SHORT).show();
            return;
        }
        java.util.ArrayList<String> urls = new java.util.ArrayList<>();
        int active = 0;
        try {
            org.json.JSONObject obj = new org.json.JSONObject(raw.trim());
            org.json.JSONArray arr = obj.getJSONArray("urls");
            for (int i = 0; i < arr.length(); i++) {
                String u = arr.getString(i).trim();
                if (!u.isEmpty()) urls.add(u);
            }
            active = obj.optInt("active", 0);
            String ua = obj.optString("ua", "");
            prefs.edit().putString(KEY_UA, ua == null ? "" : ua.trim()).apply();
        } catch (Exception notJson) {
            // fallback: raw newline-separated list of URLs
            for (String u : raw.split("\\n")) {
                u = u.trim();
                if (!u.isEmpty()) urls.add(u);
            }
        }
        // validate: keep http(s) AND Xtream pseudo-URLs — the old filter silently
        // dropped every Xtream account on restore, so a backup taken with one source
        // restored as an empty list. Dedupe preserving order.
        java.util.LinkedHashSet<String> clean = new java.util.LinkedHashSet<>();
        for (String u : urls) {
            if (u.startsWith("http://") || u.startsWith("https://")
                || u.startsWith("xtream://") || u.startsWith("xtreams://")) clean.add(u);
        }
        if (clean.isEmpty()) {
            Toast.makeText(this, "Backup code tidak sah (tiada URL)", Toast.LENGTH_LONG).show();
            return;
        }
        playlistUrls.clear();
        playlistUrls.addAll(clean);
        if (active < 0 || active >= playlistUrls.size()) active = 0;
        activePlaylist = active;
        savePlaylistSettings();
        Toast.makeText(this, "Restore ok: " + playlistUrls.size() + " playlist. Tekan LOAD SELECTED.", Toast.LENGTH_LONG).show();
        showPlaylistSettingsInner();
    }

    // ---------- playlist loading ----------

    /** Open url with the active UA re-sent on EVERY redirect hop (HttpURLConnection can drop
     *  headers across redirects; providers gate on UA, so we follow hops manually). */
    /**
     * v3.16.4 — add HTTP Basic credentials when the URL carries userinfo
     * (https://user:pass@host/...). Java's HttpURLConnection silently DROPS the
     * userinfo part of a URL and sends no Authorization header, so such playlists
     * returned 401. The credentials are lifted out and sent as a header instead.
     */
    private static void applyBasicAuth(HttpURLConnection conn, String url) {
        try {
            java.net.URI u = java.net.URI.create(url.replace(" ", "%20"));
            String info = u.getUserInfo();
            if (info == null || info.isEmpty()) return;
            String decoded = java.net.URLDecoder.decode(info, "UTF-8");
            // the header must not be stripped when the URI is rebuilt
            String b64 = android.util.Base64.encodeToString(
                decoded.getBytes("UTF-8"), android.util.Base64.NO_WRAP);
            conn.setRequestProperty("Authorization", "Basic " + b64);
        } catch (Exception ignored) { }
    }

    /** Strip userinfo from a URL before handing it to URL/URI (Java would drop it anyway). */
    private static String stripUserInfo(String url) {
        try {
            java.net.URI u = java.net.URI.create(url.replace(" ", "%20"));
            if (u.getUserInfo() == null) return url;
            String rebuilt = new java.net.URI(u.getScheme(), null, u.getHost(), u.getPort(),
                u.getPath(), u.getQuery(), u.getFragment()).toString();
            return rebuilt;
        } catch (Exception e) {
            return url;
        }
    }

    private HttpURLConnection openWithUa(String url) throws Exception {
        return openWithUa(url, null);
    }

    /** v3.33.21 — uaOverride (per-provider UA) wins; null = this URL's own or global. */
    private HttpURLConnection openWithUa(String url, String uaOverride) throws Exception {
        String ua = uaOverride != null ? uaOverride : uaForSource(url);
        if (ua == null) ua = activeUa();
        final String authUrl = url;               // keep the original for credentials
        String digestAuth = null;                 // v3.33.21 — one Digest upgrade attempt
        for (int hop = 0; hop < 6; hop++) {
            HttpURLConnection conn = (HttpURLConnection) new URL(stripUserInfo(url)).openConnection();
            conn.setConnectTimeout(20000);
            conn.setReadTimeout(30000);
            conn.setInstanceFollowRedirects(false);
            conn.setRequestProperty("User-Agent", ua);
            conn.setRequestProperty("Accept", "*/*");
            conn.setRequestProperty("Accept-Encoding", "identity");
            applyBasicAuth(conn, hop == 0 ? authUrl : url);
            if (digestAuth != null) conn.setRequestProperty("Authorization", digestAuth);
            int code = conn.getResponseCode();
            if (code == 401 && digestAuth == null) {
                // A server answering 401 with a Digest challenge (Tvheadend pattern)
                // gets the computed response once, using the login already in the URL.
                String chal = conn.getHeaderField("WWW-Authenticate");
                java.net.URI au = java.net.URI.create(authUrl.replace(" ", "%20"));
                String ui = au.getUserInfo();
                if (chal != null && chal.regionMatches(true, 0, "Digest", 0, 6)
                        && ui != null && ui.contains(":")) {
                    try {
                        String dUser = java.net.URLDecoder.decode(ui.substring(0, ui.indexOf(':')), "UTF-8");
                        String dPass = java.net.URLDecoder.decode(ui.substring(ui.indexOf(':') + 1), "UTF-8");
                        java.net.URI ru = java.net.URI.create(url.replace(" ", "%20"));
                        String dUri = (ru.getRawPath() == null ? "/" : ru.getRawPath())
                            + (ru.getRawQuery() != null ? "?" + ru.getRawQuery() : "");
                        String resp = digestResponse(chal, "GET", dUri, dUser, dPass);
                        conn.disconnect();
                        if (resp != null) {
                            digestAuth = resp;
                            hop--;
                            continue;
                        }
                    } catch (Exception ignored) { }
                }
            }
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                String loc = conn.getHeaderField("Location");
                conn.disconnect();
                if (loc == null || loc.trim().isEmpty())
                    throw new Exception("Redirect tanpa Location");
                loc = loc.trim().replace(" ", "%20");
                url = new java.net.URI(url).resolve(java.net.URI.create(loc)).toString();
                continue;
            }
            return conn;
        }
        throw new Exception("Terlalu banyak redirect");
    }

    private void loadPlaylist() {
        // v3.16 — load ONE source, or several at once when multi-select is on.
        final java.util.ArrayList<Integer> targets = effectivePlaylistIndices();
        if (targets.size() > 1) {
            loadMultiple(targets);
            return;
        }
        // v3.5 — retry + jsDelivr mirror fallback. Raw CDN kadang bagi 200 dengan
        // body kosong / potong (pernah berlaku) → "No channels found" dan playlist
        // kosong sampai manual retry. Sekarang: primary 2 cubaan, lepas tu mirror.
        Exception lastErr = null;
        // v3.16.3 — guard against an out-of-range active index left behind by a delete
        if (activePlaylist < 0 || activePlaylist >= playlistUrls.size()) activePlaylist = 0;
        // v3.28.1 — do NOT stop playback here. This runs before any network attempt, so
        // a refresh that then FAILED (HTTP 403, TLS error) left the user with a killed
        // stream: log 08:20:08 `load failed: HTTP 403` was followed by `Stall: no
        // progress buffered=0s` and `failure #1/3 reason=stream tamat`. The player is
        // stopped only when a load actually succeeds, immediately before the channel
        // list is replaced (see loadFrom and the Xtream branch).
        String stored = playlistUrls.get(activePlaylist);
        String primary = normaliseGetPhp(stored);
        // v3.28.2 — a source saved earlier as a get.php link is mapped to its Xtream
        // account here and persisted, so the row label and every later load agree.
        if (primary != null && stored != null && !primary.equals(stored)) {
            playlistUrls.set(activePlaylist, primary);
            savePlaylistSettings();
            DiagLog.i("Playlist", "get.php link mapped to Xtream account");
        }

        // v3.18 — an Xtream account is built from the player API, never fetched as m3u
        if (isXtream(primary)) {
            try {
                String label = xtreamLabel(primary);
                stopPlaybackQuietly();   // v3.28.1 — list is being replaced
                synchronized (channels) { channels.clear(); }
                fetchXtreamInto(primary, label);
                lastLoadError = null;
                try {
                    java.util.ArrayList<MainActivity.Channel> snap;
                    synchronized (channels) { snap = new ArrayList<>(channels); }
                    cache.saveAll(snap, primary);
                } catch (Exception ignored) { }
                runOnUiThread(() -> {
                    filterList(searchBox.getText().toString());
                    Toast.makeText(this, channels.size() + " channels from " + label,
                        Toast.LENGTH_SHORT).show();
                    maybeAutoOpenLast();
                });
                return;
            } catch (Exception e) {
                lastLoadError = e.getMessage();
                if (channels.isEmpty()) {
                    try {
                        List<MainActivity.Channel> cached = cache.loadAll(primary);
                        if (!cached.isEmpty()) {
                            synchronized (channels) { channels.clear(); channels.addAll(cached); }
                            runOnUiThread(() -> {
                                filterList(searchBox.getText().toString());
                                Toast.makeText(this,
                                    "Xtream unreachable — using " + channels.size() + " cached channels",
                                    Toast.LENGTH_LONG).show();
                            });
                            return;
                        }
                    } catch (Exception ignored) { }
                }
                runOnUiThread(() -> {
                    filterList(searchBox.getText().toString());
                    Toast.makeText(this, "Xtream load failed: " + noUrls(lastLoadError), Toast.LENGTH_LONG).show();
                });
                return;
            }
        }
        java.util.ArrayList<String> candidates = new java.util.ArrayList<>();
        candidates.add(primary);  // attempt 1
        candidates.add(primary);  // attempt 2 (transient retry)
        if (primary.contains("raw.githubusercontent.com/")) {
            String[] seg = primary.split("raw\\.githubusercontent\\.com/", 2)[1].split("/", 4);
            if (seg.length == 4) {
                candidates.add("https://cdn.jsdelivr.net/gh/" + seg[0] + "/" + seg[1]
                    + "@" + seg[2] + "/" + seg[3]);
            }
        }
        for (int i = 0; i < candidates.size(); i++) {
            try {
                loadFrom(candidates.get(i), i > 0);
                return;  // success — UI already updated in loadFrom
            } catch (Exception e) {
                lastErr = e;
            }
        }
        lastLoadError = lastErr == null ? "unknown" : lastErr.getMessage();
        // v3.24 — the single most useful line when "playlist tak keluar": what failed and
        // whether we fell back to the cache.
        DiagLog.e("Playlist", "load failed: " + lastLoadError
            + (lastErr == null ? "" : " (" + lastErr.getClass().getSimpleName() + ")"),
            lastErr);
        // v3.6 — network failed: fall back to the SQLite cache instead of an
        // empty list (only when nothing is loaded yet — cached channels from
        // startup stay untouched otherwise).
        if (channels.isEmpty()) {
            try {
                List<MainActivity.Channel> cached = cache.loadAll(primary);
                if (!cached.isEmpty()) {
                    synchronized (channels) { channels.clear(); channels.addAll(cached); }
                    runOnUiThread(() -> {
                        filterList(searchBox.getText().toString());
                        Toast.makeText(this,
                            "Playlist gagal dimuat — guna cache lama (" + channels.size() + " channels)",
                            Toast.LENGTH_LONG).show();
                        maybeAutoOpenLast();   // v3.13.3
                    });
                    return;
                }
            } catch (Exception ce) {
                android.util.Log.w("PlaylistCache", "load failed", ce);
            }
        }
        runOnUiThread(() -> {
            filterList(searchBox.getText().toString());
            Toast.makeText(this,
                "Playlist load failed: " + noUrls(lastLoadError), Toast.LENGTH_LONG).show();
        });
    }

    /**
     * v3.16 — load several playlists into one merged list. Each source is fetched
     * with the same retry + jsDelivr fallback as a single load; a source that fails
     * is skipped (and named in the toast) instead of aborting the whole merge.
     * URLs already seen from an earlier source are dropped so the same stream does
     * not appear twice.
     */
    private void loadMultiple(java.util.ArrayList<Integer> targets) {
        final java.util.ArrayList<String> okNames = new java.util.ArrayList<>();
        final java.util.ArrayList<String> failedNames = new java.util.ArrayList<>();
        try {
            // v3.16.3 — a merge replaces the whole channel list, so anything playing is
            // from the old set. Stop it BEFORE clearing, otherwise the player thread
            // reads a channel index that no longer exists and the app closes.
            stopPlaybackQuietly();
            synchronized (channels) { channels.clear(); }
            final java.util.HashSet<String> seenUrls = new java.util.HashSet<>();

            for (Integer idxObj : targets) {
                int idx = idxObj;
                if (idx < 0 || idx >= playlistUrls.size()) continue;
                String url = playlistUrls.get(idx);
                String label = shortPlaylistName(url);

                // v3.33.20 — a source that failed SRC_FAIL_SKIP loads in a row is
                // skipped automatically so one dead playlist stops blocking the merge.
                // Tick it ALONE and reload to retry (a success clears the counter).
                Integer prevFails = srcFails.get(url);
                if (prevFails != null && prevFails >= SRC_FAIL_SKIP) {
                    failedNames.add(label + " (auto-skip, failed " + prevFails + "x)");
                    continue;
                }

                int before;
                synchronized (channels) { before = channels.size(); }
                boolean loaded = false;
                try {
                    if (isXtream(url)) fetchXtreamInto(url, label);
                    else fetchInto(url, label);
                    loaded = true;
                } catch (Exception first) {
                    // one retry through the jsDelivr mirror for GitHub URLs
                    try {
                        String mirror = mirrorOf(url);
                        if (mirror != null) { fetchInto(mirror, label); loaded = true; }
                    } catch (Exception ignored) { }
                }
                if (!loaded) {
                    Integer f = srcFails.get(url);
                    srcFails.put(url, (f == null ? 0 : f) + 1);
                    saveSrcFails();
                    failedNames.add(label);
                    continue;
                }
                // Drop rows this source just appended whose URL an earlier source
                // already contributed. Rows below `before` belong to earlier sources
                // and are left untouched.
                synchronized (channels) {
                    java.util.List<Channel> keep = new java.util.ArrayList<>();
                    for (int i = 0; i < channels.size(); i++) {
                        Channel ch = channels.get(i);
                        if (i < before) {
                            // v3.33.18 — earlier-source URLs must enter seenUrls too,
                            // or source N+1 re-adds the same stream and the duplicate
                            // row shares one favourite with the original (unfav one,
                            // the twin lost its star as well).
                            if (ch.url != null) seenUrls.add(ch.url);
                            keep.add(ch); continue;
                        }
                        if (ch.url == null) { keep.add(ch); continue; }
                        if (seenUrls.contains(ch.url)) continue;      // duplicate stream: drop
                        seenUrls.add(ch.url);
                        keep.add(ch);
                    }
                    channels.clear();
                    channels.addAll(keep);
                }
                srcFails.remove(url);   // v3.33.20 — success clears the failure counter
                saveSrcFails();
                okNames.add(label);
            }
            saveSourceCounts();

            final int total;
            synchronized (channels) { total = channels.size(); }
            runOnUiThread(() -> {
                filterList(searchBox.getText().toString());
                StringBuilder msg = new StringBuilder(total + " channels from " + okNames.size() + " playlist"
                    + (okNames.size() == 1 ? "" : "s"));
                if (!failedNames.isEmpty()) msg.append(" · failed: ").append(String.join(", ", failedNames));
                Toast.makeText(this, msg.toString(), Toast.LENGTH_SHORT).show();
                maybeAutoOpenLast();
            });
        } catch (Exception e) {
            final String err = e.getMessage();
            runOnUiThread(() -> {
                filterList(searchBox.getText().toString());
                Toast.makeText(this, "Multi-load failed: " + err, Toast.LENGTH_LONG).show();
            });
        }
    }

    /**
     * v3.33.46 - count what each source actually contributed to the channel list
     * (live rows, movies, series) and persist it. One scan of the list after every
     * successful load; the playlists page reads the stored JSON, so the content
     * state is visible without refreshing or opening anything.
     */
    private void saveSourceCounts() {
        try {
            java.util.HashMap<String, long[]> perSource = new java.util.HashMap<>();
            synchronized (channels) {
                for (Channel ch : channels) {
                    if (ch == null || ch.sourceName == null) continue;
                    long[] c = perSource.get(ch.sourceName);
                    if (c == null) { c = new long[3]; perSource.put(ch.sourceName, c); }
                    if (ch.isVod) c[1]++;
                    else if (ch.isSeries) c[2]++;
                    else c[0]++;
                }
            }
            org.json.JSONObject root = new org.json.JSONObject();
            for (java.util.Map.Entry<String, long[]> e : perSource.entrySet()) {
                org.json.JSONObject o = new org.json.JSONObject();
                o.put("live", e.getValue()[0]);
                o.put("movies", e.getValue()[1]);
                o.put("series", e.getValue()[2]);
                root.put(e.getKey(), o);
            }
            prefs.edit().putString(KEY_SRC_COUNTS, root.toString()).apply();
        } catch (Throwable ignored) { }
    }

    /**
     * v3.33.46 - the stored content summary for one source label, as the line the
     * playlists page shows. Empty string when nothing was ever counted for it.
     */
    private String sourceCountsLine(String label) {
        try {
            String raw = prefs.getString(KEY_SRC_COUNTS, null);
            if (raw == null) return "";
            org.json.JSONObject root = new org.json.JSONObject(raw);
            if (!root.has(label)) return "";
            org.json.JSONObject o = root.getJSONObject(label);
            long live = o.optLong("live", 0), movies = o.optLong("movies", 0),
                series = o.optLong("series", 0);
            StringBuilder sb = new StringBuilder();
            sb.append(String.format(java.util.Locale.US, "%,d", live)).append(" live");
            if (movies > 0 || series > 0) {
                if (movies > 0) sb.append(" \u00b7 ")
                    .append(String.format(java.util.Locale.US, "%,d", movies))
                    .append(movies == 1 ? " movie" : " movies");
                if (series > 0) sb.append(" \u00b7 ")
                    .append(String.format(java.util.Locale.US, "%,d", series))
                    .append(series == 1 ? " series" : " series");
            } else if (xtreamLoadVod) {
                sb.append(" \u00b7 Movies not loaded yet");
            } else {
                sb.append(" \u00b7 Movies & series off");
            }
            return sb.toString();
        } catch (Throwable ignored) {
            return "";
        }
    }

    /** Fetch one URL and APPEND its channels, tagged with the source label. */
    private void fetchInto(String url, String label) throws Exception {
        HttpURLConnection conn = openWithUa(url);
        int code = conn.getResponseCode();
        if (code != 200) throw new Exception("HTTP " + code);
        BufferedReader r = new BufferedReader(
            new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8));
        try {
            // the source tag must be the URL so parseM3U can tell the default apart
            parseM3U(r, true, url, uaForSource(url));
        } finally {
            r.close();
        }
    }

    /**
     * v3.18 — build the channel list from an Xtream account. get.php is disabled on
     * many providers (HTTP 885 here), so the list comes from the player API:
     * categories first (for group titles), then live streams. Stream URLs follow the
     * standard layout HOST/live/USER/PASS/STREAM_ID.m3u8.
     */
    private void fetchXtreamInto(String url, String label) throws Exception {
        String[] p = xtreamParts(url);
        String hostPort = p[0], user = p[1], pass = p[2];
        String srcUa = uaForSource(url);   // v3.33.21 — per-provider UA
        String base = xtreamBase(url);
        String auth = "?username=" + java.net.URLEncoder.encode(user, "UTF-8")
                    + "&password=" + java.net.URLEncoder.encode(pass, "UTF-8");

        // categories: id -> name
        java.util.HashMap<String, String> catNames = new java.util.HashMap<>();
        String catJson = httpGetString(base + "/player_api.php" + auth + "&action=get_live_categories", srcUa);
        if (catJson != null) {
            org.json.JSONArray cats = new org.json.JSONArray(catJson);
            for (int i = 0; i < cats.length(); i++) {
                org.json.JSONObject c = cats.optJSONObject(i);
                if (c == null) continue;
                catNames.put(c.optString("category_id"), c.optString("category_name"));
            }
        }

        // live streams - v3.33.45: streamed, because a provider with tens of
        // thousands of channels answers as ONE line and the String path OOMs.
        final int[] added = {0};
        streamJsonArray(base + "/player_api.php" + auth + "&action=get_live_streams", srcUa,
            item -> {
                String id = item.get("stream_id");
                if (id == null || id.isEmpty()) return;
                Channel ch = new Channel();
                String nm = item.get("name");
                ch.name = (nm == null || nm.isEmpty()) ? "Channel " + id : nm;
                String catId = item.get("category_id") == null ? "" : item.get("category_id");
                String group = catNames.get(catId);
                ch.group = (group == null || group.isEmpty()) ? label : group;
                ch.sourceName = label;
                // m3u8 first: the server advertises m3u8, ts and rtmp only
                ch.url = base + "/live/" + user + "/" + pass + "/" + id + ".m3u8";
                ch.sourceUa = srcUa;   // v3.33.21 — per-provider UA (null = global default)
                ch.fromDefault = false;   // v3.18.3 — keep the provider's own categories
                // v3.33.43 - remember the provider ids so the EPG lookup can ask
                ch.xtreamStreamId = id;
                ch.xtreamBase = base;
                ch.xtreamUser = user;
                ch.xtreamPass = pass;
                synchronized (channels) { channels.add(ch); }
                added[0]++;
            });
        if (added[0] == 0) throw new Exception("Xtream account has no live channels");

        // v3.33.42 - movies and series are opt-in (a big provider returns tens of
        // thousands of titles; the phone list is already 17k rows).
        if (xtreamLoadVod) {
            try {
                added[0] += fetchXtreamVodInto(base, user, pass, srcUa, label, catNames, auth);
            } catch (Exception e) {
                DiagLog.w("Xtream", "VOD load failed: " + e.getMessage());
            }
        }
    }

    /**
     * v3.33.42 - movies and series from an Xtream account.
     *
     * Movies are plain rows with a /movie/<u>/<p>/<id>.m3u8 stream, so they play
     * like any other channel (the live configuration is skipped for them - a movie
     * is not a live stream and must not be offset behind a live edge).
     *
     * Series get one row each; the episodes are fetched from get_series_info when
     * the row is opened, so a provider with 800 series costs one request, not 800.
     */
    private int fetchXtreamVodInto(String base, String user, String pass, String srcUa,
                                   String label,
                                   java.util.HashMap<String, String> liveCats,
                                   String auth) {
        final int[] added = {0};

        // ---- movies ----
        java.util.HashMap<String, String> vodCats = new java.util.HashMap<>();
        try {
            String catJson = httpGetString(base + "/player_api.php" + auth
                + "&action=get_vod_categories", srcUa);
            if (catJson != null) {
                org.json.JSONArray cats = new org.json.JSONArray(catJson);
                for (int i = 0; i < cats.length(); i++) {
                    org.json.JSONObject c = cats.optJSONObject(i);
                    if (c == null) continue;
                    vodCats.put(c.optString("category_id"), c.optString("category_name"));
                }
            }
            // v3.33.45 - streamed: this endpoint is the one that OOMed.
            streamJsonArray(base + "/player_api.php" + auth
                + "&action=get_vod_streams", srcUa, item -> {
                String id = item.get("stream_id");
                if (id == null || id.isEmpty()) return;
                Channel ch = new Channel();
                String nm = item.get("name");
                ch.name = (nm == null || nm.isEmpty()) ? "Movie " + id : nm;
                String catId = item.get("category_id") == null ? "" : item.get("category_id");
                String g = vodCats.get(catId);
                ch.group = (g == null || g.isEmpty()) ? "Movies" : g;
                ch.sourceName = label;
                // v3.33.42 - the provider states the container: mp4 / ts / m3u8.
                String ext = item.get("container_extension");
                ext = ext == null ? "" : ext.toLowerCase();
                String suffix = "mp4".equals(ext) || "ts".equals(ext) ? "." + ext : ".m3u8";
                ch.url = base + "/movie/" + user + "/" + pass + "/" + id + suffix;
                ch.sourceUa = srcUa;
                ch.fromDefault = false;
                ch.isVod = true;
                ch.xtreamBase = base;
                ch.xtreamUser = user;
                ch.xtreamPass = pass;
                String logo = item.get("stream_icon");
                if (logo != null && !logo.isEmpty()) ch.logo = logo;
                synchronized (channels) { channels.add(ch); }
                added[0]++;
            });
        } catch (Exception e) {
            DiagLog.w("Xtream", "movies failed: " + e.getMessage());
        }

        // ---- series (one row per series; episodes fetched on open) ----
        try {
            java.util.HashMap<String, String> serCats = new java.util.HashMap<>();
            String catJson = httpGetString(base + "/player_api.php" + auth
                + "&action=get_series_categories", srcUa);
            if (catJson != null) {
                org.json.JSONArray cats = new org.json.JSONArray(catJson);
                for (int i = 0; i < cats.length(); i++) {
                    org.json.JSONObject c = cats.optJSONObject(i);
                    if (c == null) continue;
                    serCats.put(c.optString("category_id"), c.optString("category_name"));
                }
            }
            // v3.33.45 - streamed like the other big endpoints.
            streamJsonArray(base + "/player_api.php" + auth
                + "&action=get_series", srcUa, item -> {
                String id = item.get("series_id");
                if (id == null || id.isEmpty()) return;
                Channel ch = new Channel();
                String nm = item.get("name");
                ch.name = (nm == null || nm.isEmpty()) ? "Series " + id : nm;
                String catId = item.get("category_id") == null ? "" : item.get("category_id");
                String g = serCats.get(catId);
                ch.group = (g == null || g.isEmpty()) ? "Series" : g;
                ch.sourceName = label;
                ch.url = "";
                ch.sourceUa = srcUa;
                ch.fromDefault = false;
                ch.isSeries = true;
                ch.seriesId = id;
                ch.xtreamBase = base;
                ch.xtreamUser = user;
                ch.xtreamPass = pass;
                String cover = item.get("cover");
                if (cover != null && !cover.isEmpty()) ch.logo = cover;
                synchronized (channels) { channels.add(ch); }
                added[0]++;
            });
        } catch (Exception e) {
            DiagLog.w("Xtream", "series failed: " + e.getMessage());
        }

        DiagLog.i("Xtream", "on-demand loaded: " + added[0] + " titles");
        return added[0];
    }

    /**
     * v3.33.42 - a series row was opened: ask the provider for its episodes and let
     * the user pick one. The provider is asked on a background thread; the list is
     * shown when the answer arrives.
     */
    private void showSeriesEpisodes(final Channel ser) {
        if (ser == null || !ser.isSeries) return;
        Toast.makeText(this, "Loading episodes\u2026", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            final java.util.ArrayList<String> titles = new java.util.ArrayList<>();
            final java.util.ArrayList<String> urls = new java.util.ArrayList<>();
            try {
                String auth = "?username=" + java.net.URLEncoder.encode(ser.xtreamUser, "UTF-8")
                        + "&password=" + java.net.URLEncoder.encode(ser.xtreamPass, "UTF-8");
                String json = httpGetString(ser.xtreamBase + "/player_api.php" + auth
                        + "&action=get_series_info&series_id=" + ser.seriesId, ser.sourceUa);
                if (json != null) {
                    org.json.JSONObject root = new org.json.JSONObject(json);
                    org.json.JSONObject info = root.optJSONObject("seasons");
                    org.json.JSONArray eps = root.optJSONArray("episodes");
                    if (eps == null && info != null) eps = info.optJSONArray("episodes");
                    if (eps != null) {
                        for (int i = 0; i < eps.length(); i++) {
                            org.json.JSONObject e = eps.optJSONObject(i);
                            if (e == null) continue;
                            String eid = e.optString("id", "");
                            if (eid.isEmpty()) continue;
                            int season = e.optInt("season", 0);
                            int ep = e.optInt("episode_num", 0);
                            String title = e.optString("title", "");
                            String label = "S" + season + "E" + ep
                                + (title.isEmpty() ? "" : " \u00b7 " + title);
                            titles.add(label);
                            urls.add(ser.xtreamBase + "/series/" + ser.xtreamUser + "/"
                                    + ser.xtreamPass + "/" + eid + ".m3u8");
                        }
                    }
                }
            } catch (Exception ignored) { }
            final String[] t = titles.toArray(new String[0]);
            final String[] u = urls.toArray(new String[0]);
            uiHandler.post(() -> {
                if (t.length == 0) {
                    Toast.makeText(this, "No episodes found for this series",
                        Toast.LENGTH_LONG).show();
                    return;
                }
                new android.app.AlertDialog.Builder(this)
                    .setTitle(ser.name)
                    .setItems(t, (d, w) -> {
                        Channel ep = new Channel();
                        ep.name = ser.name + " " + t[w];
                        ep.group = ser.group;
                        ep.url = u[w];
                        ep.sourceUa = ser.sourceUa;
                        ep.fromDefault = false;
                        ep.isVod = true;
                        ep.xtreamBase = ser.xtreamBase;
                        ep.xtreamUser = ser.xtreamUser;
                        ep.xtreamPass = ser.xtreamPass;
                        ep.logo = ser.logo;
                        synchronized (channels) { channels.add(ep); }
                        play(channels.indexOf(ep));
                    })
                    .setNegativeButton("Cancel", null)
                    .show();
            });
        }, "series-episodes").start();
    }

    // ---------- v3.33.43: Xtream EPG (what is on now) ----------

    /**
     * Ask the provider what is on now (and next) for one stream.
     *
     * `player_api.php?action=get_short_epg&stream_id=X` returns the guide entries for
     * that stream. The answer shape varies between providers, so the parser accepts
     * both a plain array and an object with an "episodes" array, and the timestamps
     * are read from either an epoch field or the "yyyy-MM-dd HH:mm:ss" strings.
     *
     * Runs on the caller's thread (a background thread) and never throws.
     */
    private String fetchXtreamEpg(Channel ch) {
        try {
            if (ch == null || ch.xtreamStreamId == null || ch.xtreamStreamId.isEmpty()) {
                return "";
            }
            String auth = "?username=" + java.net.URLEncoder.encode(ch.xtreamUser, "UTF-8")
                    + "&password=" + java.net.URLEncoder.encode(ch.xtreamPass, "UTF-8");
            String json = httpGetString(ch.xtreamBase + "/player_api.php" + auth
                    + "&action=get_short_epg&stream_id=" + ch.xtreamStreamId
                    + "&limit=4", ch.sourceUa);
            if (json == null || json.isEmpty()) return "";
            org.json.JSONArray arr = parseEpgArray(json);
            if (arr == null || arr.length() == 0) return "";
            long now = System.currentTimeMillis();
            String nowTitle = "", nextTitle = "";
            for (int i = 0; i < arr.length(); i++) {
                org.json.JSONObject e = arr.optJSONObject(i);
                if (e == null) continue;
                String title = e.optString("title", "").trim();
                if (title.isEmpty()) title = e.optString("name", "").trim();
                if (title.isEmpty()) continue;
                long start = epgTime(e.optString("start_timestamp", ""),
                    e.optLong("start", 0L));
                long stop = epgTime(e.optString("stop_timestamp", ""),
                    e.optLong("stop", 0L));
                if (start > 0 && stop > start && now >= start && now < stop) {
                    nowTitle = title;
                    // the next entry after this one is "next"
                    if (i + 1 < arr.length()) {
                        org.json.JSONObject nx = arr.optJSONObject(i + 1);
                        if (nx != null) nextTitle = nx.optString("title", "").trim();
                    }
                    break;
                }
                if (nowTitle.isEmpty() && start > 0 && start > now) {
                    nowTitle = title;    // no live match: take the next upcoming one
                }
            }
            if (nowTitle.isEmpty()) {
                org.json.JSONObject first = arr.optJSONObject(0);
                if (first != null) nowTitle = first.optString("title", "").trim();
            }
            if (nowTitle.isEmpty()) return "";
            StringBuilder sb = new StringBuilder("Now: ").append(nowTitle);
            if (!nextTitle.isEmpty()) sb.append("  ·  Next: ").append(nextTitle);
            return sb.toString();
        } catch (Throwable t) {
            return "";
        }
    }

    /** The EPG answer is either a bare array or an object wrapping one. */
    private static org.json.JSONArray parseEpgArray(String json) {
        try {
            String t = json.trim();
            if (t.startsWith("[")) return new org.json.JSONArray(t);
            org.json.JSONObject o = new org.json.JSONObject(t);
            org.json.JSONArray a = o.optJSONArray("episodes");
            if (a == null) a = o.optJSONArray("epg_listings");
            if (a == null) a = o.optJSONArray("data");
            return a;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** "2026-12-26 20:00:00" -> epoch ms; 0 when it cannot be read. */
    private static long epgTime(String s, long fallback) {
        if (s == null || s.isEmpty()) return fallback;
        String t = s.trim();
        try {
            if (t.matches("\\d{9,13}")) {
                long v = Long.parseLong(t);
                return t.length() <= 10 ? v * 1000L : v;
            }
            String[] p = t.split("[- :T]");
            if (p.length >= 6) {
                java.util.Calendar c = java.util.Calendar.getInstance();
                c.set(Integer.parseInt(p[0]), Integer.parseInt(p[1]) - 1,
                    Integer.parseInt(p[2]), Integer.parseInt(p[3]),
                    Integer.parseInt(p[4]), Integer.parseInt(p[5]));
                c.set(java.util.Calendar.MILLISECOND, 0);
                return c.getTimeInMillis();
            }
        } catch (Throwable ignored) { }
        return fallback;
    }

    /** GET a URL as text with the app UA; null on a non-200 answer. */
    private String httpGetString(String url) {
        return httpGetString(url, null);
    }

    /** One Xtream array element, delivered as plain top-level string fields. */
    private interface XtreamItemSink {
        void onItem(java.util.Map<String, String> o);
    }

    /**
     * v3.33.45 - stream a JSON array without ever building the whole document.
     *
     * The big Xtream endpoints answer with ONE line of tens of MB. Reading that
     * line into a String costs 2x its size while the buffer doubles, and a
     * provider with 30k movies is an instant OutOfMemoryError. This walks the
     * response with JsonReader instead and hands each element over as soon as it
     * is parsed. Wrapped responses (an object holding the array) are handled too.
     *
     * Returns the number of objects handed to the sink.
     */
    private int streamJsonArray(String url, String ua, XtreamItemSink sink) throws Exception {
        HttpURLConnection c = openWithUa(url, ua);
        if (c.getResponseCode() != 200) { c.disconnect(); return 0; }
        int count = 0;
        try {
            android.util.JsonReader r = new android.util.JsonReader(
                new java.io.InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8));
            r.setLenient(true);
            // find the array: a bare response starts with it, a wrapped one has it
            // behind a key
            if (!seekArray(r)) return 0;
            r.beginArray();
            while (r.hasNext()) {
                if (r.peek() != android.util.JsonToken.BEGIN_OBJECT) { r.skipValue(); continue; }
                java.util.Map<String, String> o = new java.util.HashMap<>(24);
                r.beginObject();
                while (r.hasNext()) {
                    String name = r.nextName();
                    switch (r.peek()) {
                        case STRING:
                        case NUMBER:
                            o.put(name, r.nextString()); break;
                        case BOOLEAN:
                            o.put(name, String.valueOf(r.nextBoolean())); break;
                        default:
                            r.skipValue(); break;
                    }
                }
                r.endObject();
                sink.onItem(o);
                count++;
            }
            r.endArray();
            r.close();
            return count;
        } finally {
            c.disconnect();
        }
    }

    /** Position the reader on the first array: bare, or one level inside an object. */
    private static boolean seekArray(android.util.JsonReader r) throws Exception {
        if (r.peek() == android.util.JsonToken.BEGIN_ARRAY) return true;
        r.beginObject();
        while (r.hasNext()) {
            r.nextName();
            if (r.peek() == android.util.JsonToken.BEGIN_ARRAY) return true;
            r.skipValue();
        }
        return false;
    }

    /** v3.33.21 — same, with an explicit per-provider User-Agent. */
    private String httpGetString(String url, String ua) {
        try {
            HttpURLConnection c = openWithUa(url, ua);
            if (c.getResponseCode() != 200) { c.disconnect(); return null; }
            java.io.BufferedReader r = new java.io.BufferedReader(
                new java.io.InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            String ln;
            while ((ln = r.readLine()) != null) sb.append(ln);
            r.close();
            return sb.toString();
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * v3.18.3 — true when a parsed source is the bundled fermata playlist (or its
     * jsDelivr mirror). Only those rows get the pinned category mapping.
     */
    private static boolean isDefaultSource(String sourceUrl) {
        if (sourceUrl == null || sourceUrl.trim().isEmpty()) return true;  // first-run default
        if (DEFAULT_URL.equals(sourceUrl)) return true;
        String u = sourceUrl;
        if (u.contains("cdn.jsdelivr.net/gh/")) {
            String tail = u.split("cdn\\.jsdelivr\\.net/gh/", 2)[1];
            String raw = DEFAULT_URL.split("raw\\.githubusercontent\\.com/", 2)[1];
            // seg[0]/seg[1]@seg[2]/seg[3]  vs  owner/repo/branch/path
            String[] a = tail.split("/", 4);
            String[] b = raw.split("/", 4);
            if (a.length == 4 && b.length == 4) {
                return a[0].equals(b[0]) && a[1].equals(b[1])
                    && a[2].startsWith(b[2]) && a[3].equals(b[3]);
            }
        }
        return false;
    }

    /** jsDelivr twin of a raw.githubusercontent URL, or null when not applicable. */
    private String mirrorOf(String url) {
        if (url == null || !url.contains("raw.githubusercontent.com/")) return null;
        String[] seg = url.split("raw\\.githubusercontent\\.com/", 2)[1].split("/", 4);
        if (seg.length != 4) return null;
        return "https://cdn.jsdelivr.net/gh/" + seg[0] + "/" + seg[1] + "@" + seg[2] + "/" + seg[3];
    }

    private boolean loadFrom(String url, boolean isMirror) throws Exception {
        HttpURLConnection conn = openWithUa(url);
        int code = conn.getResponseCode();
        if (code != 200) {
            // sniff the error body so the toast tells us WHICH layer blocked us
            String body = "";
            try (java.io.InputStream es = conn.getErrorStream()) {
                if (es != null) {
                    byte[] buf = new byte[800];
                    int n = es.read(buf);
                    if (n > 0) body = new String(buf, 0, n, StandardCharsets.UTF_8);
                }
            } catch (Exception ignore) { }
            String hint;
            if (body.contains("PLAYLIST LAIN")) {
                hint = " — dihalau oleh gate provider (User-Agent tak diterima)";
            } else if (body.toLowerCase().contains("cloudflare") || body.toLowerCase().contains("attention required")) {
                hint = " — disekat oleh Cloudflare edge (bukan isu User-Agent)";
            } else if (body.isEmpty()) {
                hint = " — tiada body";
            } else {
                hint = "";
            }
            throw new Exception("HTTP " + code + hint);
        }
        BufferedReader r = new BufferedReader(
            new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8));
        // v3.28.1 — the playlist is in hand, so it is now safe to destroy the current
        // stream: the channel list is about to be replaced. Doing this after the HTTP
        // check (instead of before the request) is what keeps a failed refresh from
        // killing playback that is still running.
        stopPlaybackQuietly();
        // v3.18.3 — pass the URL as the source tag: pinned categories apply only when
        // this is the default fermata playlist, every other source keeps its groups.
        parseM3U(r, false, url, uaForSource(url));
        r.close();
        if (channels.isEmpty()) {
            throw new Exception("No channels found - is this an M3U playlist?");
        }
        lastLoadError = null;
        // v3.6 — persist to SQLite so future failures never show an empty list
        try {
            java.util.ArrayList<MainActivity.Channel> snapshot;
            synchronized (channels) { snapshot = new ArrayList<>(channels); }
            cache.saveAll(snapshot, url);
        } catch (Exception ce) {
            android.util.Log.w("PlaylistCache", "save failed", ce);
        }
        runOnUiThread(() -> {
            filterList(searchBox.getText().toString());
            Toast.makeText(this, channels.size() + " channels"
                    + (isMirror ? " (jsDelivr mirror)" : " from playlist " + (activePlaylist + 1)),
                Toast.LENGTH_SHORT).show();
            maybeAutoOpenLast();   // v3.13.3
        });
        return true;
    }

    /** v3.13.11 — [P] portal channels must not auto-resume on launch (PIN gate). */
    private void maybeAutoOpenLast() {
        if (autoOpenDone) return;
        autoOpenDone = true;
        if (currentChannelIndex >= 0) return;          // user already started something
        String last = prefs.getString(KEY_LAST_CH, null);
        if (last == null || last.isEmpty()) return;
        synchronized (channels) {
            for (int i = 0; i < channels.size(); i++) {
                if (last.equals(channels.get(i).url)) {
                    if (isLockedChannel(channels.get(i))) return;   // locked: never auto-open
                    final int idx = i;
                    // let the list settle first, then open the player
                    uiHandler.postDelayed(() -> play(idx), 350);
                    return;
                }
            }
        }
    }

    // ---------- v3.13.11: PIN lock for [P] portal channels ----------

    private static boolean isLockedChannel(Channel ch) {
        return ch != null && ch.name != null
            && ch.name.trim().toLowerCase().startsWith("[p]");
    }

    private static String sha256(String s) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(s.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    /**
     * v3.19 — PIN gate redesigned as a proper page: shield header, channel being
     * opened, six-box PIN entry with auto-advance, inline error state and a clear
     * unlock action. Same visual language as the other full pages.
     */
    private void promptPin(Channel ch, int index) {
        final String saved = prefs.getString(KEY_PIN_HASH, null);
        final String expected = null;   // validated per-digit at the end

        android.widget.LinearLayout page = new android.widget.LinearLayout(this);
        page.setOrientation(android.widget.LinearLayout.VERTICAL);
        page.setBackgroundColor(Color.parseColor("#0E0F14"));
        page.setPadding(dp(22), dp(22), dp(22), dp(18));

        // shield
        TextView shield = new TextView(this);
        shield.setText("\ud83d\udd12");
        shield.setTextSize(30);
        shield.setGravity(Gravity.CENTER);
        androidx.core.widget.TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(
            shield, 10, 30, 2, android.util.TypedValue.COMPLEX_UNIT_SP);
        LinearLayout.LayoutParams shlp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        shlp.setMargins(0, dp(4), 0, dp(12));
        page.addView(shield, shlp);

        // titles
        TextView title = new TextView(this);
        title.setText("Locked channel");
        title.setTextColor(Color.parseColor("#F2F4F8"));
        title.setTextSize(19);
        title.setTypeface(null, Typeface.BOLD);
        title.setLetterSpacing(-0.02f);
        title.setGravity(Gravity.CENTER);
        page.addView(title);

        TextView chan = new TextView(this);
        String nm = ch.name == null ? "" : ch.name.replaceFirst("(?i)^\\s*\\[p\\]\\s*", "").trim();
        chan.setText(nm.isEmpty() ? "This channel" : nm);
        chan.setTextColor(Color.parseColor("#8AB4F8"));
        chan.setTextSize(13);
        chan.setGravity(Gravity.CENTER);
        chan.setPadding(0, dp(6), 0, 0);
        chan.setSingleLine(true);
        chan.setEllipsize(android.text.TextUtils.TruncateAt.END);
        page.addView(chan);

        TextView helper = new TextView(this);
        helper.setText("Enter the 6-digit PIN to watch this channel.");
        helper.setTextColor(Color.parseColor("#767E92"));
        helper.setTextSize(12);
        helper.setGravity(Gravity.CENTER);
        helper.setPadding(0, dp(8), 0, dp(20));
        page.addView(helper);

        // six boxes, one DigitEditText each
        final android.widget.EditText[] boxes = new android.widget.EditText[6];
        android.widget.LinearLayout row = new android.widget.LinearLayout(this);
        row.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER);
        page.addView(row, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        final TextView err = new TextView(this);
        err.setText("");
        err.setTextSize(11);
        err.setGravity(Gravity.CENTER);
        err.setPadding(0, dp(12), 0, 0);
        err.setTextColor(Color.parseColor("#E88B84"));
        page.addView(err);

        final Runnable submit = new Runnable() {
            @Override public void run() {
                StringBuilder sb = new StringBuilder();
                for (android.widget.EditText b : boxes) sb.append(b.getText().toString());
                String v = sb.toString();
                boolean ok = saved != null ? sha256(v).equals(saved) : v.equals(DEFAULT_PIN);
                if (ok) {
                    pinUnlockedFor = ch.url;
                    pinSessionUnlocked = true;
                    if (pinDialog != null) pinDialog.dismiss();
                    play(index);
                } else {
                    err.setText("\u26a0  Wrong PIN — try again");
                    err.setTextSize(12);
                    err.setTypeface(null, Typeface.BOLD);
                    for (android.widget.EditText b : boxes) {
                        b.setText("");
                        b.clearFocus();
                        android.graphics.drawable.GradientDrawable bg =
                            new android.graphics.drawable.GradientDrawable();
                        bg.setCornerRadius(dp(10));
                        bg.setColor(Color.parseColor("#1E1216"));
                        bg.setStroke(dp(2), Color.parseColor("#7A3439"));
                        b.setBackground(bg);
                    }
                    boxes[0].requestFocus();
                    boxes[0].postDelayed(() -> boxes[0].requestFocus(), 60);
                }
            }
        };

        for (int i = 0; i < 6; i++) {
            final int idxBox = i;
            final android.widget.EditText b = new android.widget.EditText(this);
            b.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
            b.setGravity(Gravity.CENTER);
            b.setTextSize(20);
            b.setTypeface(Typeface.MONOSPACE);
            b.setTextColor(Color.parseColor("#F2F4F8"));
            b.setPadding(0, 0, 0, 0);
            b.setSingleLine(true);
            b.setFilters(new android.text.InputFilter[]{
                new android.text.InputFilter.LengthFilter(1)});
            android.graphics.drawable.GradientDrawable bg =
                new android.graphics.drawable.GradientDrawable();
            bg.setCornerRadius(dp(10));
            bg.setColor(Color.parseColor("#15171E"));
            bg.setStroke(dp(1), Color.parseColor("#20242F"));
            b.setBackground(bg);
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(dp(44), dp(56));
            blp.setMargins(dp(3), 0, dp(3), 0);
            row.addView(b, blp);
            boxes[i] = b;

            b.addTextChangedListener(new android.text.TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int a, int c, int d) { }
                @Override public void onTextChanged(CharSequence s, int a, int c, int d) { }
                @Override public void afterTextChanged(android.text.Editable s) {
                    // reset the error tint as soon as the user starts typing again
                    android.graphics.drawable.GradientDrawable ok =
                        new android.graphics.drawable.GradientDrawable();
                    ok.setCornerRadius(dp(10));
                    if (s.length() == 1) {
                        ok.setColor(Color.parseColor("#16233A"));
                        ok.setStroke(dp(2), Color.parseColor("#2E6BD6"));
                    } else {
                        ok.setColor(Color.parseColor("#15171E"));
                        ok.setStroke(dp(1), Color.parseColor("#20242F"));
                    }
                    b.setBackground(ok);
                    err.setText("");
                    if (s.length() == 1 && idxBox < 5) boxes[idxBox + 1].requestFocus();
                    if (s.length() == 1 && idxBox == 5) {
                        // last digit filled: verify once the UI has settled
                        b.postDelayed(submit, 80);
                    }
                }
            });
            b.setOnKeyListener((v, keyCode, event) -> {
                // backspace on an empty box moves focus left
                if (event.getAction() == android.view.KeyEvent.ACTION_DOWN
                    && keyCode == android.view.KeyEvent.KEYCODE_DEL
                    && b.getText().length() == 0 && idxBox > 0) {
                    boxes[idxBox - 1].requestFocus();
                    boxes[idxBox - 1].setSelection(boxes[idxBox - 1].getText().length());
                    return true;
                }
                return false;
            });
        }

        page.addView(new View(this), new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(16)));

        TextView unlockBtn = new TextView(this);
        unlockBtn.setText("UNLOCK");
        unlockBtn.setTextColor(Color.WHITE);
        unlockBtn.setTextSize(14);
        unlockBtn.setTypeface(null, Typeface.BOLD);
        unlockBtn.setLetterSpacing(0.12f);
        unlockBtn.setGravity(Gravity.CENTER);
        unlockBtn.setClickable(true);
        android.graphics.drawable.GradientDrawable ubg = new android.graphics.drawable.GradientDrawable();
        ubg.setCornerRadius(dp(12));
        ubg.setColor(Color.parseColor("#2E6BD6"));
        unlockBtn.setBackground(ubg);
        unlockBtn.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(48)));
        unlockBtn.setOnClickListener(v -> submit.run());
        page.addView(unlockBtn);

        TextView cancel = new TextView(this);
        cancel.setText("Cancel");
        cancel.setTextColor(Color.parseColor("#9FB4D6"));
        cancel.setTextSize(13);
        cancel.setTypeface(null, Typeface.BOLD);
        cancel.setGravity(Gravity.CENTER);
        cancel.setClickable(true);
        cancel.setPadding(0, dp(14), 0, dp(6));
        page.addView(cancel);

        pinDialog = new android.app.AlertDialog.Builder(this).setView(page).create();
        pinDialog.setCancelable(true);
        pinDialog.show();
        pinDialog.getWindow().setBackgroundDrawable(
            new android.graphics.drawable.ColorDrawable(Color.parseColor("#0E0F14")));
        pinDialog.getWindow().setSoftInputMode(
            android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE);
        cancel.setOnClickListener(v -> pinDialog.dismiss());
        boxes[0].requestFocus();
    }

    private java.util.ArrayList<String> pendingAttrs;

    private static void applyAttr(Channel cur, String line,
            Pattern pKidKey, Pattern pJwk, Pattern pKidVal, Pattern pKeyVal,
            Pattern pDict, Pattern pUa, Pattern pRef, Pattern pType,
            Pattern pLType, Pattern pLicUrl) {
        Matcher k = pKidKey.matcher(line);
        if (k.find()) {
            cur.drmKid = k.group(1).toLowerCase();
            cur.drmKey = k.group(2).toLowerCase();
            cur.drmAlreadyB64 = false;
            return;
        }
        Matcher j = pJwk.matcher(line);
        if (j.find()) {
            String json = j.group(1);
            Matcher kid = pKidVal.matcher(json);
            Matcher key = pKeyVal.matcher(json);
            if (kid.find() && key.find()) {
                cur.drmKid = kid.group(1);   // already base64url
                cur.drmKey = key.group(1);
                cur.drmAlreadyB64 = true;
            }
            return;
        }
        Matcher dd = pDict.matcher(line);
        if (dd.find()) {
            cur.drmKid = dd.group(1).toLowerCase();
            cur.drmKey = dd.group(2).toLowerCase();
            cur.drmAlreadyB64 = false;
            return;
        }
        Matcher u = pUa.matcher(line);
        if (u.find()) cur.userAgent = u.group(1).trim();
        Matcher rf = pRef.matcher(line);
        if (rf.find()) cur.referrer = rf.group(1).trim();
        Matcher t = pType.matcher(line);
        if (t.find()) cur.manifestType = t.group(1).toLowerCase();
        // v3.13.1 — license_type selects the DRM scheme for license-server channels
        Matcher lt = pLType.matcher(line);
        if (lt.find()) {
            String v = lt.group(1).toLowerCase();
            if (v.contains("widevine")) cur.drmScheme = "widevine";
            else if (v.contains("playready")) cur.drmScheme = "playready";
            else if (v.contains("clearkey")) cur.drmScheme = "clearkey";
        }
        // v3.13.1 — license_key=<url> means a license SERVER, not an inline key
        Matcher lu = pLicUrl.matcher(line);
        if (lu.find()) cur.licenseUrl = lu.group(1).trim();
    }

    private void parseM3U(BufferedReader r) throws Exception {
        parseM3U(r, false, null, null);
    }

    /**
     * v3.16 — parse an M3U, optionally APPENDING to the current channel list instead
     * of replacing it. Appending is what multi-select playlists needs: every selected
     * source contributes its own channels to one merged list. `sourceName` is stamped
     * on each channel so the UI can tell which playlist a row came from.
     */
    private void parseM3U(BufferedReader r, final boolean append, final String sourceName, final String sourceUa) throws Exception {
        Pattern pKidKey = Pattern.compile(
            "license_key\\s*=\\s*([0-9a-fA-F]{16,64})\\s*:\\s*([0-9a-fA-F]{16,64})");
        Pattern pJwk = Pattern.compile(
            "license_key\\s*=\\s*(\\{.*\"keys\".*\\})\\s*$");
        Pattern pKidVal = Pattern.compile("\"kid\"\\s*:\\s*\"([A-Za-z0-9_\\-+/=]+)\"");
        Pattern pKeyVal = Pattern.compile("\"k\"\\s*:\\s*\"([A-Za-z0-9_\\-+/=]+)\"");
        Pattern pDict = Pattern.compile(
            "license_key\\s*=\\s*\\{\\s*[\"']?([0-9a-fA-F]{32})[\"']?\\s*:\\s*[\"']?([0-9a-fA-F]{32})[\"']?\\s*\\}");
        Pattern pUa = Pattern.compile("http-user-agent\\s*=\\s*(.+)$");
        Pattern pRef = Pattern.compile("http-referrer\\s*=\\s*(.+)$");
        Pattern pType = Pattern.compile("manifest_type\\s*=\\s*(\\w+)");
        Pattern pLType = Pattern.compile("license_type\\s*=\\s*(\\S+)");
        Pattern pLicUrl = Pattern.compile("license_key\\s*=\\s*(https?://\\S+)");
        Pattern pName = Pattern.compile(",([^,]+)$");
        Pattern pGroup = Pattern.compile("group-title\\s*=\\s*\"([^\"]*)\"");
        // v3.33.4 — channel logos: tvg-logo wins, group-logo is the fallback
        Pattern pLogoTvg = Pattern.compile("tvg-logo\\s*=\\s*\"([^\"]*)\"");
        Pattern pLogoGrp = Pattern.compile("group-logo\\s*=\\s*\"([^\"]*)\"");

        Channel cur = null;
        pendingAttrs = new ArrayList<>();
        final int baseCount;
        synchronized (channels) {
            if (!append) channels.clear();
            baseCount = channels.size();
            String line;
            while ((line = r.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty()) continue;
                if (line.startsWith("#EXTINF")) {
                    cur = new Channel();
                    cur.sourceUa = sourceUa;   // v3.33.21 — per-provider UA
                    Matcher m = pName.matcher(line);
                    cur.name = m.find() ? m.group(1).trim() : "Unknown";
                    Matcher g = pGroup.matcher(line);
                    cur.group = g.find() ? g.group(1) : "";
                    // v3.33.4 — capture the channel logo for the list rows
                    Matcher lt = pLogoTvg.matcher(line);
                    Matcher lgr = pLogoGrp.matcher(line);
                    cur.logo = lt.find() ? lt.group(1) : (lgr.find() ? lgr.group(1) : null);
                    if (cur.logo != null && cur.logo.trim().isEmpty()) cur.logo = null;
                    // apply any attrs that appeared BEFORE this #EXTINF
                    if (pendingAttrs != null) {
                        for (String pa : pendingAttrs) applyAttr(cur, pa,
                            pKidKey, pJwk, pKidVal, pKeyVal, pDict, pUa, pRef, pType, pLType, pLicUrl);
                        pendingAttrs.clear();
                    }
                } else if (line.startsWith("#KODIPROP") || line.startsWith("#EXTVLCOPT")) {
                    // some playlists put #KODIPROP BEFORE #EXTINF; buffer them
                    if (cur == null) {
                        if (pendingAttrs == null) pendingAttrs = new ArrayList<>();
                        pendingAttrs.add(line);
                        continue;
                    }
                    applyAttr(cur, line, pKidKey, pJwk, pKidVal, pKeyVal, pDict, pUa, pRef, pType, pLType, pLicUrl);
                } else if (!line.startsWith("#")) {
                    if (cur != null) {
                        cur.url = line;
                        if (sourceName != null) cur.sourceName = sourceName;
                        // v3.18.3 — pinned categories are a property of the default
                        // fermata playlist only; other sources keep their own groups.
                        cur.fromDefault = isDefaultSource(sourceName);
                        channels.add(cur);
                        cur = null;
                    }
                    if (pendingAttrs != null) pendingAttrs.clear();
                }
            }
        }
    }

    // ---------- playback ----------

    // v3.13.2 — a channel counts as radio exactly like the 📻 RADIO pinned
    // category: group name matches (?i)radio. Radio lets the screen sleep
    // (audio continues via PlaybackService); TV keeps the screen on.
    private static boolean isRadioChannel(Channel ch) {
        return ch.group != null && PINNED_PATTERNS[SLOT_RADIO].matcher(ch.group).find();
    }

    /**
     * v3.16.3 — replay the current channel only when that index still points at a
     * channel. A playlist delete/merge can shrink the list while the player is
     * retrying, and calling play() with a stale index closed the app.
     */
    private void replayCurrentIfValid() {
        if (currentChannelIndex >= 0 && currentChannelIndex < channels.size()) {
            play(currentChannelIndex);
        } else {
            currentChannelIndex = -1;
        }
    }

    private void play(int index) {
        if (index < 0 || index >= channels.size()) return;
        // v3.24.6 — reset the open clock on EVERY play() call. A retry of the same
        // channel used to inherit the timestamp of the previous attempt, so Ria recorded
        // a 19.7 s connect time for an open that actually took 2.8 s (the earlier attempt
        // never reached READY and its elapsed time was charged to the successful one).
        openStartedAt = android.os.SystemClock.elapsedRealtime();
        playbackStarted = false;
        boolean channelChanged = index != currentChannelIndex;   // v3.13.8
        Channel ch = channels.get(index);
        // v3.13.11 — [P] portal channels are PIN-locked: ask before opening a NEW one.
        // Retries/reloads of the same URL keep working (pinUnlockedFor still matches).
        if (isLockedChannel(ch) && !pinSessionUnlocked && !ch.url.equals(pinUnlockedFor)) {
            promptPin(ch, index);
            return;
        }
        currentChannelIndex = index;
        rememberRecent(ch);   // v3.33.19 — ⟳ RECENT list
        // v3.27.2 — the list must repaint when the active channel changes. Nothing
        // invalidated the adapter here, so the row that was playing before kept its
        // "▶ + blue bold" state and TWO rows looked active at once (screenshot:
        // 103 TV3 (rasmi) blue while 103 TV3 (clear HD) was the one playing).
        if (adapter != null && listView != null) {
            listView.post(() -> {
                try { adapter.notifyDataSetChanged(); } catch (Exception ignored) { }
            });
        }
        // v3.13.3 — remember this channel so the next launch can resume it
        prefs.edit().putString(KEY_LAST_CH, ch.url).apply();
        // v3.13.8 (Emperor pattern) — a fresh channel starts with a clean slate:
        // full retry budget and no auto-quality cap carried over from the old one.
        if (channelChanged) {
            appRetries = 0;
            parseRetries = 0;   // v3.27.1 — a different channel gets a fresh parse budget
            autoCapHeight = Integer.MAX_VALUE;
            autoCapBitrate = Integer.MAX_VALUE;
            autoStep = 0;
            lastBufferingAt = 0;
        }

        // v3.13.2 — screen behaviour per content type:
        // TV: keep the screen on while it plays (no auto-sleep mid-show).
        // Radio: allow screen-off; audio keeps playing in the background.
        if (isRadioChannel(ch)) {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            // v3.32.2 - name the station immediately on a radio->radio zap so the
            // persistent card never shows the previous station's name mid-switch.
            if (radioCard != null && radioCard.getVisibility() == View.VISIBLE
                && radioStationName != null) {
                radioStationName.setText(ch.name);
            }
        } else {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }

        boolean fromList = listShowing;  // v3.3: returning from the list screen?
        listShowing = false;
        titleBar.setVisibility(View.VISIBLE);
        playerContainer.setVisibility(View.VISIBLE);
        controlsBarRef.setVisibility(View.VISIBLE);
        currentEpgInfo = "";   // v3.33.43 - a new channel has no guide yet
        setChannelTitle(ch.name);  // v3.9 LIVE chip
        nowPlaying.setText(displayName(ch));                      // v3.33.37
        if (nowPlayingLandscape != null) nowPlayingLandscape.setText(ch.name);
        if (landscape && !isInPictureInPictureMode()) {
            showLandscapeUiThenAutoHide();
        } else if (!landscape) {
            rotBackBtn.setVisibility(View.GONE);
            if (landscapeBar != null) landscapeBar.setVisibility(View.GONE);
        }
        // v3.13.9 — a reload while already in PiP (stall recovery, retry) must not
        // re-show the chrome in the PiP window: keep it video-only like the first enter.
        if (isInPictureInPictureMode()) hideChromeForPip();

        stallHandler.removeCallbacks(stallCheck);
        releasePlayer();
        stopClearKeyServer();

        // v3.33.42 - a series has no stream of its own: ask for the episodes first.
        if (ch.isSeries) {
            showSeriesEpisodes(ch);
            return;
        }
        MediaItem.Builder mb = new MediaItem.Builder().setUri(ch.url);

        // v2.1 — live offset 25s di belakang live edge: 25s buffer padat di depan,
        // segment hiccup diserap tanpa interrupt. Dahulu ikut manifest
        // suggestedPresentationDelay 10s — terlalu dekat dgn edge, stutter kecil
        // terus terhumbung keluar DVR window 60s (punca "terskip ke depan").
        // v3.33.42 - a movie is NOT a live stream: the live offset would start it
        // 25 s in, and the back-to-live logic would chase an edge that does not exist.
        if (!ch.isVod) mb.setLiveConfiguration(new MediaItem.LiveConfiguration.Builder()
            .setTargetOffsetMs(LIVE_OFFSET_MS)        // main N saat di belakang live
            .setMinOffsetMs(10000L)                   // jangan paksa rapatkan dgn edge
            .setMaxOffsetMs(LIVE_OFFSET_MS + 15000L)  // selepas tu: catch-up perlahan
            // v3.20 — gentler catch-up. 0.97-1.05 chased the live edge hard, and on a
            // slow source every catch-up burst drained the buffer it had just built.
            // 0.95-1.03 keeps the buffer intact; a few seconds further behind live is
            // invisible.
            .setMinPlaybackSpeed(0.95f)
            .setMaxPlaybackSpeed(1.03f)
            .build());

        if (ch.drmKid != null && ch.drmKey != null) {
            try {
                clearKeyServer = new ClearKeyServer(clearKeyJson(ch));
                clearKeyServer.start();
                MediaItem.DrmConfiguration drm =
                    new MediaItem.DrmConfiguration.Builder(C.CLEARKEY_UUID)
                        .setLicenseUri(android.net.Uri.parse(
                            "http://127.0.0.1:" + clearKeyServer.port + "/"))
                        // v3.24.5 — multiSession must be TRUE for ClearKey. With false,
                        // media3 reuses one DRM session for every track and a re-key
                        // (or any hiccup in the localhost license handshake) leaves the
                        // decryptor with a stale 16-byte AES block while it still has
                        // ~2 KB of sample data to push through it - the crash the user
                        // saw: "ArrayIndexOutOfBounds src.length=65536 srcPos=63606
                        // dst.length=16 ... length=97". One session per key id avoids it.
                        .setMultiSession(true)
                        .setKeySetId(null)
                        .build();
                mb.setDrmConfiguration(drm);
                DiagLog.i("Drm", "ClearKey session on port " + clearKeyServer.port
                    + " kid=" + (ch.drmKid.length() > 8 ? ch.drmKid.substring(0, 8) + "…" : ch.drmKid));
            } catch (Exception e) {
                DiagLog.e("Drm", "setup failed", e);
                Toast.makeText(this, "DRM setup failed: " + e.getMessage(), Toast.LENGTH_LONG).show();
            }
        } else if (ch.licenseUrl != null && !ch.licenseUrl.isEmpty()) {
            // v3.13.1 — license-server DRM. Widevine/PlayReady fetch the key from
            // the URL; ClearKey with a URL is a remote ClearKey server. The scheme
            // comes from license_type (default Widevine, the common case).
            try {
                java.util.UUID uuid;
                if ("clearkey".equals(ch.drmScheme)) {
                    uuid = C.CLEARKEY_UUID;
                } else if ("playready".equals(ch.drmScheme)) {
                    uuid = C.PLAYREADY_UUID;
                } else {
                    uuid = C.WIDEVINE_UUID;
                }
                MediaItem.DrmConfiguration drm =
                    new MediaItem.DrmConfiguration.Builder(uuid)
                        .setLicenseUri(android.net.Uri.parse(ch.licenseUrl))
                        .setMultiSession(true)
                        .build();
                mb.setDrmConfiguration(drm);
            } catch (Exception e) {
                Toast.makeText(this, "DRM license setup failed: " + e.getMessage(),
                    Toast.LENGTH_LONG).show();
            }
        }
        MediaItem mediaItem = mb.build();
        // v3.12.7 — 1-slot portals (max_connections=1): one connection at a time,
        // no probe re-roll, no silent reconnect, 1 load retry instead of 5.
        boolean singleConn = isSingleConnHost(ch);

        // v3.23 — per-channel buffer profile, learned from this channel's own history.
        // A fast CDN channel starts in ~1 s; a portal that dribbles data waits for a
        // long cushion. Same code path, different numbers per URL.
        // (openStartedAt is set at the top of play(), so every attempt is timed fairly.)
        ChannelProfile.LoadProfile profile = channelProfile.profileFor(ch.url, (int) LIVE_OFFSET_MS);
        stallCountForChannel = 0;
        boolean isManifestCh = ch.url.contains(".m3u8") || ch.url.contains(".mpd")
            || "hls".equals(ch.manifestType) || "dash".equals(ch.manifestType)
            // v3.25.2 — playlists write #KODIPROP:manifest_type=mpd, which parses to
            // "mpd" (not "dash"). Missing it made every DASH entry look like endless-ts,
            // so the DASH path never ran and the channel died with INVALID_HTTP_CONTENT_TYPE.
            || "mpd".equals(ch.manifestType);
        // v3.24.1 — count the ATTEMPT here, not on READY: a channel that fails to open
        // (401, dead URL) must not look like "0 opens with 8 stalls".
        try { channelProfile.recordOpenStart(ch.url); } catch (Exception ignored) { }
        // v3.25 — for a [P] portal channel, ask the portal about the ACCOUNT before
        // blaming the stream. A single /player_api.php call reports expired / slot-full
        // without consuming a slot, so the user gets "slot full (1/1), close the other
        // device" instead of a wall of 401s. Runs on a background thread: the probe must
        // never delay or block playback.
        if (ch.url != null && ch.url.contains("://") && !isManifestCh && singleConn) {
            final String probeUrl = ch.url;
            final String probeName = ch.name;
            new Thread(() -> {
                try {
                    PortalProbe.Info info = PortalProbe.probe(probeUrl);
                    if (info != null) {
                        DiagLog.i("Portal", "[" + probeName + "] " + info.describe());
                        // v3.33.41 - say it on screen too: an expired account and a
                        // full slot look identical from the outside (a 401), so the
                        // user needs the REASON, not just the symptom.
                        final String why = info.describe();
                        uiHandler.post(() -> Toast.makeText(this, why,
                            Toast.LENGTH_LONG).show());
                    }
                } catch (Exception ignored) { }
            }, "portal-probe").start();
        }
        // v3.32.6 — the radio cushion is no longer a group-name special case: the
        // channel profile learns "audio-only" from the track list at READY and caps
        // the learned class there (ChannelProfile.forAudio). effStart/effRebuffer just
        // carry the profile numbers the player will actually use.
        int effStart = profile.startMs, effRebuffer = profile.rebufferMs;
        // v3.24 — record what we are about to do, so the diagnostics log shows the
        // channel, the profile chosen and why, without any guessing afterwards.
        DiagLog.i("Play", "open [" + ch.name + "] profile=" + profile.label
            + " start=" + effStart + "ms rebuffer=" + effRebuffer + "ms"
            + " | history=" + channelProfile.describe(ch.url)
            + " | " + (isManifestCh ? "manifest" : "endless-ts")
            + (singleConn ? " singleConn" : ""));

        // v3.21 — raw .ts / progressive HTTP feeds are served as ONE finite chunk:
        // when the server closes at Content-Length, read() reported end-of-input,
        // ExoPlayer fired STATE_ENDED and the channel restarted from zero. That is the
        // "play ~0.4 s then load again" loop. Manifest-based sources (HLS/DASH) handle
        // live internally, so endless mode is only for the rest.
        boolean isManifest = ch.url.contains(".m3u8") || ch.url.contains(".mpd")
            || "hls".equals(ch.manifestType) || "dash".equals(ch.manifestType)
            // v3.25.2 — playlists write #KODIPROP:manifest_type=mpd, which parses to
            // "mpd" (not "dash"). Missing it made every DASH entry look like endless-ts,
            // so the DASH path never ran and the channel died with INVALID_HTTP_CONTENT_TYPE.
            || "mpd".equals(ch.manifestType);
        boolean endless = !isManifest && !singleConn && !ch.isVod;

        DataSource.Factory dsFactory = new DefaultDataSource.Factory(this,
            new UaDataSource.Factory(uaOrNull(ch), ch.referrer, singleConn, endless));

        // v3.13.8 (Emperor pattern) — fail fast at the load layer: no blind retries;
        // HTTP 400/401/403/404/410 fail immediately (they never heal by retrying) so
        // the app layer can switch source. Everything else keeps the default backoff.
        androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy errorPolicy =
            new FailFastErrorPolicy();

        MediaSource src;
        boolean isDash = "dash".equals(ch.manifestType) || "mpd".equals(ch.manifestType)
            || (ch.manifestType == null && ch.url.contains(".mpd"));
        boolean isHls = "hls".equals(ch.manifestType)
            || (ch.manifestType == null && ch.url.contains(".m3u8"));

        if (isDash) {
            src = new DashMediaSource.Factory(dsFactory)
                .setLoadErrorHandlingPolicy(errorPolicy)
                .createMediaSource(mediaItem);
        } else if (isHls) {
            src = new HlsMediaSource.Factory(dsFactory)
                .setLoadErrorHandlingPolicy(errorPolicy)
                .createMediaSource(mediaItem);
        } else {
            src = new DefaultMediaSourceFactory(dsFactory)
                .setLoadErrorHandlingPolicy(errorPolicy)
                .createMediaSource(mediaItem);
        }

        // v2.4 — ADVANCE PREFETCH: buffer sehingga 35s DI DEPAN playhead.
        // v2.2/2.3 live offset 35s cuma posisi playhead; prefetch masih 2.5s
        // (config TiviMate lama) — sebab tu "stale" kerap walaupun main lambat.
        // Sekarang loader tarik segment terkini terus ke live edge & simpan
        // 35s — server slow 30s pun playback tak terjejas. Start/rebuffer
        // kekal 0.5s/1s (fast zap).
        androidx.media3.exoplayer.DefaultLoadControl loadControl =
            new androidx.media3.exoplayer.DefaultLoadControl.Builder()
                .setBufferDurationsMs(
                    profile.minBufferMs,
                    profile.maxBufferMs,
                    // v3.23 — per-channel: a fast CDN channel starts in ~1 s, a portal that
                    // dribbles data waits for a long cushion. Same code, learned per URL.
                    // v3.32.5 — radio progressive feeds use the short radio cushion above.
                    effStart,
                    effRebuffer)
                .setPrioritizeTimeOverSizeThresholds(true)
                .setBackBuffer(0, false)  // live TV: drop back-buffer, save RAM
                .build();
        bandwidthMeter = new androidx.media3.exoplayer.upstream.DefaultBandwidthMeter.Builder(this)
            .setInitialBitrateEstimate(2_000_000L)   // v3.20 — conservative ABR start
            .build();
        bandwidthMeter.addEventListener(uiHandler, speedListener);  // v3.12.6
        player = new ExoPlayer.Builder(this)
            .setBandwidthMeter(bandwidthMeter)
            .setLoadControl(loadControl)
            // v3.3 — Emperor TV playback upgrades:
            // prefer extension renderers (kalau ada) + auto fallback decoder bila
            // hardware codec gagal, dan bagi masa 5s untuk join live stream.
            .setRenderersFactory(makeRenderersFactory())
            // keep stream downloading while screen dims / audio-only background
            .setWakeMode(C.WAKE_MODE_NETWORK)
            // audio focus + mute speaker on unplugged headphones (no blast)
            .setAudioAttributes(new AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                .build(), true)
            .setHandleAudioBecomingNoisy(true)
            .build();
        if (fromList) {
            // v3.3 — container baru VISIBLE semula selepas showList (contoh lepas
            // back-gesture landscape exit). SurfaceView di-recreate semasa GONE /
            // rotation belum siap → measured size stale → video kecil. Rebuild
            // fresh di sini sebelum bind player.
            recreatePlayerView();
        }
        currentVideoInfo = "";  // v3.12.3 — reset info for the new channel
        audioOnlyStream = false;   // v3.32 — assume video until the track list says otherwise
        // v3.32.2 - keep the station card UP across a radio->radio zap: hiding it on
        // every open gave a black flash between two stations. Hide only when the
        // incoming channel is NOT in the radio group; READY's track detection then
        // re-affirms the final state (video track -> hide, audio-only -> show + name).
        if (radioCard != null && !isRadioChannel(ch)) radioCard.setVisibility(View.GONE);
        synchronized (speedSamples) { speedSamples.clear(); }
        if (videoInfo != null) videoInfo.setText("");
        applyQuality();  // v3.12 — apply saved quality cap to the new player
        playerView.setPlayer(player);
        player.addListener(new Player.Listener() {
            // v3.33.30 — anamorphic DASH (TV3: 640x480 with SAR 4:3 = 16:9 display):
            // some decoder paths drop the sample aspect ratio, so the picture lands
            // pillarboxed and vertically stretched. Apply the display aspect ratio
            // to the surface whenever the video size is announced.
            @Override
            public void onVideoSizeChanged(androidx.media3.common.VideoSize videoSize) {
                if (playerView != null && videoSize.height > 0 && videoSize.width > 0) {
                    // media3 1.5: the field is pixelWidthHeightRatio, and the aspect
                    // ratio lives on the AspectRatioFrameLayout content frame.
                    float ratio = videoSize.pixelWidthHeightRatio > 0
                        ? (float) videoSize.width * videoSize.pixelWidthHeightRatio / videoSize.height
                        : (float) videoSize.width / videoSize.height;
                    android.view.View cf = playerView.findViewById(
                        androidx.media3.ui.R.id.exo_content_frame);
                    if (cf instanceof androidx.media3.ui.AspectRatioFrameLayout) {
                        // v3.33.36 - the 16:9 / 4:3 display modes pin the ratio, so
                        // the source ratio must not overwrite them here.
                        if (displayMode != 3 && displayMode != 4) {
                            ((androidx.media3.ui.AspectRatioFrameLayout) cf).setAspectRatio(ratio);
                        }
                    }
                }
            }

            // v3.31.1 - the user reports "setiap kali buffer sekejap, sound volume tak
            // consistent". Nothing in the app calls setVolume(), so the change comes from
            // either audio focus (another app ducking us) or the audio track being
            // re-created after a rebuild. Log both so the next report is measurable
            // instead of guessed at.
            @Override
            public void onVolumeChanged(float volume) {
                DiagLog.i("Audio", "player volume -> " + volume);
            }

            @Override
            public void onPlayerError(PlaybackException error) {
                runOnUiThread(() -> handlePlayerError(error));   // v3.13.8
            }

            @Override
            public void onPlaybackStateChanged(int state) {
                if (state == Player.STATE_READY || state == Player.STATE_ENDED) {
                    stallHandler.removeCallbacks(stallCheck);
                }
                if (state == Player.STATE_READY) {
                    stallHandler.removeCallbacks(initialLoadCheck);  // v3.27.3 — it loaded
                    initLoadExtends = 0;                            // v3.27.4
                    playRetries = 0;  // recovered — reset the retry budget
                    parseRetries = 0; // v3.27.1 — clean playback clears parse budget too
                    bufferingCounted = true;   // v3.23 — next stall is a new episode
                    playbackStarted = true;    // v3.24.1 — only now can a rebuffer be a stall
                    // v3.24.9 — the profile needs the STREAM'S BITRATE, not the download
                    // speed. Every previous attempt measured how fast bytes arrived, which
                    // reports a 20 Mbps burst on a 1.6 Mbps feed (TV2/TV3 logged 22 Mbps)
                    // and then flips the profile between fast and cautious on every open.
                    // The declared bitrate of the selected video track is the honest number.
                    try {
                        long connectMs = android.os.SystemClock.elapsedRealtime() - openStartedAt;
                        long streamKbps = 0;
                        long audioKbps = 0;
                        androidx.media3.common.Tracks tracks = player.getCurrentTracks();
                        for (androidx.media3.common.Tracks.Group g : tracks.getGroups()) {
                            int type = g.getType();
                            if (!g.isSelected()) continue;
                            if (type != C.TRACK_TYPE_VIDEO && type != C.TRACK_TYPE_AUDIO) continue;
                            for (int i = 0; i < g.length; i++) {
                                if (!g.isTrackSupported(i)) continue;
                                androidx.media3.common.Format f = g.getTrackFormat(i);
                                if (f.bitrate <= 0) continue;
                                if (type == C.TRACK_TYPE_VIDEO) streamKbps = f.bitrate / 1000;
                                else if (audioKbps == 0) audioKbps = f.bitrate / 1000;
                            }
                        }
                        // v3.29.0 — audio-only streams (the radio feeds) have NO video
                        // track, so the old lookup fell through to the measured download
                        // rate and reported a startup burst as "19631kbps" on a 40 kbps
                        // station. The declared audio bitrate is the honest number; only
                        // fall back to measurement when nothing is declared (raw MPEG-TS,
                        // where the container carries no bitrate at all).
                        if (streamKbps <= 0 && audioKbps > 0) streamKbps = audioKbps;
                        if (streamKbps > 0 && audioKbps > 0 && streamKbps < 10_000) {
                            streamKbps += audioKbps;   // A/V total, video was not the whole stream
                        }
                        if (streamKbps <= 0) {
                            streamKbps = UaDataSource.measuredKbps(ch.url);
                            if (streamKbps <= 0) {
                                long bps = smoothedSpeedBps();
                                streamKbps = bps > 0 ? bps / 1000 : 0;
                            }
                            if (streamKbps > 25_000) streamKbps = 0;
                        }
                        channelProfile.recordReady(ch.url, connectMs, streamKbps);
                        // v3.30.7 - a manifest with no usable availability window reports a
                        // buffered position of ~9.2e12 ms (TSN SPORTS 1 NITRO logged
                        // "buffered=9223298373991s"), and C.TIME_UNSET arrives as a huge
                        // negative. Anything outside one day is not a measurement: log it
                        // as unknown instead of printing nonsense the user reads as a bug.
                        long bufMs = 0;
                        try {
                            long raw = player.getBufferedPosition();
                            if (raw > 0 && raw < 86_400_000L) bufMs = raw;
                        } catch (Exception ignored) { }
                        // v3.31.1 - name the audio track's format in the same line: if a
                        // rebuild lands on a different sample rate or channel count, the
                        // perceived loudness changes even when player volume is 1.0.
                        String audioFmt = "";
                        try {
                            for (androidx.media3.common.Tracks.Group g : tracks.getGroups()) {
                                if (!g.isSelected() || g.getType() != C.TRACK_TYPE_AUDIO) continue;
                                for (int i = 0; i < g.length; i++) {
                                    if (!g.isTrackSupported(i)) continue;
                                    androidx.media3.common.Format f = g.getTrackFormat(i);
                                    audioFmt = " | audio " + f.sampleRate + "Hz "
                                        + (f.channelCount > 0 ? f.channelCount + "ch " : "")
                                        + (f.sampleMimeType == null ? "" : f.sampleMimeType);
                                    break;
                                }
                                if (!audioFmt.isEmpty()) break;
                            }
                        } catch (Exception ignored) { }
                        DiagLog.i("Play", "ready in " + connectMs + "ms, buffered="
                            + (bufMs / 1000) + "s, bitrate="
                            + (streamKbps > 0 ? streamKbps + "kbps" : "unknown") + audioFmt);
                        // v3.32 - audio-only detection from the REAL track list: no
                        // selected video track at all. Radio feeds show the station
                        // card instead of a dead black box; anything with a video
                        // track renders video even if its group is named "radio".
                        boolean hasVideo = false;
                        for (androidx.media3.common.Tracks.Group g : tracks.getGroups()) {
                            if (g.getType() == C.TRACK_TYPE_VIDEO && g.isSelected()) { hasVideo = true; break; }
                        }
                        audioOnlyStream = !hasVideo;
                        // v3.32.6 — remember it: the learned audio flag caps the buffer
                        // cushion on the next open (auto-learning, not a name guess).
                        try { channelProfile.setAudioOnly(ch.url, audioOnlyStream); } catch (Exception ignored) { }
                        DiagLog.i("Audio", audioOnlyStream ? "audio-only stream: station card shown"
                                                           : "video track present");
                    } catch (Exception ignored) { }
                    // card state applies even if the format probe above threw
                    runOnUiThread(() -> showRadioCard(audioOnlyStream));
                }
                if (state == Player.STATE_BUFFERING) {
                    bufferingSince = System.currentTimeMillis();
                    onBufferingStarted();   // v3.13.8 — repeated buffering lowers quality
                    // v3.24.1 — the FIRST buffering of an open is the initial load, not a
                    // stall. Counting it made every channel look unstable.
                    if (playbackStarted && bufferingCounted) {
                        stallCountForChannel++;
                        bufferingCounted = false;
                        long buf = 0;
                        try { buf = player.getBufferedPosition(); } catch (Exception ignored) { }
                        DiagLog.w("Play", "REBUFFER (stall #" + stallCountForChannel
                            + ") buffered=" + (Math.max(0, buf) / 1000) + "s"
                            + " vol=" + (player != null ? player.getVolume() : -1));   // v3.33.4
                        try { channelProfile.recordStall(ch.url); } catch (Exception ignored) { }
                    } else {
                        DiagLog.i("Play", "initial buffering");
                    }
                }
                // v3.13.6 — a live stream that simply ENDS (server closed it, no
                // error event) used to do nothing. Route it through the same
                // retry/skip logic so it reloads instead of staying dead.
                // v3.21 — also covers a NON-live-labelled stream that ends: a raw .ts
                // feed whose server closed used to sit there dead because
                // isCurrentMediaItemLive() was false. Any ended stream while watching
                // now goes through recovery.
                if (state == Player.STATE_ENDED && !listShowing && player != null) {
                    handlePlaybackFailure("stream tamat");
                }
            }

            @Override
            public void onIsPlayingChanged(boolean isPlaying) {
                stallHandler.removeCallbacks(stallCheck);
                // v3.13.6 — arm the watchdog in BOTH cases: a stream that
                // silently stops (buffer dries up, no error) must be noticed,
                // not only the one that reports isPlaying=true.
                if (!listShowing) stallHandler.postDelayed(stallCheck, STALL_RELOAD_MS);
            }
        });
        // v3.33.4 — "volume turun naik" diagnostics: name the AAC decoder and the
        // input format on EVERY open/rebuild, plus the AudioTrack actually opened.
        // Hardware vs software AAC decoders (and the HE-AAC SBR stage) can differ in
        // output level, so the log must show whether a rebuild lands on a different
        // decoder before the swing is blamed on the source.
        player.addAnalyticsListener(new androidx.media3.exoplayer.analytics.AnalyticsListener() {
            @Override public void onAudioDecoderInitialized(
                    androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime et,
                    String decoderName, long initializedTimestampMs, long initializationDurationMs) {
                DiagLog.i("Audio", "decoder -> " + decoderName + " (init " + initializationDurationMs + "ms)");
            }
            @Override public void onAudioInputFormatChanged(
                    androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime et,
                    androidx.media3.common.Format f,
                    androidx.media3.exoplayer.DecoderReuseEvaluation reuse) {
                DiagLog.i("Audio", "input format " + f.sampleRate + "Hz "
                    + (f.channelCount > 0 ? f.channelCount + "ch " : "")
                    + (f.sampleMimeType == null ? "" : f.sampleMimeType)
                    + (f.codecs == null ? "" : " codecs=" + f.codecs)
                    + (f.bitrate > 0 ? " " + (f.bitrate / 1000) + "kbps" : ""));
            }
            @Override public void onAudioTrackInitialized(
                    androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime et,
                    androidx.media3.exoplayer.audio.AudioSink.AudioTrackConfig cfg) {
                DiagLog.i("Audio", "track enc=" + cfg.encoding + " rate=" + cfg.sampleRate
                    + " chCfg=" + cfg.channelConfig + " offload=" + cfg.offload
                    + " tunnel=" + cfg.tunneling);
            }
            @Override public void onDroppedVideoFrames(
                    androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime et,
                    int droppedFrames, long elapsedMs) {
                MainActivity.this.droppedFrames += droppedFrames;   // v3.33.36
            }
            @Override public void onAudioUnderrun(
                    androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime et,
                    int bufferSize, long bufferSizeMs, long elapsedSinceLastFeedMs) {
                DiagLog.w("Audio", "underrun buf=" + bufferSize + " filled=" + bufferSizeMs + "ms");
            }
        });
        player.setMediaSource(src);
        player.prepare();
        // v3.33.43 - ask the provider what is on now for this stream. One request per
        // channel, on a background thread, and the answer lands in the title bar's info
        // line next to the bitrate.
        if (ch.xtreamStreamId != null && !ch.xtreamStreamId.isEmpty()
                && !ch.xtreamStreamId.equals(lastEpgStreamId)) {
            lastEpgStreamId = ch.xtreamStreamId;
            final Channel ech = ch;
            new Thread(() -> {
                final String epg = fetchXtreamEpg(ech);
                if (epg.isEmpty()) return;
                uiHandler.post(() -> {
                    currentEpgInfo = epg;
                    setChannelTitle(currentTitleName);
                });
            }, "xtream-epg").start();
        }
        // v3.27.3 — arm an initial-load deadline. The stall watchdog is armed from
        // onIsPlayingChanged, which never fires when playback never starts, so a
        // source that opens the socket and then delivers nothing sat on "initial
        // buffering" forever (log: THR Gegar, 52 s with no READY and no error).
        stallHandler.removeCallbacks(initialLoadCheck);
        initLoadExtends = 0;    // v3.27.4 — fresh budget for this open
        stallHandler.postDelayed(initialLoadCheck, INITIAL_LOAD_TIMEOUT_MS);
        // v2.1 — recovery kekal posisi: sambung main dari tempat tertinggal
        // (ExoPlayer auto-clamp ke DVR window 60s). Live edge hanya untuk
        // buka channel baru.
        if (pendingSeekPos != C.TIME_UNSET) {
            player.seekTo(pendingSeekPos);
            pendingSeekPos = C.TIME_UNSET;
        }
        player.setPlayWhenReady(true);
        applyPlaybackSpeed();                       // v3.33.36
        // v3.12.8 — keep the process alive so audio survives the screen going off
        PlaybackService.start(this, ch.name, "Playing in background");
    }

    /** v2.1 — posisi playback masa failure, untuk sambung main di tempat sama. */
    private long pendingSeekPos = C.TIME_UNSET;

    /** v3.12.7 — hosts/lines that allow only ONE concurrent connection
     *  (verified via player_api.php: max_connections=1). Extra connections there
     *  kick the stream or get the account flagged, so pull strictly one at a time. */
    private static boolean isSingleConnHost(Channel ch) {
        String u = ch.url == null ? "" : ch.url.toLowerCase();
        String ua = ch.userAgent == null ? "" : ch.userAgent;
        return u.contains("iptv12k.com") || ua.startsWith("EmperorTV/");
    }

    private static String normalizeName(String n) {
        return n == null ? "" : n.toLowerCase().replaceAll("[^a-z0-9]", "");
    }

    /** v3.12.1 — another channel with the same normalized name but a different
     *  URL (alternate source). Prefer one that carries a DRM key. */
    /** v3.31.0 - park a source that answered 401/403 so it is not chosen as an alternate. */
    private void markUrlDead(String url) {
        if (url == null || url.isEmpty()) return;
        deadUrlUntil.put(url, System.currentTimeMillis() + DEAD_URL_COOLDOWN_MS);
    }

    /** v3.31.0 - true while a source is parked after a 401/403. */
    private boolean isUrlDead(String url) {
        if (url == null) return false;
        Long until = deadUrlUntil.get(url);
        if (until == null) return false;
        if (until <= System.currentTimeMillis()) {
            deadUrlUntil.remove(url);
            return false;
        }
        return true;
    }

    private int findAlternateChannel(int fromIdx) {
        if (fromIdx < 0 || fromIdx >= channels.size()) return -1;
        Channel cur = channels.get(fromIdx);
        String key = normalizeName(cur.name);
        if (key.isEmpty()) return -1;
        int anyMatch = -1;
        for (int i = 0; i < channels.size(); i++) {
            if (i == fromIdx) continue;
            Channel c = channels.get(i);
            if (!key.equals(normalizeName(c.name))) continue;
            if (c.url == null || c.url.equals(cur.url)) continue;
            if (isUrlDead(c.url)) continue;   // v3.31.0 - no ping-pong between two sources
            if (cur.drmKid == null && c.drmKid != null) return i;   // keyed source wins
            if (anyMatch < 0) anyMatch = i;
        }
        return anyMatch;
    }

    /** TiviMate-style failure handling: retry up to MAX_PLAY_RETRIES, then skip. */
    private void handlePlaybackFailure(String reason) {
        if (skippingDeadChannel) return;
        playRetries++;
        DiagLog.w("Play", "failure #" + playRetries + "/" + MAX_PLAY_RETRIES + " reason=" + reason);
        if (playRetries <= MAX_PLAY_RETRIES) {
            long pos = (player != null) ? player.getCurrentPosition() : C.TIME_UNSET;
            long delay = 2000L * playRetries;  // 2s, 4s, 6s backoff
            // v3.13.7 — silent auto-reload: no toast per retry, watching stays clean
            stallHandler.postDelayed(() -> {
                if (!listShowing && currentChannelIndex >= 0 && currentChannelIndex < channels.size()) {
                    pendingSeekPos = pos;
                    replayCurrentIfValid();
                }
            }, delay);
        } else {
            skipOrAlternate();
        }
    }

    /** v3.13.8 (Emperor pattern) — targeted recovery instead of blind retries:
     *  unparseable media re-prepares, 403/DRM get ONE extra attempt, network
     *  errors keep the full budget; anything else goes to alternate/skip. */
    private String lastErrorDiag = "";
    private void handlePlayerError(PlaybackException error) {
        int ec = error.errorCode;
        // v3.13.10 — keep a human-readable fingerprint for the final toast
        lastErrorDiag = error.getErrorCodeName();
        // v3.24 — log the error with its code and cause; this is the single most useful
        // line when the user reports "it stops" or "it says something wrong".
        DiagLog.e("Play", "player error " + error.getErrorCodeName()
            + " (code " + ec + ")"
            + (error.getCause() == null ? "" : " cause=" + error.getCause().getClass().getSimpleName()
                + (error.getCause().getMessage() == null ? "" : ": " + error.getCause().getMessage())),
            error);
        // v3.33.8 — the next line names each cause level with its top frames, so a
        // report says WHICH load failed (manifest vs segment vs extractor read) instead
        // of only "cause=EOFException".
        try {
            StringBuilder tb = new StringBuilder("cause trace:");
            Throwable c = error.getCause();
            for (int lvl = 0; c != null && lvl < 4; lvl++, c = c.getCause()) {
                tb.append(" [").append(lvl).append("] ").append(c.getClass().getSimpleName());
                StackTraceElement[] st = c.getStackTrace();
                for (int i = 0; i < st.length && i < 2; i++) tb.append(" @ ").append(st[i]);
            }
            DiagLog.e("Play", tb.toString());
        } catch (Exception ignored) { }
        // v3.24.1 — a channel that errors before ever reaching READY is remembered as a
        // FAILING channel, so its next open gets a heavy cushion instead of "fast".
        if (!playbackStarted && currentChannelIndex >= 0 && currentChannelIndex < channels.size()) {
            try { channelProfile.recordFail(channels.get(currentChannelIndex).url); }
            catch (Exception ignored) { }
        }
        // 1) unparseable container/manifest: the bytes themselves are wrong — a
        // truncated segment, or an error page read as MP4, which surfaces as
        // "Skipping atom with length > 2147483647". seekToDefaultPosition() +
        // prepare() keeps the same session on the same bad data, so the channel
        // sat there for ~40 s (log 21:31:07). Rebuild the player instead: the next
        // attempt opens a fresh HTTP session and can land on a clean segment.
        if (ec == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED
                || ec == PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED) {
            if (parseRetries < MAX_PARSE_RETRIES) {
                parseRetries++;
                DiagLog.w("Play", "damaged segment (unparseable), rebuilding player "
                        + parseRetries + "/" + MAX_PARSE_RETRIES);
                final long pos = player != null ? player.getCurrentPosition() : C.TIME_UNSET;
                stallHandler.postDelayed(() -> {
                    if (!listShowing && currentChannelIndex >= 0
                            && currentChannelIndex < channels.size()) {
                        pendingSeekPos = pos;
                        play(currentChannelIndex);
                    }
                }, 600L * parseRetries);
                return;
            }
            // Still unparseable after a clean rebuild: the source is serving broken
            // media, not a one-off. Reset and let the normal path skip it.
            parseRetries = 0;
            DiagLog.w("Play", "segment still unparseable after "
                    + MAX_PARSE_RETRIES + " rebuilds - skipping source");
            skipOrAlternate();
            return;
        }
        // 1a) v3.27.9 — fallen behind the live window. The HLS playlist has slid past
        // the position we were trying to start from, so re-preparing the SAME position
        // fails again. Jump to the default (live) position instead; this is the
        // documented recovery for this error and it is what Best 104 FM hit at
        // 23:50:34 after a 29 s stall ("buffered=-10s").
        if (ec == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
            DiagLog.w("Play", "behind live window - jumping to the live edge");
            if (player != null) {
                player.seekToDefaultPosition();
                player.prepare();
            }
            return;
        }
        // 1b) v3.24.5 — a runtime crash inside the DRM decryptor (the ClearKey
        // ArrayIndexOutOfBounds above). The player cannot recover its own decryption
        // state, so rebuild the player once for this channel; the new session starts
        // clean. Without this the channel stayed broken until the user re-opened it.
        if (ec == PlaybackException.ERROR_CODE_UNSPECIFIED
                && error.getCause() instanceof ArrayIndexOutOfBoundsException) {
            DiagLog.w("Drm", "decryptor crashed, rebuilding the player once");
            playRetries = 0;
            stallHandler.postDelayed(() -> {
                if (!listShowing && currentChannelIndex >= 0 && currentChannelIndex < channels.size()) {
                    play(currentChannelIndex);
                }
            }, 400);
            return;
        }
        // 2) classify the cause chain
        int http = -1;
        boolean drm = (ec >= 6000 && ec <= 6008) || ec == 4001;
        for (Throwable t = error.getCause(); t != null; t = t.getCause()) {
            if (http < 0 && t instanceof androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException) {
                http = ((androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException) t).responseCode;
            }
            if (t instanceof androidx.media3.exoplayer.drm.MediaDrmCallbackException
                    || t instanceof androidx.media3.exoplayer.drm.DrmSession.DrmSessionException) {
                drm = true;
            }
        }
        boolean is403 = http == 403;
        // v3.25 — a 401 on a [P] portal channel is almost always the ACCOUNT, not the
        // stream: the portal allows max_connections (often 1) and another device or app
        // already holds the slot. Say that instead of a generic HTTP error, and reuse the
        // cached probe so no extra request is made here.
        if (http == 401 && currentChannelIndex >= 0 && currentChannelIndex < channels.size()) {
            Channel cur = channels.get(currentChannelIndex);
            PortalProbe.Info info = PortalProbe.probe(cur.url);
            String why;
            if (info == null) {
                why = "Portal rejected the login (401)";
            } else {
                why = info.describe();
            }
            DiagLog.w("Portal", "[" + cur.name + "] 401 - " + why);
            Toast.makeText(this, why, Toast.LENGTH_LONG).show();
            markUrlDead(cur.url);   // v3.31.0 - stop bouncing back to this source
        } else if (http == 403 && currentChannelIndex >= 0 && currentChannelIndex < channels.size()) {
            markUrlDead(channels.get(currentChannelIndex).url);   // v3.31.0
        }
        boolean net = ec == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED
                || ec == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT
                || ec == PlaybackException.ERROR_CODE_IO_UNSPECIFIED;
        if (http > 0) lastErrorDiag += " (HTTP " + http + ")";   // v3.13.10
        // 3) retry only what can actually heal
        boolean retryable = net || ((is403 || drm) && appRetries == 0);
        if (retryable && playRetries < MAX_PLAY_RETRIES) {
            playRetries++;
            if (is403 || drm) appRetries++;
            long pos = player != null ? player.getCurrentPosition() : C.TIME_UNSET;
            long delay = 1500L * playRetries;
            stallHandler.postDelayed(() -> {
                if (!listShowing && currentChannelIndex >= 0 && currentChannelIndex < channels.size()) {
                    pendingSeekPos = pos;
                    replayCurrentIfValid();
                }
            }, delay);
            return;
        }
        skipOrAlternate();
    }

    /** Give up on this source: prefer a same-name alternate, else the next channel. */
    private void skipOrAlternate() {
        if (skippingDeadChannel) return;
        // v3.12.1 — no DRM key but a same-name source has one: switch at once
        if (currentChannelIndex >= 0 && currentChannelIndex < channels.size()
            && channels.get(currentChannelIndex).drmKid == null) {
            int alt = findAlternateChannel(currentChannelIndex);
            if (alt >= 0 && channels.get(alt).drmKid != null) {
                Toast.makeText(this, "Tiada kunci DRM — tukar ke sumber lain (" + channels.get(alt).name + ")",
                    Toast.LENGTH_LONG).show();
                skippingDeadChannel = true;
                stallHandler.postDelayed(() -> {
                    skippingDeadChannel = false;
                    playRetries = 0;
                    if (!listShowing) play(alt);
                }, 600);
                return;
            }
        }
        skippingDeadChannel = true;
        // v3.12.1 — try a same-name alternate source before jumping to the next channel
        final int alt = findAlternateChannel(currentChannelIndex);
        String diag = lastErrorDiag;
        lastErrorDiag = "";
        Toast.makeText(this, (alt >= 0
                ? "Sumber gagal"
                : "Channel mati")
                + (diag.isEmpty() ? "" : " [" + diag + "]")
                + (alt >= 0 ? " — cuba sumber lain…" : " — lompat ke channel seterusnya…"),
            Toast.LENGTH_LONG).show();
        stallHandler.postDelayed(() -> {
            skippingDeadChannel = false;
            playRetries = 0;
            appRetries = 0;
            if (!listShowing && alt >= 0) {
                play(alt);
            } else if (!listShowing && channels.size() > 1) {
                stepChannel(1);
            } else if (channels.size() <= 1) {
                showList();
            }
        }, 1200);
    }

    /** v3.13.6 — watchdog RE-ENABLED as a SOFT reload (the v3.1 version silently
     *  skipped; that is why a stopped stream never reloaded). If playback makes
     *  no progress for STALL_RELOAD_MS, reload the SAME channel from its current
     *  position. After MAX_STALL_RELOADS consecutive failures it falls through to
     *  the normal retry/skip logic. A deliberate pause is never touched. */
    private void onStallDetected() {
        if (player == null || listShowing || skippingDeadChannel) return;
        if (!player.getPlayWhenReady()) return;               // user paused on purpose
        long now = System.currentTimeMillis();
        if (player.isPlaying()) {
            if (stallHealthyAt == 0) stallHealthyAt = now;
            if (now - stallHealthyAt > 60000) stallReloads = 0;   // long healthy run resets budget
            stallHandler.postDelayed(stallCheck, STALL_RELOAD_MS);
            return;
        }
        // v3.20 — a SLOW source is not a DEAD source. If the loader is still filling
        // the buffer (bufferedPosition moving), re-preparing throws away the progress
        // it just made and restarts the wait from zero - that is the "stuck stuck"
        // loop. Leave it alone and check again shortly.
        long buffered = 0;
        long playPos = 0;
        try { buffered = player.getBufferedPosition(); } catch (Exception ignored) { }
        try { playPos = player.getCurrentPosition(); } catch (Exception ignored) { }
        boolean bufferGrew = buffered > lastStallBufferedPos + 2500;
        boolean posMoved = playPos > lastStallPositionMs + 400;
        lastStallBufferedPos = buffered;
        lastStallPositionMs = playPos;
        // v3.30.3 — "buffer growing" only proves the LOADER is alive before the first
        // frame. Once playback has started the only progress that matters is the PLAYHEAD.
        // Astro Ceria Feed 2 proved the old rule wrong: after an EOF-reopen its buffer
        // climbed 41 s -> 80 -> 168 -> 290 -> 330 -> 430 s across six REBUFFERs while
        // getCurrentPosition() never moved, and every 20 s check reset stallReloads to 0
        // because "buffered > last" — so the watchdog never escalated and the channel
        // stayed dead 5+ minutes (only a manual channel change recovered it).
        if (bufferGrew && posMoved) {
            stallHealthyAt = 0;
            stallReloads = 0;                                  // real progress
            frozenChecks = 0;
            stallHandler.postDelayed(stallCheck, STALL_RELOAD_MS);
            return;
        }
        if (bufferGrew && !playbackStarted) {
            stallHealthyAt = 0;
            stallReloads = 0;                                  // still joining: filling is progress
            stallHandler.postDelayed(stallCheck, STALL_RELOAD_MS);
            return;
        }
        if (!posMoved && buffered > 60000) {
            // v3.30.7 - a frozen playhead WITH a large buffer is a decoder/PTS stall, and
            // it does not need the buffer to be growing: TNT SPORTS 4 sat on a saturated
            // 3,571 s buffer (the DASH window) and still froze for 28 s twice. Requiring
            // "buffer grew" (v3.30.3) missed exactly that shape. Escalate to a full
            // rebuild after two consecutive frozen checks (~40 s).
            frozenChecks++;
            String curUrl = "";
            try { curUrl = channels.get(currentChannelIndex).url; } catch (Exception ignored) { }
            final boolean known = curUrl != null && frozenUrlHistory.contains(curUrl);
            final int need = known ? 1 : 2;   // v3.30.8 - adapt per URL, not per channel name
            DiagLog.w("Stall", "frozen playhead: buffered=" + (buffered / 1000)
                + "s pos=" + (playPos / 1000) + "s frozen=" + frozenChecks + "/" + need
                + (known ? " (repeat offender)" : ""));
            if (frozenChecks >= need) {
                if (curUrl != null && !curUrl.isEmpty()) frozenUrlHistory.add(curUrl);
                frozenChecks = 0;
                stallReloads = 0;
                if (bufferingCounted) {
                    stallCountForChannel++;
                    bufferingCounted = false;
                }
                handlePlaybackFailure("stream tersekat (decoder)");
                return;
            }
            stallHandler.postDelayed(stallCheck, STALL_RELOAD_MS);
            return;
        }
        if (bufferGrew) {
            stallHealthyAt = 0;
            stallReloads = 0;                                  // slow source, small buffer
            stallHandler.postDelayed(stallCheck, STALL_RELOAD_MS);
            return;
        }
        stallHealthyAt = 0;
        stallReloads++;
        // v3.23 — this channel is stalling: remember it (throttled to once per episode).
        if (bufferingCounted) {
            stallCountForChannel++;
            bufferingCounted = false;
        }
        DiagLog.w("Stall", "no progress: buffered=" + (buffered / 1000) + "s reload="
            + stallReloads + "/" + MAX_STALL_RELOADS
            + " pos=" + (player.getCurrentPosition() / 1000) + "s");
        if (stallReloads <= MAX_STALL_RELOADS) {
            // v3.20 — soft re-prepare: same player, same surface, no black frame.
            try {
                player.seekToDefaultPosition();
                player.prepare();
                player.setPlayWhenReady(true);
            } catch (Exception e) {
                long pos = player.getCurrentPosition();
                pendingSeekPos = pos;
                replayCurrentIfValid();
            }
            long backoff = STALL_RELOAD_MS * stallReloads;
            stallHandler.postDelayed(stallCheck, Math.min(backoff, 45000));
        } else {
            stallReloads = 0;
            handlePlaybackFailure("stream tersekat");
        }
    }

    private String activeUa() {
        String u = prefs.getString(KEY_UA, null);
        return (u == null || u.trim().isEmpty()) ? defaultUa() : u.trim();
    }

    private String uaOrNull(Channel ch) {
        if (ch.userAgent != null && !ch.userAgent.isEmpty()) return ch.userAgent;
        if (ch.sourceUa != null && !ch.sourceUa.isEmpty()) return ch.sourceUa;   // v3.33.21
        return activeUa();
    }

    // ------------------------------------------------------------------
    // v3.33.24 — in-player quick menu: a NON-MODAL side panel over the video.
    // It never blocks the drawer, the list or playback: opening one closes the
    // other, and every card closes the panel before it runs.
    // ------------------------------------------------------------------

    private android.widget.FrameLayout rootLayout;
    private android.widget.LinearLayout playerMenuPanel;
    private boolean playerMenuOpen;
    private android.view.View playerMenuScrim;              // v3.33.32 — tap-outside close

    private void showPlayerMenu() {
        Channel cur = null;
        synchronized (channels) {
            if (currentChannelIndex >= 0 && currentChannelIndex < channels.size()) {
                cur = channels.get(currentChannelIndex);
            }
        }
        if (cur == null) {
            Toast.makeText(this, "Tiada channel sedang main", Toast.LENGTH_SHORT).show();
            return;
        }
        if (playerMenuOpen) { closePlayerMenu(); return; }   // the button toggles
        if (rootLayout == null) return;
        if (playerMenuPanel == null) {
            playerMenuPanel = new android.widget.LinearLayout(this);
            playerMenuPanel.setOrientation(android.widget.LinearLayout.VERTICAL);
            playerMenuPanel.setPadding(dp(14), dp(12), dp(14), dp(12));
            android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
            bg.setCornerRadius(dp(14));
            bg.setColor(Color.parseColor("#EE12141B"));
            bg.setStroke(dp(1), Color.parseColor("#272C39"));
            playerMenuPanel.setBackground(bg);
            playerMenuPanel.setVisibility(View.GONE);
        }
        // v3.33.32 — scrim behind the sheet: a touch outside closes it, so the menu
        // no longer lingers over the video after a stray long-press.
        if (playerMenuScrim == null) {
            playerMenuScrim = new android.view.View(this);
            playerMenuScrim.setBackgroundColor(0x66000000);
            playerMenuScrim.setOnClickListener(v -> closePlayerMenu());
            playerMenuScrim.setVisibility(View.GONE);
        }
        if (playerMenuScrim.getParent() == null) {
            rootLayout.addView(playerMenuScrim, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }
        if (playerMenuPanel.getParent() == null) {
            rootLayout.addView(playerMenuPanel, new FrameLayout.LayoutParams(
                dp(300), ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.END | Gravity.CENTER_VERTICAL));
        }
        // rebuilt on every open so the favourite card reflects the live state
        playerMenuPanel.removeAllViews();
        final Channel ch = cur;

        // v3.33.48 - the OSD header bar: what is playing and how, in one line.
        android.widget.LinearLayout bar = new android.widget.LinearLayout(this);
        bar.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        android.graphics.drawable.GradientDrawable barBg =
            new android.graphics.drawable.GradientDrawable();
        barBg.setColor(Color.parseColor("#7FB3F0"));
        barBg.setCornerRadius(dp(3));
        bar.setBackground(barBg);
        bar.setPadding(dp(10), dp(6), dp(10), dp(6));
        android.widget.TextView bt = new android.widget.TextView(this);
        bt.setText(ch.name == null ? "" : ch.name.toUpperCase(java.util.Locale.US));
        bt.setTextColor(Color.parseColor("#04101F"));
        bt.setTextSize(12);
        bt.setTypeface(android.graphics.Typeface.MONOSPACE, Typeface.BOLD);
        bt.setSingleLine(true);
        bt.setEllipsize(android.text.TextUtils.TruncateAt.END);
        bar.addView(bt, new LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        android.widget.TextView bi = new android.widget.TextView(this);
        String info = currentVideoInfo == null ? "" : currentVideoInfo.replace("Speed: ", "");
        if (!info.isEmpty()) {
            bi.setText(info.toUpperCase(java.util.Locale.US));
            bi.setTextColor(Color.parseColor("#0A2440"));
            bi.setTextSize(10);
            bi.setTypeface(android.graphics.Typeface.MONOSPACE);
            bi.setSingleLine(true);
            bi.setPadding(dp(10), 0, 0, 0);
            bar.addView(bi, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        playerMenuPanel.addView(bar, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        android.view.View barGap = new android.view.View(this);
        barGap.setBackgroundColor(Color.parseColor("#0B0C10"));
        playerMenuPanel.addView(barGap, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(6)));

        // v3.33.32 — in landscape the sheet used to overflow the screen height and was
        // clipped with no way to scroll; wrap the cards in a height-bounded ScrollView.
        final int maxSheetH = (int) (getResources().getDisplayMetrics().heightPixels * 0.80f);
        final android.widget.ScrollView sheetScroll = new android.widget.ScrollView(this) {
            @Override protected void onMeasure(int wSpec, int hSpec) {
                super.onMeasure(wSpec, android.view.View.MeasureSpec.makeMeasureSpec(
                    maxSheetH, android.view.View.MeasureSpec.AT_MOST));
            }
        };
        sheetScroll.setVerticalScrollBarEnabled(true);
        final android.widget.LinearLayout sheetBody = new android.widget.LinearLayout(this);
        sheetBody.setOrientation(android.widget.LinearLayout.VERTICAL);

        // v3.33.48 - the OSD rows. Every row shows its CURRENT value, so the sheet
        // answers "what is set right now" without opening anything.
        boolean fav = isFav(ch);
        long sleepLeft = sleepRemainingMs();
        String bufLabel;
        try {
            bufLabel = channelProfile.profileFor(ch.url, (int) LIVE_OFFSET_MS)
                .label.toUpperCase(java.util.Locale.US);
        } catch (Throwable t) { bufLabel = null; }
        final java.util.List<View> osdRows = new java.util.ArrayList<>();
        osdRows.add(addOsdRow(sheetBody, "FAV", "Favourite", fav ? "ON" : "OFF", () -> {
            toggleFav(ch);
            Toast.makeText(this, isFav(ch) ? "Added to favourites"
                : "Removed from favourites", Toast.LENGTH_SHORT).show();
        }));
        osdRows.add(addOsdRow(sheetBody, "RLD", "Reload channel", null,
            () -> replayCurrentIfValid()));
        osdRows.add(addOsdRow(sheetBody, "AUD", "Audio track", selectedAudioLabel(),
            () -> showTrackDialog(C.TRACK_TYPE_AUDIO)));
        osdRows.add(addOsdRow(sheetBody, "TXT", "Subtitles", selectedTextLabel(),
            () -> showTrackDialog(C.TRACK_TYPE_TEXT)));
        osdRows.add(addOsdRow(sheetBody, "SLP", "Sleep timer",
            sleepLeft > 0 ? sleepClock(sleepLeft) : "OFF",
            () -> showSleepTimerDialog()));
        osdRows.add(addOsdRow(sheetBody, "BUF", "Buffer", bufLabel,
            () -> showBufferOverrideDialog(ch)));
        osdRows.add(addOsdRow(sheetBody, "DSP", "Display mode",
            DISPLAY_NAMES[displayMode].toUpperCase(java.util.Locale.US),
            () -> showDisplayModeDialog()));
        osdRows.add(addOsdRow(sheetBody, "ZM", "Zoom", zoomPct + "%",
            () -> showZoomDialog()));
        osdRows.add(addOsdRow(sheetBody, "SPD", "Speed",
            String.format(java.util.Locale.US, "%.2fx", playbackSpeed),
            () -> showSpeedDialog()));
        osdRows.add(addOsdRow(sheetBody, "STAT", "Stats overlay",
            statsOverlayOn ? "ON" : "OFF", () -> showStatsDialog()));
        osdRows.add(addOsdRow(sheetBody, "LST", "Channel list", null,
            () -> toggleLandscapeDrawer(true)));
        osdRows.add(addOsdRow(sheetBody, "BAR", "Control bar", null,
            () -> showLandscapeUiThenAutoHide()));
        osdRows.add(addOsdRow(sheetBody, "ESC", "Close menu", null,
            () -> { }));
        for (View r : osdRows) { if (r != null) r.setTag(r); }

        sheetScroll.addView(sheetBody, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        playerMenuPanel.addView(sheetScroll, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // v3.33.48 - an honest legend, not decorative padding.
        android.widget.TextView legend = new android.widget.TextView(this);
        legend.setText("TAP AN ITEM TO ACT  \u00b7  TAP OUTSIDE TO CLOSE");
        legend.setTextColor(Color.parseColor("#6B7280"));
        legend.setTextSize(9);
        legend.setTypeface(android.graphics.Typeface.MONOSPACE);
        legend.setLetterSpacing(0.12f);
        legend.setGravity(Gravity.CENTER);
        legend.setPadding(0, dp(8), 0, dp(2));
        playerMenuPanel.addView(legend, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        if (landscapeDrawerOpen) toggleLandscapeDrawer(false);   // must not stack
        playerMenuScrim.setVisibility(View.VISIBLE);              // v3.33.32
        playerMenuPanel.bringToFront();
        playerMenuPanel.setVisibility(View.VISIBLE);
        playerMenuOpen = true;
        logUiAction("player menu OPEN");                         // v3.33.33
    }

    private void closePlayerMenu() {
        playerMenuOpen = false;
        if (playerMenuPanel != null) playerMenuPanel.setVisibility(View.GONE);
        if (playerMenuScrim != null) playerMenuScrim.setVisibility(View.GONE);  // v3.33.32
    }

    /**
     * v3.33.48 - one OSD row: hotkey | label | CURRENT VALUE. Full width, thin
     * bottom divider, no card chrome. A null value renders as the open-item mark.
     */
    private android.widget.LinearLayout addOsdRow(android.widget.LinearLayout parent,
            String key, String label, String value, Runnable action) {
        android.widget.LinearLayout row = new android.widget.LinearLayout(this);
        row.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(46));
        row.setPadding(dp(12), 0, dp(12), 0);
        row.setClickable(true);

        android.widget.TextView k = new android.widget.TextView(this);
        k.setText(key);
        k.setTextColor(Color.parseColor("#6B7280"));
        k.setTextSize(10);
        k.setTypeface(android.graphics.Typeface.MONOSPACE);
        k.setLetterSpacing(0.08f);
        row.addView(k, new LinearLayout.LayoutParams(
            dp(52), ViewGroup.LayoutParams.WRAP_CONTENT));

        android.widget.TextView t = new android.widget.TextView(this);
        t.setText(label);
        t.setTextColor(Color.parseColor("#E7ECF4"));
        t.setTextSize(13);
        t.setTypeface(android.graphics.Typeface.MONOSPACE);
        t.setSingleLine(true);
        row.addView(t, new LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        android.widget.TextView v = new android.widget.TextView(this);
        v.setText(value == null ? "\u25b8" : value);
        v.setTextColor(Color.parseColor(value == null ? "#767E92" : "#7FB3F0"));
        v.setTextSize(10);
        v.setTypeface(android.graphics.Typeface.MONOSPACE);
        v.setSingleLine(true);
        row.addView(v, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // pressed state: the OSD selection bar
        android.graphics.drawable.StateListDrawable sl =
            new android.graphics.drawable.StateListDrawable();
        android.graphics.drawable.GradientDrawable pressed =
            new android.graphics.drawable.GradientDrawable();
        pressed.setColor(Color.parseColor("#12161F"));
        android.graphics.drawable.GradientDrawable idle =
            new android.graphics.drawable.GradientDrawable();
        idle.setColor(Color.TRANSPARENT);
        sl.addState(new int[]{android.R.attr.state_pressed}, pressed);
        sl.addState(new int[]{}, idle);
        row.setBackground(sl);

        row.setOnClickListener(act -> { closePlayerMenu(); action.run(); });

        android.view.View div = new android.view.View(this);
        div.setBackgroundColor(Color.parseColor("#16181F"));
        parent.addView(row, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        parent.addView(div, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));
        return row;
    }

    /** v3.33.48 - the selected audio track's label, for the OSD row's value. */
    private String selectedAudioLabel() {
        try {
            if (player == null) return null;
            androidx.media3.common.Tracks ts = player.getCurrentTracks();
            for (androidx.media3.common.Tracks.Group tg : ts.getGroups()) {
                if (tg.getType() != C.TRACK_TYPE_AUDIO) continue;
                for (int i = 0; i < tg.length; i++) {
                    if (!tg.isTrackSelected(i)) continue;
                    androidx.media3.common.Format f = tg.getTrackFormat(i);
                    if (f.label != null && !f.label.isEmpty()) return f.label;
                    if (f.language != null && !f.language.isEmpty()) {
                        return f.language.toUpperCase(java.util.Locale.US);
                    }
                    return "STEREO";
                }
            }
        } catch (Throwable ignored) { }
        return null;
    }

    /** v3.33.48 - the selected subtitle track's label, or OFF. */
    private String selectedTextLabel() {
        try {
            if (player == null) return null;
            androidx.media3.common.Tracks ts = player.getCurrentTracks();
            for (androidx.media3.common.Tracks.Group tg : ts.getGroups()) {
                if (tg.getType() != C.TRACK_TYPE_TEXT) continue;
                for (int i = 0; i < tg.length; i++) {
                    if (!tg.isTrackSelected(i)) continue;
                    androidx.media3.common.Format f = tg.getTrackFormat(i);
                    if (f.language != null && !f.language.isEmpty()) {
                        return f.language.toUpperCase(java.util.Locale.US);
                    }
                    return "ON";
                }
            }
        } catch (Throwable ignored) { }
        return null;
    }

    /** One rounded row of the side panel; the panel closes before the action runs. */
    private android.widget.LinearLayout playerMenuCard(String icon, String color,
            String title, Runnable action) {
        android.widget.LinearLayout row = new android.widget.LinearLayout(this);
        row.setOrientation(android.widget.LinearLayout.VERTICAL);
        row.setPadding(dp(12), dp(8), dp(12), dp(8));
        android.graphics.drawable.GradientDrawable cardBg = new android.graphics.drawable.GradientDrawable();
        cardBg.setCornerRadius(dp(10));
        cardBg.setColor(Color.parseColor("#1A1F2B"));
        cardBg.setStroke(dp(1), Color.parseColor("#272C39"));
        row.setBackground(cardBg);
        row.setClickable(true);
        android.widget.LinearLayout.LayoutParams lp = new android.widget.LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, dp(6));
        row.setLayoutParams(lp);
        android.widget.TextView t = new android.widget.TextView(this);
        t.setText(icon + "   " + title);
        t.setTextColor(Color.parseColor(color));
        t.setTextSize(13);
        t.setTypeface(null, Typeface.BOLD);
        row.addView(t);
        row.setOnClickListener(v -> {
            closePlayerMenu();
            action.run();
        });
        return row;
    }

    /** v3.33.24 — audio / subtitle track picker on the media3 Tracks API. */
    private void showTrackDialog(final int trackType) {
        if (player == null) return;
        androidx.media3.common.Tracks tracks = player.getCurrentTracks();
        java.util.ArrayList<androidx.media3.common.TrackGroup> groups = new java.util.ArrayList<>();
        java.util.ArrayList<Integer> fmtIdx = new java.util.ArrayList<>();
        java.util.ArrayList<String> labels = new java.util.ArrayList<>();
        for (androidx.media3.common.Tracks.Group tg : tracks.getGroups()) {
            if (tg.getType() != trackType) continue;
            for (int f = 0; f < tg.length; f++) {
                androidx.media3.common.Format fmt = tg.getTrackFormat(f);
                String label;
                if (trackType == C.TRACK_TYPE_AUDIO) {
                    label = (fmt.label != null ? fmt.label + "  " : "")
                        + (fmt.language != null ? "[" + fmt.language + "] " : "")
                        + (fmt.sampleRate > 0 ? fmt.sampleRate + " Hz  " : "")
                        + (fmt.channelCount > 0 ? fmt.channelCount + "ch" : "audio");
                } else {
                    label = fmt.label != null ? fmt.label
                        : (fmt.language != null ? "[" + fmt.language + "] subtitle" : "subtitle");
                }
                labels.add(label); groups.add(tg.getMediaTrackGroup()); fmtIdx.add(f);
            }
        }
        if (groups.isEmpty()) {
            Toast.makeText(this, trackType == C.TRACK_TYPE_AUDIO
                ? "No audio track detected" : "No subtitles detected",
                Toast.LENGTH_SHORT).show();
            return;
        }
        final boolean isText = trackType == C.TRACK_TYPE_TEXT;
        // v3.33.49 - OSD picker: rows, the selected track carries a checkmark, and
        // the two special actions live as rows instead of light-dialog buttons.
        java.util.List<String> keys = new java.util.ArrayList<>();
        java.util.List<String> lbls = new java.util.ArrayList<>();
        java.util.List<String> vv = new java.util.ArrayList<>();
        java.util.List<Integer> pickIdx = new java.util.ArrayList<>();   // index -> (group,fmt) slot
        int sel = -1;
        for (int i = 0; i < labels.size(); i++) {
            keys.add(isText ? "TXT" : "AUD");
            lbls.add(labels.get(i));
            vv.add(null);
            pickIdx.add(i);
        }
        // mark the selected track by re-reading the live selection state
        for (androidx.media3.common.Tracks.Group tg : tracks.getGroups()) {
            if (tg.getType() != trackType) continue;
            for (int f = 0; f < tg.length; f++) {
                if (!tg.isTrackSelected(f)) continue;
                int slot = -1;
                for (int i = 0; i < groups.size(); i++) {
                    if (groups.get(i) == tg.getMediaTrackGroup() && fmtIdx.get(i) == f) {
                        slot = i; break;
                    }
                }
                if (slot >= 0) { vv.set(slot, "\u2713"); sel = slot; }
            }
        }
        if (isText) {
            keys.add("TXT"); lbls.add("Turn off subtitles"); vv.add(null);
            pickIdx.add(-2);
        }
        keys.add("DEF"); lbls.add("Default (automatic)"); vv.add(null); pickIdx.add(-1);

        osdPicker(isText ? "Subtitles" : "Audio track", keys, lbls, vv, sel, w -> {
            int slot = pickIdx.get(w);
            if (slot == -1) {
                androidx.media3.common.TrackSelectionParameters.Builder pb =
                    player.getTrackSelectionParameters().buildUpon()
                        .clearOverridesOfType(trackType);
                if (isText) pb.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false);
                player.setTrackSelectionParameters(pb.build());
            } else if (slot == -2) {
                player.setTrackSelectionParameters(
                    player.getTrackSelectionParameters().buildUpon()
                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build());
                Toast.makeText(this, "Subtitles off", Toast.LENGTH_SHORT).show();
                return;
            } else {
                androidx.media3.common.TrackSelectionParameters.Builder pb =
                    player.getTrackSelectionParameters().buildUpon()
                        .clearOverridesOfType(trackType);
                if (isText) pb.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false);
                pb.setOverrideForType(new androidx.media3.common.TrackSelectionOverride(
                    groups.get(slot), fmtIdx.get(slot)));
                player.setTrackSelectionParameters(pb.build());
                Toast.makeText(this, "Track selected", Toast.LENGTH_SHORT).show();
            }
        });
    }

    private final android.os.Handler sleepHandler =
        new android.os.Handler(android.os.Looper.getMainLooper());
    private Runnable sleepAction;
    // v3.33.40 - the timer is stored as an ABSOLUTE end time, so the remaining
    // time can be shown (and stays right across a rotation) instead of only
    // living inside the pending callback.
    private long sleepEndAt = 0;
    private int sleepChosenMin = 0;              // which preset is armed (0 = none)
    private android.widget.TextView sleepChip;
    private final Runnable sleepTick = new Runnable() {
        @Override public void run() {
            updateSleepChip();
            if (sleepEndAt > 0) {
                uiHandler.postDelayed(this, 1000);
            }
        }
    };

    // ---------- v3.33.40 sleep timer ----------

    /** Remaining time in ms, 0 when the timer is off. */
    private long sleepRemainingMs() {
        if (sleepEndAt <= 0) return 0;
        long left = sleepEndAt - android.os.SystemClock.elapsedRealtime();
        return left > 0 ? left : 0;
    }

    /** "29:58" or "1:04:12" - the format the chip and the status line use. */
    private static String sleepClock(long ms) {
        long total = Math.max(0, ms) / 1000L;
        long h = total / 3600L, m = (total % 3600L) / 60L, sec = total % 60L;
        if (h > 0) {
            return String.format(java.util.Locale.US, "%d:%02d:%02d", h, m, sec);
        }
        return String.format(java.util.Locale.US, "%d:%02d", m, sec);
    }

    /** The always-visible chip over the video: it tells the user the timer is
     *  armed and how long is left, without opening anything. */
    private void updateSleepChip() {
        long left = sleepRemainingMs();
        if (left <= 0) {
            if (sleepChip != null) sleepChip.setVisibility(View.GONE);
            return;
        }
        if (sleepChip == null && playerContainer != null) {
            sleepChip = new android.widget.TextView(this);
            sleepChip.setTextSize(11);
            sleepChip.setTypeface(android.graphics.Typeface.MONOSPACE);
            sleepChip.setTextColor(Color.parseColor("#F2F4F8"));
            sleepChip.setPadding(dp(8), dp(5), dp(8), dp(5));
            android.graphics.drawable.GradientDrawable bg =
                new android.graphics.drawable.GradientDrawable();
            bg.setColor(0xCC2A2F3D);
            bg.setCornerRadius(dp(8));
            bg.setStroke(dp(1), Color.parseColor("#3A4152"));
            sleepChip.setBackground(bg);
            playerContainer.addView(sleepChip, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.END));
        }
        if (sleepChip != null) {
            sleepChip.setText("SLEEP " + sleepClock(left));
            sleepChip.setVisibility(View.VISIBLE);
        }
    }

    /** Arm / disarm the timer. minutes <= 0 turns it off. */
    private void setSleepTimer(int minutes) {
        if (sleepAction != null) {
            sleepHandler.removeCallbacks(sleepAction);
            sleepAction = null;
        }
        uiHandler.removeCallbacks(sleepTick);
        if (minutes <= 0) {
            sleepEndAt = 0;
            sleepChosenMin = 0;
            updateSleepChip();
            Toast.makeText(this, "Sleep timer off", Toast.LENGTH_SHORT).show();
            return;
        }
        sleepChosenMin = minutes;
        sleepEndAt = android.os.SystemClock.elapsedRealtime() + minutes * 60_000L;
        sleepAction = () -> {
            sleepEndAt = 0;
            sleepChosenMin = 0;
            updateSleepChip();
            uiHandler.removeCallbacks(sleepTick);
            stopPlaybackQuietly();
            Toast.makeText(this, "Sleep timer finished \u2014 playback stopped",
                Toast.LENGTH_LONG).show();
        };
        sleepHandler.postDelayed(sleepAction, minutes * 60_000L);
        uiHandler.postDelayed(sleepTick, 500);
        updateSleepChip();
        Toast.makeText(this, "Sleep timer set for " + minutes + " minutes",
            Toast.LENGTH_SHORT).show();
    }

    /** The redesigned timer page: heading, live status, presets with a checkmark. */
    private void showSleepTimerDialog() {
        final android.app.AlertDialog.Builder builder =
            new android.app.AlertDialog.Builder(this);
        final android.widget.LinearLayout page = new android.widget.LinearLayout(this);
        page.setOrientation(android.widget.LinearLayout.VERTICAL);
        page.setBackgroundColor(Color.parseColor("#0E0F14"));
        page.setPadding(dp(18), dp(16), dp(18), dp(14));

        android.widget.ScrollView scroll = new android.widget.ScrollView(this);
        scroll.setVerticalScrollBarEnabled(false);
        final android.widget.LinearLayout content = new android.widget.LinearLayout(this);
        content.setOrientation(android.widget.LinearLayout.VERTICAL);
        scroll.addView(content);
        page.addView(scroll, new android.widget.LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        android.widget.TextView head = new android.widget.TextView(this);
        head.setText("Sleep timer");
        head.setTextColor(Color.parseColor("#F2F4F8"));
        head.setTextSize(20);
        head.setTypeface(null, Typeface.BOLD);
        content.addView(head, new android.widget.LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        android.widget.TextView sub = new android.widget.TextView(this);
        sub.setText("Playback stops automatically when the timer runs out.");
        sub.setTextColor(Color.parseColor("#8B93A7"));
        sub.setTextSize(12);
        sub.setPadding(0, dp(6), 0, dp(14));
        content.addView(sub, new android.widget.LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // live status line - v3.33.44: 40sp so the countdown, not the title, is the
        // thing the eye lands on. The OFF state uses its own wording instead of a
        // dead "OFF", so the two states read as one component.
        final android.widget.TextView status = new android.widget.TextView(this);
        status.setTextSize(40);
        status.setTypeface(android.graphics.Typeface.MONOSPACE, Typeface.BOLD);
        status.setPadding(0, dp(2), 0, dp(2));
        content.addView(status, new android.widget.LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        final android.widget.TextView statusHint = new android.widget.TextView(this);
        statusHint.setText("REMAINING");
        statusHint.setTextColor(Color.parseColor("#8B93A7"));
        statusHint.setTextSize(11);
        statusHint.setTypeface(null, Typeface.BOLD);
        statusHint.setLetterSpacing(0.12f);
        statusHint.setPadding(0, 0, 0, dp(20));
        content.addView(statusHint, new android.widget.LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // the dialog handle, needed by the row click handlers below
        final android.app.AlertDialog[] handle = new android.app.AlertDialog[1];

        // preset rows
        final java.util.ArrayList<android.widget.LinearLayout> rows =
            new java.util.ArrayList<>();
        final int[] mins = {15, 30, 45, 60, 90};
        for (final int m : mins) {
            final android.widget.LinearLayout row = sleepPresetRow(m);
            rows.add(row);
            content.addView(row, new android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            row.setOnClickListener(v -> {
                setSleepTimer(m);
                if (handle[0] != null) handle[0].dismiss();
            });
        }

        // v3.33.44 - "Turn off" used to look exactly like a duration, so it read as a
        // sixth option. It is now a separate terminal action: a divider, then a red
        // text action with no card around it.
        final android.view.View offDivider = new android.view.View(this);
        android.graphics.drawable.GradientDrawable divBg =
            new android.graphics.drawable.GradientDrawable();
        divBg.setColor(Color.parseColor("#262A36"));
        offDivider.setBackground(divBg);
        android.widget.LinearLayout.LayoutParams divLp =
            new android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(1));
        divLp.topMargin = dp(20);
        content.addView(offDivider, divLp);

        final android.widget.TextView offRow = new android.widget.TextView(this);
        offRow.setText("Turn off sleep timer");
        offRow.setTextColor(Color.parseColor("#E88B84"));
        offRow.setTextSize(14);
        offRow.setGravity(Gravity.CENTER_VERTICAL);
        offRow.setPadding(dp(2), 0, dp(2), 0);
        offRow.setClickable(true);
        android.widget.LinearLayout.LayoutParams offLp =
            new android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(48));
        offLp.topMargin = dp(4);
        content.addView(offRow, offLp);
        offRow.setVisibility(sleepEndAt > 0 ? View.VISIBLE : View.GONE);
        offRow.setOnClickListener(v -> {
            setSleepTimer(0);
            if (handle[0] != null) handle[0].dismiss();
        });

        // live countdown while the page is open
        final Runnable tick = new Runnable() {
            @Override public void run() {
                long left = sleepRemainingMs();
                if (left > 0) {
                    status.setText(sleepClock(left));
                    status.setTextSize(40);
                    status.setTypeface(android.graphics.Typeface.MONOSPACE, Typeface.BOLD);
                    status.setTextColor(Color.parseColor("#8AB4F8"));
                    statusHint.setText("REMAINING");
                    statusHint.setTextColor(Color.parseColor("#8B93A7"));
                } else {
                    // v3.33.44 - the OFF state keeps the same slot but says what it is.
                    status.setText("Not set");
                    status.setTextSize(24);
                    status.setTypeface(null, Typeface.BOLD);
                    status.setTextColor(Color.parseColor("#767E92"));
                    statusHint.setText("CHOOSE A DURATION");
                    statusHint.setTextColor(Color.parseColor("#6B7280"));
                }
                // the "Turn off" action only exists while a timer is armed
                offRow.setVisibility(left > 0 ? View.VISIBLE : View.GONE);
                offDivider.setVisibility(left > 0 ? View.VISIBLE : View.GONE);
                // the checkmark follows the armed preset, and the selected row is
                // painted so the choice is obvious at a glance
                for (android.widget.LinearLayout r : rows) {
                    android.widget.TextView c =
                        (android.widget.TextView) r.findViewWithTag("sleepcheck");
                    if (c == null) continue;
                    int mins0 = (Integer) r.getTag();
                    boolean on = mins0 > 0 && mins0 == sleepChosenMin && left > 0;
                    c.setVisibility(on ? View.VISIBLE : View.GONE);
                    android.widget.TextView lb = (android.widget.TextView) r.getChildAt(0);
                    android.graphics.drawable.GradientDrawable g =
                        new android.graphics.drawable.GradientDrawable();
                    g.setCornerRadius(dp(10));
                    if (on) {
                        g.setColor(Color.parseColor("#1B2434"));
                        g.setStroke(dp(2), Color.parseColor("#8AB4F8"));
                        if (lb != null) {
                            lb.setTextColor(Color.parseColor("#F2F4F8"));
                            lb.setTypeface(null, Typeface.BOLD);
                        }
                    } else {
                        g.setColor(Color.parseColor("#16181F"));
                        g.setStroke(dp(1), Color.parseColor("#2A3040"));
                        if (lb != null) {
                            lb.setTextColor(Color.parseColor("#D7DBE3"));
                            lb.setTypeface(null, Typeface.NORMAL);
                        }
                    }
                    r.setBackground(g);
                }
                uiHandler.postDelayed(this, 1000);
            }
        };
        tick.run();

        builder.setView(page);
        final android.app.AlertDialog dlg = builder.create();
        handle[0] = dlg;
        dlg.setOnDismissListener(d -> uiHandler.removeCallbacks(tick));
        dlg.show();
        dlg.getWindow().setLayout(ViewGroup.LayoutParams.MATCH_PARENT, fitDialogHeight(460));
        dlg.getWindow().setBackgroundDrawable(
            new android.graphics.drawable.ColorDrawable(Color.parseColor("#0E0F14")));
    }

    /** One preset row: title on the left, a checkmark on the right when active.
     *  The row's tag carries its minutes (-1 = the "Turn off" row). */
    private android.widget.LinearLayout sleepPresetRow(int minutes) {
        android.widget.LinearLayout row = new android.widget.LinearLayout(this);
        row.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(16), 0, dp(16), 0);
        row.setMinimumHeight(dp(48));
        android.graphics.drawable.GradientDrawable bg =
            new android.graphics.drawable.GradientDrawable();
        bg.setColor(Color.parseColor("#16181F"));
        bg.setCornerRadius(dp(10));
        bg.setStroke(dp(1), Color.parseColor("#2A3040"));
        row.setBackground(bg);
        row.setClickable(true);

        android.widget.TextView label = new android.widget.TextView(this);
        label.setText(minutes + " minutes");
        label.setTextSize(15);
        label.setTextColor(Color.parseColor("#D7DBE3"));
        row.addView(label, new android.widget.LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        android.widget.TextView check = new android.widget.TextView(this);
        check.setText("\u2713");
        check.setTextSize(16);
        check.setTextColor(Color.parseColor("#8AB4F8"));
        check.setVisibility(View.GONE);
        check.setTag("sleepcheck");
        row.addView(check, new android.widget.LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        row.setTag(Integer.valueOf(minutes));
        return row;
    }

    /** v3.3 — Emperor TV renderer setup: prefer extension (ffmpeg) renderers bila
     *  ada, auto-fallback decoder bila hardware codec gagal, dan beri 5s masa
     *  utk join live stream tanpa abort. */
    private androidx.media3.exoplayer.DefaultRenderersFactory makeRenderersFactory() {
        androidx.media3.exoplayer.DefaultRenderersFactory rf =
            new androidx.media3.exoplayer.DefaultRenderersFactory(this);
        // v3.33.29 — EXTENSION_RENDERER_MODE_ON (was PREFER): the FFmpeg software
        // decoder must stay a FALLBACK. Under PREFER it decoded channels like TV3
        // (biasa) itself and reported the aspect ratio wrong; ON keeps hardware
        // decoding for every codec the device has, FFmpeg only for the rest.
        rf.setExtensionRendererMode(
            androidx.media3.exoplayer.DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON);
        rf.setEnableDecoderFallback(true);
        rf.setAllowedVideoJoiningTimeMs(5000);
        return rf;
    }

    private static String clearKeyJson(Channel ch) {
        if (ch.drmAlreadyB64) {
            // JWK input: kid/key already base64url
            return "{\"keys\":[{\"kty\":\"oct\",\"kid\":\"" + ch.drmKid
                + "\",\"k\":\"" + ch.drmKey + "\"}],\"type\":\"temporary\"}";
        }
        return "{\"keys\":[{\"kty\":\"oct\",\"kid\":\"" + b64url(ch.drmKid)
            + "\",\"k\":\"" + b64url(ch.drmKey) + "\"}],\"type\":\"temporary\"}";
    }

    static String b64url(String hex) {
        byte[] bytes = new byte[hex.length() / 2];
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
        }
        return android.util.Base64.encodeToString(bytes,
            android.util.Base64.URL_SAFE | android.util.Base64.NO_WRAP
                | android.util.Base64.NO_PADDING);
    }

    // ---------- ui helpers ----------

    private void showList() {
        listShowing = true;
        currentChannelIndex = -1;  // user intentionally left the player; don't auto-resume
        playRetries = 0;
        parseRetries = 0;          // v3.27.1 — leaving the player clears the parse budget
        skippingDeadChannel = false;
        stallHandler.removeCallbacks(stallCheck);
        stallHandler.removeCallbacks(initialLoadCheck);   // v3.27.3
        titleBar.setVisibility(View.GONE);
        playerContainer.setVisibility(View.GONE);
        controlsBarRef.setVisibility(View.GONE);
        uiHandler.removeCallbacks(autoHideLandscapeUi);
        landscapeUiVisible = false;
        rotBackBtn.setVisibility(View.GONE);
        if (landscapeBar != null) landscapeBar.setVisibility(View.GONE);
        if (landscape) setLandscape(false);
        releasePlayer();
        stopClearKeyServer();
        // v3.12.8 — user deliberately left the player: stop background audio
        PlaybackService.stop(this);
        // v3.13.2 — nothing playing: let the screen sleep again
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        // v3.13.6 — leaving playback resets the stall-reload budget
        stallReloads = 0;
        stallHealthyAt = 0;
        lastStallBufferedPos = 0;   // v3.20 — new source, new progress baseline
        lastStallPositionMs = 0;    // v3.30.3
        frozenChecks = 0;
        // v3.13.13 — [P] lock is session-based: leaving the player keeps the
        // session unlocked; it re-locks only when the app goes to the background.
    }

    private void releasePlayer() {
        if (player != null) {
            player.release();
            player = null;
        }
    }

    // v3.12.9 — the notification's Stop action arrives from PlaybackService,
    // possibly while this Activity is stopped (screen off) or already destroyed.
    // A static handle lets the service reach the live instance; when there is
    // none the player is gone anyway, so there is nothing left to stop.
    private static MainActivity liveInstance;

    static void requestStopPlayback() {
        final MainActivity a = liveInstance;
        if (a == null) return;
        a.runOnUiThread(() -> {
            try {
                a.stopPlaybackFromNotification();
            } catch (Exception e) {
                android.util.Log.w("MyTV", "stop from notification failed", e);
            }
        });
    }

    private void stopPlaybackFromNotification() {
        if (player == null && listShowing) return;   // nothing playing
        showList();                                  // releases player + stops service
    }

    private void stopClearKeyServer() {
        if (clearKeyServer != null) {
            clearKeyServer.stop();
            clearKeyServer = null;
        }
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private int portraitPlayerHeight() {
        // "awal-awal buka" size — the original big player look.
        // v3.11.4 — use the REAL display height (system metrics), not the activity's:
        // after PiP expand the activity metrics are still PiP-window-sized, so
        // 42% of them produced a tiny player. System metrics always reflect the
        // full screen.
        // v3.33.51 — system metrics STILL rotate: heightPixels in landscape is the
        // short side (1080), so a restore computed while the rotation was pending
        // gave 1080*0.42=453px instead of 972px — the "player separuh" after exiting
        // landscape fullscreen. Use the physical LONG side, rotation-proof.
        android.util.DisplayMetrics sm = getResources().getSystem().getDisplayMetrics();
        int realH = Math.max(sm.widthPixels, sm.heightPixels);
        return (int) (realH * 0.42f);
    }

    /** Rebuilds the PlayerView so the video surface measures fresh at the current
     *  container size. SurfaceView keeps stale measured sizes across big resizes
     *  (landscape/PiP), rendering as a small centered thumbnail — recreating fixes it. */
    private void recreatePlayerView() {
        playerContainer.removeAllViews();
        playerView = createPlayerView();
        playerView.setKeepContentOnPlayerReset(true);
        playerView.setUseController(true);
        playerView.setOnTouchListener(new SwipeListener());
        playerContainer.addView(playerView, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        // v3.33.36 - a fresh PlayerView is a fresh content frame: the aspect guard
        // and the zoom listener belong to the OLD instance and must be re-armed.
        aspectGuardSet = false;
        zoomListenerSet = false;
        // v3.29.5 — removeAllViews() above also detached the landscape drawer, which is
        // why the channels button appeared to do nothing: toggleLandscapeDrawer() was
        // flipping visibility on a panel that no longer had a parent. Re-attach the
        // overlays on top of the fresh player view every time the surface is rebuilt.
        attachLandscapeDrawerOverlay();
        // v3.32.1 — removeAllViews() detached the radio station card too: showRadioCard()
        // was then flipping visibility on a view with no parent, so audio-only channels
        // (Fly FM, Kedah FM) still showed a blank black box. Re-attach it above the
        // fresh player view; its visibility state is restored by the pending
        // showRadioCard(audioOnlyStream) call on READY, and stayGone here avoids a
        // one-frame flash of the card on a video channel.
        if (radioCard == null) radioCard = buildRadioCard();
        radioCard.setVisibility(View.GONE);
        playerContainer.addView(radioCard, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        // v3.33.36 - the rebuilt surface loses the display mode, the zoom and the
        // stats overlay (playerContainer is wiped above), so re-assert them.
        applyDisplaySettings();
        applyPlaybackSpeed();
        // v3.33.40 - the chip lives on playerContainer, which is wiped above.
        sleepChip = null;
        updateSleepChip();
        if (statsOverlayOn) {
            if (statsOverlay == null) statsOverlay = buildStatsOverlay();
            if (statsOverlay.getParent() == null) {
                playerContainer.addView(statsOverlay, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP | Gravity.START));
            }
            statsOverlay.setVisibility(View.VISIBLE);
            uiHandler.removeCallbacks(statsTick);
            uiHandler.postDelayed(statsTick, 500);
        }
    }

    /** v3.29.5 — (re)attach the landscape drawer above the player. Safe to call when the
     *  drawer was never built (portrait-only paths) and idempotent when already attached. */
    private void attachLandscapeDrawerOverlay() {
        if (playerContainer == null) return;
        if (landscapeDrawerScrim != null) {
            android.view.ViewParent p = landscapeDrawerScrim.getParent();
            if (p instanceof ViewGroup) ((ViewGroup) p).removeView(landscapeDrawerScrim);
            playerContainer.addView(landscapeDrawerScrim, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }
        if (landscapeDrawerPanel != null) {
            android.view.ViewParent p = landscapeDrawerPanel.getParent();
            if (p instanceof ViewGroup) ((ViewGroup) p).removeView(landscapeDrawerPanel);
            playerContainer.addView(landscapeDrawerPanel, new FrameLayout.LayoutParams(
                dp(560), ViewGroup.LayoutParams.MATCH_PARENT));
        }
    }

    /** v3.32 - apply the audio-only card state: visible with the station name on a
     *  pure audio stream, GONE the moment any video track is selected. */
    private void showRadioCard(boolean audioOnly) {
        if (radioCard == null || radioStationName == null) return;
        if (audioOnly) {
            String name = currentTitleName == null || currentTitleName.isEmpty()
                ? (nowPlaying != null ? nowPlaying.getText().toString() : "")
                : currentTitleName;
            radioStationName.setText(name);
            radioCard.setVisibility(View.VISIBLE);
        } else {
            radioCard.setVisibility(View.GONE);
        }
    }

    /** v3.32 - the audio-only station card. One rounded surface, a drawn note glyph,
     *  station name and a small-caps AUDIO ONLY caption; mirrors the control-bar
     *  token palette so it reads as part of the app, not an error page. */
    private FrameLayout buildRadioCard() {
        FrameLayout card = new FrameLayout(this);
        card.setClickable(true);   // swallow taps so they never reach the player controls

        android.graphics.drawable.GradientDrawable bg =
            new android.graphics.drawable.GradientDrawable();
        bg.setColors(new int[]{0xFF10131B, 0xFF0E0F14});
        bg.setOrientation(android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM);
        card.setBackground(bg);

        LinearLayout center = new LinearLayout(this);
        center.setOrientation(LinearLayout.VERTICAL);
        center.setGravity(android.view.Gravity.CENTER);

        // rounded tile with the drawn note glyph (same palette as VectorIcon)
        FrameLayout tile = new FrameLayout(this);
        android.graphics.drawable.GradientDrawable tileBg =
            new android.graphics.drawable.GradientDrawable();
        tileBg.setColor(Color.parseColor("#1A1F2B"));
        tileBg.setStroke(dp(1), Color.parseColor("#2A3242"));
        tileBg.setCornerRadius(dp(14));
        tile.setBackground(tileBg);
        int tileSide = dp(72);
        android.widget.ImageView glyph = new android.widget.ImageView(this);
        glyph.setImageDrawable(radioGlyph());
        glyph.setScaleType(android.widget.ImageView.ScaleType.CENTER);
        tile.addView(glyph, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        LinearLayout.LayoutParams tileLp = new LinearLayout.LayoutParams(tileSide, tileSide);
        tileLp.bottomMargin = dp(14);
        center.addView(tile, tileLp);

        radioStationName = new android.widget.TextView(this);
        radioStationName.setTextColor(Color.WHITE);
        radioStationName.setTextSize(17);
        radioStationName.setTypeface(null, Typeface.BOLD);
        radioStationName.setGravity(android.view.Gravity.CENTER);
        radioStationName.setMaxLines(2);
        radioStationName.setEllipsize(android.text.TextUtils.TruncateAt.END);
        radioStationName.setPadding(dp(24), 0, dp(24), 0);
        center.addView(radioStationName, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        radioCaption = new android.widget.TextView(this);
        radioCaption.setTextColor(Color.parseColor("#8B93A7"));
        radioCaption.setTextSize(11);
        radioCaption.setTypeface(null, Typeface.BOLD);
        radioCaption.setLetterSpacing(0.12f);
        radioCaption.setAllCaps(true);
        radioCaption.setPadding(0, dp(6), 0, 0);
        radioCaption.setText("Audio only \u00b7 Live radio");
        center.addView(radioCaption, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // v3.32.2 - app brand, quiet small-caps footer inside the card
        radioBrand = new android.widget.TextView(this);
        radioBrand.setTextColor(Color.parseColor("#5A6273"));
        radioBrand.setTextSize(10);
        radioBrand.setTypeface(null, Typeface.BOLD);
        radioBrand.setLetterSpacing(0.14f);
        radioBrand.setAllCaps(true);
        radioBrand.setPadding(0, dp(14), 0, 0);
        radioBrand.setText("MYTV IPTV");
        center.addView(radioBrand, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.gravity = android.view.Gravity.CENTER;
        card.addView(center, clp);
        return card;
    }

    /** v3.32 - a Canvas-drawn musical note on a 24dp grid, tinted like the
     *  control-bar glyphs (#E6EAF2 stroke look via filled shapes). */
    private android.graphics.drawable.Drawable radioGlyph() {
        final int col = Color.parseColor("#E6EAF2");
        return new android.graphics.drawable.Drawable() {
            private final android.graphics.Paint p = new android.graphics.Paint(
                android.graphics.Paint.ANTI_ALIAS_FLAG);
            @Override public void draw(android.graphics.Canvas c) {
                int w = getBounds().width(), h = getBounds().height();
                float g = Math.max(1f, Math.min(w, h)) / 24f;   // 24dp grid scale
                float u = 1.6f * g;                              // stem width
                p.setColor(col);
                p.setStyle(android.graphics.Paint.Style.FILL);
                // two stems, right one shorter (classic beamed-note silhouette)
                c.drawRoundRect(14f * g - u / 2, 4f * g, 14f * g + u / 2, 16.5f * g, u / 2, u / 2, p);
                c.drawRoundRect(8.5f * g - u / 2, 5.5f * g, 8.5f * g + u / 2, 18f * g, u / 2, u / 2, p);
                // beam joining the stems
                android.graphics.Path beam = new android.graphics.Path();
                beam.moveTo(8.5f * g - u / 2, 4f * g);
                beam.lineTo(14f * g + u / 2, 2.5f * g);
                beam.lineTo(14f * g + u / 2, 6.5f * g);
                beam.lineTo(8.5f * g - u / 2, 8f * g);
                beam.close();
                c.drawPath(beam, p);
                // two note heads
                c.drawCircle(6.6f * g, 18f * g, 2.6f * g, p);
                c.drawCircle(12.1f * g, 16.5f * g, 2.6f * g, p);
            }
            @Override public void setAlpha(int a) { }
            @Override public void setColorFilter(android.graphics.ColorFilter cf) { }
            @Override public int getOpacity() { return android.graphics.PixelFormat.TRANSLUCENT; }
        };
    }

    /** v3.13.5 — build the PlayerView from XML so it uses a TextureView surface.
     *  A SurfaceView turns black inside Picture-in-Picture (audio keeps playing)
     *  because its surface is detached from the PiP window on many devices. */
    private PlayerView createPlayerView() {
        PlayerView pv = (PlayerView) getLayoutInflater().inflate(
            R.layout.player_view, playerContainer, false);
        // v3.33.24 — long-press on the video opens the action sheet (Tiviate pattern)
        pv.setOnLongClickListener(v -> {
            showPlayerMenu();
            return true;
        });
        return pv;
    }

    // exact player height at the moment PiP was entered — restored on exit
    private int prePipPlayerHeight = -1;
    private android.app.AlertDialog settingsDialog;
    private android.app.AlertDialog playlistsDialog;   // v3.15 — separate Playlists page
    private android.app.AlertDialog aboutDialog;       // v3.17 — About page
    private android.app.AlertDialog pinDialog;         // v3.19 — PIN gate page
    private String editedUrl;

    // resilience state (TiviMate-style): retry a failing stream, then skip channel
    private static final int MAX_PLAY_RETRIES = 3;
    private int playRetries = 0;
    // v3.27.1 — a segment whose BYTES are damaged (truncated transfer, or a CDN
    // error page parsed as MP4) fails as "Skipping atom with length > 2147483647".
    // Re-preparing the same session re-reads the same bad bytes, which is how one
    // damaged segment froze TV3 for ~40 s (log 21:31:07: ready in 39996ms). Rebuild
    // the player so the retry starts clean, bounded, then give up and skip.
    private static final int MAX_PARSE_RETRIES = 2;
    private int parseRetries = 0;
    // v3.13.8 (Emperor pattern) — one-shot retry budget for 403/DRM errors, which
    // rarely heal on a second attempt; network errors keep the full retry budget.
    private int appRetries = 0;
    // v3.13.8 (Emperor pattern) — auto quality downgrade when buffering repeats
    private int autoCapHeight = Integer.MAX_VALUE;
    private int autoCapBitrate = Integer.MAX_VALUE;
    private int autoStep = 0;
    private long lastBufferingAt = 0;
    // v3.13.6 — soft stall reload: no-progress window before reloading the same channel
    private static final long STALL_RELOAD_MS = 20000;
    // v3.27.3 — how long a channel may sit in initial buffering before it is
    // treated as a failure. Slow-but-working sources land in 500 ms - 6 s (TV3
    // clear HD took 5.1 s at 4.6 Mbps), so 25 s only catches genuinely dead ones.
    private static final long INITIAL_LOAD_TIMEOUT_MS = 25000;
    // v3.27.4 — a live-but-slow source buys another 12.5 s window, up to 3 times
    // (worst case ~62 s), instead of being failed at 25 s. Fly FM genuinely needed
    // 36.5 s on this connection, so a hard 25 s cut would have killed it.
    private static final int MAX_INIT_EXTENDS = 3;
    private int initLoadExtends = 0;
    private static final int MAX_STALL_RELOADS = 3;
    private int stallReloads = 0;
    private long stallHealthyAt = 0;
    /** v3.20 — buffered position at the last watchdog tick, so a SLOW source still
     *  filling its buffer is never mistaken for a dead one. */
    private long lastStallBufferedPos = 0;
    private long lastStallPositionMs = 0;   // v3.30.3 — playhead is the only real progress
    private int frozenChecks = 0;
    // v3.31.0 - a source that answered 401/403 is not retried as an "alternate" for 90 s.
    // Without this, two sources of the same channel pointed at each other: portal 401 ->
    // alternate plays -> alternate's own alternate is the portal -> 401 -> ... three
    // rounds in four seconds (seen on a 1-slot portal channel whose slot was busy).
    private final java.util.HashMap<String, Long> deadUrlUntil = new java.util.HashMap<>();
    private static final long DEAD_URL_COOLDOWN_MS = 90_000L;
    // v3.30.8 - a channel that has ALREADY frozen once this session gets rebuilt on the
    // first frozen check instead of the second. This keeps the watchdog generic (no
    // channel names, no per-source rules) while still adapting to the channels that
    // actually misbehave.
    private final java.util.HashSet<String> frozenUrlHistory = new java.util.HashSet<>();
    /** v3.23 — per-channel playback history (learned buffer profiles). */
    private ChannelProfile channelProfile;
    private int stallCountForChannel = 0;
    /** True once per buffering episode, so a long stall is not counted on every tick. */
    private boolean bufferingCounted = true;
    /** v3.23 — when the current channel open started, for the connect-time measurement. */
    private long openStartedAt = 0;
    /** v3.24.1 — true once the current open reached READY, so only later rebuffers count
     *  as stalls (the initial buffering of an open is not a stall). */
    private boolean playbackStarted = false;
    // v3.30.6 - update-notification de-duplication
    private boolean updateCheckRunning = false;
    private int updateNotifiedVersion = -1;   // sheet already shown for this version
    private int bannerShownVersion = -1;      // banner already shown for this version
    private android.app.AlertDialog updateDialog;
    /** v3.33.52 — the full-block compulsory-update gate (one at a time). */
    private android.app.AlertDialog gateDialog;
    /** v3.33.57 - the "Paste portal list" convert dialog (one at a time). */
    private android.app.AlertDialog portalDialog;
    private static final long STALL_TIMEOUT_MS = 10000;
    private final Handler stallHandler = new Handler(Looper.getMainLooper());
    private final Runnable stallCheck = this::onStallDetected;
    // v3.27.3 — initial-load deadline (see INITIAL_LOAD_TIMEOUT_MS)
    private final Runnable initialLoadCheck = this::onInitialLoadTimeout;

    /** A channel that never reached READY is dead for the user; fail it so the
     *  normal retry/skip logic takes over instead of leaving "initial buffering".
     *
     *  "Alive but slow" must NOT be killed: the radio endless-ts feeds measured
     *  here needed 12 s (THR Gegar) and 36.5 s (Fly FM, 31-60 kbps) to load, and
     *  their buffered position can still read 0 while bytes are arriving. So any
     *  sign of progress buys another window, bounded, and only a source with no
     *  buffer AND no measured throughput is failed. */
    private void onInitialLoadTimeout() {
        if (playbackStarted || listShowing || skippingDeadChannel) return;
        if (player == null || currentChannelIndex < 0) return;
        long buffered = 0;
        try { buffered = player.getBufferedPosition(); } catch (Exception ignored) { }
        long kbps = 0;
        try {
            if (currentChannelIndex < channels.size()) {
                kbps = UaDataSource.measuredKbps(channels.get(currentChannelIndex).url);
            }
        } catch (Exception ignored) { }
        if ((buffered > 0 || kbps > 0) && initLoadExtends < MAX_INIT_EXTENDS) {
            initLoadExtends++;
            DiagLog.i("Play", "still loading (buffered=" + (buffered / 1000)
                    + "s rate=" + kbps + "kbps) extend " + initLoadExtends
                    + "/" + MAX_INIT_EXTENDS);
            stallHandler.postDelayed(initialLoadCheck, INITIAL_LOAD_TIMEOUT_MS / 2);
            return;
        }
        DiagLog.w("Play", "no READY after " + (INITIAL_LOAD_TIMEOUT_MS / 1000)
                + "s with no data - treating as failure");
        handlePlaybackFailure("tiada data selepas " + (INITIAL_LOAD_TIMEOUT_MS / 1000) + "s");
    }
    private boolean skippingDeadChannel = false;
    private long bufferingSince = 0;
    // exact player height before entering landscape — restored on exit
    private int preLandscapePlayerHeight = -1;

    @Override
    protected void onStart() {
        super.onStart();
        // v3.12.8 — the player now SURVIVES onStop (background playback), so on
        // return we only need to re-attach the surface; it keeps playing.
        if (player != null && !listShowing && !isInPictureInPictureMode()) {
            try {
                playerView.setPlayer(player);
                playerContainer.setVisibility(View.VISIBLE);
                // v3.32.1 - after a system stop/start the card must follow its last
                // known state, otherwise a radio channel comes back as a black box.
                showRadioCard(audioOnlyStream);
            } catch (Exception ignored) {
            }
        }
        // If the system stopped us while a channel was open (player released in
        // onStop), the UI would come back as a blank video screen. Re-launch the
        // current channel instead.
        if (!listShowing && player == null && currentChannelIndex >= 0
                && !isInPictureInPictureMode()) {
            recreatePlayerView();
            replayCurrentIfValid();
        }
    }

    @Override
    protected void onStop() {
        super.onStop();
        // v3.12.8 — background playback. The player is KEPT alive when the
        // Activity stops (screen off / app switched away) so radio keeps
        // playing; a foreground service holds the process up. Only an explicit
        // exit (showList) releases it.
        if (!isInPictureInPictureMode()) {
            playRetries = 0;
            stallHandler.removeCallbacks(stallCheck);
            // v3.25.1 — do NOT re-lock the [P] PIN here. onStop() fires every time the
            // user leaves the app (home button, switch app, screen off), so re-locking
            // meant the PIN was demanded constantly - and worse, the old code re-locked
            // but kept pinUnlockedFor, so the state was inconsistent. The PIN is now
            // asked once per cold start and stays unlocked for the life of the process;
            // it is re-armed only when the process itself dies (see onCreate).
        }
        if (player == null) {
            stopClearKeyServer();
            PlaybackService.stop(this);
        }
    }

    @Override
    protected void onDestroy() {
        uiHandler.removeCallbacks(statsTick);      // v3.33.36
        // v3.12.8 — the process is going away for good: drop the service so the
        // notification does not outlive the app.
        if (liveInstance == this) liveInstance = null;   // v3.12.9
        PlaybackService.stop(this);
        releasePlayer();
        stopClearKeyServer();
        super.onDestroy();
    }

    /** v3.13.9 — PiP window must show ONLY the player. Shared by the PiP enter
     *  callback and by play(), so a stall reload inside PiP doesn't bring the
     *  title/controls back into the small window. */
    private void hideChromeForPip() {
        if (playerContainer == null) return;
        uiHandler.removeCallbacks(autoHideLandscapeUi);
        titleBar.setVisibility(View.GONE);
        searchBox.setVisibility(View.GONE);
        listView.setVisibility(View.GONE);
        if (controlsBarRef != null) controlsBarRef.setVisibility(View.GONE);
        if (landscapeBar != null) landscapeBar.setVisibility(View.GONE);
        rotBackBtn.setVisibility(View.GONE);
        // hide every other child of videoScreen so only playerContainer remains
        for (int i = 0; i < videoScreen.getChildCount(); i++) {
            View child = videoScreen.getChildAt(i);
            if (child != playerContainer) child.setVisibility(View.GONE);
        }
        // player fills the whole activity (the PiP window crops to this view)
        LinearLayout.LayoutParams pc = (LinearLayout.LayoutParams) playerContainer.getLayoutParams();
        pc.height = ViewGroup.LayoutParams.MATCH_PARENT;
        pc.weight = 0;
        playerContainer.setLayoutParams(pc);
        videoScreen.setBackgroundColor(Color.BLACK);
        // v3.32.3 - a radio channel in PiP must show the station card, not black:
        // assert the known state whenever chrome is hidden for PiP (enter, or a
        // reload/retry while already in PiP).
        showRadioCard(audioOnlyStream);
    }

    @Override
    public void onPictureInPictureModeChanged(boolean isInPip, Configuration newConfig) {
        super.onPictureInPictureModeChanged(isInPip, newConfig);
        logUiAction(isInPip ? "PiP ENTERED" : "PiP EXITED");     // v3.33.33
        try {
        if (isInPip) {
            hideChromeForPip();
        } else {
            // Back from PiP: restore EXACTLY the standard open-app state.
            if (landscape) {
                // same as user pressing fullscreen with a channel playing
                setLandscape(true);
                // v3.33.34 — the surface was measured at the PiP-window size (a 595x335
                // exit, per diagnostics); restoring MATCH_PARENT height alone leaves the
                // stale measure and the video renders small in fullscreen - the same
                // defect the portrait branch has fixed since v3.3.1. Rebuild fresh and
                // run the same settle ticks, so the rebuild lands after the expand
                // animation has finished resizing the window.
                logUiAction("PiP exit rebuild (landscape)");    // v3.33.34 evidence
                recreatePlayerView();
                if (player != null) playerView.setPlayer(player);
                // every surface rebuild re-attaches the station card GONE; restore it
                // from the live audio-only state immediately (the settle ticks re-assert).
                showRadioCard(audioOnlyStream);
                prePipPlayerHeight = -1;
                uiHandler.postDelayed(this::relayoutAfterPipExit, 300);
                uiHandler.postDelayed(this::relayoutAfterPipExit, 700);
                uiHandler.postDelayed(this::relayoutAfterPipExit, 1500);
                uiHandler.postDelayed(this::relayoutAfterPipExit, 2500);
            } else {
                // same size as BEFORE PiP was opened (pixel-exact), else standard
                LinearLayout.LayoutParams pc = (LinearLayout.LayoutParams) playerContainer.getLayoutParams();
                int restore = (prePipPlayerHeight > 0 && prePipPlayerHeight != ViewGroup.LayoutParams.MATCH_PARENT)
                    ? prePipPlayerHeight : portraitPlayerHeight();
                pc.height = restore;
                pc.weight = 0;
                playerContainer.setLayoutParams(pc);
                prePipPlayerHeight = -1;
                // v3.3.1 — surface measured at PiP-window size; restore height
                // alone leaves a stale SurfaceView (small video). Rebuild fresh.
                recreatePlayerView();
                if (player != null) playerView.setPlayer(player);
                // v3.32.3 - recreatePlayerView re-attaches the station card GONE, so a
                // radio channel left PiP as a black box. Restore it from the live
                // audio-only state immediately; relayoutAfterPipExit (below) re-asserts
                // it after each surface rebuild too.
                showRadioCard(audioOnlyStream);
                // v3.11.3 — the window grows with an animation after expand; the
                // recreate above can land while it is still PiP-sized. Rebuild the
                // surface again once the final size has settled (long-PiP case).
                uiHandler.postDelayed(this::relayoutAfterPipExit, 300);
                uiHandler.postDelayed(this::relayoutAfterPipExit, 700);
                uiHandler.postDelayed(this::relayoutAfterPipExit, 1500);
                uiHandler.postDelayed(this::relayoutAfterPipExit, 2500);
                searchBox.setVisibility(View.VISIBLE);
                listView.setVisibility(View.VISIBLE);
                titleBar.setVisibility(View.VISIBLE);
                if (controlsBarRef != null) controlsBarRef.setVisibility(View.VISIBLE);
                // v3.11.3 — deterministic list restore (same as landscape exit)
                listView.post(() -> {
                    filterList(searchBox.getText().toString());
                    if (listWrapRef != null) listWrapRef.setVisibility(View.VISIBLE);
                    listView.setVisibility(View.VISIBLE);
                    listView.setAdapter(adapter);
                    adapter.notifyDataSetChanged();
                    if (!listItems.isEmpty()) emptyState.setVisibility(View.GONE);
                });
                // all other children visible (only bars/rotBtn are outside videoScreen)
                for (int i = 0; i < videoScreen.getChildCount(); i++) {
                    View child = videoScreen.getChildAt(i);
                    if (child != playerContainer) child.setVisibility(View.VISIBLE);
                }
                TextView np = nowPlaying;
                if (currentChannelIndex >= 0 && np != null
                    && currentChannelIndex < channels.size()) {
                    np.setText(channels.get(currentChannelIndex).name);
                    setChannelTitle(channels.get(currentChannelIndex).name);
                }
            }
        }
        } catch (Exception e) {
            // never let a PiP transition hard-crash the app
            android.util.Log.e("MainActivity", "PiP transition error", e);
        }
    }

    @Override
    public void onUserLeaveHint() {
        super.onUserLeaveHint();
        // auto-enter PiP when the user goes home with video playing (Android 8+)
        if (!listShowing && player != null
            && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
            && !isInPictureInPictureMode()) {
            try {
                enterPictureInPictureMode(new PictureInPictureParams.Builder()
                    .setAspectRatio(new Rational(16, 9)).build());
            } catch (Exception ignored) {
            }
        }
    }

    @Override
    public void onBackPressed() {
        if (landscape && !listShowing) {
            // v3.4 — back gesture/fullscreen: balik portrait, video TERUS main
            setLandscape(false);
        } else if (!listShowing) showList();  // stop video, back to plain list
        else super.onBackPressed();    // already on list -> exit app
    }

    @Override
    public void onConfigurationChanged(android.content.res.Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        // SurfaceView kekal measured size LAMA selepas rotation (landscape exit
        // via back gesture / portrait button) → video jadi thumbnail kecil di
        // tengah. Rebuild surface SELEPAS orientation betul-betul landed.
        recreatePlayerView();
        if (player != null) playerView.setPlayer(player);
    }
}
