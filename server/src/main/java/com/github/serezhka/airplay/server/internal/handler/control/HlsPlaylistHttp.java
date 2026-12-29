package com.github.serezhka.airplay.server.internal.handler.control;

import com.dd.plist.NSData;
import com.dd.plist.NSDictionary;
import com.github.serezhka.airplay.server.AirPlayConfig;
import com.github.serezhka.airplay.server.Playback;
import com.github.serezhka.airplay.server.internal.handler.session.HlsCdnProxy;
import com.github.serezhka.airplay.server.internal.handler.session.HlsMediaUriClassifier;
import com.github.serezhka.airplay.server.internal.handler.session.HlsPlaylistState;
import com.github.serezhka.airplay.server.internal.handler.session.HlsUriRewrite;
import com.github.serezhka.airplay.server.internal.handler.session.PlaylistRequest;
import com.github.serezhka.airplay.server.internal.handler.session.Session;
import com.github.serezhka.airplay.server.internal.handler.session.SessionManager;
import io.lindstrom.m3u8.parser.MediaPlaylistParser;
import io.lindstrom.m3u8.parser.ParsingMode;
import io.lindstrom.m3u8.parser.PlaylistParserException;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.socket.ServerSocketChannel;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.QueryStringDecoder;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * HTTP playlist / FCUP exchange paths used by YouTube-style HLS (GET /playlist +
 * unhandledURLResponse). Extracted from {@link ControlHandler} for readability.
 */
@Slf4j
@RequiredArgsConstructor
final class HlsPlaylistHttp {

    private final SessionManager sessionManager;
    private final HlsFcupService hlsFcupService;
    private final HlsSessionControl hlsSession;
    private final Playback airPlayConsumer;
    private final ControlResponses responses;
    private final AirPlayConfig airPlayConfig;
    /** Cap empty-FCUP plist dumps so a sender storm cannot fill the disk. */
    private final AtomicInteger emptyFcupDumps = new AtomicInteger();

    void handleUnhandledUrlResponse(ChannelHandlerContext ctx, FullHttpRequest request, NSDictionary action) {
        var params = action.get("params") instanceof NSDictionary dictionary ? dictionary : null;
        if (params == null || params.get("FCUP_Response_URL") == null) {
            log.warn("FCUP response is missing URL: {}", action.toXMLPropertyList());
            return;
        }
        var fcupResponseURL = normalizeFcupUrl(params.get("FCUP_Response_URL").toJavaObject(String.class));
        var session = resolveSession(request);
        if (params.get("FCUP_Response_Data") == null) {
            // The sender often still includes status when the body is empty.
            Object status = params.get("FCUP_Response_StatusCode");
            Object headers = params.get("FCUP_Response_Headers");
            log.warn("FCUP response without data: url={}, session={}, status={}, headers={}, keys={}",
                    fcupResponseURL, session.getId(), status, headers, params.allKeys());
            maybeDumpEmptyFcup(session.getId(), fcupResponseURL, action);
            var hls = session.getHlsPlaylistState();
            if (hls != null && !hls.isWaitingForMasterChange()) {
                if (fcupResponseURL != null && fcupResponseURL.contains("mediadata.m3u8")) {
                    hls.noteFailedMediaUri(fcupResponseURL);
                    if (tryNextAvcVariantAfterFailure(ctx, session, hls, fcupResponseURL)) {
                        return;
                    }
                }
                continueMediaPrefetch(session, hls);
            }
            return;
        }
        var fcupResponseBase64 = ((NSData) params.get("FCUP_Response_Data")).getBase64EncodedData();
        var fcupResponse = new String(Base64.getDecoder().decode(fcupResponseBase64), StandardCharsets.UTF_8);
        log.debug("FCUP response: url={}, bytes={}, session={}", fcupResponseURL, fcupResponse.length(), session.getId());

        String body;
        List<String> remoteMediaUris = null;
        try {
            if (fcupResponseURL.contains("master.m3u8")) {
                var rewritten = rewriteMasterPlaylist(fcupResponse, playlistBaseUrl(ctx), session.getId());
                body = rewritten.localBody();
                remoteMediaUris = rewritten.remoteMediaUris();
            } else if (fcupResponseURL.contains("mediadata.m3u8")) {
                body = mediaPlaylistBody(fcupResponse, playlistBaseUrl(ctx), session.getId());
            } else {
                body = fcupResponse;
            }
        } catch (Exception e) {
            log.warn("Failed to rewrite playlist {}, forwarding raw FCUP body", fcupResponseURL, e);
            body = fcupResponse;
        }

        var hls = session.getHlsPlaylistState();
        if (hls != null) {
            try {
                if (fcupResponseURL.contains("master.m3u8")) {
                    if (hls.isPlaybackStarted()) {
                        hlsFcupService.onMasterRefreshDuringPlayback(session, body, fcupResponse, remoteMediaUris);
                    } else {
                        hls.storeMasterPlaylist(body, remoteMediaUris);
                        hls.recordRawMasterIfChanged(fcupResponse);
                        maybeDumpMaster(session.getId(), fcupResponse);
                        log.debug("HLS master received: {} media playlists queued ({} video), state={}",
                                hls.pendingMediaUriCount(), hls.videoMediaUriCount(), hls);
                        if (!hls.isPlaybackStarted()) {
                            hlsSession.schedulePlaybackStartFallback(session, hls);
                        }
                    }
                } else {
                    hls.putPlaylist(fcupResponseURL, body);
                    hlsSession.maybeStartHlsPlayback(session, hls, "mediadata ready");
                }
            } catch (Exception e) {
                log.warn("Failed to update HLS state for {}", fcupResponseURL, e);
                hls.putPlaylist(fcupResponseURL, body);
                hlsSession.maybeStartHlsPlayback(session, hls, "mediadata ready after error");
            }
            airPlayConsumer.onPlaylistContent(fcupResponseURL, body);

            replyPendingPlaylists(session, fcupResponseURL, body);

            if (hls.isPostEosMediaRefreshing()) {
                if (fcupResponseURL.contains("mediadata.m3u8")) {
                    if (hls.hasMoreMediaUris()) {
                        hlsFcupService.sendFcupRequest(session, hls.nextMediaUri());
                    } else {
                        hlsFcupService.onPostEosMediaRefreshComplete(session);
                    }
                }
            } else if (!hls.isWaitingForMasterChange()) {
                continueMediaPrefetch(session, hls);
            }
            return;
        }

        if (replyPendingPlaylists(session, fcupResponseURL, body)) {
            airPlayConsumer.onPlaylistContent(fcupResponseURL, body);
        } else {
            log.warn("No pending GET /playlist for {}", fcupResponseURL);
        }
    }

