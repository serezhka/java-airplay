package com.github.serezhka.airplay.app.mse;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.epoll.Epoll;
import io.netty.channel.epoll.EpollServerSocketChannel;
import io.netty.channel.group.ChannelGroup;
import io.netty.channel.group.DefaultChannelGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import com.github.serezhka.airplay.client.netty.NettyEventLoops;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.QueryStringDecoder;
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;
import io.netty.handler.codec.http.websocketx.CloseWebSocketFrame;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketServerHandshaker;
import io.netty.handler.codec.http.websocketx.WebSocketServerHandshakerFactory;
import io.netty.util.AttributeKey;
import io.netty.util.concurrent.GlobalEventExecutor;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import com.github.serezhka.airplay.app.common.hls.HlsPlaybackClock;
import com.github.serezhka.airplay.app.common.hls.HlsPlaybackMath;
import com.github.serezhka.airplay.server.internal.handler.session.HlsCdnProxy;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Localhost HTTP + WebSockets for the Chromium MSE page:
 * {@code /} static assets, {@code /control} JSON commands, {@code /mirror} H.264 NALs,
 * {@code /hls?u=} same-origin proxy so Chromium can load AirPlay playlists + googlevideo segments
 * (cross-origin fetch from the player page would fail without CORS).
 */
@Slf4j
final class MseMediaServer implements AutoCloseable {

    private static final AttributeKey<WebSocketServerHandshaker> HANDSHAKER =
            AttributeKey.valueOf("mse.handshaker");
    private static final AttributeKey<String> WS_PATH = AttributeKey.valueOf("mse.wsPath");
    private static final int HLS_PROXY_MAX_BYTES = 32 * 1024 * 1024;
    /** Pre-WS mirror NALs (SPS often arrives ~300ms before Chromium connects after HLS→mirror). */
    private static final int MAX_PENDING_NAL_BYTES = 512 * 1024;
    /**
     * Hard cap so a cold Chromium does not dump a huge AU burst into jmuxer (that left a
     * permanent black/Starting window in testing). Keep about half a second at 30fps.
     */
    private static final int MAX_PENDING_NAL_FRAMES = 16;
    /** Deferred remirror waits out the HLS hold; keep about a GOP so commit still has SPS/IDR. */
    private static final int MAX_DEFERRED_NAL_FRAMES = 180;
    /** Phone 1080p GOPs exceed the cold-start 512 KiB cap during the 3 s hold. */
    private static final int MAX_DEFERRED_NAL_BYTES = 4 * 1024 * 1024;
    /** ~0.5s of stereo ALAC/AAC AUs while /audio WS is still connecting after late control. */
    private static final int MAX_PENDING_AUDIO_AUS = 64;
    private static final int MAX_PENDING_AUDIO_BYTES = 256 * 1024;

    private final EventLoopGroup boss = NettyEventLoops.create();
    private final EventLoopGroup worker = NettyEventLoops.create();
    private final ChannelGroup mirrorClients = new DefaultChannelGroup(GlobalEventExecutor.INSTANCE);
    private final ChannelGroup audioClients = new DefaultChannelGroup(GlobalEventExecutor.INSTANCE);
    private final ChannelGroup controlClients = new DefaultChannelGroup(GlobalEventExecutor.INSTANCE);
    private final Map<String, byte[]> staticFiles = new ConcurrentHashMap<>();
    private final AtomicReference<Channel> serverChannel = new AtomicReference<>();
    private volatile CountDownLatch pageReady = new CountDownLatch(1);
    private final AtomicReference<PlaybackSnapshot> lastPlayback =
            new AtomicReference<>(new PlaybackSnapshot(0, 0, 0, "idle"));
    private final Object pendingNalsLock = new Object();
    private final ArrayDeque<byte[]> pendingNals = new ArrayDeque<>();
    private int pendingNalBytes;
    private final Object artworkLock = new Object();
    private volatile byte[] artworkBytes;
    private volatile String artworkMime = "image/jpeg";
    private final Object pendingAudioLock = new Object();
    private final ArrayDeque<byte[]> pendingAudioAus = new ArrayDeque<>();
    private int pendingAudioBytes;
    /**
     * Last {@code configureAac}/{@code configureAlac} JSON. Music SETUP often races ahead of
     * Chromium /control — replayed from {@link #resyncPresentationToControlClients()}.
     */
    private volatile String lastAudioConfigureJson;

    private volatile int port = -1;
    private volatile boolean hlsActive;
    private volatile boolean mirrorActive;
    private volatile boolean mirrorDeferred;
    /** Last mirror fps / HLS URI so a late Chromium control socket can catch up. */
    private volatile int lastMirrorFps = 30;
    private volatile String lastHlsPlaylistUri;
    /** Bumped on every {@link #startMirror}; resync reuses the same epoch so the page does not tear down. */
    private final AtomicInteger mirrorEpoch = new AtomicInteger();
    private volatile int lastMirrorEpoch;
    /** Last Annex-B that contained SPS — re-sent when /mirror reconnects after a dead flush. */
    private volatile byte[] lastCodecAnnexB;
    private volatile double mediaDurationHint;
    private volatile double volumeLinear = 1.0;

    /**
     * Authoritative HLS transport clock (same idea as GST/FFmpeg pipelines).
     * Must not derive rate from the browser {@code readyState}: during scrub/buffer
     * hls.js drops readyState and the page reported rate=0, so YouTube sent /stop
     * on the next item and left a black window.
     */
    private final AtomicInteger hlsEpoch = new AtomicInteger();
    private volatile int activeHlsEpoch;
    private volatile boolean hlsPaused;
    private volatile boolean hlsEnded;
    private final HlsPlaybackClock clock = new HlsPlaybackClock();

