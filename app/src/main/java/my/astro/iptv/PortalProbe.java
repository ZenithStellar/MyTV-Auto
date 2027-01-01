package my.astro.iptv;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLDecoder;
import java.util.concurrent.ConcurrentHashMap;

/**
 * v3.25 — portal account probe for [P] channels.
 *
 * A [P] channel URL embeds the portal credentials:
 *
 *     http://iptv12k.com:35461/m260807962950028/111111/51603
 *                              └─ username ──┘ └─ pass ┘ └ id ┘
 *
 * The portal is an Xtream server, so `/player_api.php?username=..&password=..` answers
 * with the account state WITHOUT consuming a stream slot. That is the whole point: the
 * user was getting a wall of 401s on [P] channels and had no idea whether the account had
 * expired or was simply busy. One cheap call up front turns "it doesn't work" into
 * "your account expired on X" or "slot full (1/1), close the other app".
 *
 * Deliberate limits:
 *  - Only http(s) URLs with a numeric port and exactly three trailing path segments.
 *  - The result is cached for 90 s: the probe must never be the reason playback stalls.
 *  - Any failure returns null and the caller proceeds exactly as before. A probe that
 *    cannot answer must never block a channel that would otherwise have played.
 */
public final class PortalProbe {

    /** Cached account state for one portal+username. */
    public static final class Info {
        public final boolean active;
        public final long expEpochSec;
        public final int activeCons;
        public final int maxCons;
        public final String raw;

        Info(boolean active, long expEpochSec, int activeCons, int maxCons, String raw) {
            this.active = active;
            this.expEpochSec = expEpochSec;
            this.activeCons = activeCons;
            this.maxCons = maxCons;
            this.raw = raw;
        }

        /** Days until the account expires; -1 when the provider did not say. */
        public long daysLeft() {
            if (expEpochSec <= 0) return -1;
            long diff = expEpochSec - (System.currentTimeMillis() / 1000L);
            if (diff <= 0) return 0;
            return diff / 86400L;
        }

        /** One short line for the playlists page: state, expiry, slots. */
        public String summary() {
            if (!active) return "Account not active";
            long d = daysLeft();
            StringBuilder sb = new StringBuilder("Active");
            if (d == 0) sb.append(" \u00b7 expires today");
            else if (d > 0) sb.append(" \u00b7 ").append(d)
                .append(d == 1 ? " day left" : " days left");
            if (maxCons > 0) sb.append(" \u00b7 ").append(activeCons)
                .append("/").append(maxCons).append(" connections");
            return sb.toString();
        }

        /** True when every slot is taken - the usual cause of a 401 on [P]. */
        public boolean slotsFull() {
            return maxCons > 0 && activeCons >= maxCons;
        }

        public boolean expired() {
            return expEpochSec > 0 && (System.currentTimeMillis() / 1000L) > expEpochSec;
        }

        /** Short, user-facing explanation. English, like every other release string. */
        public String describe() {
            if (!active) return "Portal account is not active";
            if (expired()) return "Portal account expired";
            if (slotsFull()) return "Portal slot full (" + activeCons + "/" + maxCons
                    + ") - close the other device or app";
            return "Portal ready (" + activeCons + "/" + maxCons + ")";
        }
    }

    private static final ConcurrentHashMap<String, Info> CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Long> STAMP = new ConcurrentHashMap<>();
    private static final long TTL_MS = 90_000L;

    private PortalProbe() { }

    /** Credentials extracted from a [P] stream URL. */
    public static final class Creds {
        public final String base;      // http://iptv12k.com:35461
        public final String username;
        public final String password;
        Creds(String base, String username, String password) {
            this.base = base;
            this.username = username;
            this.password = password;
        }
    }

