package my.astro.iptv;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MediaMetadata;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DefaultDataSource;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.datasource.HttpDataSource;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.drm.DefaultDrmSessionManager;
import androidx.media3.exoplayer.drm.FrameworkMediaDrm;
import androidx.media3.exoplayer.drm.HttpMediaDrmCallback;
import androidx.media3.exoplayer.drm.MediaDrmCallback;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.session.LibraryResult;
import androidx.media3.session.MediaLibraryService;
import androidx.media3.session.MediaSession;

import com.google.common.collect.ImmutableList;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Android Auto media source for MyTV IPTV.
 *
 * Serves the SAME channel cache the phone UI uses (PlaylistCache, keyed to
 * PLAYLIST_URL) as a browsable tree (root -> group -> channel) and plays
 * channels through its own ExoPlayer instance with the per-channel
 * User-Agent and ClearKey DRM (local ClearKeyServer, same recipe as the
 * phone player). Phone UI keeps working exactly as before — this service
 * only runs when Android Auto binds to it.
 *
 * Playback in the car is AUDIO ONLY (AA media-source policy).
 */
public final class AutoMediaService extends MediaLibraryService {

    static final String PLAYLIST_URL =
        "https://raw.githubusercontent.com/ZenithStellar/mytviptv/main/mytviptv.m3u";

    private static final String ROOT_ID = "root";

    /** AA-call diagnostics ring — read by LauncherActivity (same process). */
    static final java.util.ArrayDeque<String> DIAG = new java.util.ArrayDeque<>();
    private static volatile java.io.File diagFile;
    static void diag(String msg) {
        String line = new java.text.SimpleDateFormat("HH:mm:ss",
                java.util.Locale.US).format(new java.util.Date()) + "  " + msg;
        synchronized (DIAG) {
            DIAG.addLast(line);
            while (DIAG.size() > 60) DIAG.pollFirst();
        }
        // Persist so the log survives a process restart (e.g. AA bind crash).
        try {
            java.io.File f = diagFile;
            if (f != null) {
                java.io.FileWriter w = new java.io.FileWriter(f, true);
                w.write(line + "\n");
                w.close();
            }
        } catch (Throwable ignored) { }
    }

    private final ExecutorService io = Executors.newSingleThreadExecutor();

    private volatile MediaDrmCallback clearKeyCallback;
    private volatile String currentUa;
    private volatile List<MainActivity.Channel> cachedChannels;
    private volatile boolean loadingChannels;
    private ClearKeyServer keyServer;

    private MediaLibraryService.MediaLibrarySession session;
    private ExoPlayer player;

    @Override
    public void onCreate() {
        super.onCreate();
        if (diagFile == null) diagFile = new java.io.File(getFilesDir(), "aa_diag.txt");
        diag("onCreate: service created");
        try {
        createSession();
        } catch (Throwable t) {
            diag("onCreate FAILED: " + t);
            android.util.Log.e("AutoMedia", "onCreate failed", t);
        }
    }

    private void createSession() {

        DataSource.Factory uaFactory = () -> {
            DataSource ds = new DefaultHttpDataSource.Factory()
                    .setAllowCrossProtocolRedirects(true)
                    .setConnectTimeoutMs(12_000)
                    .setReadTimeoutMs(15_000)
                    .createDataSource();
            String ua = currentUa;
            if ((ua != null) && !ua.isEmpty() && (ds instanceof HttpDataSource)) {
                ((HttpDataSource) ds).setRequestProperty("User-Agent", ua);
            }
            return ds;
        };
        DefaultDataSource.Factory dsFactory = new DefaultDataSource.Factory(this, uaFactory);
        MediaSource.Factory msFactory = new DefaultMediaSourceFactory(this)
                .setDataSourceFactory(dsFactory);
        msFactory.setDrmSessionManagerProvider(item -> {
            MediaDrmCallback cb = clearKeyCallback;
            return (cb == null) ? null : new DefaultDrmSessionManager.Builder()
                    .setUuidAndExoMediaDrmProvider(C.CLEARKEY_UUID, FrameworkMediaDrm.DEFAULT_PROVIDER)
                    .build(cb);
        });

        AudioAttributes audio = new AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                .build();

        player = new ExoPlayer.Builder(this)
                .setAudioAttributes(audio, true)
                .setHandleAudioBecomingNoisy(true)
                .setLoadControl(new DefaultLoadControl.Builder()
                        .setBufferDurationsMs(45_000, 120_000, 4_000, 8_000)
                        .setBackBuffer(90_000, true)
                        .build())
                .setMediaSourceFactory(msFactory)
                .build();

        session = new MediaLibraryService.MediaLibrarySession.Builder(this, player, new LibraryCallback())
                .build();
        diag("session ready (player built OK)");
    }

