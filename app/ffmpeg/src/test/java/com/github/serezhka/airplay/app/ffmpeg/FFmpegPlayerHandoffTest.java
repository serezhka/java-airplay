package com.github.serezhka.airplay.app.ffmpeg;

import com.github.serezhka.airplay.protocol.media.VideoStreamInfo;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Picture switches keep a fullscreen ffplay until the next one is up.
 * Missing playlists: no display and no media, only the hold / stop decisions.
 */
class FFmpegPlayerHandoffTest {

    @Test
    void playlistRemoveKeepsPlaybackUntilHoldElapses() throws Exception {
        System.setProperty("airplay.ffmpeg.hls.headless", "true");
        FFmpegPlayer player = new FFmpegPlayer();
        try {
            player.onPlaylist("http://127.0.0.1:9/missing.m3u8");
            assertTrue(player.isHlsActive());
            player.onPlaylistRemoved();
            assertTrue(player.isHlsActive(), "removed item must keep its window during the hold");
            Thread.sleep(400);
            assertTrue(player.isHlsActive(), "hold must outlast a short gap between items");
            long deadline = System.nanoTime() + 5_000_000_000L;
            while (player.isHlsActive() && System.nanoTime() < deadline) {
                Thread.sleep(100);
            }
            assertFalse(player.isHlsActive(), "hold must close the window when nothing follows");
        } finally {
            player.onPresentationEnded();
            System.clearProperty("airplay.ffmpeg.hls.headless");
        }
    }

    @Test
    void nextPlaylistCancelsTheHold() throws Exception {
        System.setProperty("airplay.ffmpeg.hls.headless", "true");
        FFmpegPlayer player = new FFmpegPlayer();
        try {
            player.onPlaylist("http://127.0.0.1:9/missing-a.m3u8");
            player.onPlaylistRemoved();
            player.onPlaylist("http://127.0.0.1:9/missing-b.m3u8");
            Thread.sleep(3_400);
            assertTrue(player.isHlsActive(), "the next item must replace the held window, not close it");
        } finally {
            player.onPresentationEnded();
            System.clearProperty("airplay.ffmpeg.hls.headless");
        }
    }

    @Test
    void clientDisconnectKeepsTheHeldWindowUntilHoldElapses() throws Exception {
        System.setProperty("airplay.ffmpeg.hls.headless", "true");
        FFmpegPlayer player = new FFmpegPlayer();
        try {
            player.onPlaylist("http://127.0.0.1:9/missing.m3u8");
            player.onHlsClientDisconnected();
            assertTrue(player.isHlsActive(), "disconnect must keep the last frame during the hold");
            Thread.sleep(400);
            assertTrue(player.isHlsActive(), "disconnect hold must outlast a short remirror gap");
            long deadline = System.nanoTime() + 5_000_000_000L;
            while (player.isHlsActive() && System.nanoTime() < deadline) {
                Thread.sleep(100);
            }
            assertFalse(player.isHlsActive(), "hold must close the window when nothing follows");
        } finally {
            player.onPresentationEnded();
            System.clearProperty("airplay.ffmpeg.hls.headless");
        }
    }

    @Test
    void mirrorDuringDisconnectHoldDoesNotDropTheHeldFrame() {
        System.setProperty("airplay.ffmpeg.hls.headless", "true");
        FFmpegPlayer player = new FFmpegPlayer();
        try {
            player.onPlaylist("http://127.0.0.1:9/missing.m3u8");
            player.onHlsClientDisconnected();
            player.onVideoFormat(new VideoStreamInfo("deferred-remirror"));
            player.onVideo(new byte[] {0, 0, 0, 1, 9});
            assertTrue(player.isHlsActive(), "remirror during the disconnect hold must keep the held frame");
            assertFalse(player.isVideoProcessAlive(), "mirror stays buffered until the hold commits");
        } finally {
            player.onPresentationEnded();
            System.clearProperty("airplay.ffmpeg.hls.headless");
        }
    }

    @Test
    void mirrorDuringHoldDoesNotOpenAWindowOrDropTheItem() {
        System.setProperty("airplay.ffmpeg.hls.headless", "true");
        FFmpegPlayer player = new FFmpegPlayer();
        try {
            player.onPlaylist("http://127.0.0.1:9/missing.m3u8");
            player.onPlaylistRemoved();
            player.onVideoFormat(new VideoStreamInfo("deferred-mirror"));
            player.onVideo(new byte[] {0, 0, 0, 1, 9});
            assertTrue(player.isHlsActive(), "a brief mirror during the hold must not tear the item down");
            assertFalse(player.isVideoProcessAlive(), "mirror bytes stay buffered until the hold commits");
            player.onPresentationEnded();
            assertFalse(player.isHlsActive());
            assertFalse(player.isVideoProcessAlive());
        } finally {
            player.onPresentationEnded();
            System.clearProperty("airplay.ffmpeg.hls.headless");
        }
    }

    @Test
    void briefMirrorDisconnectDuringHoldDoesNotCommitLeftoverNals() throws Exception {
        System.setProperty("airplay.ffmpeg.hls.headless", "true");
        FFmpegPlayer player = new FFmpegPlayer();
        try {
            player.onPlaylist("http://127.0.0.1:9/missing.m3u8");
            player.onPlaylistRemoved();
            player.onVideoFormat(new VideoStreamInfo("brief-mirror"));
            player.onVideo(new byte[] {0, 0, 0, 1, 9});
            player.onVideoSrcDisconnect();
            Thread.sleep(3_400);
            assertFalse(player.isVideoProcessAlive(), "a closed brief mirror must not start ffplay from leftover NALs");
            assertFalse(player.isHlsActive(), "hold must still clear when nothing follows");
        } finally {
            player.onPresentationEnded();
            System.clearProperty("airplay.ffmpeg.hls.headless");
        }
    }
}
