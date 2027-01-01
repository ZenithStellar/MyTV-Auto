package my.astro.iptv;

import android.net.Uri;
import androidx.media3.common.C;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.BaseDataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.HttpDataSource;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Map;

/** OkHttp-backed DataSource that sends a per-channel User-Agent (Tiviate pattern). */
@UnstableApi
public final class UaDataSource extends BaseDataSource {

    private final String userAgent;
    private final String referrer; // v3.3 — per-channel Referer (null = tak hantar)
    // v3.12.7 — single-connection portal mode (max_connections=1 lines such as
    // iptv12k.com:35461 / EmperorTV UA). One connection per host at a time,
    // no probe re-roll, no silent reconnect — extra connections are what make a
    // 1-slot portal kick the stream (or the account).
    private final boolean singleConn;
    private java.util.concurrent.locks.ReentrantLock hostLock;
    private boolean lockHeld;
    private static final long SINGLE_CONN_GAP_MS = 1500L;
    private static final java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.locks.ReentrantLock> HOST_LOCKS =
        new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<String, Long> HOST_LAST_CLOSE =
        new java.util.concurrent.ConcurrentHashMap<>();

    private static String hostOf(Uri u) {
        String h = u == null ? null : u.getHost();
        return h == null ? "" : h.toLowerCase();
    }

    private okhttp3.Response response;
    private DeadlineStream inputStream;
    private Uri uri;
    private DataSpec dataSpec;
    private long bytesRemaining;
    private boolean opened;

    private UaDataSource(String userAgent, String referrer, boolean singleConn) {
        super(true);
        this.userAgent = userAgent;
        this.referrer = referrer;
        this.singleConn = singleConn;
    }

    private byte[] probeBuf;      // v2.5 — probed bytes, delivered before the stream
    private int probePos;
    private static final byte[] PROBE_CHUNK = new byte[16384];
    private boolean eof416;
    /**
     * v3.21 — endless (live) source. A raw .ts / progressive HTTP stream is served as
     * one finite chunk: the server closes at Content-Length and read() would report
     * RESULT_END_OF_INPUT, so ExoPlayer declared STATE_ENDED and the app reloaded the
     * channel from zero. The user saw "play 0.4 s, then load again, forever" instead
     * of a continuous stream. When this flag is set, hitting EOF simply re-opens the
     * connection (or returns silence) and the stream keeps running.
     */
    private boolean endless;
    private static final long ENDLESS_REOPEN_GAP_MS = 250L;
    private static final long ENDLESS_MAX_WAIT_MS = 30000L;
    /** Bytes delivered on the current open, used to resume with a Range request. */
    private long deliveredPosition;

