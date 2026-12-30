package com.github.serezhka.airplay.app.gstreamer;

import com.github.serezhka.airplay.protocol.media.VideoStreamInfo;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Hold / defer decisions without a phone. Uses appsink so the test does not need a display.
 */
class GstPlayerHandoffTest {

    @BeforeEach
    void headless() {
        Assumptions.assumeTrue(gstAvailable(), "GStreamer is required");
        System.setProperty("airplay.gst.appsink", "true");
        System.setProperty("airplay.gst.hls.headless", "true");
    }

    @AfterEach
    void clearProps() {
        System.clearProperty("airplay.gst.appsink");
        System.clearProperty("airplay.gst.hls.headless");
    }

    @Test
    void briefMirrorDisconnectDuringHoldKeepsTheHoldTimer() throws Exception {
        GstPlayer player = new GstPlayer();
        try {
            player.onPlaylist("http://127.0.0.1:9/missing.m3u8");
            assertTrue(player.isHlsActive());
            player.onPlaylistRemoved();
            player.onVideoFormat(new VideoStreamInfo("brief-mirror"));
            player.onVideoSrcDisconnect();
            Thread.sleep(400);
            assertTrue(player.isHlsActive(), "hold must survive a brief mirror disconnect");
            long deadline = System.nanoTime() + 5_000_000_000L;
            while (player.isHlsActive() && System.nanoTime() < deadline) {
                Thread.sleep(100);
            }
            assertFalse(player.isHlsActive(), "hold must clear when nothing follows the brief mirror");
        } finally {
            player.onPresentationEnded();
        }
    }

    @Test
    void nextPlaylistCancelsTheHold() throws Exception {
        GstPlayer player = new GstPlayer();
        try {
            player.onPlaylist("http://127.0.0.1:9/missing-a.m3u8");
            player.onPlaylistRemoved();
            player.onPlaylist("http://127.0.0.1:9/missing-b.m3u8");
            Thread.sleep(3_400);
            assertTrue(player.isHlsActive(), "the next item must replace the held window");
        } finally {
            player.onPresentationEnded();
        }
    }

    private static boolean gstAvailable() {
        try {
            Class.forName("org.freedesktop.gstreamer.Gst");
            return true;
        } catch (ClassNotFoundException e) {
            return false;
        }
    }
}
