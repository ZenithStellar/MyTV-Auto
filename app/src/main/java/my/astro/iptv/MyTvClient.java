package my.astro.iptv;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.util.concurrent.TimeUnit;
import okhttp3.Dns;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

/** v3.33.23 — the ONE shared OkHttp client for stream playback (Tiviate pattern):
 *  session cookies, URL-login Basic auth, a Digest upgrade on 401, and IPv4-first
 *  DNS all live here so every channel gets the same provider-friendly behaviour.
 *  Redirects stay manual (UaDataSource follows the chain to keep `uri` updated). */
public final class MyTvClient {

    private static final OkHttpClient PLAYBACK = build();

    public static OkHttpClient playback() { return PLAYBACK; }

    private MyTvClient() { }

    private static OkHttpClient build() {
        return new OkHttpClient.Builder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(true)
            .dns(new Dns() {
                @Override public java.util.List<InetAddress> lookup(String hostname)
                        throws java.net.UnknownHostException {
                    // IPv4 first: half-working IPv6 networks accept connections that
                    // never deliver data, which stalls streams and logos.
                    java.util.List<InetAddress> all = Dns.SYSTEM.lookup(hostname);
                    java.util.ArrayList<InetAddress> v4 = new java.util.ArrayList<>();
                    java.util.ArrayList<InetAddress> rest = new java.util.ArrayList<>();
                    for (InetAddress a : all) {
                        if (a instanceof Inet4Address) v4.add(a); else rest.add(a);
                    }
                    if (v4.isEmpty()) return all;
                    v4.addAll(rest);
                    return v4;
                }
            })
            .cookieJar(new SessionCookies())
            .addInterceptor(chain -> {
                Request original = chain.request();
                okhttp3.HttpUrl u = original.url();
                Request req = original;
                // HttpURLConnection dropped userinfo from a URL, so providers using
                // https://user:pass@host streams failed with 401. OkHttp keeps the
                // login in the URL but never sends it: lift it into a Basic header.
                if (!u.username().isEmpty() && original.header("Authorization") == null) {
                    req = original.newBuilder()
                        .header("Authorization", okhttp3.Credentials.basic(u.username(), u.password()))
                        .build();
                }
                Response resp = chain.proceed(req);
                if (resp.code() == 401) {
                    String chal = resp.header("WWW-Authenticate");
                    if (chal != null && chal.regionMatches(true, 0, "Digest", 0, 6)
                            && !req.url().username().isEmpty()) {
                        okhttp3.HttpUrl u2 = req.url();
                        String dUri = u2.encodedPath()
                            + (u2.encodedQuery() != null ? "?" + u2.encodedQuery() : "");
                        String auth = MainActivity.digestResponse(chal, req.method(), dUri,
                            u2.username(), u2.password());
                        if (auth != null) {
                            resp.close();
                            return chain.proceed(req.newBuilder()
                                .header("Authorization", auth).build());
                        }
                    }
                }
                return resp;
            })
            .build();
    }

    /** Cookies servers set are sent back until the app closes: some providers gate
     *  their streams behind an "activate" request that sets a session cookie. */
    private static final class SessionCookies implements okhttp3.CookieJar {
        private final java.util.ArrayList<okhttp3.Cookie> jar = new java.util.ArrayList<>();

        @Override public synchronized void saveFromResponse(okhttp3.HttpUrl url,
                java.util.List<okhttp3.Cookie> cookies) {
            for (okhttp3.Cookie c : cookies) {
                for (java.util.Iterator<okhttp3.Cookie> it = jar.iterator(); it.hasNext(); ) {
                    okhttp3.Cookie e = it.next();
                    if (e.name().equals(c.name()) && e.domain().equals(c.domain())
                            && e.path().equals(c.path())) {
                        it.remove();
                    }
                }
                if (c.expiresAt() > System.currentTimeMillis()) jar.add(c);
            }
        }

        @Override public synchronized java.util.List<okhttp3.Cookie> loadForRequest(
                okhttp3.HttpUrl url) {
            long now = System.currentTimeMillis();
            for (java.util.Iterator<okhttp3.Cookie> it = jar.iterator(); it.hasNext(); ) {
                if (it.next().expiresAt() <= now) it.remove();
            }
            java.util.ArrayList<okhttp3.Cookie> out = new java.util.ArrayList<>();
            for (okhttp3.Cookie c : jar) if (c.matches(url)) out.add(c);
            return out;
        }
    }
}
