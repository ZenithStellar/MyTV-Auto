package my.astro.iptv.auto;

import static com.google.common.util.concurrent.Futures.immediateFailedFuture;
import static com.google.common.util.concurrent.Futures.immediateFuture;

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
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * MyTV IPTV for Android Auto — a MediaLibraryService that serves the
 * mytviptv playlist as a browsable media tree (groups -> channels) and plays
 * channels through ExoPlayer with per-channel User-Agent and ClearKey DRM
 * (via a local ClearKeyServer answering license requests).
 *
 * Playback in the car is AUDIO ONLY (Android Auto media-source policy) —
 * Astro radio/SYOK stations play fully; TV channels play sound.
 */
public final class MyTvAutoService extends MediaLibraryService {

    public static final String DEFAULT_PLAYLIST_URL =
            "https://raw.githubusercontent.com/ZenithStellar/mytviptv/main/mytviptv.m3u";

    private static final String ROOT_ID = "root";
    private final ExecutorService io = Executors.newSingleThreadExecutor();

    private volatile PlaylistParser playlist; // loaded on first browse
    private volatile String currentUa;
    private volatile MediaDrmCallback clearKeyCallback;

    private MediaLibraryService.MediaLibrarySession session;
    private ExoPlayer player;
    private ClearKeyServer keyServer;

    @Override
    public void onCreate() {
        super.onCreate();

        // Per-track User-Agent: shared factories carry NO UA of their own, so a
        // per-instance request property wins for DefaultHttpDataSource.
        DataSource.Factory uaFactory = () -> {
            DataSource ds = httpFactory().createDataSource();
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
        return session;
    }

    private static DefaultHttpDataSource.Factory httpFactory() {
        return new DefaultHttpDataSource.Factory()
                .setAllowCrossProtocolRedirects(true)
                .setConnectTimeoutMs(12_000)
                .setReadTimeoutMs(15_000);
    }

    /* ------------------------------------------------------------------ */
    /* Playlist loading                                                    */
    /* ------------------------------------------------------------------ */

    private ListenableFuture<PlaylistParser> ensurePlaylist() {
        if (playlist != null) return immediateFuture(playlist);
        SettableFuture<PlaylistParser> f = SettableFuture.create();
        io.execute(() -> {
            try {
                PlaylistParser p = PlaylistParser.parse(fetch(DEFAULT_PLAYLIST_URL));
                playlist = p;
                f.set(p);
            } catch (Throwable err) {
                f.setException(err);
            }
        });
        return f;
    }

    private static String fetch(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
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
    /* MediaItem building                                                  */
    /* ------------------------------------------------------------------ */

    private MediaItem rootItem() {
        return new MediaItem.Builder()
                .setMediaId(ROOT_ID)
                .setMediaMetadata(new MediaMetadata.Builder()
                        .setTitle("MyTV IPTV")
                        .setIsBrowsable(true)
                        .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_RADIO_STATIONS)
                        .build())
                .build();
    }

    private MediaItem groupItem(PlaylistParser.Group g, int idx) {
        return new MediaItem.Builder()
                .setMediaId("g:" + idx)
                .setMediaMetadata(new MediaMetadata.Builder()
                        .setTitle(g.name)
                        .setIsBrowsable(true)
                        .setIsPlayable(false)
                        .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_RADIO_STATIONS)
                        .build())
                .build();
    }

    private MediaItem channelItem(PlaylistParser.Channel ch, String id) {
        return new MediaItem.Builder()
                .setMediaId(id)
                .setMediaMetadata(new MediaMetadata.Builder()
                        .setTitle(ch.title)
                        .setArtist(ch.group)
                        .setIsBrowsable(false)
                        .setIsPlayable(true)
                        .setMediaType(MediaMetadata.MEDIA_TYPE_RADIO_STATION)
                        .build())
                .build();
    }

