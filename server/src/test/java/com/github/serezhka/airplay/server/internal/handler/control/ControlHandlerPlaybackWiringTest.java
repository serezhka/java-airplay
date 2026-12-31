package com.github.serezhka.airplay.server.internal.handler.control;

import com.dd.plist.BinaryPropertyListWriter;
import com.dd.plist.NSArray;
import com.dd.plist.NSDictionary;
import com.github.serezhka.airplay.protocol.media.AirPlayStreamType;
import com.github.serezhka.airplay.server.AirPlayConfig;
import com.github.serezhka.airplay.server.internal.handler.session.HlsPlaylistState;
import com.github.serezhka.airplay.server.internal.handler.session.Session;
import com.github.serezhka.airplay.server.internal.handler.session.SessionManager;
import com.github.serezhka.airplay.server.internal.handler.util.AirPlayVolume;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.rtsp.RtspMethods;
import io.netty.handler.codec.rtsp.RtspVersions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Control HTTP/RTSP paths must drive {@link com.github.serezhka.airplay.server.Playback}
 * without a native player. Uses {@link EmbeddedChannel} — no production hooks.
 */
class ControlHandlerPlaybackWiringTest {

    private static final String SESSION = "control-wiring-session";

    private SessionManager sessions;
    private RecordingPlayback playback;
    private HlsFcupService fcup;
    private EmbeddedChannel channel;

    @BeforeEach
    void setUp() {
        sessions = new SessionManager();
        playback = new RecordingPlayback();
        fcup = new HlsFcupService(sessions, playback);
        AirPlayConfig config = new AirPlayConfig();
        config.setHlsEnabled(true);
        channel = new EmbeddedChannel(new ControlHandler(sessions, fcup, config, playback));
    }

