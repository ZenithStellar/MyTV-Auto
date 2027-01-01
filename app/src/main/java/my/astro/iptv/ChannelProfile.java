package my.astro.iptv;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * v3.24.1 — per-channel playback profile.
 *
 * Every channel is measured on its own history instead of sharing one global buffer
 * configuration. A fast CDN channel should start almost instantly; a portal that dribbles
 * data must wait for a big cushion before it shows a frame, or it stutters forever.
 *
 * BUGS FIXED IN v3.24.1 (both visible in a real diagnostics log):
 *
 * 1. `fillKbps` was derived from `getBufferedPosition()`, which returns MILLISECONDS OF
 *    MEDIA, not bytes. A channel that buffered 26 s in 1.5 s was logged as "140 kbps",
 *    so EVERY channel looked hopelessly slow and was classified "stable" (6 s / 12 s).
 *    Throughput now comes from the real BandwidthMeter estimate, and 0 means "not
 *    measured" rather than "slow". The pref store is versioned v2 so the garbage
 *    measurements from v1 are discarded on upgrade.
 *
 * 2. The initial buffering of a channel open was counted as a stall, and `opens` only
 *    incremented on a successful READY - so a dead channel showed "8 stalls/1 opens" and
 *    was pinned to the heaviest profile forever. Opens are now counted at open time, and
 *    only a rebuffer AFTER playback started counts as a stall.
 */
public final class ChannelProfile {

    private static final String PREF = "channel_profiles_v3";
    /** A profile older than this is not trusted: the CDN may have changed. */
    private static final long STALE_MS = 1000L * 60 * 60 * 24 * 14;   // 14 days

    /** Immutable snapshot for one channel. */
    public static final class Entry {
        public long connectMs;      // time to first frame
        public long fillKbps;       // measured throughput while filling (0 = unknown)
        public int stalls;          // rebuffers AFTER playback started
        public int opens;           // every open attempt, including failed ones
        public int fails;           // opens that never reached READY (dead URL, 401...)
        public long updatedAt;
        /** v3.32.6 - 1 = the stream proved audio-only at READY (no video track). */
        public int audio;

        String encode() {
            return connectMs + ":" + fillKbps + ":" + stalls + ":" + opens
                    + ":" + fails + ":" + updatedAt + ":" + audio;
        }

        static Entry decode(String s) {
            if (s == null) return null;
            String[] p = s.split(":");
            if (p.length != 6 && p.length != 7) return null;
            try {
                Entry e = new Entry();
                e.connectMs = Long.parseLong(p[0]);
                e.fillKbps = Long.parseLong(p[1]);
                e.stalls = Integer.parseInt(p[2]);
                e.opens = Integer.parseInt(p[3]);
                e.fails = Integer.parseInt(p[4]);
                e.updatedAt = Long.parseLong(p[5]);
                e.audio = p.length == 7 ? Integer.parseInt(p[6]) : 0;
                return e;
            } catch (NumberFormatException ex) {
                return null;
            }
        }
    }

    /**
     * v3.23 — the numbers handed to DefaultLoadControl for one playback.
     *
     * `startMs` is the cushion required before the first frame, `rebufferMs` the cushion
     * after a stall, `minBufferMs`/`maxBufferMs` the steady-state window.
     */
    public static final class LoadProfile {
        public final int minBufferMs;
        public final int maxBufferMs;
        public final int startMs;
        public final int rebufferMs;
        /** Human label for the Settings screen / debug chip. */
        public final String label;

        LoadProfile(int minBufferMs, int maxBufferMs, int startMs, int rebufferMs, String label) {
            this.minBufferMs = minBufferMs;
            this.maxBufferMs = maxBufferMs;
            this.startMs = startMs;
            this.rebufferMs = rebufferMs;
            this.label = label;
        }

        /**
         * Pick buffer numbers from the channel's history.
         *
         * Fast + healthy  -> tiny start cushion, normal window: near-instant zapping.
         * Slow to fill    -> long start cushion and a long rebuffer cushion: no stutter.
         * Stall-prone     -> very long cushions regardless of raw speed (the stall count
         *                    is the better predictor than throughput).
         */
        /** v3.32.6 - audio-only keeps the learned class but caps the cushions: a short
         *  gap in radio is cheap, waiting for a cushion that never fills is not. */
        LoadProfile forAudio() {
            return new LoadProfile(minBufferMs, maxBufferMs,
                Math.min(startMs, 1500), Math.min(rebufferMs, 4000), label);
        }