    void handleGetPlaylist(ChannelHandlerContext ctx, FullHttpRequest request) {
        var decoder = new QueryStringDecoder(request.uri());
        if ("/playlist/cdn".equals(decoder.path())) {
            handleCdnProxy(ctx, request, decoder);
            return;
        }
        var playlistUriRemote = playlistPathToRemote(request.uri());
        var session = sessionManager.getSession(decoder.parameters().get("session").get(0));

        var pending = new PlaylistRequest(
                ctx,
                request.protocolVersion().text(),
                request.method().name(),
                request.uri(),
                ControlResponses.copyHeaders(request.headers()),
                ByteBufUtil.getBytes(request.content()),
                HttpUtil.isKeepAlive(request));

        var hls = session.getHlsPlaylistState();
        var cached = hls != null ? hls.getPlaylist(playlistUriRemote) : null;
        boolean isMasterPlaylist = playlistUriRemote.contains("master.m3u8");
        boolean refreshPlaylist = isMasterPlaylist && hls != null && hls.isPlaybackStarted() && cached == null;

        if (cached != null) {
            log.debug("Serving cached playlist {}", playlistUriRemote);
            replyPlaylist(pending, cached);
            if (hls != null && hls.isPlaybackStarted()
                    && hls.shouldRefreshPlaylist(playlistUriRemote, TimeUnit.MILLISECONDS.toNanos(1500))) {
                hlsFcupService.sendFcupRequest(session, playlistUriRemote);
            }
            return;
        }

        session.enqueuePlaylistRequest(playlistUriRemote, pending);
        recordPendingPlaylistRequest(pending);

        if (cached == null && (refreshPlaylist || hls == null || !hls.hasMoreMediaUris())) {
            log.debug("GET /playlist {} requesting FCUP", playlistUriRemote);
            hlsFcupService.sendFcupRequest(session, playlistUriRemote);
        } else {
            log.debug("GET /playlist {} waiting for HLS prefetch ({})", playlistUriRemote, hls);
        }
    }