    @AfterEach
    void tearDown() {
        fcup.stopStateHeartbeat();
        if (channel != null) {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    void rtspSetParameterVolumeReachesPlayback() {
        FullHttpRequest req = new DefaultFullHttpRequest(
                RtspVersions.RTSP_1_0, RtspMethods.SET_PARAMETER, "/",
                Unpooled.copiedBuffer("volume: -6.000000\r\n", StandardCharsets.US_ASCII));
        req.headers().set("Active-Remote", SESSION);
        req.headers().set(HttpHeaderNames.CONTENT_TYPE, "text/parameters");
        req.headers().set(HttpHeaderNames.CONTENT_LENGTH, req.content().readableBytes());

        writeInbound(req);

        assertTrue(playback.eventsContainInOrder("volume"));
        assertEquals(AirPlayVolume.fromDecibels(-6.0), playback.volume(), 1e-6);
    }

    @Test
    void rtspGetParameterReflectsPlaybackVolume() {
        playback.onVolume(0.25);
        playback.clearEvents();

        FullHttpRequest req = new DefaultFullHttpRequest(
                RtspVersions.RTSP_1_0, RtspMethods.GET_PARAMETER, "/");
        req.headers().set("Active-Remote", SESSION);

        channel.writeInbound(req);
        channel.checkException();
        FullHttpResponse response = channel.readOutbound();
        assertEquals(HttpResponseStatus.OK, response.status());
        String body = response.content().toString(StandardCharsets.US_ASCII);
        response.release();
        assertTrue(body.startsWith("volume:"), body);
        assertEquals(AirPlayVolume.toDecibels(0.25),
                Double.parseDouble(body.substring("volume:".length()).trim()), 0.05);
    }

    @Test
    void rateZeroThenOnePauseResume() {
        seedHlsStarted();

        postHttp("/rate?value=0");
        assertTrue(playback.eventsContainInOrder("pause"));

        playback.clearEvents();
        postHttp("/rate?value=1");
        assertTrue(playback.eventsContainInOrder("resume"));
    }

    @Test
    void rateIgnoredWhileWaitingForMasterChange() {
        HlsPlaylistState hls = seedHlsStarted();
        hls.setWaitingForMasterChange(true);

        postHttp("/rate?value=0");
        assertFalse(playback.events().contains("pause"));
        postHttp("/rate?value=1");
        assertFalse(playback.events().contains("resume"));
    }

    @Test
    void scrubSeeksWhenPlaybackStarted() {
        seedHlsStarted();

        postHttp("/scrub?position=4.5");
        assertTrue(playback.eventsContainInOrder("seek"));
        assertEquals(4.5, playback.lastSeek(), 1e-6);
    }

    @Test
    void httpStopLeavesRunningMirrorVideoUp() throws Exception {
        sessions.markScreenMirrorSeen();
        Session session = sessions.getSession(SESSION);
        session.getVideoServer().start(playback, 1, () -> 1);
        try {
            seedHlsStarted();
            playback.clearEvents();
            postHttp("/stop");
            assertTrue(session.getVideoServer().isRunning(),
                    "/stop must leave the resumed mirror socket accepting");
            assertFalse(playback.events().contains("videoDisconnect"),
                    "/stop must not disconnect the picture while mirror video is still up");
            assertTrue(playback.eventsContainInOrder("playlistRemoved"));
            assertFalse(playback.events().contains("presentationEnded"));
        } finally {
            session.getVideoServer().stop();
        }
    }

    @Test
    void reverseEventCloseLeavesRunningMirrorVideoUp() throws Exception {
        sessions.markScreenMirrorSeen();
        Session session = sessions.getSession(SESSION);
        session.getVideoServer().start(playback, 1, () -> 1);
        try {
            seedHlsStarted();
            ChannelHandlerContext ctx = channel.pipeline().context(ControlHandler.class);
            session.getReverseContexts().put("event", ctx);
            playback.clearEvents();
            channel.close().syncUninterruptibly();
            assertTrue(session.getVideoServer().isRunning(),
                    "reverse /event close must leave the resumed mirror socket accepting");
            assertFalse(playback.events().contains("videoDisconnect"));
            assertTrue(playback.eventsContainInOrder("hlsClientDisconnected"));
            assertFalse(playback.events().contains("presentationEnded"));
        } finally {
            session.getReverseContexts().remove("event");
            session.getVideoServer().stop();
        }
    }

    @Test
    void youtubeOnlyStopEndsPresentation() {
        // No prior VIDEO SETUP → screenMirrorSeen=false (YouTube cast from the app).
        seedHlsStarted();

        postHttp("/stop");
        assertTrue(playback.eventsContainInOrder("playlistRemoved", "presentationEnded"));
        assertNull(sessions.getSession(SESSION).getHlsPlaylistState());
    }

    @Test
    void stopAfterMirrorSeenKeepsPresentationForRemirror() {
        sessions.markScreenMirrorSeen();
        seedHlsStarted();

        postHttp("/stop");
        assertTrue(playback.eventsContainInOrder("playlistRemoved"));
        assertFalse(playback.events().contains("presentationEnded"),
                "/stop after mirror must keep Chromium warm for remirror");
    }

    @Test
    void stopAndStop2RemovePlaylist() {
        sessions.markScreenMirrorSeen();
        seedHlsStarted();

        postHttp("/stop");
        assertTrue(playback.eventsContainInOrder("playlistRemoved"));
        assertTrue(sessions.getSession(SESSION).getHlsPlaylistState() == null);

        playback.clearEvents();
        seedHlsStarted();
        postHttp("/stop2");
        assertTrue(playback.eventsContainInOrder("playlistRemoved"));
    }

    @Test
    void playlistRemoveActionStopsHls() throws Exception {
        sessions.markScreenMirrorSeen();
        seedHlsStarted();

        NSDictionary action = new NSDictionary();
        action.put("type", "playlistRemove");
        byte[] body = BinaryPropertyListWriter.writeToArray(action);

        FullHttpRequest req = new DefaultFullHttpRequest(
                HttpVersion.HTTP_1_1, HttpMethod.POST, "/action",
                Unpooled.wrappedBuffer(body));
        req.headers().set("X-Apple-Session-ID", SESSION);
        req.headers().set(HttpHeaderNames.CONTENT_LENGTH, body.length);
        writeInbound(req);

        assertTrue(playback.eventsContainInOrder("playlistRemoved"));
        assertFalse(playback.events().contains("presentationEnded"));
    }

    @Test
    void youtubeOnlyPlaylistRemoveEndsPresentation() throws Exception {
        seedHlsStarted();

        NSDictionary action = new NSDictionary();
        action.put("type", "playlistRemove");
        byte[] body = BinaryPropertyListWriter.writeToArray(action);

        FullHttpRequest req = new DefaultFullHttpRequest(
                HttpVersion.HTTP_1_1, HttpMethod.POST, "/action",
                Unpooled.wrappedBuffer(body));
        req.headers().set("X-Apple-Session-ID", SESSION);
        req.headers().set(HttpHeaderNames.CONTENT_LENGTH, body.length);
        writeInbound(req);

        assertTrue(playback.eventsContainInOrder("playlistRemoved", "presentationEnded"));
    }

    @Test
    void videoTeardownOnMirrorSessionKeepsPresentationWhenOtherSessionHasHls() throws Exception {
        Session hlsSession = sessions.getSession("youtube-hls-session");
        HlsPlaylistState hls = new HlsPlaylistState(
                "mlhls://localhost/master.m3u8",
                "http://127.0.0.1/playlist/master.m3u8?session=youtube-hls-session");
        hls.markPlaybackStarted();
        hlsSession.setHlsPlaylistState(hls);

        // Mirror TEARDOWN uses Active-Remote (different session id than YouTube).
        writeInbound(rtspTeardownWithStream(AirPlayStreamType.SCREEN));
        assertTrue(playback.eventsContainInOrder("videoDisconnect"));
        assertFalse(playback.events().contains("presentationEnded"),
                "mirror TEARDOWN must not kill Chromium while YouTube HLS is live");
        assertFalse(playback.events().contains("playlistRemoved"));
    }

    @Test
    void rtspTeardownVideoDisconnectsVideoOnly() throws Exception {
        seedHlsStarted();
        writeInbound(rtspTeardownWithStream(AirPlayStreamType.SCREEN));
        assertTrue(playback.eventsContainInOrder("videoDisconnect"));
        assertFalse(playback.events().contains("audioDisconnect"));
        assertFalse(playback.events().contains("playlistRemoved"),
                "stream TEARDOWN must not stop HLS");
        assertFalse(playback.events().contains("presentationEnded"),
                "VIDEO TEARDOWN during HLS must not end presentation");
        assertTrue(sessions.getSession(SESSION).getHlsPlaylistState() != null);
    }

    @Test
    void rtspTeardownVideoWithoutHlsEndsPresentation() throws Exception {
        writeInbound(rtspTeardownWithStream(AirPlayStreamType.SCREEN));
        assertTrue(playback.eventsContainInOrder("videoDisconnect", "presentationEnded"));
        assertFalse(playback.events().contains("playlistRemoved"));
    }

    @Test
    void rtspTeardownAudioOnlyMusicKeepsPresentation() throws Exception {
        writeInbound(rtspTeardownWithStream(AirPlayStreamType.AUDIO_REALTIME));
        assertTrue(playback.eventsContainInOrder("audioDisconnect"));
        assertFalse(playback.events().contains("videoDisconnect"));
        // Next Music track often SETUP on the same control TCP — keep Chromium.
        assertFalse(playback.events().contains("presentationEnded"));
    }

    @Test
    void rtspTeardownAudioWhileHlsKeepsPresentation() throws Exception {
        seedHlsStarted();
        writeInbound(rtspTeardownWithStream(AirPlayStreamType.AUDIO_REALTIME));
        assertTrue(playback.eventsContainInOrder("audioDisconnect"));
        assertFalse(playback.events().contains("presentationEnded"));
    }

    @Test
    void controlChannelDropAfterBoundSessionEndsPresentation() {
        sessions.getSession(SESSION);
        // Same pooled name as ControlHandler.BOUND_SESSION_ID.
        channel.attr(io.netty.util.AttributeKey.<String>valueOf("airplay.boundSessionId")).set(SESSION);
        channel.close().syncUninterruptibly();
        channel.checkException();
        assertNull(sessions.findSession(SESSION));
        assertTrue(playback.eventsContainInOrder("presentationEnded"));
    }

    @Test
    void videoSetupKeepsMusicAudioUntilMirrorAudioReplacesIt() throws Exception {
        Session music = sessions.getSession("music-session");
        music.getAudioServer().start(playback);
        Session mirror = null;
        try {
            assertTrue(music.getAudioServer().isRunning());
            // EmbeddedChannel has no parent socket, so the video SETUP response NPEs
            // after the session decision. The audio port must already have been left up.
            try {
                channel.writeInbound(rtspSetup("mirror-session", AirPlayStreamType.SCREEN));
                channel.checkException();
            } catch (NullPointerException expected) {
                assertTrue(String.valueOf(expected.getMessage()).contains("parent")
                        || expected.getMessage() == null);
            }
            mirror = sessions.getSession("mirror-session");
            assertTrue(music.getAudioServer().isRunning(), "mirror video stopped Music audio");
            assertFalse(playback.events().contains("audioDisconnect"));

            writeInbound(rtspSetup("mirror-session", AirPlayStreamType.AUDIO_REALTIME));
            assertFalse(music.getAudioServer().isRunning(), "mirror audio left Music port open");
            assertTrue(playback.eventsContainInOrder("audioDisconnect", "audioFormat"));
        } finally {
            music.getAudioServer().stop();
            music.getAudioControlServer().stop();
            if (mirror != null) {
                mirror.getVideoServer().stop();
                mirror.getAudioServer().stop();
                mirror.getAudioControlServer().stop();
            }
        }
    }

    @Test
    void rtspTeardownFullStopsMirrorAudioAndHls() throws Exception {
        seedHlsStarted();
        // Plist without "streams" → full session teardown (audio + video + HLS).
        byte[] body = BinaryPropertyListWriter.writeToArray(new NSDictionary());
        FullHttpRequest req = new DefaultFullHttpRequest(
                RtspVersions.RTSP_1_0, RtspMethods.TEARDOWN, "/",
                Unpooled.wrappedBuffer(body));
        req.headers().set("Active-Remote", SESSION);
        req.headers().set(HttpHeaderNames.CONTENT_LENGTH, body.length);

        writeInbound(req);

        assertTrue(playback.eventsContainInOrder("audioDisconnect"));
        assertTrue(playback.eventsContainInOrder("videoDisconnect"));
        assertTrue(playback.eventsContainInOrder("playlistRemoved"));
        assertTrue(playback.eventsContainInOrder("presentationEnded"));
        assertNull(sessions.getSession(SESSION).getHlsPlaylistState());
    }

    private FullHttpRequest rtspSetup(String sessionId, int streamType) throws Exception {
        NSDictionary stream = new NSDictionary();
        stream.put("type", streamType);
        if (streamType == AirPlayStreamType.AUDIO_REALTIME) {
            stream.put("ct", 2);
            stream.put("spf", 352);
            stream.put("audioFormat", 0x40000);
        }
        NSArray streams = new NSArray(1);
        streams.setValue(0, stream);
        NSDictionary setup = new NSDictionary();
        setup.put("streams", streams);
        byte[] body = BinaryPropertyListWriter.writeToArray(setup);
        FullHttpRequest req = new DefaultFullHttpRequest(
                RtspVersions.RTSP_1_0, RtspMethods.SETUP, "/",
                Unpooled.wrappedBuffer(body));
        req.headers().set("Active-Remote", sessionId);
        req.headers().set(HttpHeaderNames.CONTENT_TYPE, "application/x-apple-binary-plist");
        req.headers().set(HttpHeaderNames.CONTENT_LENGTH, body.length);
        return req;
    }

    private FullHttpRequest rtspTeardownWithStream(int streamType) throws Exception {
        NSDictionary stream = new NSDictionary();
        stream.put("type", streamType);
        NSArray streams = new NSArray(1);
        streams.setValue(0, stream);
        NSDictionary teardown = new NSDictionary();
        teardown.put("streams", streams);
        byte[] body = BinaryPropertyListWriter.writeToArray(teardown);

        FullHttpRequest req = new DefaultFullHttpRequest(
                RtspVersions.RTSP_1_0, RtspMethods.TEARDOWN, "/",
                Unpooled.wrappedBuffer(body));
        req.headers().set("Active-Remote", SESSION);
        req.headers().set(HttpHeaderNames.CONTENT_LENGTH, body.length);
        return req;
    }

    private HlsPlaylistState seedHlsStarted() {
        Session session = sessions.getSession(SESSION);
        HlsPlaylistState hls = new HlsPlaylistState(
                "mlhls://localhost/master.m3u8",
                "http://127.0.0.1/playlist/master.m3u8?session=" + SESSION);
        hls.markPlaybackStarted();
        hls.setPlaybackRate(1);
        session.setHlsPlaylistState(hls);
        return hls;
    }

    private void postHttp(String uri) {
        FullHttpRequest req = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, uri);
        req.headers().set("X-Apple-Session-ID", SESSION);
        writeInbound(req);
    }

    /**
     * Terminal inbound handlers do not forward the message, so {@code writeInbound}
     * returns false — that is expected. Always drain outbound + checkException.
     */
    private void writeInbound(FullHttpRequest req) {
        channel.writeInbound(req);
        channel.checkException();
        drainOutbound();
    }

    private void drainOutbound() {
        Object msg;
        while ((msg = channel.readOutbound()) != null) {
            if (msg instanceof FullHttpResponse response) {
                response.release();
            }
        }
    }
}
