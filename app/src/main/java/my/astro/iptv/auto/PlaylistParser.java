package my.astro.iptv.auto;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Block-wise M3U parser for the Android Auto media browse tree.
 *
 * Mirrors the proven Fermata2.0 v130 playlist reader: #KODIPROP / #EXTVLCOPT
 * lines may sit BEFORE their #EXTINF or between #EXTINF and the URL — props
 * accumulate across the whole window between URL lines and attach to the next
 * track created. Unknown tags are ignored.
 */
public final class PlaylistParser {

    /** A channel: name, URL, per-channel User-Agent and ClearKey ("kid:key" hex). */
    public static final class Channel {
        public final String title;
        public final String group;
        public final String logo;
        public final String url;
        public final String userAgent;
        public final String clearKey;

        Channel(String title, String group, String logo, String url, String ua, String key) {
            this.title = title;
            this.group = group;
            this.logo = logo;
            this.url = url;
            this.userAgent = ua;
            this.clearKey = key;
        }
    }

    /** A browse-tree group with its channels, in playlist order. */
    public static final class Group {
        public final String name;
        public final List<Channel> channels = new ArrayList<>();

        Group(String name) {
            this.name = name;
        }
    }

    public final List<Group> groups = new ArrayList<>();
    public final Map<String, Channel> byId = new LinkedHashMap<>();

    private static final Pattern EXTINF = Pattern.compile(
            "^#EXTINF[^,]*(?:,[^\\\"]*)*$");
    private static final Pattern ATTR = Pattern.compile("([\\w-]+)=\"([^\"]*)\"");
    private static final Pattern HEX32 = Pattern.compile("[0-9a-fA-F]{32}");

    public static PlaylistParser parse(String text) {
        PlaylistParser out = new PlaylistParser();

        String pendingTitle = null;
        String pendingGroup = null;
        String pendingLogo = null;
        String pendingUa = null;
        String pendingKey = null;
        // Props seen since the last URL line (covers pre- and post-EXTINF styles).
        String pendUa = null;
        String pendKey = null;

        for (String raw : text.split("\n")) {
            String line = raw.trim();
            if (line.isEmpty()) continue;

            if (line.startsWith("#EXTINF")) {
                pendingTitle = title(line);
                Map<String, String> attrs = attrs(line);
                pendingGroup = attrs.get("group-title");
                pendingLogo = attrs.get("tvg-logo");
                continue;
            }
            if (line.startsWith("#EXTVLCOPT:") || line.startsWith("#KODIPROP:")) {
                int e = line.indexOf('=');
                if (e > 0) {
                    String k = line.substring(line.indexOf(':') + 1, e).trim().toLowerCase();
                    String v = line.substring(e + 1).trim();
                    if (k.endsWith("http-user-agent") || k.endsWith("https-user-agent")) {
                        pendUa = v;
                    } else if (k.endsWith("license_key")) {
                        String nk = ClearKey.normalise(v);
                        if (nk != null) pendKey = nk;
                    }
                }
                continue;
            }
            if (line.startsWith("#")) continue; // unknown tag
            if (!line.startsWith("http://") && !line.startsWith("https://")) continue;

            String title = (pendingTitle != null) ? pendingTitle : line;
            String group = (pendingGroup != null) ? pendingGroup : "Live";
            String ua = (pendUa != null) ? pendUa : pendingUa;
            String key = (pendKey != null) ? pendKey : pendingKey;

            Group g = out.group(group);
            Channel ch = new Channel(title, group, pendingLogo, line, ua, key);
            g.channels.add(ch);
            out.byId.put("c:" + (out.groups.indexOf(g)) + ":" + (g.channels.size() - 1), ch);

            pendingTitle = pendingGroup = pendingLogo = pendingUa = pendingKey = null;
            pendUa = pendKey = null;
        }
        return out;
    }

    private Group group(String name) {
        for (Group g : groups) {
            if (g.name.equals(name)) return g;
        }
        Group g = new Group(name);
        groups.add(g);
        return g;
    }

    private static String title(String extinf) {
        int c = extinf.indexOf(',');
        return (c >= 0 && c + 1 < extinf.length()) ? extinf.substring(c + 1).trim() : "";
    }

    private static Map<String, String> attrs(String extinf) {
        Map<String, String> out = new LinkedHashMap<>();
        Matcher m = ATTR.matcher(extinf);
        while (m.find()) out.put(m.group(1).toLowerCase(), m.group(2));
        return out;
    }
}