    /**
     * v3.24.2 — measured throughput per URL, in kbps.
     *
     * The BandwidthMeter only samples when a LOAD COMPLETES, so an endless raw .ts stream
     * never produces a sample and every one of those channels logged `rate=unmeasured` -
     * which left them stuck on the "auto" profile forever. This DataSource knows exactly
     * how many bytes it has handed over and how long it has been open, so it can measure
     * the real rate for every stream type, manifests included.
     */
    private static final java.util.concurrent.ConcurrentHashMap<String, Long> RATES =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** v3.27.6 — remember which channels already reported "non-TS", so the note is
     *  logged once per channel instead of once per HLS segment open. */
    private static final java.util.Set<String> NOT_TS_LOGGED =
            java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<>());

    /**
     * v3.24.6 — the URL the RATE is keyed by.
     *
     * These portals 302-redirect to a raw IP (tv.cloudcdn.me -> 31.42.176.223). `uri` is
     * reassigned during the redirect, so publishing under `uri.toString()` filed the
     * measurement under the IP while MainActivity looked it up by the CHANNEL url - the
     * lookup always missed and every channel logged `rate=unmeasured`. The channel URL is
     * captured at open() time and never changes.
     */
    private String rateKey;

    /** Measured throughput for this URL in kbps (0 = not measured yet). */
    public static long measuredKbps(String url) {
        if (url == null) return 0;
        Long v = RATES.get(url);
        return v == null ? 0 : v;
    }

    private static void publishRate(String url, long kbps) {
        if (url == null || kbps <= 0) return;
        // Clamp to something physically plausible: below 1 kbps is a rounding artefact,
        // above 200 Mbps is a timer glitch, not a video stream.
        long v = Math.max(1, Math.min(kbps, 200_000));
        RATES.put(url, v);
    }

    /** Bytes delivered since this open, for the rate calculation. */
    private long openBytes;
    private long openAtMs;

    /**
     * v3.22 — TS timestamp tracking, for feeds whose server replays an overlapping
     * window on every reconnect.
     *
     * tv.cloudcdn / hitrow 3.1.2 serves ~30 s of video and closes the connection, and
     * IGNORES Range requests: a reconnect returns a fresh chunk that starts ~20 s
     * EARLIER than where the last chunk ended (measured: previous chunk ended at PTS
     * 20290, next started at 20270). The TS demuxer sees the timeline jump backwards,
     * resets, and the viewer gets the same 20 s again - "it plays 40 s then starts
     * over". Tracking the highest PTS delivered and discarding the overlap after a
     * reconnect turns that into a genuinely continuous stream.
     */
    private long lastVideoPts = -1;
    /** Carries the tail of a chunk (<188 bytes) so a TS packet is never split-scanned. */
    private final byte[] tsCarry = new byte[188];
    private int tsCarryLen;
    private static final long PTS_NONE = -1;

    /** Endless mode: keep the stream open across EOF instead of reporting end-of-input. */
    public void setEndless(boolean endless) {
        this.endless = endless;
    }

    // ---------------------------------------------------------------------
    // v3.22 — TS PTS scanning, to detect and drop a replayed overlap.
    // ---------------------------------------------------------------------

    /** PTS of the TS packet starting at p (90 kHz ticks), or PTS_NONE. */
    private long ptsAt(byte[] b, int p) {
        if (p + 188 > b.length) return PTS_NONE;
        if ((b[p] & 0xFF) != 0x47) return PTS_NONE;
        if ((b[p + 1] & 0x40) == 0) return PTS_NONE;          // no payload unit start
        int afc = (b[p + 3] & 0x30) >> 4;
        if (afc != 1 && afc != 3) return PTS_NONE;            // needs a payload
        int q = p + 4;
        if (afc == 3) q += 1 + (b[p + 4] & 0xFF);             // skip the adaptation field
        if (q + 14 > p + 188 || q + 5 > b.length) return PTS_NONE;
        if ((b[q] & 0xFF) != 0 || (b[q + 1] & 0xFF) != 0 || (b[q + 2] & 0xFF) != 1) {
            return PTS_NONE;                                  // no PES start code
        }
        q += 3;
        int sid = b[q] & 0xFF;
        q += 1;
        if (sid == 0xBE || sid == 0xBF || sid == 0xFE || sid == 0xFF
                || sid == 0xF0 || sid == 0xF1 || sid == 0xF2 || sid == 0xF8) {
            return PTS_NONE;
        }
        q += 2;                                               // PES packet_length
        // q -> flags1, q+1 -> flags2, q+2 -> header_data_length
        if ((b[q + 1] & 0x80) == 0) return PTS_NONE;           // PTS_DTS_flags == 0
        q += 3;
        int b0 = b[q] & 0xFF;
        int pref = b0 & 0xF0;
        if (pref != 0x20 && pref != 0x30) return PTS_NONE;    // PTS only / PTS+DTS
        return ((long) (b0 & 0x0E) << 29)
             | ((long) (b[q + 1] & 0xFF) << 22)
             | ((long) (b[q + 2] & 0xFE) << 14)
             | ((long) (b[q + 3] & 0xFF) << 7)
             | ((long) (b[q + 4] & 0xFE) >> 1);
    }

    /** v3.27.5 — classify the connection from its first bytes, once per open.
     *  0x47 is the MPEG-TS sync byte; anything else (ADTS 0xFFFx, an ICY header,
     *  plain text) must not be byte-resumed or PTS-trimmed. */
    private void noteStreamType(byte[] b, int off, int len) {
        if (isTsKnown || len <= 0 || off >= b.length) return;
        isTsStream = (b[off] & 0xFF) == 0x47;
        isTsKnown = true;
        if (!isTsStream) {
            // Only streams that the decision actually affects are worth a line, and
            // only once per channel: an HLS/fMP4 channel opens the DataSource for
            // every segment (endless is false there, so nothing is decided) and that
            // filled the page with 20+ identical lines per channel switch.
            if (endless) {
                String key = rateKey != null ? rateKey : String.valueOf(uri);
                if (NOT_TS_LOGGED.add(key)) {
                    DiagLog.i("Net", "non-TS stream (first byte 0x"
                        + Integer.toHexString(b[off] & 0xFF)
                        + ") -> reopen from 0, no PTS trim");
                }
            }
        }
    }

    /** First byte offset in [from,to) that looks like a TS sync byte, or -1. */
    private int findSync(byte[] b, int from, int to) {
        for (int i = Math.max(0, from); i + 188 <= to && i < b.length; i++) {
            if ((b[i] & 0xFF) == 0x47) return i;
        }
        return -1;
    }

    /** Offset of the first packet in [from,to) whose PTS is greater than threshold. */
    private int firstPacketAfter(byte[] b, int from, int to, long threshold) {
        int i = findSync(b, from, to);
        while (i >= 0) {
            long pts = ptsAt(b, i);
            if (pts != PTS_NONE && pts > threshold) return i;
            i = findSync(b, i + 1, to);
        }
        return -1;
    }

    /** Highest PTS found in [from,to), or PTS_NONE. */
    private long lastPtsIn(byte[] b, int from, int to) {
        long best = PTS_NONE;
        int i = findSync(b, from, to);
        while (i >= 0) {
            long pts = ptsAt(b, i);
            if (pts != PTS_NONE && pts > best) best = pts;
            i = findSync(b, i + 188, to);
        }
        return best;
    }

    /** Set after a reconnect: the next delivered bytes must skip the replayed overlap. */
    private boolean needTrim;
    // v3.27.5 — what kind of stream this connection carries, decided from its FIRST
    // bytes. A raw TS feed can be re-entered at a byte offset and trimmed by PTS; an
    // ADTS/ICY audio feed (Fly FM: https://n02-us1.rcs.revma.com/...) cannot - the
    // server ignores Range, so resuming mid-frame splices a different live point onto
    // the stream and the decoder stalls with a full buffer (measured: REBUFFER at
    // buffered=49s, recovery 70-102 s, rate reported 13-59 kbps against a real 160).
    private boolean isTsStream = true;
    private boolean isTsKnown = false;
    /** v3.24.8 — bounded attempts at trimming, so a bad baseline cannot loop forever. */
    private int trimSkips;
    /** v3.24.12 — bytes examined while trimming; the real bound (chunks are 5-7 MB). */
    private long trimBytesSkipped;
    /** v3.24.13 — consecutive empty chunks; stops an endless reopen loop. */
    private int emptyChunks;

    /** First PTS found in [from,to), or PTS_NONE. */
    private long firstPtsIn(byte[] b, int from, int to) {
        int i = findSync(b, from, to);
        while (i >= 0) {
            long p = ptsAt(b, i);
            if (p != PTS_NONE) return p;
            i = findSync(b, i + 188, to);
        }
        return PTS_NONE;
    }

    @Override
    public long open(DataSpec dataSpec) throws IOException {
        this.dataSpec = dataSpec;
        // v3.24.10 — always start from the ORIGINAL channel url. openStream() rewrites
        // `uri` as it follows redirects, and a probe re-roll / reconnect then began from
        // the CDN url instead of the channel - which loses the signed token and the
        // cookie handshake that the first hop issues.
        this.uri = dataSpec.uri;
        emptyChunks = 0;
        // v3.27.5 — a fresh open may be a different channel: re-detect the stream type
        // from its first bytes (a reused DataSource must not carry the old verdict).
        isTsStream = true;
        isTsKnown = false;
        // v3.24.8 — capture the CHANNEL url before any redirect rewrites `uri`, and
        // RESET the PTS baseline on a fresh open. The previous guard only set rateKey
        // once per DataSource instance; a new channel reuses the instance, so
        // lastVideoPts from the OLD channel survived and every packet of the new one
        // looked like "replayed overlap" - read() looped on `continue` forever and the
        // channel never reached READY (the .ts channels in the log with no ready line).
        if (dataSpec.uri != null) rateKey = dataSpec.uri.toString();
        long position = dataSpec.position;
        long length = dataSpec.length;
        boolean sendRange = position > 0 || length != C.LENGTH_UNSET;
        deliveredPosition = position;   // v3.21 — resume baseline for endless re-open
        openBytes = 0;                  // v3.24.2 — rate measurement window
        openAtMs = android.os.SystemClock.elapsedRealtime();
        if (position == 0) {
            // A fresh open (new channel / user seek) restarts the timeline: forget the
            // previous PTS so the first chunk is never trimmed away.
            lastVideoPts = PTS_NONE;
            needTrim = false;
        }

        // v3.12.7 — serialize per host + leave a gap after the previous close so
        // the portal has dropped its single slot before we claim it again.
        if (singleConn) {
            String h = hostOf(uri);
            hostLock = HOST_LOCKS.computeIfAbsent(h, k -> new java.util.concurrent.locks.ReentrantLock());
            try {
                lockHeld = hostLock.tryLock(30, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            Long last = HOST_LAST_CLOSE.get(h);
            if (last != null) {
                long wait = last + SINGLE_CONN_GAP_MS - android.os.SystemClock.elapsedRealtime();
                if (wait > 0) {
                    try { Thread.sleep(wait); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                }
            }
        }

        try {
            // v2.5 — slow-start probe: erratic gate servers (tv.cloudcdn family)
            // clamp SOME fresh connections to 2-7 KB/s for the first seconds,
            // which starves playback ("berhenti terus"). Probe: collect 64KB
            // within 2s. Too slow -> disconnect & re-open (a fresh connection
            // re-rolls the gate), max 2 re-rolls. Probed bytes are queued and
            // delivered first, so nothing is lost. Small requests (MPD, tiny
            // segments) skip the probe entirely — zero added latency.
            java.io.ByteArrayOutputStream probe = null;
            long contentLength = -1;
            int rolls = 0;
            while (true) {
                openStream(position, sendRange);
                if (eof416) {
                    eof416 = false;
                    close();
                    bytesRemaining = 0;
                    opened = true;
                    transferStarted(dataSpec);
                    return 0;
                }
                contentLength = response.body() == null ? -1 : response.body().contentLength();
                boolean doProbe = !singleConn
                    && ((length == C.LENGTH_UNSET) || contentLength > 262144);
                if (!doProbe) { probe = null; break; }
                probe = new java.io.ByteArrayOutputStream();
                if (inputStream != null) inputStream.arm(2000);   // probe must stay bounded
                long t0 = android.os.SystemClock.elapsedRealtime();
                boolean probeEof = false;          // v3.33.8 — body ended inside the probe
                while (probe.size() < 65536
                    && android.os.SystemClock.elapsedRealtime() - t0 < 2000) {
                    int n;
                    try {
                        n = inputStream.read(PROBE_CHUNK, 0, PROBE_CHUNK.length);
                    } catch (java.net.SocketTimeoutException ste) {
                        break;   // probe deadline hit
                    }
                    if (n == -1) { probeEof = true; break; }
                    probe.write(PROBE_CHUNK, 0, n);
                }
                if (inputStream != null) inputStream.arm(0);  // restore long-read resilience
                // v3.33.8 — a body that ENDED inside the probe is COMPLETE (a 2.7 KB
                // manifest, a 859 B init segment). The old check read it as "too slow",
                // closed it and re-opened 3 more times — 4 connections per manifest
                // refresh for no reason. Only a short-but-OPEN body is a slow start.
                if (probeEof) break;
                if (probe.size() >= 65536 || rolls >= 3) break;
                // v3.24.7 — only re-roll when the connection is genuinely DEAD (nothing
                // at all arrived). A stream that is merely SLOW (Astro Citra: 199 KB/s,
                // so 40 KB in the 2 s window) was being torn down and re-opened three
                // times, adding ~6 s of pure latency before a single frame appeared -
                // the channel looked hung. Data arriving at any rate is progress: use it.
                if (probe.size() >= 8192) break;
                // too slow -> re-roll the connection
                close();
                rolls++;
            }
            probeBuf = probe == null ? null : probe.toByteArray();
            probePos = 0;
            contentType = response.header("Content-Type");

            // v2.8 FIX: bytesRemaining mesti PANJANG PENUH — read() dah tolak
            // bytesRemaining untuk setiap byte probe yang dihantar. (v2.5–v2.7
            // tolak probe 64KB dua kali → setiap segment yang di-probe terpotong
            // → loading selamanya, skrin hitam. Ini punca v2.6 "tak play", BUKAN
            // offset 40s.)
            if (length != C.LENGTH_UNSET) {
                bytesRemaining = length;
            } else if (contentLength > 0) {
                bytesRemaining = contentLength;
            } else {
                // v3.27.6 — ICECAST/Revma style servers answer `Content-Length: 0` on a
                // stream that never ends. Treating 0 as "nothing left" made read() report
                // end-of-chunk immediately, so endless mode re-opened in a tight loop and
                // the channel spun instead of playing. 0 means UNKNOWN here, not empty.
                bytesRemaining = C.LENGTH_UNSET;
            }
            opened = true;
            transferStarted(dataSpec);
            return bytesRemaining == C.LENGTH_UNSET ? C.LENGTH_UNSET : bytesRemaining;
        } catch (IOException e) {
            close();
            if (e instanceof HttpDataSource.InvalidResponseCodeException) throw e;
            throw new HttpDataSource.InvalidContentTypeException(
                "open failed: " + e.getMessage(), dataSpec);
        }
    }

    /** v2.5 — connect + manual redirects + status checks + range-skip. Leaves
     *  response/inputStream ready, or throws. eof416 = clean past-end EOF. */
    private void openStream(long position, boolean sendRange) throws IOException {
        response = makeRequest(uri, position, sendRange);
        int code = response.code();

        // follow redirects manually: the chain must update `uri` (rate keys, error
        // reports use it) and the shared client is configured not to follow them.
        int redirects = 0;
        // v3.33.23 — Set-Cookie along the chain is now kept by MyTvClient's cookie
        // jar and replayed per hop automatically (bheem.tv 307 case included).
        while (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
            if (++redirects > 5) throw new IOException("Too many redirects");
            String loc = response.header("Location");
            if (loc == null) break;
            closeResponse();
            uri = Uri.parse(java.net.URI.create(uri.toString()).resolve(loc).toString());
            response = makeRequest(uri, position, sendRange);
            code = response.code();
        }

        if (code == 416 && position > 0) {
            // requested range past end — treat as clean EOF for this segment
            eof416 = true;
            return;
        }

        if (code < 200 || code >= 300) {
            closeResponse();
            throw new HttpDataSource.InvalidResponseCodeException(
                code, response.message(), null,
                response.headers().toMultimap(), dataSpec, null);
        }

        if (code == 200 && position > 0) {
            // server ignored Range; skip forward
            long skipped = 0;
            while (skipped < position) {
                long n = inputStream.skip(position - skipped);
                if (n <= 0) throw new IOException("Failed to skip to range start");
                skipped += n;
            }
        }
    }

    private String contentType;

    @Override
    public int read(byte[] buffer, int offset, int length) throws IOException {
        if (bytesRemaining == 0 && !endless) return C.RESULT_END_OF_INPUT;
        // v2.5 — deliver queued probe bytes first (nothing from the probe is lost)
        if (probeBuf != null && probePos < probeBuf.length) {
            int n = Math.min(length, probeBuf.length - probePos);
            System.arraycopy(probeBuf, probePos, buffer, offset, n);
            probePos += n;
            if (bytesRemaining != C.LENGTH_UNSET) bytesRemaining -= n;
            // v3.33.8 — probe bytes ARE delivered bytes: without this a mid-chunk
            // resume (Range from deliveredPosition) restarted 64 KB behind.
            deliveredPosition += n;
            noteStreamType(buffer, offset, n);   // v3.27.5
            bytesTransferred(n);
            if (probePos >= probeBuf.length) probeBuf = null;
            return n;
        }
        IOException lastError = null;
        // v3.2 — silent reconnect loop: each failed read re-opens the connection
        // (= a fresh gate roll on lottery servers like tv.cloudcdn) instead of
        // surfacing an error. Up to 6 attempts before the load really fails —
        // no "Stream gagal — retry" toast, no reload; the player just buffers
        // quietly until a good connection lands.
        // v3.12.7 — a 1-slot portal must not be re-connected in a loop
        int maxAttempts = singleConn ? 1 : 6;
        // v3.24.11 — a trim skip is NOT a failed attempt. `continue` used to consume one
        // of the 6 reconnect attempts, so a run of overlapped chunks exhausted the loop
        // with lastError still null and the throw below NPE'd on lastError.getMessage().
        // Track trims separately and give the loop headroom for them.
        int trimsConsumed = 0;
        for (int attempt = 0; attempt < maxAttempts + 16; attempt++) {
            if (attempt >= maxAttempts && trimsConsumed == 0) break;   // real budget spent
            try {
                if (inputStream == null) {
                    makeRequest(uri, dataSpec.position, false);
                }
                int n = inputStream.read(buffer, offset,
                    bytesRemaining == C.LENGTH_UNSET ? length
                        : (int) Math.min(length, bytesRemaining));
                if (n == -1) {
                    // v3.33.8 — the stream ended BEFORE its Content-Length: a connection
                    // cut mid-chunk, not a clean end. Continue from the byte we already
                    // delivered (Range) instead of reporting end-of-input, which handed
                    // the extractor a truncated MP4 and surfaced as
                    // ERROR_CODE_IO_UNSPECIFIED cause=EOFException.
                    if (!endless && !singleConn && bytesRemaining != C.LENGTH_UNSET
                            && bytesRemaining > 0 && resumeAtDelivered()) {
                        continue;
                    }
                    // v3.21 — ENDLESS (live) source: EOF is not the end of the
                    // programme, it is just the end of this server chunk. Re-open and
                    // carry on instead of reporting end-of-input, which made ExoPlayer
                    // fire STATE_ENDED and the app restart the channel from zero.
                    if (endless && !singleConn) {
                        // v3.27.7 — a NON-TS stream (ADTS/ICECAST audio, e.g. Fly FM on
                        // n0x-us1.rcs.revma.com) must not be re-opened by us: the origin
                        // rotates its token and restarts at the live edge, so every
                        // reconnect splices a different point onto the stream and the
                        // decoder stalls with a full buffer (measured: REBUFFER at
                        // buffered=17s, back to READY only after 56.8 s). Hand the EOF
                        // back to the player: it ends the item and the app's normal
                        // retry/replay path reconnects once, cleanly, instead of us
                        // patching two live points together on every chunk boundary.
                        if (!isTsStream) {
                            DiagLog.w("Net", "non-TS EOF after " + openBytes
                                + "B -> handing back to player (no app reopen)");
                            return C.RESULT_END_OF_INPUT;
                        }
                        DiagLog.w("Net", "EOF on chunk -> reopen (delivered=" + openBytes + ")");
                        // v3.24.13 — an EMPTY chunk is not "carry on", it is the server
                        // saying there is nothing more. Re-opening in that state produced
                        // an endless reopen loop (delivered=0, reopen OK, delivered=0...)
                        // and the channel never opened. Count consecutive empty chunks and
                        // give up so the app can retry or skip instead of spinning.
                        // v3.24.14 — the empty-chunk guard only caught EXACTLY 0 bytes.
                        // One server answered with 80 bytes per connection and the loop
                        // ran forever (13 reopens in 3 s, channel never opened). 80 bytes
                        // is not even one TS packet (188), so anything below a single
                        // packet is equally useless - treat it as empty.
                        if (openBytes < 188) {
                            if (++emptyChunks > 3) {
                                DiagLog.e("Net", "4 useless chunks in a row (" + openBytes
                                    + "B each) - giving up");
                                emptyChunks = 0;
                                return C.RESULT_END_OF_INPUT;
                            }
                        } else {
                            emptyChunks = 0;
                        }
                        if (reopenEndless()) {
                            // v3.30.9 - a 200 here means the server ignored our Range and
                            // restarted its feed from byte 0. Splicing that onto the old
                            // timeline forces the TS extractor to drop packets until the
                            // PTS catches up, which measured 24-48 s of frozen picture per
                            // chunk boundary (buffered=0s -> ready with buffered=50s). Hand
                            // the EOF back instead: the app reopens cleanly in 2-4 s.
                            if (isTsStream && lastReopenCode == 200) {
                                DiagLog.w("Net", "EOF reopen got 200 (feed restarted from 0)"
                                    + " -> handing back to player, no splice");
                                return C.RESULT_END_OF_INPUT;
                            }
                            continue;                        // 206: timeline continued
                        }
                        DiagLog.e("Net", "reopen FAILED after 30s");
                        return C.RESULT_END_OF_INPUT;       // gave up: let the app decide
                    }
                    return C.RESULT_END_OF_INPUT;
                }
                if (n == 0) {
                    // v3.24.3 — a zero-length read means we asked for 0 bytes, which
                    // happens when the server DID send a Content-Length and the chunk has
                    // been fully consumed (bytesRemaining == 0). Returning 0 tells
                    // ExoPlayer "no data right now" and it waits forever: the channel
                    // buffers and never reaches READY. Astro Ria Feed 2 did exactly this.
                    // In endless mode, consume the end of the chunk by re-opening.
                    DiagLog.w("Net", "read returned 0 (bytesRemaining=" + bytesRemaining
                        + " endless=" + endless + " single=" + singleConn + ")");
                    if (endless && !singleConn && bytesRemaining == 0) {
                        if (reopenEndless()) {
                            if (isTsStream && lastReopenCode == 200) {
                                DiagLog.w("Net", "zero-length reopen got 200 -> handing back");
                                return C.RESULT_END_OF_INPUT;
                            }
                            continue;
                        }
                        return C.RESULT_END_OF_INPUT;
                    }
                    return n;
                }
                if (bytesRemaining != C.LENGTH_UNSET) bytesRemaining -= n;
                noteStreamType(buffer, offset, n);   // v3.27.5
                deliveredPosition += n;
                openBytes += n;
                // v3.29.0 — the rate is a MEASUREMENT WINDOW, not a single burst sample.
                // Publishing after 700 ms / 32 KB reported whatever the start-up fill
                // happened to hit: a 2 Mbps Astro TS feed logged 5156 kbps and a 40 kbps
                // radio station logged 19631 kbps, because the first second of a live
                // stream is a burst. A 4 s rolling window with an EMA makes the number
                // track the stream instead of the buffer fill.
                {
                    long dt = android.os.SystemClock.elapsedRealtime() - openAtMs;
                    if (dt >= 4000 && openBytes >= 8192) {
                        long sample = openBytes * 8 / dt;              // kbps over this window
                        Long prev = RATES.get(rateKey);
                        long shown = prev == null ? sample : (prev * 3 + sample) / 4;
                        publishRate(rateKey, shown);
                        // roll the window so the next sample covers the next 4 s only
                        openBytes = 0;
                        openAtMs = android.os.SystemClock.elapsedRealtime();
                    }
                }

                // v3.22 — a reconnecting feed (hitrow/tv.cloudcdn) replays an OVERLAPPING
                // window: the new chunk starts ~20 s before the previous one ended, so
                // the TS demuxer sees PTS go backwards and restarts the programme.
                // Measured on the real feed: previous chunk ended at PTS 20290.04 s, the
                // next started at 20270.24 s (19.8 s of replay). On the first bytes after
                // a reconnect, skip whole packets until the PTS catches up.
                if (endless && needTrim) {
                    int cut = firstPacketAfter(buffer, offset, offset + n, lastVideoPts);
                    if (cut < 0) {
                        // v3.24.12 — the cap was 8 READS = ~512 KB = ~2 s of video, while
                        // these chunks are 5-7 MB (~20-30 s) and the server replays a window
                        // that overlaps by most of that. 8 reads could never reach the new
                        // content, so trim gave up on EVERY reconnect and the raw jump
                        // restarted the picture. Cap on BYTES instead, and log the real PTS
                        // values so the gap is visible instead of guessed.
                        trimBytesSkipped += n;
                        if (trimBytesSkipped > 8_000_000 || ++trimSkips > 200) {
                            DiagLog.w("Net", "trim gave up: lastPts=" + lastVideoPts
                                + " chunkFirst=" + firstPtsIn(buffer, offset, offset + n)
                                + " skipped=" + trimBytesSkipped + "B");
                            needTrim = false;
                            trimSkips = 0;
                            trimBytesSkipped = 0;
                            lastVideoPts = PTS_NONE;
                        } else {
                            trimsConsumed++;
                            continue;                     // all overlap: read more
                        }
                    } else {
                        needTrim = false;
                        trimSkips = 0;
                        trimBytesSkipped = 0;
                        int skipped = cut - offset;
                        if (skipped > 0) {
                            System.arraycopy(buffer, cut, buffer, offset, n - skipped);
                            n -= skipped;
                        }
                    }
                }
                // Track the highest PTS delivered so the next reconnect knows where to
                // resume. Only the tail matters - earlier packets are older by definition.
                if (endless) {
                    long pts = lastPtsIn(buffer, Math.max(offset, offset + n - 188 * 40), offset + n);
                    if (pts != PTS_NONE && pts > lastVideoPts) lastVideoPts = pts;
                }

                bytesTransferred(n);
                return n;
            } catch (IOException e) {
                lastError = e;
                try {
                    if (inputStream != null) inputStream.close();
                } catch (IOException ignored) {
                }
                inputStream = null;
                // v3.33.8 — the connection dropped mid-chunk. Resume from the bytes we
                // already delivered (Range) instead of reconnecting at dataSpec.position:
                // replaying the head of the segment makes the extractor read corrupt MP4
                // (the EOFException path). Fall back to the old clean reopen otherwise.
                if (!endless && !singleConn && deliveredPosition > dataSpec.position
                        && resumeAtDelivered()) {
                    continue;
                }
                try { Thread.sleep(1000); } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        throw new HttpDataSource.InvalidContentTypeException(
            "read failed after retry: "
                + (lastError == null ? "no data delivered (loop exhausted)" : lastError.getMessage()),
            dataSpec);
    }

    @Override
    public Uri getUri() {
        return uri;
    }

    /**
     * v3.21 — endless (live) re-open after EOF on a finite HTTP chunk.
     *
     * Resumes at the byte position the stream has already delivered (Range request), so
     * the media timeline continues instead of restarting. Servers that ignore Range
     * answer 200 and we simply keep reading from the start of the new chunk - the TS
     * demuxer resyncs on the next packet header, which is what makes this safe for a
     * raw .ts feed. Returns true when a fresh chunk is ready to read.
     */
    /** v3.30.9 - response code of the most recent endless reopen: 206 means the server
     *  honoured our Range request and the media timeline continues; 200 means it ignored
     *  the Range and restarted its own feed, so our byte offset is meaningless. */
    private int lastReopenCode = -1;

    private boolean reopenEndless() {
        long start = android.os.SystemClock.elapsedRealtime();
        // v3.27.5 — only a TS feed may be resumed by byte offset. For anything else
        // (ADTS/ICY audio) the origin ignores Range anyway, and asking for a position
        // mid-frame splices unrelated audio onto the stream.
        long resumeAt = isTsStream ? deliveredPosition : 0;
        DiagLog.i("Net", "reopen at pos=" + resumeAt + " endless=" + endless);
        try {
            if (inputStream != null) inputStream.close();
        } catch (IOException ignored) {
        }
        inputStream = null;
        closeResponse();
        // Small gap so the portal sees a clean close before the next open (lottery
        // gate servers count connections).
        try { Thread.sleep(ENDLESS_REOPEN_GAP_MS); } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
        while (android.os.SystemClock.elapsedRealtime() - start < ENDLESS_MAX_WAIT_MS) {
            try {
                response = makeRequest(uri, resumeAt, resumeAt > 0);
                int code = response.code();
                if (code == 416) {
                    // Requested range past the live edge: start this chunk from 0.
                    closeResponse();
                    response = makeRequest(uri, 0, false);
                    code = response.code();
                }
                if (code < 200 || code >= 300) {
                    DiagLog.w("Net", "reopen HTTP " + code + ", retrying");
                    closeResponse();
                    try { Thread.sleep(500); } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return false;
                    }
                    continue;
                }
                long cl = response.body() == null ? -1 : response.body().contentLength();
                bytesRemaining = cl > 0 ? cl : C.LENGTH_UNSET;
                lastReopenCode = code;                    // v3.30.9
                if (code == 200) deliveredPosition = 0;   // server restarted the feed
                // v3.24.6 — restart the rate window for the new chunk. Keeping the old
                // openBytes/openAtMs across a reconnect made the measured rate drift.
                openBytes = 0;
                openAtMs = android.os.SystemClock.elapsedRealtime();
                probeBuf = null;
                probePos = 0;
                // v3.22 — this feed replays an overlapping window; the first read after
                // the reconnect must drop the overlap (see the read() trim block).
                needTrim = isTsStream;   // v3.27.5 — only a TS feed can be re-entered by PTS
                DiagLog.i("Net", "reopen OK http=" + code + " cl=" + cl
                    + " bytesRemaining=" + bytesRemaining);
                return true;
            } catch (IOException e) {
                closeResponse();
                inputStream = null;
                try { Thread.sleep(500); } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
        }
        return false;
    }

    /**
     * v3.33.8 — resume the CURRENT request at the byte already delivered.
     *
     * When a connection is cut mid-segment the read loop used to reconnect at
     * dataSpec.position (byte 0): the head of the segment was delivered twice and the
     * MP4/TS extractor read the replay as corrupt data — which surfaced at the player
     * as ERROR_CODE_IO_UNSPECIFIED cause=EOFException on Astro DASH segments.
     *
     * Asks for Range: bytes=deliveredPosition- ; the CDN answers 206 and we continue.
     * A 200 (server ignored Range) is handled by skipping forward ourselves; a 416
     * means the chunk was actually complete. Returns false when resuming is not
     * possible so the caller falls back to its old behaviour.
     */
    private boolean resumeAtDelivered() {
        long skip = deliveredPosition - dataSpec.position;
        if (skip <= 0) return false;
        try {
            if (inputStream != null) inputStream.close();
        } catch (IOException ignored) { }
        inputStream = null;
        try {
            closeResponse();
            response = makeRequest(uri, deliveredPosition, true);
            int code = response.code();
            if (code == 416) {
                DiagLog.i("Net", "resume: 416 at " + deliveredPosition + " (chunk complete)");
                return false;
            }
            if (code != 200 && code != 206) {
                DiagLog.w("Net", "resume HTTP " + code + " at " + deliveredPosition);
                return false;
            }
            if (code == 200) {
                long toSkip = skip;
                while (toSkip > 0) {
                    long s = inputStream.skip(toSkip);
                    if (s <= 0) {
                        DiagLog.w("Net", "resume: 200 but skip failed");
                        try { inputStream.close(); } catch (IOException ignored) { }
                        inputStream = null;
                        return false;
                    }
                    toSkip -= s;
                }
            }
            DiagLog.i("Net", "resumed at byte " + deliveredPosition + " (http " + code + ")");
            return true;
        } catch (IOException e) {
            DiagLog.w("Net", "resume failed at " + deliveredPosition + ": " + e);
            inputStream = null;
            return false;
        }
    }

    @Override
    public Map<String, List<String>> getResponseHeaders() {
        return response == null ? null : response.headers().toMultimap();
    }

    @Override
    public void close() throws IOException {
        probeBuf = null;
        probePos = 0;
        try {
            if (inputStream != null) inputStream.close();
        } catch (IOException ignored) {
        }
        closeResponse();
        inputStream = null;
        if (opened) {
            opened = false;
            transferEnded();
        }
        // v3.12.7 — release the host slot and stamp the close time
        if (singleConn) {
            HOST_LAST_CLOSE.put(hostOf(uri), android.os.SystemClock.elapsedRealtime());
            if (lockHeld && hostLock != null) {
                try { hostLock.unlock(); } catch (IllegalMonitorStateException ignored) { }
            }
            lockHeld = false;
        }
    }

    // v3.33.23 — OkHttp transport (Tiviate pattern): one shared client keeps session
    // cookies, lifts the URL login into a Basic header, upgrades Digest on 401 and
    // prefers IPv4 DNS. Redirects stay manual so `uri` follows the chain.
    private okhttp3.Response makeRequest(Uri uri, long position, boolean sendRange) throws IOException {
        okhttp3.Request.Builder rb = new okhttp3.Request.Builder().url(uri.toString());
        rb.header("User-Agent", userAgent);
        if (referrer != null && !referrer.isEmpty()) rb.header("Referer", referrer);
        rb.header("Accept", "*/*");
        if (sendRange) rb.header("Range", "bytes=" + position + "-");
        okhttp3.Response resp = MyTvClient.playback().newCall(rb.build()).execute();
        okhttp3.ResponseBody body = resp.body();
        inputStream = body == null ? null : new DeadlineStream(body.byteStream());
        return resp;
    }

    private void closeResponse() {
        if (response != null) {
            try { response.close(); } catch (Exception ignored) { }
            response = null;
        }
    }

    /** v3.33.23 — a read deadline that can be armed for the slow-start probe and
     *  disarmed after it, replacing HttpURLConnection's per-connection timeouts. */
    private static final class DeadlineStream extends java.io.FilterInputStream {
        private long deadlineMs;
        DeadlineStream(InputStream in) { super(in); }
        void arm(long ms) { deadlineMs = ms > 0 ? System.currentTimeMillis() + ms : 0; }
        private void check() throws java.net.SocketTimeoutException {
            if (deadlineMs > 0 && System.currentTimeMillis() > deadlineMs) {
                throw new java.net.SocketTimeoutException("probe deadline");
            }
        }
        @Override public int read() throws IOException { check(); return super.read(); }
        @Override public int read(byte[] b, int off, int len) throws IOException { check(); return super.read(b, off, len); }
        @Override public long skip(long n) throws IOException { check(); return super.skip(n); }
    }

    /** Factory bound to one channel's User-Agent (+ optional Referer). */
    public static final class Factory implements DataSource.Factory {
        private final String userAgent;
        private final String referrer;
        private final boolean singleConn;
        /** v3.21 — raw .ts / progressive feed: keep the connection alive across EOF. */
        private final boolean endless;
        public Factory(String userAgent, String referrer, boolean singleConn) {
            this(userAgent, referrer, singleConn, false);
        }
        public Factory(String userAgent, String referrer, boolean singleConn, boolean endless) {
            this.userAgent = userAgent;
            this.referrer = referrer;
            this.singleConn = singleConn;
            this.endless = endless;
        }
        public Factory(String userAgent, String referrer) {
            this(userAgent, referrer, false, false);
        }
        public Factory(String userAgent) {
            this(userAgent, null, false, false);
        }
        @Override
        public UaDataSource createDataSource() {
            UaDataSource ds = new UaDataSource(userAgent, referrer, singleConn);
            ds.setEndless(endless);
            return ds;
        }
    }
}