    String playlistBaseUrl(ChannelHandlerContext ctx) {
        int port = 7000;
        if (ctx.channel().parent() instanceof ServerSocketChannel server) {
            port = server.localAddress().getPort();
        }
        // IPv4 loopback: on Windows "localhost" often resolves to ::1 while the
        // control server listens on IPv4, so the local HLS consumer cannot fetch.
        return String.format("http://127.0.0.1:%s/playlist", port);
    }

    private void continueMediaPrefetch(Session session, HlsPlaylistState hls) {
        while (hls.hasMoreMediaUris()) {
            String next = hls.nextMediaUri();
            if (next == null) {
                return;
            }
            // Do not keep hammering a URI the sender already 404'd.
            if (hls.isFailedMediaUri(next)) {
                continue;
            }
            hlsFcupService.sendFcupRequest(session, next);
            return;
        }
    }

    /**
     * Startup rung sometimes 404s over FCUP. One retry asks for the largest AVC
     * that fits the display — the playlist the sender is most likely to have built.
     * Rebuild the local master once, excluding failed video URIs, and prefetch again.
     *
     * @return true if a different video URI was queued
     */
    private boolean tryNextAvcVariantAfterFailure(ChannelHandlerContext ctx, Session session,
                                                  HlsPlaylistState hls, String failedUri) {
        String raw = hls.getLastRawMasterBody();
        if (raw == null || raw.isBlank()) {
            return false;
        }
        if (!HlsMediaUriClassifier.isLikelyVideo(failedUri)) {
            return false;
        }
        if (!hls.tryConsumeVideoFallback()) {
            log.warn("FCUP 404 on {} — not walking the rest of the ladder session={}",
                    failedUri, session.getId());
            return false;
        }
        String filtered = HlsUriRewrite.preferAvcVariants(raw, hls.failedMediaUris(), variantConstraints());
        if (filtered.equals(raw)) {
            return false;
        }
        List<String> remoteMediaUris;
        try {
            remoteMediaUris = HlsUriRewrite.extractMediaUris(filtered);
        } catch (PlaylistParserException e) {
            log.warn("FCUP 404 fallback: cannot parse next AVC master", e);
            return false;
        }
        String localBody = HlsUriRewrite.rewritePlaylist(filtered, playlistBaseUrl(ctx), session.getId());
        String previousVideo = hls.getVideoMediaUris().isEmpty() ? null : hls.getVideoMediaUris().get(0);
        try {
            hls.storeMasterPlaylist(localBody, remoteMediaUris);
        } catch (PlaylistParserException e) {
            log.warn("FCUP 404 fallback: cannot store next AVC master", e);
            return false;
        }
        String nextVideo = hls.getVideoMediaUris().isEmpty() ? null : hls.getVideoMediaUris().get(0);
        if (nextVideo == null || nextVideo.equals(previousVideo) || hls.isFailedMediaUri(nextVideo)) {
            return false;
        }
        log.warn("FCUP 404 on {} — retrying next AVC video {}", failedUri, nextVideo);
        hlsFcupService.sendFcupRequest(session, nextVideo);
        return true;
    }

    private boolean replyPendingPlaylists(Session session, String remoteUri, String body) {
        PlaylistRequest pending;
        boolean replied = false;
        while ((pending = session.pollPlaylistRequest(remoteUri)) != null) {
            replyPlaylist(pending, body);
            replied = true;
        }
        return replied;
    }

    private String mediaPlaylistBody(String fcupResponse, String playlistBaseUrl, String sessionId)
            throws PlaylistParserException {
        var parser = new MediaPlaylistParser(ParsingMode.LENIENT);
        var mediaPlaylist = HlsCondensedUrls.expand(parser.readPlaylist(fcupResponse));
        String expanded = parser.writePlaylistAsString(mediaPlaylist);
        // Resolve relatives against a https base so absolute CDN URIs stay absolute.
        String proxyPrefix = HlsCdnProxy.proxyPrefix(playlistBaseUrl, sessionId);
        return HlsCdnProxy.rewritePlaylistForProxy(expanded, "https://cdn.invalid/", proxyPrefix);
    }