    @Override
    public void onDestroy() {
        if (session != null) {
            session.release();
            session = null;
        }
        if (player != null) {
            player.release();
            player = null;
        }
        stopKeyServer();
        io.shutdown();
        super.onDestroy();
    }

    @Nullable
    @Override
    public MediaLibraryService.MediaLibrarySession onGetSession(MediaSession.ControllerInfo controllerInfo) {
        diag("onGetSession: controller=" + controllerInfo.getPackageName());
        return session;
    }

    /* ------------------------------------------------------------------ */
    /* Channel source: PlaylistCache (same DB the phone UI fills)          */
    /* ------------------------------------------------------------------ */

    /**
     * media3 verifies that onGetChildren returns at most pageSize items —
     * returning the whole list throws IllegalStateException("Invalid size=N,
     * pageSize=M") inside MediaLibrarySessionImpl and kills the service.
     */
    private static List<MediaItem> paginate(List<MediaItem> items, int page, int pageSize) {
        if (pageSize <= 0) return items;
        int from = page * pageSize;
        if (from >= items.size()) return new ArrayList<>();
        int to = Math.min(items.size(), from + pageSize);
        return new ArrayList<>(items.subList(from, to));
    }

    private List<MainActivity.Channel> channels() {
        List<MainActivity.Channel> ch = cachedChannels;
        if (ch != null) return ch;
        // Fast, local, non-blocking: the phone UI fills this cache.
        // loadAllAny ignores the saved playlist URL — the AA app may have been
        // pointed at a different playlist than this service's default.
        List<MainActivity.Channel> db = new PlaylistCache(this).loadAllAny();
        if (!db.isEmpty()) {
            cachedChannels = db;
            return db;
        }
        kickAsyncLoad();
        return new ArrayList<>();
    }

    /**
     * One-shot background fetch+parse of the default playlist (used only when
     * the phone UI has never filled the cache). NEVER runs inside a browse
     * call — browse returns immediately and notifyChildrenChanged wakes the
     * controller when the list is ready.
     */
    private void kickAsyncLoad() {
        if (loadingChannels) return;
        loadingChannels = true;
        io.execute(() -> {
            try {
                PlaylistParser p = PlaylistParser.parse(ioFetch(PLAYLIST_URL));
                List<MainActivity.Channel> out = new ArrayList<>();
                for (PlaylistParser.Group g : p.groups) {
                    for (PlaylistParser.Channel c : g.channels) {
                        MainActivity.Channel m = new MainActivity.Channel();
                        m.name = c.title;
                        m.group = c.group;
                        m.userAgent = c.userAgent;
                        m.url = c.url;
                        if (c.clearKey != null) {
                            int i = c.clearKey.indexOf(':');
                            m.drmKid = c.clearKey.substring(0, i);
                            m.drmKey = c.clearKey.substring(i + 1);
                        }
                        out.add(m);
                    }
                }
                cachedChannels = out;
                MediaLibraryService.MediaLibrarySession s = session;
                if (s != null && !out.isEmpty()) {
                    s.notifyChildrenChanged(ROOT_ID, 0, null);
                }
            } catch (Throwable ignored) {
            } finally {
                loadingChannels = false;
            }
        });
    }