    /**
     * Parse a [P] stream URL into portal base + credentials, or null when the URL does not
     * follow the `scheme://host:port/user/pass/streamid` shape.
     *
     * Deliberately strict: a wrong guess would send the user's credentials to a host they
     * never intended to contact.
     */
    public static Creds parse(String streamUrl) {
        if (streamUrl == null) return null;
        try {
            String u = streamUrl.trim();
            int schemeEnd = u.indexOf("://");
            if (schemeEnd < 0) return null;
            String scheme = u.substring(0, schemeEnd);
            if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) return null;

            String rest = u.substring(schemeEnd + 3);
            int q = rest.indexOf('?');
            if (q >= 0) rest = rest.substring(0, q);
            int hash = rest.indexOf('#');
            if (hash >= 0) rest = rest.substring(0, hash);

            String[] seg = rest.split("/");
            // host:port + username + password + streamId
            if (seg.length != 4) return null;
            String hostPort = seg[0];
            if (hostPort.indexOf(':') < 0) return null;      // portal URLs always carry a port
            if (seg[1].isEmpty() || seg[2].isEmpty()) return null;
            if (seg[3].isEmpty() || !seg[3].matches("[0-9]+")) return null;

            return new Creds(scheme + "://" + hostPort,
                    URLDecoder.decode(seg[1], "UTF-8"),
                    URLDecoder.decode(seg[2], "UTF-8"));
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * v3.33.41 - account state for a plain Xtream account (host:port + user + pass).
     * Same call as the [P] path, so the expiry and the connection slots are known
     * BEFORE a channel is opened - which is the whole point: the user sees why the
     * account will not play instead of guessing.
     */
    public static Info probeAccount(String base, String username, String password) {
        if (base == null || username == null || password == null) return null;
        String b = base.trim();
        while (b.endsWith("/")) b = b.substring(0, b.length() - 1);
        String key = b + "|" + username;
        Long stamp = STAMP.get(key);
        if (stamp != null && System.currentTimeMillis() - stamp < TTL_MS) {
            return CACHE.get(key);
        }
        Info info = fetch(new Creds(b, username, password));
        if (info != null) {
            CACHE.put(key, info);
            STAMP.put(key, System.currentTimeMillis());
        }
        return info;
    }

    /** Cached account state for this stream URL, or null when it cannot be determined. */
    public static Info probe(String streamUrl) {
        Creds c = parse(streamUrl);
        if (c == null) return null;
        String key = c.base + "|" + c.username;
        Long stamp = STAMP.get(key);
        if (stamp != null && System.currentTimeMillis() - stamp < TTL_MS) {
            return CACHE.get(key);
        }
        Info info = fetch(c);
        if (info != null) {
            CACHE.put(key, info);
            STAMP.put(key, System.currentTimeMillis());
        }
        return info;
    }

    /**
     * One HTTP GET to player_api.php. Runs on the caller's thread; callers invoke this from
     * a background thread (see MainActivity). Never throws.
     */
    private static Info fetch(Creds c) {
        HttpURLConnection conn = null;
        try {
            String url = c.base + "/player_api.php?username="
                    + java.net.URLEncoder.encode(c.username, "UTF-8")
                    + "&password=" + java.net.URLEncoder.encode(c.password, "UTF-8");
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(6000);
            conn.setReadTimeout(6000);
            conn.setRequestProperty("User-Agent", "IPTVSmartersPro/1.0");
            conn.setRequestProperty("Accept", "*/*");
            if (conn.getResponseCode() != 200) return null;

            StringBuilder sb = new StringBuilder(2048);
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(conn.getInputStream(), "UTF-8"))) {
                char[] buf = new char[2048];
                int n;
                while ((n = r.read(buf)) > 0) {
                    sb.append(buf, 0, n);
                    if (sb.length() > 8192) break;      // never read a huge body
                }
            }
            return parseJson(sb.toString());
        } catch (Exception e) {
            return null;
        } finally {
            if (conn != null) {
                try { conn.disconnect(); } catch (Exception ignored) { }
            }
        }
    }

    /**
     * Minimal JSON reading for the user_info block. org.json is available on Android, so
     * use it rather than hand-rolling a parser.
     */
    private static Info parseJson(String body) {
        try {
            org.json.JSONObject root = new org.json.JSONObject(body);
            org.json.JSONObject ui = root.optJSONObject("user_info");
            if (ui == null) return null;
            String status = ui.optString("status", "");
            boolean active = "Active".equalsIgnoreCase(status);
            long exp = parseLong(ui.optString("exp_date", "0"));
            int ac = (int) parseLong(ui.optString("active_cons", "0"));
            int mc = (int) parseLong(ui.optString("max_connections", "0"));
            return new Info(active, exp, ac, mc, status);
        } catch (Exception e) {
            return null;
        }
    }

    private static long parseLong(String s) {
        if (s == null) return 0;
        s = s.trim();
        if (s.isEmpty() || "null".equalsIgnoreCase(s)) return 0;
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException e) {
            // Some portals answer exp_date as a float string.
            try { return (long) Double.parseDouble(s); } catch (Exception ignored) { return 0; }
        }
    }

    /** Drop the cache (used when the user changes playlists). */
    public static void clear() {
        CACHE.clear();
        STAMP.clear();
    }
}