    private volatile Runnable onEnded = () -> {};
    private volatile Runnable onPresented = () -> {};
    /** Last {@code presented} from the page; reset when a new picture mode starts. */
    private volatile boolean picturePresented;

    void start(Path assetDir) throws InterruptedException, IOException {
        loadAssets(assetDir);
        Channel channel = new ServerBootstrap()
                .group(boss, worker)
                .channel(Epoll.isAvailable() ? EpollServerSocketChannel.class : NioServerSocketChannel.class)
                .childHandler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel ch) {
                        ChannelPipeline p = ch.pipeline();
                        p.addLast(new HttpServerCodec());
                        p.addLast(new HttpObjectAggregator(16 * 1024 * 1024));
                        p.addLast(new FrontHandler());
                    }
                })
                .bind(new InetSocketAddress("127.0.0.1", 0))
                .sync()
                .channel();
        serverChannel.set(channel);
        port = ((InetSocketAddress) channel.localAddress()).getPort();
        log.info("MSE media server http://127.0.0.1:{}/ (control+mirror WS)", port);
    }

    int port() {
        return port;
    }

    String pageUrl() {
        return "http://127.0.0.1:" + port + "/";
    }

    String mirrorWsUrl() {
        return "ws://127.0.0.1:" + port + "/mirror";
    }

    String audioWsUrl() {
        return "ws://127.0.0.1:" + port + "/audio";
    }

    boolean awaitReady(long timeout, TimeUnit unit) throws InterruptedException {
        return pageReady.await(timeout, unit);
    }

    boolean hasControlClient() {
        return !controlClients.isEmpty();
    }

    boolean hasMirrorClient() {
        return !mirrorClients.isEmpty();
    }

    /** After Chromium relaunch, wait again for the page {@code ready} event. */
    void resetPageReady() {
        pageReady = new CountDownLatch(1);
    }

    void deferMirror(int fps) {
        mirrorDeferred = true;
        lastMirrorFps = fps > 0 ? fps : 30;
    }

    void cancelDeferredMirror() {
        mirrorDeferred = false;
        if (!mirrorActive) {
            clearPendingNals();
        }
    }

    void startMirror(int fps) {
        // Deferred remirror already buffered SPS/IDR while the HLS hold stayed up.
        // Clearing that GOP here leaves jmuxer with only later P-frames and a frozen hold.
        boolean keepDeferredGop = mirrorDeferred;
        mirrorDeferred = false;
        mirrorActive = true;
        lastMirrorFps = fps > 0 ? fps : 30;
        lastMirrorEpoch = mirrorEpoch.incrementAndGet();
        lastHlsPlaylistUri = null;
        picturePresented = false;
        if (!keepDeferredGop) {
            lastCodecAnnexB = null;
            clearPendingNals();
        }
        clearHlsClock(false);
        if (!hasControlClient()) {
            log.warn("MSE startMirror with no control client — Chromium page not connected");
        }
        sendStartMirrorControl(lastMirrorFps, lastMirrorEpoch);
        applyVolume();
    }

    void stopMirror() {
        mirrorDeferred = false;
        mirrorActive = false;
        picturePresented = false;
        lastCodecAnnexB = null;
        clearPendingNals();
        closeMirrorClients();
        closeAudioClients();
        sendControl("{\"cmd\":\"stopMirror\"}");
    }

    /**
     * Chromium often connects /control after SETUP already called {@link #startMirror}/{@link #startHls}
     * / audio configure. Re-push the active presentation so the page catches up.
     */
    void resyncPresentationToControlClients() {
        if (!hasControlClient()) {
            return;
        }
        if (mirrorActive) {
            log.info("MSE resync startMirror → late control client (fps={} epoch={})",
                    lastMirrorFps, lastMirrorEpoch);
            sendStartMirrorControl(lastMirrorFps, lastMirrorEpoch);
            // Mirror also needs AAC/ALAC configure when audio SETUP raced ahead of /control.
            pushAudioConfigureIfPresent();
            applyVolume();
            return;
        }
        if (hlsActive && lastHlsPlaylistUri != null && !lastHlsPlaylistUri.isBlank()) {
            String proxied = hlsProxyUrl(lastHlsPlaylistUri);
            log.info("MSE resync startHls → late control client epoch={}", activeHlsEpoch);
            sendControl("{\"cmd\":\"startHls\",\"url\":" + jsonString(proxied)
                    + ",\"epoch\":" + activeHlsEpoch + "}");
            applyVolume();
            return;
        }
        // Audio-only Music: no mirror/HLS — still must replay configure.
        if (pushAudioConfigureIfPresent()) {
            log.info("MSE resync audio configure → late control client");
        }
        applyVolume();
    }

    private boolean pushAudioConfigureIfPresent() {
        String json = lastAudioConfigureJson;
        if (json == null || json.isBlank()) {
            return false;
        }
        sendControl(json);
        return true;
    }

    /** Test hook: last audio configure command, or null. */
    String lastAudioConfigureJson() {
        return lastAudioConfigureJson;
    }

    boolean hasAudioClient() {
        return !audioClients.isEmpty();
    }

    private void sendStartMirrorControl(int fps, int epoch) {
        clearArtwork();
        sendControl("{\"cmd\":\"startMirror\",\"wsUrl\":\"" + mirrorWsUrl()
                + "\",\"audioWsUrl\":\"" + audioWsUrl() + "\",\"fps\":" + fps
                + ",\"epoch\":" + epoch + "}");
    }

    /**
     * Hold album artwork from RTSP for audio-only sessions. Served at {@code GET /artwork};
     * not pushed to the page (no cover rendering in the MSE player).
     */
    void setArtwork(String mimeType, byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            clearArtwork();
            return;
        }
        synchronized (artworkLock) {
            artworkBytes = bytes.clone();
            artworkMime = mimeType == null || mimeType.isBlank() ? "image/jpeg" : mimeType;
        }
        log.debug("MSE artwork held {} bytes mime={}", bytes.length, artworkMime);
    }

    void clearArtwork() {
        synchronized (artworkLock) {
            artworkBytes = null;
        }
    }

    /**
     * Configure in-page fdk-aac WASM for raw AAC-ELD/LC AUs on {@code /audio}.
     * {@code codec} is {@code aac-eld}, {@code aac-lc}, or {@code none} to tear down.
     */
    void configureAac(String codec, int sampleRate, int channels, byte[] asc) {
        StringBuilder sb = new StringBuilder(160);
        sb.append("{\"cmd\":\"configureAac\",\"codec\":").append(jsonString(codec == null ? "none" : codec))
                .append(",\"sampleRate\":").append(sampleRate)
                .append(",\"channels\":").append(channels)
                .append(",\"ascHex\":").append(jsonString(toHex(asc)))
                .append(",\"audioWsUrl\":").append(jsonString(audioWsUrl()));
        sb.append('}');
        String json = sb.toString();
        if (codec == null || "none".equals(codec)) {
            lastAudioConfigureJson = null;
            clearPendingAudio();
        } else {
            lastAudioConfigureJson = json;
        }
        sendControl(json);
    }

    /** Tell the page to open pure-JS ALAC with the 24-byte ALACSpecificConfig. */
    void configureAlac(int sampleRate, int channels, byte[] cookie) {
        String json = "{\"cmd\":\"configureAlac\",\"sampleRate\":" + sampleRate
                + ",\"channels\":" + channels
                + ",\"cookieHex\":" + jsonString(toHex(cookie))
                + ",\"audioWsUrl\":" + jsonString(audioWsUrl()) + "}";
        lastAudioConfigureJson = json;
        sendControl(json);
    }


    /** Send one raw AAC or ALAC access unit to the page for in-browser decode. */
    void sendAudioAu(byte[] au, int offset, int length) {
        if (au == null || length <= 0) {
            return;
        }
        int off = Math.max(0, offset);
        int len = Math.min(length, au.length - off);
        if (len <= 0) {
            return;
        }
        if (audioClients.isEmpty()) {
            bufferPendingAudio(au, off, len);
            return;
        }
        audioClients.writeAndFlush(new BinaryWebSocketFrame(Unpooled.copiedBuffer(au, off, len)));
    }

    private void bufferPendingAudio(byte[] au, int off, int len) {
        byte[] copy = new byte[len];
        System.arraycopy(au, off, copy, 0, len);
        synchronized (pendingAudioLock) {
            while ((pendingAudioBytes + copy.length > MAX_PENDING_AUDIO_BYTES
                    || pendingAudioAus.size() >= MAX_PENDING_AUDIO_AUS) && !pendingAudioAus.isEmpty()) {
                byte[] dropped = pendingAudioAus.removeFirst();
                pendingAudioBytes -= dropped.length;
            }
            pendingAudioAus.addLast(copy);
            pendingAudioBytes += copy.length;
        }
    }

    private void flushPendingAudio() {
        ArrayDeque<byte[]> batch;
        synchronized (pendingAudioLock) {
            if (pendingAudioAus.isEmpty()) {
                return;
            }
            batch = new ArrayDeque<>(pendingAudioAus);
            pendingAudioAus.clear();
            pendingAudioBytes = 0;
        }
        log.info("MSE flushing {} buffered audio AU(s) to late /audio client", batch.size());
        for (byte[] au : batch) {
            audioClients.writeAndFlush(new BinaryWebSocketFrame(Unpooled.copiedBuffer(au)));
        }
    }

    private void clearPendingAudio() {
        synchronized (pendingAudioLock) {
            pendingAudioAus.clear();
            pendingAudioBytes = 0;
        }
    }

    /** Test hook: AUs waiting for the first /audio WebSocket. */
    int pendingAudioAuCount() {
        synchronized (pendingAudioLock) {
            return pendingAudioAus.size();
        }
    }

    private static String toHex(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            return "";
        }
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format("%02x", b & 0xff));
        }
        return sb.toString();
    }

    void startHls(String playlistUri) {
        int epoch = hlsEpoch.incrementAndGet();
        activeHlsEpoch = epoch;
        hlsActive = true;
        mirrorActive = false;
        mirrorDeferred = false;
        lastHlsPlaylistUri = playlistUri;
        picturePresented = false;
        hlsPaused = false;
        hlsEnded = false;
        mediaDurationHint = 0;
        clock.start(0);
        // Publish rate=1 immediately — waiting for hls.js readyState made YouTube /stop
        // the item before the first frame (black Chrome on the next video).
        lastPlayback.set(new PlaybackSnapshot(0, 0, 1, "hls"));
        closeMirrorClients();
        closeAudioClients();
        // Same-origin proxy: Chromium page cannot fetch AirPlay :control /playlist (no CORS)
        // and cannot fetch googlevideo segment URLs either.
        String proxied = hlsProxyUrl(playlistUri);
        clearArtwork();
        sendControl("{\"cmd\":\"startHls\",\"url\":" + jsonString(proxied)
                + ",\"epoch\":" + epoch + "}");
        applyVolume();
        log.info("MSE HLS clock start epoch={} uri={}", epoch, playlistUri);
    }

    String hlsProxyUrl(String upstream) {
        return "http://127.0.0.1:" + port + "/hls?u="
                + URLEncoder.encode(upstream, StandardCharsets.UTF_8);
    }

    void stopHls() {
        int epoch = activeHlsEpoch;
        clearHlsClock(true);
        sendControl("{\"cmd\":\"stopHls\",\"epoch\":" + epoch + "}");
    }

    void clearHold() {
        sendControl("{\"cmd\":\"clearHold\"}");
    }

    void stopAll() {
        mirrorDeferred = false;
        mirrorActive = false;
        picturePresented = false;
        clearHlsClock(true);
        clearPendingNals();
        clearArtwork();
        lastAudioConfigureJson = null;
        closeMirrorClients();
        closeAudioClients();
        sendControl("{\"cmd\":\"stopAll\"}");
    }

    void pause() {
        if (hlsActive) {
            clock.pause();
            hlsPaused = true;
            double dur = hlsDurationSeconds();
            lastPlayback.set(new PlaybackSnapshot(dur, clock.positionSeconds(), 0, "hls"));
            log.debug("MSE HLS pause at {}s", clock.positionSeconds());
        }
        sendControl("{\"cmd\":\"pause\"}");
    }

    void resume() {
        if (hlsActive && !hlsEnded) {
            hlsPaused = false;
            clock.resume();
            double dur = hlsDurationSeconds();
            lastPlayback.set(new PlaybackSnapshot(dur, clock.positionSeconds(), 1, "hls"));
            log.debug("MSE HLS resume from {}s", clock.positionSeconds());
        }
        sendControl("{\"cmd\":\"resume\"}");
    }

    void seek(double seconds) {
        if (HlsPlaybackMath.isAbsurdSeek(seconds)) {
            log.warn("MSE ignoring absurd HLS seek to {}s", seconds);
            return;
        }
        if (hlsActive) {
            // Match GST: scrub leaves the transport playing (leading rate=0 is not a pause).
            hlsPaused = false;
            hlsEnded = false;
            clock.seekUntilPicture(seconds);
            double dur = hlsDurationSeconds();
            lastPlayback.set(new PlaybackSnapshot(dur, seconds, 1, "hls"));
            log.debug("MSE HLS seek to {}s", seconds);
        }
        sendControl("{\"cmd\":\"seek\",\"seconds\":" + seconds + "}");
        // Ensure the page is playing after a scrub soft-pause on the wire.
        sendControl("{\"cmd\":\"resume\"}");
    }

    void setVolume(double linear) {
        volumeLinear = HlsPlaybackMath.clampVolume(linear);
        applyVolume();
    }

    double volume() {
        return volumeLinear;
    }

    void setOnEnded(Runnable onEnded) {
        this.onEnded = onEnded == null ? () -> {} : onEnded;
    }

    void setOnPresented(Runnable onPresented) {
        this.onPresented = onPresented == null ? () -> {} : onPresented;
    }


    void noteMediaDuration(double seconds) {
        if (seconds > mediaDurationHint) {
            mediaDurationHint = seconds;
            clock.setDurationSeconds(seconds);
        }
    }

    /** Test hook: first picture arrived, start the shared HLS clock. */
    void noteHlsPresented() {
        clock.notePresented();
    }

    boolean isHlsActive() {
        return hlsActive;
    }

    boolean isMirrorActive() {
        return mirrorActive || mirrorDeferred;
    }

    boolean isMirrorDeferred() {
        return mirrorDeferred;
    }

    boolean isPicturePresented() {
        return picturePresented;
    }

    int pendingNalCount() {
        synchronized (pendingNalsLock) {
            return pendingNals.size();
        }
    }

    private void clearHlsClock(boolean resetSnapshot) {
        hlsActive = false;
        hlsPaused = false;
        hlsEnded = false;
        clock.stop();
        if (resetSnapshot) {
            lastHlsPlaylistUri = null;
            lastPlayback.set(new PlaybackSnapshot(0, 0, 0, "idle"));
        }
    }

    private double hlsDurationSeconds() {
        PlaybackSnapshot snap = lastPlayback.get();
        return Math.max(mediaDurationHint, snap != null ? Math.max(0, snap.duration()) : 0);
    }

    double currentHlsPositionSeconds() {
        double dur = hlsDurationSeconds();
        if (dur > 0) {
            clock.setDurationSeconds(dur);
        }
        return clock.positionSeconds();
    }

    void sendNal(byte[] nal) {
        if (nal == null || nal.length == 0) {
            return;
        }
        if (annexBContainsNalType(nal, 7)) {
            lastCodecAnnexB = nal.clone();
        }
        if (mirrorClients.isEmpty()) {
            if (mirrorActive || mirrorDeferred) {
                bufferPendingNal(nal);
            }
            return;
        }
        flushPendingNals();
        mirrorClients.writeAndFlush(new BinaryWebSocketFrame(Unpooled.copiedBuffer(nal)));
    }

    private void bufferPendingNal(byte[] nal) {
        byte[] copy = nal.clone();
        synchronized (pendingNalsLock) {
            // New SPS → drop stale frames from the previous IDR window.
            if (annexBContainsNalType(copy, 7)) {
                pendingNals.clear();
                pendingNalBytes = 0;
            }
            // Until /mirror connects, keep the deferred GOP. Dropping to the cold-start
            // cap of 16 after commit leaves jmuxer with P-frames and a frozen hold.
            boolean keepBacklog = mirrorDeferred || (mirrorActive && mirrorClients.isEmpty());
            int frameCap = keepBacklog ? MAX_DEFERRED_NAL_FRAMES : MAX_PENDING_NAL_FRAMES;
            int byteCap = keepBacklog ? MAX_DEFERRED_NAL_BYTES : MAX_PENDING_NAL_BYTES;
            while ((pendingNalBytes + copy.length > byteCap
                    || pendingNals.size() >= frameCap) && !pendingNals.isEmpty()) {
                byte[] dropped = pendingNals.removeFirst();
                pendingNalBytes -= dropped.length;
            }
            pendingNals.addLast(copy);
            pendingNalBytes += copy.length;
        }
    }

    private void flushPendingNals() {
        ArrayDeque<byte[]> batch;
        synchronized (pendingNalsLock) {
            if (pendingNals.isEmpty()) {
                return;
            }
            batch = new ArrayDeque<>(pendingNals);
            pendingNals.clear();
            pendingNalBytes = 0;
        }
        log.info("MSE flushing {} buffered mirror NAL(s) to Chromium", batch.size());
        for (byte[] nal : batch) {
            mirrorClients.writeAndFlush(new BinaryWebSocketFrame(Unpooled.copiedBuffer(nal)));
        }
    }

    private void clearPendingNals() {
        synchronized (pendingNalsLock) {
            pendingNals.clear();
            pendingNalBytes = 0;
        }
    }

    /** Annex-B scan for a NAL unit type (e.g. 7=SPS, 8=PPS, 5=IDR). */
    static boolean annexBContainsNalType(byte[] bytes, int nalType) {
        if (bytes == null || bytes.length < 5) {
            return false;
        }
        int i = 0;
        while (i + 4 < bytes.length) {
            int sc;
            if (bytes[i] == 0 && bytes[i + 1] == 0 && bytes[i + 2] == 0 && bytes[i + 3] == 1) {
                sc = 4;
            } else if (bytes[i] == 0 && bytes[i + 1] == 0 && bytes[i + 2] == 1) {
                sc = 3;
            } else {
                i++;
                continue;
            }
            int start = i + sc;
            if (start < bytes.length && (bytes[start] & 0x1f) == nalType) {
                return true;
            }
            i = start + 1;
        }
        return false;
    }

    PlaybackSnapshot playback() {
        if (!hlsActive) {
            return new PlaybackSnapshot(0, 0, 0, "idle");
        }
        double duration = hlsDurationSeconds();
        double position = currentHlsPositionSeconds();
        // Transport rate is owned here — not the browser readyState.
        double rate = hlsEnded ? 1 : (hlsPaused ? 0 : 1);
        return new PlaybackSnapshot(duration, position, rate, "hls");
    }

    private void applyVolume() {
        sendControl("{\"cmd\":\"setVolume\",\"value\":" + volumeLinear + "}");
    }

    private void sendControl(String json) {
        controlClients.writeAndFlush(new TextWebSocketFrame(json));
    }

    private void closeMirrorClients() {
        for (Channel ch : mirrorClients.toArray(new Channel[0])) {
            ch.writeAndFlush(new CloseWebSocketFrame()).addListener(ChannelFutureListener.CLOSE);
        }
        mirrorClients.clear();
    }

    private void closeAudioClients() {
        clearPendingAudio();
        for (Channel ch : audioClients.toArray(new Channel[0])) {
            ch.writeAndFlush(new CloseWebSocketFrame()).addListener(ChannelFutureListener.CLOSE);
        }
        audioClients.clear();
    }

    private void loadAssets(Path dir) throws IOException {
        for (String name : new String[]{
                "player.html", "hls.min.js", "jmuxer.min.js",
                "fdk_aac.js", "fdk_aac.wasm", "FDK_AAC_NOTICE.txt",
                "alac.js", "ALAC_JS_NOTICE.txt"}) {
            Path file = dir.resolve(name);
            if (!Files.isRegularFile(file)) {
                if (name.startsWith("fdk_") || name.startsWith("FDK_")
                        || name.startsWith("alac") || name.startsWith("ALAC_")) {
                    throw new IOException("Missing MSE asset " + name);
                }
                continue;
            }
            byte[] bytes = Files.readAllBytes(file);
            staticFiles.put("/" + name, bytes);
            if ("player.html".equals(name)) {
                staticFiles.put("/", bytes);
                staticFiles.put("/index.html", bytes);
            }
        }
    }

    @Override
    public void close() {
        stopAll();
        Channel channel = serverChannel.getAndSet(null);
        if (channel != null) {
            channel.close();
        }
        boss.shutdownGracefully();
        worker.shutdownGracefully();
    }

    private static String jsonString(String value) {
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    static boolean isAllowedUpstream(String url) {
        try {
            URI uri = URI.create(url);
            String scheme = uri.getScheme();
            if (scheme == null) {
                return false;
            }
            String host = uri.getHost();
            if ("https".equalsIgnoreCase(scheme)) {
                return host != null && !host.isBlank();
            }
            if ("http".equalsIgnoreCase(scheme)) {
                return "127.0.0.1".equals(host) || "localhost".equalsIgnoreCase(host);
            }
            // Local VOD fixtures for the lifecycle harness (file:/…/mediadata.m3u8).
            if ("file".equalsIgnoreCase(scheme)) {
                return Boolean.parseBoolean(System.getProperty("airplay.mse.allow-file-hls", "false"));
            }
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    static boolean looksLikePlaylist(String url, String contentType, byte[] body) {
        String lowerType = contentType == null ? "" : contentType.toLowerCase();
        if (lowerType.contains("mpegurl") || lowerType.contains("x-mpegurl")) {
            return true;
        }
        // YouTube segment URLs embed ".../playlist/index.m3u8/.../file/seg.ts" — do NOT
        // classify by URL substring ".m3u8", or we rewrite binary TS as text and hls.js
        // dies with fragParsingError.
        int n = Math.min(body.length, 16);
        if (n == 0) {
            return false;
        }
        String head = new String(body, 0, n, StandardCharsets.UTF_8).trim();
        return head.startsWith("#EXTM3U");
    }

    /**
     * Rewrite absolute/relative playlist URIs so Chromium fetches them via {@code /hls?u=}.
     */
    static String rewritePlaylistForProxy(String body, String playlistUrl, String proxyPrefix) {
        URI base = URI.create(playlistUrl);
        StringBuilder out = new StringBuilder(body.length() + 256);
        for (String rawLine : body.split("\n", -1)) {
            String line = rawLine.endsWith("\r") ? rawLine.substring(0, rawLine.length() - 1) : rawLine;
            if (line.isEmpty()) {
                out.append(line).append('\n');
                continue;
            }
            if (line.startsWith("#")) {
                out.append(rewriteAttributeUris(line, base, proxyPrefix)).append('\n');
                continue;
            }
            String resolved = resolveAgainst(base, line.trim());
            if (resolved != null && isAllowedUpstream(resolved)) {
                out.append(proxyPrefix).append(URLEncoder.encode(resolved, StandardCharsets.UTF_8)).append('\n');
            } else {
                out.append(line).append('\n');
            }
        }
        if (!body.endsWith("\n") && out.length() > 0 && out.charAt(out.length() - 1) == '\n') {
            out.setLength(out.length() - 1);
        }
        return out.toString();
    }

    private static String rewriteAttributeUris(String line, URI base, String proxyPrefix) {
        // #EXT-X-MEDIA:URI="...", #EXT-X-KEY:METHOD=...,URI="..."
        int idx = 0;
        StringBuilder sb = new StringBuilder(line.length() + 64);
        while (true) {
            int uriKey = line.indexOf("URI=\"", idx);
            if (uriKey < 0) {
                sb.append(line.substring(idx));
                break;
            }
            int valueStart = uriKey + "URI=\"".length();
            int valueEnd = line.indexOf('"', valueStart);
            if (valueEnd < 0) {
                sb.append(line.substring(idx));
                break;
            }
            sb.append(line, idx, valueStart);
            String original = line.substring(valueStart, valueEnd);
            String resolved = resolveAgainst(base, original);
            if (resolved != null && isAllowedUpstream(resolved)) {
                sb.append(proxyPrefix).append(URLEncoder.encode(resolved, StandardCharsets.UTF_8));
            } else {
                sb.append(original);
            }
            sb.append('"');
            idx = valueEnd + 1;
        }
        return sb.toString();
    }

    private static String resolveAgainst(URI base, String ref) {
        try {
            return base.resolve(ref).toString();
        } catch (Exception e) {
            return null;
        }
    }

    record PlaybackSnapshot(double duration, double position, double rate, String mode) {
    }

    private final class FrontHandler extends SimpleChannelInboundHandler<Object> {
        @Override
        protected void channelRead0(ChannelHandlerContext ctx, Object msg) {
            if (msg instanceof FullHttpRequest request) {
                handleHttp(ctx, request);
            } else if (msg instanceof WebSocketFrame frame) {
                handleFrame(ctx, frame);
            }
        }

        private void handleHttp(ChannelHandlerContext ctx, FullHttpRequest request) {
            String path = new QueryStringDecoder(request.uri()).path();
            if ("/mirror".equals(path) || "/audio".equals(path) || "/control".equals(path)) {
                WebSocketServerHandshakerFactory factory = new WebSocketServerHandshakerFactory(
                        "ws://127.0.0.1:" + port + path, null, true, 8 * 1024 * 1024);
                WebSocketServerHandshaker handshaker = factory.newHandshaker(request);
                if (handshaker == null) {
                    WebSocketServerHandshakerFactory.sendUnsupportedVersionResponse(ctx.channel());
                    return;
                }
                ctx.channel().attr(HANDSHAKER).set(handshaker);
                ctx.channel().attr(WS_PATH).set(path);
                handshaker.handshake(ctx.channel(), request).addListener(f -> {
                    if (!f.isSuccess()) {
                        return;
                    }
                    if ("/mirror".equals(path)) {
                        mirrorClients.add(ctx.channel());
                        log.info("MSE mirror WS connected — flushing buffered NALs");
                        byte[] codec = lastCodecAnnexB;
                        if (codec != null) {
                            mirrorClients.writeAndFlush(new BinaryWebSocketFrame(Unpooled.copiedBuffer(codec)));
                        }
                        flushPendingNals();
                    } else if ("/audio".equals(path)) {
                        audioClients.add(ctx.channel());
                        log.info("MSE audio client connected {}", ctx.channel().remoteAddress());
                        flushPendingAudio();
                    } else {
                        controlClients.add(ctx.channel());
                        log.info("MSE control client connected");
                        applyVolume();
                        // Full presentation resync waits for page "ready" (see handleControlMessage).
                    }
                });
                return;
            }
            if (request.method() != HttpMethod.GET) {
                writeHttp(ctx, request, HttpResponseStatus.METHOD_NOT_ALLOWED, new byte[0], "text/plain");
                return;
            }
            if ("/artwork".equals(path)) {
                byte[] art;
                String mime;
                synchronized (artworkLock) {
                    art = artworkBytes;
                    mime = artworkMime;
                }
                if (art == null || art.length == 0) {
                    writeHttp(ctx, request, HttpResponseStatus.NOT_FOUND,
                            "no artwork".getBytes(StandardCharsets.UTF_8), "text/plain");
                    return;
                }
                writeHttp(ctx, request, HttpResponseStatus.OK, art, mime);
                return;
            }
            if ("/hls".equals(path)) {
                handleHlsProxy(ctx, request);
                return;
            }
            byte[] body = staticFiles.get(path);
            if (body == null) {
                writeHttp(ctx, request, HttpResponseStatus.NOT_FOUND,
                        "not found".getBytes(StandardCharsets.UTF_8), "text/plain");
                return;
            }
            writeHttp(ctx, request, HttpResponseStatus.OK, body, contentType(path));
        }

        private void handleHlsProxy(ChannelHandlerContext ctx, FullHttpRequest request) {
            QueryStringDecoder decoder = new QueryStringDecoder(request.uri());
            List<String> values = decoder.parameters().get("u");
            if (values == null || values.isEmpty() || values.getFirst().isBlank()) {
                writeHttp(ctx, request, HttpResponseStatus.BAD_REQUEST,
                        "missing u".getBytes(StandardCharsets.UTF_8), "text/plain");
                return;
            }
            String upstream = values.getFirst();
            if (!isAllowedUpstream(upstream)) {
                writeHttp(ctx, request, HttpResponseStatus.FORBIDDEN,
                        "upstream not allowed".getBytes(StandardCharsets.UTF_8), "text/plain");
                return;
            }
            // After stopHls, hls.js may still have in-flight playlist polls — fail fast
            // instead of blocking for 30s on a dead AirPlay session (scrub/stop fallout).
            if (!hlsActive) {
                writeHttp(ctx, request, HttpResponseStatus.SERVICE_UNAVAILABLE,
                        "hls inactive".getBytes(StandardCharsets.UTF_8), "text/plain");
                return;
            }
            // Retain across the async hop: SimpleChannelInboundHandler releases after channelRead0.
            request.retain();
            URI upstreamUri = URI.create(upstream);
            if ("file".equalsIgnoreCase(upstreamUri.getScheme())) {
                ctx.channel().eventLoop().execute(() -> {
                    try {
                        writeProxiedUpstream(ctx, request, upstream, Files.readAllBytes(Path.of(upstreamUri)),
                                "application/octet-stream");
                    } catch (Exception e) {
                        log.warn("MSE HLS file proxy failed for {}: {}", upstream, e.toString());
                        writeHttp(ctx, request, HttpResponseStatus.BAD_GATEWAY,
                                e.toString().getBytes(StandardCharsets.UTF_8), "text/plain");
                    } finally {
                        request.release();
                    }
                });
                return;
            }
            // Never fetch on the Netty event loop: a slow mediadata/FCUP refresh
            // during scrub stalls control WS + every other /hls fetch (cascade timeouts).
            HlsCdnProxy.fetchAsync(upstream, java.util.Optional.ofNullable(request.headers().get(HttpHeaderNames.RANGE)))
                    .whenComplete((upstreamResponse, err) -> ctx.channel().eventLoop().execute(() -> {
                        try {
                            if (err != null) {
                                log.warn("MSE HLS proxy failed for {}: {}", upstream, err.toString());
                                writeHttp(ctx, request, HttpResponseStatus.BAD_GATEWAY,
                                        err.toString().getBytes(StandardCharsets.UTF_8), "text/plain");
                                return;
                            }
                            if (upstreamResponse.status() >= 400) {
                                writeHttp(ctx, request, HttpResponseStatus.valueOf(upstreamResponse.status()),
                                        ("upstream " + upstreamResponse.status())
                                                .getBytes(StandardCharsets.UTF_8),
                                        "text/plain");
                                return;
                            }
                            String contentType = upstreamResponse.contentType() == null
                                    ? "application/octet-stream"
                                    : upstreamResponse.contentType();
                            writeProxiedUpstream(ctx, request, upstream, upstreamResponse.body(), contentType);
                        } finally {
                            request.release();
                        }
                    }));
        }

        private void writeProxiedUpstream(ChannelHandlerContext ctx, FullHttpRequest request,
                                          String upstream, byte[] bytes, String contentType) {
            if (!hlsActive) {
                writeHttp(ctx, request, HttpResponseStatus.SERVICE_UNAVAILABLE,
                        "hls inactive".getBytes(StandardCharsets.UTF_8), "text/plain");
                return;
            }
            if (bytes.length > HLS_PROXY_MAX_BYTES) {
                writeHttp(ctx, request, HttpResponseStatus.REQUEST_ENTITY_TOO_LARGE,
                        "too large".getBytes(StandardCharsets.UTF_8), "text/plain");
                return;
            }
            boolean playlist = looksLikePlaylist(upstream, contentType, bytes);
            if (playlist) {
                String text = new String(bytes, StandardCharsets.UTF_8);
                String rewritten = rewritePlaylistForProxy(
                        text, upstream, "http://127.0.0.1:" + port + "/hls?u=");
                writeHttp(ctx, request, HttpResponseStatus.OK,
                        rewritten.getBytes(StandardCharsets.UTF_8),
                        "application/vnd.apple.mpegurl");
            } else {
                writeHttp(ctx, request, HttpResponseStatus.OK, bytes, contentType);
            }
        }

        private void handleFrame(ChannelHandlerContext ctx, WebSocketFrame frame) {
            String path = ctx.channel().attr(WS_PATH).get();
            WebSocketServerHandshaker handshaker = ctx.channel().attr(HANDSHAKER).get();
            if (frame instanceof CloseWebSocketFrame close) {
                if (handshaker != null) {
                    handshaker.close(ctx.channel(), close.retain());
                } else {
                    ctx.close();
                }
                return;
            }
            if (frame instanceof TextWebSocketFrame text && "/control".equals(path)) {
                handleControlMessage(text.text());
            }
        }

        private void writeHttp(ChannelHandlerContext ctx, FullHttpRequest request, HttpResponseStatus status,
                               byte[] body, String contentType) {
            DefaultFullHttpResponse response = new DefaultFullHttpResponse(
                    HttpVersion.HTTP_1_1, status, Unpooled.wrappedBuffer(body));
            response.headers().set(HttpHeaderNames.CONTENT_TYPE, contentType);
            HttpUtil.setContentLength(response, body.length);
            response.headers().set(HttpHeaderNames.CACHE_CONTROL, "no-store");
            boolean keepAlive = HttpUtil.isKeepAlive(request);
            if (!keepAlive) {
                response.headers().set(HttpHeaderNames.CONNECTION, "close");
            }
            ctx.writeAndFlush(response).addListener(keepAlive
                    ? ChannelFutureListener.CLOSE_ON_FAILURE
                    : ChannelFutureListener.CLOSE);
        }

        private String contentType(String path) {
            if (path.endsWith(".js")) {
                return "application/javascript; charset=utf-8";
            }
            if (path.endsWith(".html") || "/".equals(path)) {
                return "text/html; charset=utf-8";
            }
            if (path.endsWith(".wasm")) {
                return "application/wasm";
            }
            if (path.endsWith(".txt")) {
                return "text/plain; charset=utf-8";
            }
            return "application/octet-stream";
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) {
            mirrorClients.remove(ctx.channel());
            audioClients.remove(ctx.channel());
            controlClients.remove(ctx.channel());
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            log.debug("MSE media server client error: {}", cause.toString());
            ctx.close();
        }
    }

    private void handleControlMessage(String payload) {
        if (payload.contains("\"event\":\"ready\"")) {
            pageReady.countDown();
            log.info("MSE page ready");
            resyncPresentationToControlClients();
            return;
        }
        if (payload.contains("\"event\":\"presented\"")) {
            picturePresented = true;
            clock.notePresented();
            onPresented.run();
            return;
        }
        if (payload.contains("\"event\":\"ended\"")) {
            log.info("MSE HLS ended");
            // Keep hlsActive so /playback-info still comes from the player clock.
            // Pin D/D/rate=1 — "playing at end", not user pause (same as GStreamer path).
            hlsEnded = true;
            hlsPaused = true;
            double dur = hlsDurationSeconds();
            if (dur <= 0) {
                dur = currentHlsPositionSeconds();
            }
            if (dur > 0) {
                clock.setDurationSeconds(dur);
            }
            clock.markEnded();
            if (dur > 0) {
                lastPlayback.set(new PlaybackSnapshot(dur, dur, 1, "hls"));
            }
            onEnded.run();
            return;
        }
        if (payload.contains("\"event\":\"error\"")) {
            // AbortError on play() during rapid startHls/stopHls is expected; not fatal.
            if (payload.contains("AbortError")) {
                log.debug("MSE page abort (ignored): {}", payload);
            } else {
                log.warn("MSE page error: {}", payload);
            }
            return;
        }
        if (payload.contains("\"event\":\"playback\"")) {
            if (!hlsActive) {
                return;
            }
            double duration = extractNumber(payload, "duration");
            double position = extractNumber(payload, "position");
            if (duration > mediaDurationHint) {
                mediaDurationHint = duration;
            }
            // Once the browser has a real media clock, gently sync so we do not drift
            // forever on wall-clock alone — but never while scrubbing or before first media.
            // A segmented reload can report an earlier currentTime; walking /playback-info
            // backward makes the sender timeline jump behind the picture.
            if (!hlsPaused && !hlsEnded && position > 0.05) {
                double reported = currentHlsPositionSeconds();
                if (!clock.noteMediaSample(position)) {
                    if (position + HlsPlaybackClock.BACKWARD_SLACK_SECONDS < reported) {
                        log.debug("MSE HLS clock ignored backward sample {} < {}", position, reported);
                    }
                }
            }
            return;
        }
        if (payload.contains("\"event\":\"log\"")) {
            if (payload.contains("loader fallback") || payload.contains("jmuxer")
                    || payload.contains("mirror ws") || payload.contains("SPS")) {
                log.info("MSE page: {}", payload);
            } else {
                log.debug("MSE page: {}", payload);
            }
        }
    }

    private static double extractNumber(String json, String key) {
        String marker = "\"" + key + "\":";
        int i = json.indexOf(marker);
        if (i < 0) {
            return 0;
        }
        int start = i + marker.length();
        int end = start;
        while (end < json.length()) {
            char c = json.charAt(end);
            if ((c >= '0' && c <= '9') || c == '.' || c == '-' || c == 'e' || c == 'E') {
                end++;
            } else {
                break;
            }
        }
        try {
            return Double.parseDouble(json.substring(start, end));
        } catch (Exception e) {
            return 0;
        }
    }

    private static String extractString(String json, String key) {
        String marker = "\"" + key + "\":\"";
        int i = json.indexOf(marker);
        if (i < 0) {
            return null;
        }
        int start = i + marker.length();
        int end = json.indexOf('"', start);
        return end < 0 ? null : json.substring(start, end);
    }
}
