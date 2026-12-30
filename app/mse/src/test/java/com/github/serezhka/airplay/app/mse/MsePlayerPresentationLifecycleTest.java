package com.github.serezhka.airplay.app.mse;

import com.github.serezhka.airplay.protocol.media.VideoStreamInfo;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * MSE must keep Chromium across mirror↔HLS stream switches and only tear it down on
 * {@link MsePlayer#onPresentationEnded()}. Uses a missing browser binary so the test
 * stays hermetic (no real Chrome).
 */
class MsePlayerPresentationLifecycleTest {

    @BeforeEach
    void forceMissingBrowser() {
        System.setProperty("airplay.mse.browser", "/nonexistent/mse-browser-for-lifecycle-test");
    }

    @AfterEach
    void clearBrowserProp() {
        System.clearProperty("airplay.mse.browser");
    }

    @Test
    @Timeout(30)
    void playlistRemovedDoesNotClearMirrorArmForRemirror() throws Exception {
        try (MsePlayer player = new MsePlayer(30)) {
            player.onVideoFormat(new VideoStreamInfo("lifecycle-mirror"));
            assertTrue(player.isMirrorActive());

            player.onVideoSrcDisconnect();
            assertFalse(player.isMirrorActive());

            player.onPlaylist("http://127.0.0.1/playlist/master.m3u8?session=t");
            assertTrue(player.isHlsActive());
            assertFalse(player.isMirrorActive());

            player.onPlaylistRemoved();
            assertFalse(player.isHlsActive());
            // Remirror on the same AirPlay session. The page keeps the last frame
            // until the first mirror picture.
            player.onVideoFormat(new VideoStreamInfo("lifecycle-remirror"));
            assertTrue(player.isMirrorActive(), "deferred remirror still counts as armed");
        }
    }

    @Test
    @Timeout(30)
    void briefMirrorDuringHoldDoesNotStartMirrorImmediately() throws Exception {
        try (MsePlayer player = new MsePlayer(30)) {
            player.onPlaylist("http://127.0.0.1/playlist/master.m3u8?session=t");
            player.onPlaylistRemoved();
            player.onVideoFormat(new VideoStreamInfo("brief-mirror"));
            assertTrue(player.isMirrorActive());
            player.onVideoSrcDisconnect();
            player.onPlaylist("http://127.0.0.1/playlist/next.m3u8?session=t");
            assertTrue(player.isHlsActive(), "the next item must replace the held frame");
            assertFalse(player.isMirrorActive());
        }
    }

    @Test
    @Timeout(30)
    void presentationEndedStopsMirrorAndHls() throws Exception {
        try (MsePlayer player = new MsePlayer(30)) {
            player.onPlaylist("http://127.0.0.1/playlist/master.m3u8?session=t");
            assertTrue(player.isHlsActive());

            player.onPresentationEnded();
            // onPresentationEnded runs on the browser executor — wait briefly.
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (System.nanoTime() < deadline && player.isHlsActive()) {
                Thread.sleep(20);
            }
            assertFalse(player.isHlsActive());
            assertFalse(player.isMirrorActive());
        }
    }

    @Test
    @Timeout(30)
    void clientDisconnectKeepsHoldThenRemirrorCommits() throws Exception {
        try (MsePlayer player = new MsePlayer(30)) {
            player.onPlaylist("http://127.0.0.1/playlist/master.m3u8?session=t");
            assertTrue(player.isHlsActive());
            player.onHlsClientDisconnected();
            assertFalse(player.isHlsActive());
            player.onVideoFormat(new VideoStreamInfo("disconnect-remirror"));
            assertTrue(player.isMirrorActive(), "remirror must start without closing the presentation");
            player.onVideo(new byte[]{0x00, 0x00, 0x00, 0x01, 0x67, 0x42});
            player.onVideo(new byte[]{0x00, 0x00, 0x00, 0x01, 0x65, 0x11});
            Thread.sleep(3_400);
            assertTrue(player.isMirrorActive(), "held remirror must commit after the grace");
        }
    }

    @Test
    @Timeout(30)
    void videoDisconnectDoesNotBlockLaterHls() throws Exception {
        try (MsePlayer player = new MsePlayer(30)) {
            player.onVideoFormat(new VideoStreamInfo("handoff"));
            player.onVideoSrcDisconnect();
            player.onPlaylist("http://127.0.0.1/playlist/master.m3u8?session=t");
            assertTrue(player.isHlsActive());
            assertFalse(player.isMirrorActive());
        }
    }

    @Test
    @Timeout(30)
    void playlistRemoveThenRemirrorCommitsAfterGrace() throws Exception {
        try (MsePlayer player = new MsePlayer(30)) {
            player.onPlaylist("http://127.0.0.1/playlist/master.m3u8?session=t");
            player.onPlaylistRemoved();
            assertTrue(player.isHolding());
            player.onVideoFormat(new VideoStreamInfo("stop-remirror"));
            assertTrue(player.isMirrorDeferred());
            player.onVideo(new byte[]{0x00, 0x00, 0x00, 0x01, 0x67, 0x42});
            player.onVideo(new byte[]{0x00, 0x00, 0x00, 0x01, 0x65, 0x11});
            Thread.sleep(3_400);
            assertTrue(player.isMirrorActive(), "playlistRemove remirror must commit after the grace");
            assertFalse(player.isMirrorDeferred());
            assertFalse(player.isHolding());
        }
    }

    @Test
    @Timeout(30)
    void itemChangeBriefMirrorThenNextPlaylistKeepsHls() throws Exception {
        try (MsePlayer player = new MsePlayer(30)) {
            player.onPlaylist("http://127.0.0.1/playlist/ad.m3u8?session=t");
            player.onPlaylistRemoved();
            player.onVideoFormat(new VideoStreamInfo("item-flash"));
            player.onVideoSrcDisconnect();
            player.onPlaylist("http://127.0.0.1/playlist/main.m3u8?session=t");
            assertTrue(player.isHlsActive(), "the next item must replace the held frame");
            assertFalse(player.isMirrorActive());
            assertFalse(player.isHolding());
            Thread.sleep(3_400);
            assertTrue(player.isHlsActive(), "brief mirror must not steal the next item after grace");
            assertFalse(player.isMirrorActive());
        }
    }

    @Test
    @Timeout(30)
    void holdClearsWhenNothingFollows() throws Exception {
        try (MsePlayer player = new MsePlayer(30)) {
            player.onPlaylist("http://127.0.0.1/playlist/master.m3u8?session=t");
            player.onHlsClientDisconnected();
            assertTrue(player.isHolding());
            Thread.sleep(3_400);
            assertFalse(player.isHolding(), "hold must clear when the phone does not remirror");
            assertFalse(player.isHlsActive());
            assertFalse(player.isMirrorActive());
        }
    }

    @Test
    @Timeout(30)
    void secondYoutubeCycleStillRemirrors() throws Exception {
        try (MsePlayer player = new MsePlayer(30)) {
            for (int i = 0; i < 2; i++) {
                player.onPlaylist("http://127.0.0.1/playlist/item-" + i + ".m3u8?session=t");
                player.onHlsClientDisconnected();
                player.onVideoFormat(new VideoStreamInfo("cycle-" + i));
                player.onVideo(new byte[]{0x00, 0x00, 0x00, 0x01, 0x67, 0x42});
                Thread.sleep(3_400);
                assertTrue(player.isMirrorActive(), "cycle " + i + " remirror must commit");
                player.onVideoSrcDisconnect();
            }
        }
    }
}