    /**
     * Local CDN hop for GST/FFmpeg: fetch googlevideo (etc.) via Java HttpClient so
     * native IPv6-first HTTP stacks never open the CDN socket themselves.
     */
    private void handleCdnProxy(ChannelHandlerContext ctx, FullHttpRequest request, QueryStringDecoder decoder) {
        List<String> sessions = decoder.parameters().get("session");
        List<String> upstreams = decoder.parameters().get("u");
        if (sessions == null || sessions.isEmpty() || upstreams == null || upstreams.isEmpty()) {
            writePlain(ctx, request, HttpResponseStatus.BAD_REQUEST, "missing session or u");
            return;
        }
        String sessionId = sessions.getFirst();
        String upstream = upstreams.getFirst();
        Session session = sessionManager.getSession(sessionId);
        if (session.getHlsPlaylistState() == null) {
            writePlain(ctx, request, HttpResponseStatus.SERVICE_UNAVAILABLE, "hls inactive");
            return;
        }
        if (!HlsCdnProxy.isAllowedUpstream(upstream)) {
            writePlain(ctx, request, HttpResponseStatus.FORBIDDEN, "upstream not allowed");
            return;
        }

        // Retain across async hop: inbound handler may release after channelRead.
        request.retain();
        Optional<String> range = Optional.ofNullable(request.headers().get(HttpHeaderNames.RANGE));
        HlsCdnProxy.fetchAsync(upstream, range).whenComplete((upstreamResponse, err) ->
                ctx.channel().eventLoop().execute(() -> {
                    try {
                        if (err != null) {
                            log.warn("HLS CDN proxy failed for {}: {}", upstream, err.toString());
                            writePlain(ctx, request, HttpResponseStatus.BAD_GATEWAY, err.toString());
                            return;
                        }
                        int status = upstreamResponse.status();
                        if (status >= 400) {
                            writePlain(ctx, request, HttpResponseStatus.valueOf(status), "upstream " + status);
                            return;
                        }
                        byte[] bytes = upstreamResponse.body();
                        if (bytes.length > HlsCdnProxy.MAX_BYTES) {
                            writePlain(ctx, request, HttpResponseStatus.REQUEST_ENTITY_TOO_LARGE, "too large");
                            return;
                        }
                        String contentType = upstreamResponse.contentType() == null
                                ? "application/octet-stream"
                                : upstreamResponse.contentType();
                        if (HlsCdnProxy.looksLikePlaylist(contentType, bytes)) {
                            String text = new String(bytes, StandardCharsets.UTF_8);
                            String rewritten = HlsCdnProxy.rewritePlaylistForProxy(
                                    text, upstream, HlsCdnProxy.proxyPrefix(playlistBaseUrl(ctx), sessionId));
                            writeBytes(ctx, request, HttpResponseStatus.OK,
                                    rewritten.getBytes(StandardCharsets.UTF_8),
                                    "application/vnd.apple.mpegurl");
                        } else {
                            HttpResponseStatus ok = status == 206
                                    ? HttpResponseStatus.PARTIAL_CONTENT
                                    : HttpResponseStatus.OK;
                            DefaultFullHttpResponse response = new DefaultFullHttpResponse(
                                    HttpVersion.HTTP_1_1, ok, Unpooled.wrappedBuffer(bytes));
                            response.headers().set(HttpHeaderNames.CONTENT_TYPE, contentType);
                            HttpUtil.setContentLength(response, bytes.length);
                            response.headers().set(HttpHeaderNames.CACHE_CONTROL, "no-store");
                            if (upstreamResponse.contentRange() != null) {
                                response.headers().set(HttpHeaderNames.CONTENT_RANGE, upstreamResponse.contentRange());
                            }
                            boolean keepAlive = HttpUtil.isKeepAlive(request);
                            if (!keepAlive) {
                                response.headers().set(HttpHeaderNames.CONNECTION, "close");
                            }
                            ctx.writeAndFlush(response).addListener(keepAlive
                                    ? ChannelFutureListener.CLOSE_ON_FAILURE
                                    : ChannelFutureListener.CLOSE);
                        }
                    } finally {
                        request.release();
                    }
                }));
    }

    private void writePlain(ChannelHandlerContext ctx, FullHttpRequest request,
                            HttpResponseStatus status, String message) {
        writeBytes(ctx, request, status, message.getBytes(StandardCharsets.UTF_8), "text/plain");
    }

    private void writeBytes(ChannelHandlerContext ctx, FullHttpRequest request,
                            HttpResponseStatus status, byte[] body, String contentType) {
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

    private void replyPlaylist(PlaylistRequest pending, String body) {
        var response = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK);
        response.headers().set(HttpHeaderNames.CONTENT_TYPE, "application/vnd.apple.mpegurl");
        response.content().writeCharSequence(body == null ? "" : body, StandardCharsets.UTF_8);
        HttpUtil.setContentLength(response, response.content().readableBytes());
        responses.publishControlExchange(pending, response);
        var future = pending.context().writeAndFlush(response);
        if (!pending.keepAlive()) {
            future.addListener(ChannelFutureListener.CLOSE);
        }
    }