        /** v3.33.39 - a profile chosen BY HAND for one channel. The steady-state
         *  window is unchanged (it comes from the live offset); only the cushions
         *  (start / rebuffer) are pinned. */
        static LoadProfile named(String level, int liveOffsetMs) {
            int minBuf = liveOffsetMs - 5000;
            int maxBuf = liveOffsetMs;
            if ("fast".equals(level)) {
                return new LoadProfile(minBuf, maxBuf, 1200, 5000, "fast (manual)");
            }
            if ("cautious".equals(level)) {
                return new LoadProfile(minBuf, maxBuf, 4000, 10000, "cautious (manual)");
            }
            if ("stable".equals(level)) {
                return new LoadProfile(minBuf, maxBuf, 6000, 12000, "stable (manual)");
            }
            return new LoadProfile(minBuf, maxBuf, 2500, 8000, "auto (manual)");
        }

        static LoadProfile of(Entry e, int liveOffsetMs) {
            int minBuf = liveOffsetMs - 5000;
            int maxBuf = liveOffsetMs;

            if (e == null || e.opens < 1) {
                // No history yet: the neutral default (v3.20 tuned values).
                return new LoadProfile(minBuf, maxBuf, 2500, 8000, "auto");
            }

            // v3.24.9 — BEHAVIOUR ONLY, no throughput term.
            //
            // Every attempt to classify a channel by measured speed flip-flopped: a burst
            // reported 22 Mbps on a 1.6 Mbps feed, so Ria went cautious -> fast -> cautious
            // -> fast across four consecutive opens. What actually matters is what the user
            // experienced: did it stall, and how long did it take to appear. Those two are
            // stable and directly actionable.
            float stallRatio = ((float) e.stalls) / e.opens;
            float failRatio = ((float) e.fails) / e.opens;
            boolean slowConnect = e.connectMs > 3000;

            // v3.24.9 — a ratio needs a sample. 1 stall in 2 opens is 50% and would pin
            // TV2 to the heaviest profile off a single hiccup; require 3 opens before the
            // stall RATIO can trigger "stable". A FAIL ratio is trusted earlier because a
            // dead URL is unambiguous.
            if ((e.opens >= 3 && stallRatio >= 0.34f) || failRatio >= 0.5f) {
                // Stalls on a third of its opens, or fails half the time: buy stability.
                return new LoadProfile(minBuf, maxBuf, 6000, 12000, "stable");
            }
            // v3.29.2 — ONE stall is no longer a demotion. TV3 carried "2 stalls / 69
            // opens" and sat on "cautious" for hours: a 2.9% stall rate is a channel that
            // works, and punishing it costs 4 s of extra cushion on every open. A stall
            // now only demotes when it is REPEATED (2+), or when it is a meaningful share
            // of a SMALL sample (any stall inside the first 4 opens). A long history with
            // a couple of hiccups keeps "fast" and climbs back on its own through the
            // half-life decay.
            boolean repeatedStalls = (e.opens < 5 && stallRatio > 0f)
                || stallRatio >= 0.2f;
            if (repeatedStalls || failRatio > 0f || slowConnect) {
                // Enough stutter to be worth a bigger cushion, or takes over 3 s to appear.
                return new LoadProfile(minBuf, maxBuf, 4000, 10000, "cautious");
            }
            // Never stalled, always appeared quickly, at least twice: safe to be snappy.
            if (e.connectMs > 0 && e.connectMs <= 1500 && e.opens >= 2) {
                return new LoadProfile(minBuf, maxBuf, 1200, 5000, "fast");
            }
            // Clean but unproven (first open, or a slower-but-steady start).
            return new LoadProfile(minBuf, maxBuf, 2500, 8000, "auto");
        }
    }

    private final SharedPreferences prefs;
    private final Map<String, Entry> cache = new HashMap<>();