    /** Fill a placeholder item (from the car controller) with URI/DRM/UA. */
    private MediaItem resolveForPlayback(MediaItem in) {
        PlaylistParser p = playlist;
        if (p == null) return in;
        PlaylistParser.Channel ch = p.byId.get(in.mediaId);
        if (ch == null) return in;

        currentUa = ch.userAgent;
        stopKeyServer();

        MediaItem.Builder b = new MediaItem.Builder()
                .setMediaId(in.mediaId)
                .setUri(ch.url)
                .setMediaMetadata(in.mediaMetadata.buildUpon().build());

        if (ch.clearKey != null) {
            try {
                int c = ch.clearKey.indexOf(':');
                String kid = ch.clearKey.substring(0, c);
                String key = ch.clearKey.substring(c + 1);
                String licenseJson = "{\"keys\":[{\"kty\":\"oct\",\"k\":\""
                        + ClearKey.toB64Url(ClearKey.hexToBytes(key))
                        + "\",\"kid\":\"" + ClearKey.toB64Url(ClearKey.hexToBytes(kid))
                        + "\"}],\"type\":\"temporary\"}";
                keyServer = new ClearKeyServer(licenseJson);
                keyServer.start();
                HttpMediaDrmCallback drmCb = new HttpMediaDrmCallback(
                        "http://127.0.0.1:" + keyServer.port, httpFactory());
                clearKeyCallback = drmCb;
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

    private void stopKeyServer() {
        if (keyServer != null) {
            keyServer.stop();
            keyServer = null;
        }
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
            return immediateFuture(LibraryResult.ofItem(rootItem(), null));
        }

        @Override
        public ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> onGetChildren(
                @NonNull MediaLibraryService.MediaLibrarySession session,
                @NonNull MediaSession.ControllerInfo controller,
                @NonNull String parentId, int page, int pageSize,
                @Nullable LibraryParams params) {
            SettableFuture<LibraryResult<ImmutableList<MediaItem>>> f = SettableFuture.create();
            com.google.common.util.concurrent.Futures.addCallback(ensurePlaylist(),
                    new com.google.common.util.concurrent.FutureCallback<PlaylistParser>() {
                        @Override
                        public void onSuccess(PlaylistParser p) {
                            try {
                                browse(p, parentId, f);
                            } catch (Throwable t) {
                                f.set(LibraryResult.ofError(LibraryResult.RESULT_ERROR_UNKNOWN));
                            }
                        }

                        @Override
                        public void onFailure(Throwable err) {
                            f.set(LibraryResult.ofError(LibraryResult.RESULT_ERROR_BAD_VALUE));
                        }
                    }, com.google.common.util.concurrent.MoreExecutors.directExecutor());
            return f;
        }

        private void browse(PlaylistParser p, String parentId,
                            SettableFuture<LibraryResult<ImmutableList<MediaItem>>> f) {
            {
                if (true) {
                    if (ROOT_ID.equals(parentId)) {
                        List<MediaItem> items = new ArrayList<>();
                        for (int i = 0; i < p.groups.size(); i++) {
                            PlaylistParser.Group g = p.groups.get(i);
                            if (!g.channels.isEmpty()) items.add(groupItem(g, i));
                        }
                        f.set(LibraryResult.ofItemList(items, null));
                    } else if (parentId.startsWith("g:")) {
                        int idx = Integer.parseInt(parentId.substring(2));
                        if (idx >= 0 && idx < p.groups.size()) {
                            PlaylistParser.Group g = p.groups.get(idx);
                            List<MediaItem> items = new ArrayList<>();
                            for (int i = 0; i < g.channels.size(); i++) {
                                items.add(channelItem(g.channels.get(i), "c:" + idx + ":" + i));
                            }
                            f.set(LibraryResult.ofItemList(items, null));
                        } else {
                            f.set(LibraryResult.ofError(LibraryResult.RESULT_ERROR_BAD_VALUE));
                        }
                    } else {
                        f.set(LibraryResult.ofError(LibraryResult.RESULT_ERROR_BAD_VALUE));
                    }
                }
            }
        }

        @Override
        public ListenableFuture<LibraryResult<MediaItem>> onGetItem(
                @NonNull MediaLibraryService.MediaLibrarySession session,
                @NonNull MediaSession.ControllerInfo controller,
                @NonNull String mediaId) {
            PlaylistParser p = playlist;
            if (ROOT_ID.equals(mediaId)) {
                return immediateFuture(LibraryResult.ofItem(rootItem(), null));
            }
            if (p != null && p.byId.containsKey(mediaId)) {
                return immediateFuture(LibraryResult.ofItem(
                        channelItem(p.byId.get(mediaId), mediaId), null));
            }
            if (mediaId.startsWith("g:")) {
                int idx = Integer.parseInt(mediaId.substring(2));
                if (p != null && idx < p.groups.size()) {
                    return immediateFuture(LibraryResult.ofItem(groupItem(p.groups.get(idx), idx), null));
                }
            }
            return immediateFuture(LibraryResult.ofError(LibraryResult.RESULT_ERROR_BAD_VALUE));
        }

        @Override
        public ListenableFuture<List<MediaItem>> onAddMediaItems(
                @NonNull MediaSession session, @NonNull MediaSession.ControllerInfo controller,
                @NonNull List<MediaItem> items) {
            try {
                PlaylistParser p = playlist;
                if (p == null) {
                    p = ensurePlaylist().get(20, java.util.concurrent.TimeUnit.SECONDS);
                }
                ImmutableList.Builder<MediaItem> out = ImmutableList.builder();
                for (MediaItem in : items) {
                    PlaylistParser.Channel ch = p.byId.get(in.mediaId);
                    if (ch != null) out.add(resolveForPlayback(in));
                }
                ImmutableList<MediaItem> list = out.build();
                if (list.isEmpty()) {
                    return immediateFailedFuture(new RuntimeException("Unknown channel"));
                }
                return immediateFuture(list);
            } catch (Throwable err) {
                return immediateFailedFuture(err);
            }
        }
    }
}