    /** Info item shown while the background playlist load is running. */
    private MediaItem loadingItem() {
        return new MediaItem.Builder()
                .setMediaId("loading")
                .setMediaMetadata(new MediaMetadata.Builder()
                        .setTitle("Muat playlist…")
                        .setSubtitle("Buka app MyTV IPTV AA pada fon sekali untuk cache terus")
                        .setIsBrowsable(false)
                        .setIsPlayable(false)
                        .build())
                .build();
    }

    private static String ioFetch(String url) throws Exception {
        java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
        c.setConnectTimeout(12_000);
        c.setReadTimeout(15_000);
        c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 13) MyTV-Auto/1.0");
        StringBuilder sb = new StringBuilder(512 * 1024);
        try (BufferedReader r = new BufferedReader(
                new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))) {
            char[] buf = new char[8192];
            int n;
            while ((n = r.read(buf)) != -1) sb.append(buf, 0, n);
        }
        return sb.toString();
    }

    /* ------------------------------------------------------------------ */
    /* Playback helpers                                                    */
    /* ------------------------------------------------------------------ */

    private MediaItem channelItem(MainActivity.Channel ch, String id) {
        return new MediaItem.Builder()
                .setMediaId(id)
                .setMediaMetadata(new MediaMetadata.Builder()
                        .setTitle(ch.name)
                        .setArtist(ch.group)
                        .setIsBrowsable(false)
                        .setIsPlayable(true)
                        .setMediaType(MediaMetadata.MEDIA_TYPE_RADIO_STATION)
                        .build())
                .build();
    }

    /** Fill a placeholder item from the car with URI/DRM/UA. */
    private MediaItem resolveForPlayback(MediaItem in) {
        List<MainActivity.Channel> all = channels();
        int gi = -1, ci = -1;
        String id = in.mediaId;
        if (id.startsWith("c:")) {
            String[] parts = id.split(":");
            try {
                gi = Integer.parseInt(parts[1]);
                ci = Integer.parseInt(parts[2]);
            } catch (Exception ignored) { }
        }
        // group by order of first appearance (matches the browse tree)
        Map<String, List<MainActivity.Channel>> groups = groupBy(all);
        List<String> keys = new ArrayList<>(groups.keySet());
        MainActivity.Channel ch = null;
        if (gi >= 0 && ci >= 0 && gi < keys.size() && ci < groups.get(keys.get(gi)).size()) {
            ch = groups.get(keys.get(gi)).get(ci);
        } else {
            for (MainActivity.Channel c : all) {
                if (id.equals(hashId(c))) { ch = c; break; }
            }
        }
        if (ch == null) return in;

        currentUa = ch.userAgent;
        stopKeyServer();

        MediaItem.Builder b = new MediaItem.Builder()
                .setMediaId(id)
                .setUri(ch.url)
                .setMediaMetadata(in.mediaMetadata.buildUpon().build());

        if (ch.drmKid != null && ch.drmKey != null) {
            try {
                keyServer = new ClearKeyServer(clearKeyJson(ch));
                keyServer.start();
                clearKeyCallback = new HttpMediaDrmCallback(
                        "http://127.0.0.1:" + keyServer.port, httpFactory());
                b.setDrmConfiguration(new MediaItem.DrmConfiguration.Builder(C.CLEARKEY_UUID)
                        .setMultiSession(false).build());
            } catch (Throwable err) {
                clearKeyCallback = null;
                stopKeyServer();
            }
        } else {
            clearKeyCallback = null;
        }
        return b.build();
    }

    private static DefaultHttpDataSource.Factory httpFactory() {
        return new DefaultHttpDataSource.Factory()
                .setAllowCrossProtocolRedirects(true)
                .setConnectTimeoutMs(12_000)
                .setReadTimeoutMs(15_000);
    }

    /** Same JSON the phone player feeds its ClearKeyServer (MainActivity.clearKeyJson). */
    private static String clearKeyJson(MainActivity.Channel ch) {
        if (ch.drmAlreadyB64) {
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

    private void stopKeyServer() {
        if (keyServer != null) {
            keyServer.stop();
            keyServer = null;
        }
    }

    private static Map<String, List<MainActivity.Channel>> groupBy(List<MainActivity.Channel> all) {
        Map<String, List<MainActivity.Channel>> out = new LinkedHashMap<>();
        for (MainActivity.Channel c : all) {
            String g = (c.group == null || c.group.isEmpty()) ? "Live" : c.group;
            List<MainActivity.Channel> list = out.get(g);
            if (list == null) { list = new ArrayList<>(); out.put(g, list); }
            list.add(c);
        }
        return out;
    }

    private static String hashId(MainActivity.Channel c) {
        return "c:" + (c.url == null ? "" : Integer.toHexString(c.url.hashCode()));
    }

    /* ------------------------------------------------------------------ */
    /* Library callback                                                    */
    /* ------------------------------------------------------------------ */

    private final class LibraryCallback implements MediaLibraryService.MediaLibrarySession.Callback {

        @Override
        public ListenableFuture<LibraryResult<MediaItem>> onGetLibraryRoot(
                @NonNull MediaLibraryService.MediaLibrarySession session,
                @NonNull MediaSession.ControllerInfo controller,
                @Nullable LibraryParams params) {
            diag("onGetLibraryRoot from " + controller.getPackageName());
            return com.google.common.util.concurrent.Futures.immediateFuture(
                    LibraryResult.ofItem(new MediaItem.Builder()
                            .setMediaId(ROOT_ID)
                            .setMediaMetadata(new MediaMetadata.Builder()
                                    .setTitle("MyTV IPTV")
                                    .setIsBrowsable(true)
                                    .setIsPlayable(false)
                                    .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_RADIO_STATIONS)
                                    .build())
                            .build(), null));
        }

        @Override
        public ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> onGetChildren(
                @NonNull MediaLibraryService.MediaLibrarySession session,
                @NonNull MediaSession.ControllerInfo controller,
                @NonNull String parentId, int page, int pageSize,
                @Nullable LibraryParams params) {
            diag("onGetChildren: " + parentId);
            SettableFuture<LibraryResult<ImmutableList<MediaItem>>> f = SettableFuture.create();
            io.execute(() -> {
                try {
                    List<MainActivity.Channel> all = channels();
                    diag("onGetChildren " + parentId + " -> " + all.size() + " channels cached");
                    if (ROOT_ID.equals(parentId)) {
                        List<MediaItem> items = new ArrayList<>();
                        int i = 0;
                        for (Map.Entry<String, List<MainActivity.Channel>> e : groupBy(all).entrySet()) {
                            items.add(new MediaItem.Builder()
                                    .setMediaId("g:" + i)
                                    .setMediaMetadata(new MediaMetadata.Builder()
                                            .setTitle(e.getKey())
                                            .setIsBrowsable(true)
                                            .setIsPlayable(false)
                                            .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_RADIO_STATIONS)
                                            .build())
                                    .build());
                            i++;
                        }
                        if (items.isEmpty()) {
                            items.add(loadingItem());   // background load in progress
                        }
                        f.set(LibraryResult.ofItemList(paginate(items, page, pageSize), null));
                    } else if (parentId.startsWith("g:")) {
                        int idx = Integer.parseInt(parentId.substring(2));
                        List<String> keys = new ArrayList<>(groupBy(all).keySet());
                        if (idx >= 0 && idx < keys.size()) {
                            List<MainActivity.Channel> chs = groupBy(all).get(keys.get(idx));
                            List<MediaItem> items = new ArrayList<>();
                            for (int i = 0; i < chs.size(); i++) {
                                items.add(channelItem(chs.get(i), "c:" + idx + ":" + i));
                            }
                            f.set(LibraryResult.ofItemList(paginate(items, page, pageSize), null));
                        } else {
                            f.set(LibraryResult.ofError(LibraryResult.RESULT_ERROR_BAD_VALUE));
                        }
                    } else {
                        f.set(LibraryResult.ofError(LibraryResult.RESULT_ERROR_BAD_VALUE));
                    }
                } catch (Throwable t) {
                    diag("onGetChildren ERROR: " + t);
                    f.set(LibraryResult.ofError(LibraryResult.RESULT_ERROR_UNKNOWN));
                }
            });
            return f;
        }

        @Override
        public ListenableFuture<LibraryResult<MediaItem>> onGetItem(
                @NonNull MediaLibraryService.MediaLibrarySession session,
                @NonNull MediaSession.ControllerInfo controller,
                @NonNull String mediaId) {
            if (ROOT_ID.equals(mediaId)) {
                return com.google.common.util.concurrent.Futures.immediateFuture(
                        LibraryResult.ofItem(new MediaItem.Builder()
                                .setMediaId(ROOT_ID)
                                .setMediaMetadata(new MediaMetadata.Builder()
                                        .setTitle("MyTV IPTV")
                                        .setIsBrowsable(true)
                                        .setIsPlayable(false)
                                        .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_RADIO_STATIONS)
                                        .build())
                                .build(), null));
            }
            SettableFuture<LibraryResult<MediaItem>> f = SettableFuture.create();
            io.execute(() -> {
                try {
                    List<MainActivity.Channel> all = channels();
                    List<String> keys = new ArrayList<>(groupBy(all).keySet());
                    if (mediaId.startsWith("g:")) {
                        int idx = Integer.parseInt(mediaId.substring(2));
                        if (idx >= 0 && idx < keys.size()) {
                            String name = keys.get(idx);
                            f.set(LibraryResult.ofItem(new MediaItem.Builder()
                                    .setMediaId(mediaId)
                                    .setMediaMetadata(new MediaMetadata.Builder()
                                            .setTitle(name)
                                            .setIsBrowsable(true)
                                            .setIsPlayable(false)
                                            .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_RADIO_STATIONS)
                                            .build())
                                    .build(), null));
                            return;
                        }
                    } else if (mediaId.startsWith("c:")) {
                        String[] parts = mediaId.split(":");
                        int gi = Integer.parseInt(parts[1]);
                        int ci = Integer.parseInt(parts[2]);
                        if (gi >= 0 && gi < keys.size()) {
                            List<MainActivity.Channel> chs = groupBy(all).get(keys.get(gi));
                            if (ci >= 0 && ci < chs.size()) {
                                f.set(LibraryResult.ofItem(channelItem(chs.get(ci), mediaId), null));
                                return;
                            }
                        }
                    }
                    f.set(LibraryResult.ofError(LibraryResult.RESULT_ERROR_BAD_VALUE));
                } catch (Throwable t) {
                    f.set(LibraryResult.ofError(LibraryResult.RESULT_ERROR_UNKNOWN));
                }
            });
            return f;
        }

        @Override
        public ListenableFuture<List<MediaItem>> onAddMediaItems(
                @NonNull MediaSession session, @NonNull MediaSession.ControllerInfo controller,
                @NonNull List<MediaItem> items) {
            diag("onAddMediaItems: " + items.size() + " item(s)");
            try {
                List<MainActivity.Channel> all = channels();
                if (all.isEmpty()) {
                    kickAsyncLoad();
                    return com.google.common.util.concurrent.Futures.immediateFailedFuture(
                            new RuntimeException("Playlist belum dimuat — buka app MyTV IPTV AA pada fon dahulu, cuba lagi."));
                }
                ImmutableList.Builder<MediaItem> out = ImmutableList.builder();
                for (MediaItem in : items) {
                    out.add(resolveForPlayback(in));
                }
                ImmutableList<MediaItem> list = out.build();
                if (list.isEmpty()) {
                    return com.google.common.util.concurrent.Futures.immediateFailedFuture(
                            new RuntimeException("Unknown channel"));
                }
                return com.google.common.util.concurrent.Futures.immediateFuture(list);
            } catch (Throwable err) {
                return com.google.common.util.concurrent.Futures.immediateFailedFuture(err);
            }
        }
    }
}