    public ChannelProfile(Context ctx) {
        prefs = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    private static String key(String url) {
        // Keep it short and stable; the URL itself is unique enough.
        return "p_" + Integer.toHexString(url == null ? 0 : url.hashCode());
    }

    public Entry get(String url) {
        if (url == null) return null;
        String k = key(url);
        if (cache.containsKey(k)) return cache.get(k);
        Entry e = Entry.decode(prefs.getString(k, null));
        if (e != null && System.currentTimeMillis() - e.updatedAt > STALE_MS) {
            e = null;   // forget stale measurements
            prefs.edit().remove(k).apply();
        }
        cache.put(k, e);
        return e;
    }

    /** Buffer numbers for this channel right now. */
    public LoadProfile profileFor(String url, int liveOffsetMs) {
        Entry e = get(url);
        // v3.33.39 - a manual pin wins over the learned class.
        String ov = overrideFor(url);
        LoadProfile p = (ov != null)
            ? LoadProfile.named(ov, liveOffsetMs)
            : LoadProfile.of(e, liveOffsetMs);
        // v3.32.6 - an audio-only stream (detected at READY, remembered per URL) never
        // needs the video cushion: a 12 s after-stall cushion on a link slower than the
        // bitrate is exactly what turned one Fly FM stall into a 59.5 s wait.
        if (e != null && e.audio != 0) p = p.forAudio();
        return p;
    }

    /** v3.32.6 - remember what the track list proved at READY: audio-only or not. */
    public void setAudioOnly(String url, boolean audioOnly) {
        if (url == null) return;
        Entry old = get(url);
        int want = audioOnly ? 1 : 0;
        if (old != null && old.audio == want) return;
        Entry e = new Entry();
        if (old != null) {
            e.connectMs = old.connectMs;
            e.fillKbps = old.fillKbps;
            e.stalls = old.stalls;
            e.opens = old.opens;
            e.fails = old.fails;
        }
        e.audio = want;
        e.updatedAt = System.currentTimeMillis();
        String k = key(url);
        cache.put(k, e);
        prefs.edit().putString(k, e.encode()).apply();
    }

    /**
     * Called the moment an open starts, so `opens` counts every ATTEMPT - including ones
     * that never reach READY (dead URL, 401). Without this a failing channel showed
     * ratios like 8 stalls / 1 open and was misclassified forever.
     */
    public void recordOpenStart(String url) {
        if (url == null) return;
        Entry old = get(url);
        Entry e = new Entry();
        if (old != null) {
            e.connectMs = old.connectMs;
            e.fillKbps = old.fillKbps;
            e.stalls = old.stalls;
            e.opens = old.opens + 1;
            e.fails = old.fails;
            e.audio = old.audio;
        } else {
            e.opens = 1;
        }
        e.updatedAt = System.currentTimeMillis();
        String k = key(url);
        cache.put(k, e);
        prefs.edit().putString(k, e.encode()).apply();
    }

    /**
     * Playback reached READY: record the real connect time and the measured throughput.
     * `fillKbps <= 0` means "not measured" and leaves the previous value alone.
     */
    public void recordReady(String url, long connectMs, long fillKbps) {
        if (url == null) return;
        Entry old = get(url);
        Entry e = new Entry();
        e.connectMs = connectMs;
        if (fillKbps > 0) {
            // Smooth 50/50 so one burst does not redefine the channel.
            e.fillKbps = (old != null && old.fillKbps > 0)
                    ? (old.fillKbps + fillKbps) / 2 : fillKbps;
        } else {
            e.fillKbps = old != null ? old.fillKbps : 0;
        }
        e.stalls = old != null ? old.stalls : 0;
        e.opens = old != null ? old.opens : 1;
        e.fails = old != null ? old.fails : 0;
        e.audio = old != null ? old.audio : 0;
        // v3.28.0 — history now DECAYS instead of being permanent. Every 4th open that
        // reaches READY halves the accumulated stall/fail counts, so a channel that was
        // fixed stops being punished forever: Fly FM carried "19 stalls / 26 opens" from
        // before the audio fixes, which pinned it to the "stable" profile (12 s rebuffer
        // target) and produced 57 s recoveries on a 50 kbps stream. A channel that still
        // misbehaves re-accrues the counts immediately, and a hard-failure ratio
        // (fails/opens >= 0.5) still forces "stable" because those marks also halve.
        if (e.opens >= 4 && e.opens % 4 == 0) {
            e.stalls = e.stalls / 2;
            e.fails = e.fails / 2;
        }
        e.updatedAt = System.currentTimeMillis();
        String k = key(url);
        cache.put(k, e);
        prefs.edit().putString(k, e.encode()).apply();
    }

    // ---------- v3.33.39: manual per-channel buffer override ----------

    /** The levels a channel can be pinned to. "auto" means "use the learned one". */
    public static final String[] LEVELS = {"auto", "fast", "cautious", "stable"};

    /** The override key for a URL (same file as the learned profiles). */
    private static String ovrKey(String url) {
        return "ovr_" + key(url);
    }

    /** The manual level for this URL, or null when the channel follows the
     *  learned profile. */
    public String overrideFor(String url) {
        if (url == null) return null;
        try {
            String v = prefs.getString(ovrKey(url), null);
            if (v == null || v.isEmpty() || "auto".equals(v)) return null;
            return v;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Pin this channel to a level. "auto" (or null) clears the pin. */
    public void setOverride(String url, String level) {
        if (url == null) return;
        try {
            if (level == null || level.isEmpty() || "auto".equals(level)) {
                prefs.edit().remove(ovrKey(url)).apply();
            } else {
                prefs.edit().putString(ovrKey(url), level).apply();
            }
        } catch (Throwable ignored) { }
    }

    /** How many channels are pinned (diagnostics / settings line). */
    public int overrideCount() {
        try {
            int n = 0;
            for (java.util.Map.Entry<String, ?> e : prefs.getAll().entrySet()) {
                if (e.getKey() != null && e.getKey().startsWith("ovr_")) {
                    String v = String.valueOf(e.getValue());
                    if (v != null && !v.isEmpty() && !"auto".equals(v)) n++;
                }
            }
            return n;
        } catch (Throwable ignored) {
            return 0;
        }
    }

    /** An open that never reached READY (dead URL, 401, immediate error). */
    public void recordFail(String url) {
        if (url == null) return;
        Entry old = get(url);
        Entry e = new Entry();
        if (old != null) {
            e.connectMs = old.connectMs;
            e.fillKbps = old.fillKbps;
            e.stalls = old.stalls;
            e.opens = old.opens;
            e.fails = old.fails + 1;
            e.audio = old.audio;
        } else {
            e.opens = 1;
            e.fails = 1;
        }
        e.updatedAt = System.currentTimeMillis();
        String k = key(url);
        cache.put(k, e);
        prefs.edit().putString(k, e.encode()).apply();
    }

    /** A rebuffer AFTER playback started: remember it so the next open is cautious. */
    public void recordStall(String url) {
        if (url == null) return;
        Entry old = get(url);
        Entry e = new Entry();
        if (old != null) {
            e.connectMs = old.connectMs;
            e.fillKbps = old.fillKbps;
            e.stalls = old.stalls + 1;
            e.opens = old.opens;
            e.fails = old.fails;
            e.audio = old.audio;
        } else {
            e.stalls = 1;
            e.opens = 1;
        }
        e.updatedAt = System.currentTimeMillis();
        String k = key(url);
        cache.put(k, e);
        prefs.edit().putString(k, e.encode()).apply();
    }

    /** Debug/diagnostics summary, e.g. "fast · 3.2 Mbps · 0.8s · 0 stalls/4 opens". */
    public String describe(String url) {
        String ov = overrideFor(url);
        Entry e = get(url);
        if (e == null) return "no history";
        String speed;
        if (e.fillKbps <= 0) {
            speed = "unmeasured";
        } else if (e.fillKbps >= 1000) {
            speed = String.format(Locale.US, "%.1f Mbps", e.fillKbps / 1000.0);
        } else {
            speed = e.fillKbps + " kbps";
        }
        String label = (ov != null)
                ? LoadProfile.named(ov, 45000).label
                : LoadProfile.of(e, 45000).label;
        return label
                + " · " + speed
                + " · " + String.format(Locale.US, "%.1fs", e.connectMs / 1000.0)
                + " · " + e.stalls + " stalls/" + e.opens + " opens"
                + (e.fails > 0 ? " (" + e.fails + " failed)" : "");
    }
}