    private void recordPendingPlaylistRequest(PlaylistRequest pending) {
        var processing = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.PROCESSING);
        responses.publishControlExchange(pending, processing);
    }

    private String playlistPathToRemote(String playlistPath) {
        var playlistUriLocal = "mlhls://localhost" + playlistPath.replace("/playlist", "");
        return playlistUriLocal.split("\\?")[0];
    }

    private record MasterRewrite(String localBody, List<String> remoteMediaUris) {
    }

    private HlsUriRewrite.VariantConstraints variantConstraints() {
        int width = airPlayConfig.getWidth();
        int height = airPlayConfig.getHeight();
        int fps = airPlayConfig.getFps();
        return HlsUriRewrite.VariantConstraints.startup(
                width > 0 ? width : 1920,
                height > 0 ? height : 1080,
                fps > 0 ? fps : 60);
    }

    private MasterRewrite rewriteMasterPlaylist(String masterPlaylist, String baseUrl, String sessionId) {
        String filteredRemote = HlsUriRewrite.preferAvcVariants(
                masterPlaylist, Set.of(), variantConstraints());
        if (!filteredRemote.equals(masterPlaylist)) {
            log.debug("Filtered HLS master to AVC variants and the default audio track");
        }
        List<String> remoteMediaUris;
        try {
            remoteMediaUris = HlsUriRewrite.extractMediaUris(filteredRemote);
        } catch (PlaylistParserException e) {
            log.warn("Failed to extract media URIs from filtered master", e);
            remoteMediaUris = List.of();
        }
        String localBody = HlsUriRewrite.rewritePlaylist(filteredRemote, baseUrl, sessionId);
        return new MasterRewrite(localBody, remoteMediaUris);
    }

    private static String normalizeFcupUrl(String url) {
        if (url == null) {
            return null;
        }
        String bare = url.split("\\?")[0];
        int playlistIdx = bare.indexOf("/playlist/");
        if (bare.startsWith("http") && playlistIdx >= 0) {
            return "mlhls://localhost" + bare.substring(playlistIdx + "/playlist".length());
        }
        return bare;
    }

    /**
     * Opt-in via {@code -Dairplay.hls.fcup.dump=true}. Writes the reverse-event plist
     * for empty mediadata/master replies so a failed start can be diagnosed offline.
     */
    private void maybeDumpEmptyFcup(String sessionId, String url, NSDictionary action) {
        if (!Boolean.getBoolean("airplay.hls.fcup.dump")) {
            return;
        }
        int n = emptyFcupDumps.incrementAndGet();
        if (n > 40) {
            return;
        }
        try {
            Path dir = Path.of(System.getProperty("airplay.logs.directory", "logs"), "fcup-empty");
            Files.createDirectories(dir);
            String safeUrl = url == null ? "unknown" : url.replaceAll("[^a-zA-Z0-9._-]+", "_");
            if (safeUrl.length() > 80) {
                safeUrl = safeUrl.substring(0, 80);
            }
            Path file = dir.resolve(n + "-" + sessionId + "-" + safeUrl + ".plist");
            Files.writeString(file, action.toXMLPropertyList(), StandardCharsets.UTF_8);
            log.info("FCUP empty dump written {}", file.toAbsolutePath());
        } catch (Exception e) {
            log.debug("FCUP empty dump failed: {}", e.toString());
        }
    }

    private void maybeDumpMaster(String sessionId, String rawMaster) {
        if (!Boolean.getBoolean("airplay.hls.fcup.dump") || rawMaster == null) {
            return;
        }
        try {
            Path dir = Path.of(System.getProperty("airplay.logs.directory", "logs"), "fcup-master");
            Files.createDirectories(dir);
            Path file = dir.resolve(sessionId + "-raw-master.m3u8");
            Files.writeString(file, rawMaster, StandardCharsets.UTF_8);
            log.info("FCUP raw master dump written {} ({} bytes)", file.toAbsolutePath(), rawMaster.length());
        } catch (Exception e) {
            log.debug("FCUP master dump failed: {}", e.toString());
        }
    }

    private Session resolveSession(FullHttpRequest request) {
        var sessionId = java.util.Optional.ofNullable(request.headers().get("Active-Remote"))
                .orElseGet(() -> request.headers().get("X-Apple-Session-ID"));
        return sessionManager.getSession(sessionId);
    }
}
