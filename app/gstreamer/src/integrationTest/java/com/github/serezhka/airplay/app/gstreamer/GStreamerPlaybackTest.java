package com.github.serezhka.airplay.app.gstreamer;

import com.github.serezhka.airplay.app.common.test.PlaybackFixture;
import com.github.serezhka.airplay.app.common.test.PlaybackLifecycleHarness;
import com.github.serezhka.airplay.protocol.media.VideoStreamInfo;
import com.github.serezhka.airplay.server.Playback;
import org.freedesktop.gstreamer.Gst;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.DoubleSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Production {@link GstPlayer} lifecycle. Timeline diagram:
 * {@code app/common/src/testFixtures/docs/playback-lifecycle.md}.
 */
@Tag("gstreamer")
class GStreamerPlaybackTest {

    @AfterAll
    static void releaseGst() {
        try {
            Gst.deinit();
        } catch (Throwable ignored) {
            // already torn down / never inited
        }
    }

    @Test
    @Timeout(90)
    void playsMirrorH264() throws Exception {
        GstPlayer player = new GstPlayer();
        if (!forceAppsink()) {
            assertTrue(player.isFullscreenConfigured(), "Selected GStreamer sink is not configured for fullscreen");
        }
        try {
            player.onVideoFormat(new VideoStreamInfo("playback-test"));
            PlaybackFixture.play(player);
            assertTrue(player.isVideoPipelinePlaying(), "GStreamer pipeline stopped while receiving H264");
        } finally {
            player.onVideoSrcDisconnect();
            player.onPresentationEnded();
        }
        assertFalse(player.isVideoPipelinePlaying(), "video pipeline should stop after disconnect");
    }

    @Test
    @Timeout(90)
    void reconnectsMirrorTwice() throws Exception {
        GstPlayer player = new GstPlayer();
        try {
            for (int i = 0; i < 2; i++) {
                player.onVideoFormat(new VideoStreamInfo("reconnect-" + i));
                PlaybackFixture.playVideo(player, PlaybackFixture.WATCH_FRAMES);
                assertTrue(player.isVideoPipelinePlaying(), "pipeline dead on reconnect pass " + i);
                player.onVideoSrcDisconnect();
                assertFalse(player.isVideoPipelinePlaying(), "pipeline still playing after disconnect " + i);
            }
        } finally {
            player.onVideoSrcDisconnect();
            player.onPresentationEnded();
        }
    }

    @Test
    @Timeout(90)
    void mirrorWithAacLcAudioAndVolume() throws Exception {
        GstPlayer player = new GstPlayer();
        try {
            player.onVideoFormat(new VideoStreamInfo("av-test"));
            player.onAudioFormat(PlaybackFixture.aacLcStreamInfo());
            player.onVolume(0.4);
            assertEquals(0.4, player.volume(), 1e-6);

            Thread video = new Thread(() -> {
                try {
                    PlaybackFixture.playVideo(player, PlaybackFixture.WATCH_FRAMES);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }, "gst-av-video");
            video.start();
            PlaybackFixture.playAacLc(player);
            video.join(10_000);

            assertTrue(player.isVideoPipelinePlaying(), "video pipeline died during A/V feed");
            assertTrue(player.isAudioPipelinePlaying(), "AAC-LC pipeline did not stay PLAYING");

            player.onVolume(0.0);
            assertEquals(0.0, player.volume(), 1e-6);
            player.onVolume(1.0);
        } finally {
            player.onAudioSrcDisconnect();
            player.onVideoSrcDisconnect();
            player.onPresentationEnded();
        }
        assertFalse(player.isAudioPipelinePlaying());
    }

    @Test
    @Timeout(90)
    void audioOnlyThenDisconnect() throws Exception {
        PlaybackLifecycleHarness.audioOnlyThenDisconnect(probe(new GstPlayer()));
    }

    @Test
    @Timeout(90)
    void alacOnlyThenDisconnect() throws Exception {
        PlaybackLifecycleHarness.alacOnlyThenDisconnect(probe(new GstPlayer()));
    }

    @Test
    @Timeout(90)
    void aacEldOnlyThenDisconnect() throws Exception {
        PlaybackLifecycleHarness.aacEldOnlyThenDisconnect(probe(new GstPlayer()));
    }

    @Test
    @Timeout(90)
    void audioReconnectWhileMirroring() throws Exception {
        PlaybackLifecycleHarness.audioReconnectWhileMirroring(probe(new GstPlayer()));
    }

    @Test
    @Timeout(30)
    void volumeClamp() {
        PlaybackLifecycleHarness.volumeClamp(probe(new GstPlayer()));
    }

    @Test
    @Timeout(90)
    void idempotentDoubleDisconnect() throws Exception {
        PlaybackLifecycleHarness.idempotentDoubleDisconnect(probe(new GstPlayer()));
    }

    @Test
    @Timeout(180)
    void hlsVolumeStopMidPlayThenMirror() throws Exception {
        Path hlsDir = Files.createTempDirectory("airplay-gst-hls-vol-");
        PlaybackLifecycleHarness.hlsVolumeStopMidPlayThenMirror(
                probe(new GstPlayer()), hlsDir, "airplay.gst.hls.headless");
    }

    @Test
    @Timeout(180)
    void mirrorTearsActiveHls() throws Exception {
        Path hlsDir = Files.createTempDirectory("airplay-gst-hls-tear-");
        PlaybackLifecycleHarness.mirrorTearsActiveHls(
                probe(new GstPlayer()), hlsDir, "airplay.gst.hls.headless");
    }

    @Test
    @Timeout(180)
    void segmentedHlsClockTracksWall() throws Exception {
        Path hlsDir = Files.createTempDirectory("airplay-gst-hls-seg-");
        PlaybackLifecycleHarness.segmentedHlsClockTracksWall(probe(new GstPlayer()), hlsDir);
    }

    @Test
    @Timeout(180)
    void hlsPauseResumeSeekThenBackToMirror() throws Exception {
        assumeTrue(PlaybackFixture.ffmpegAvailable(), "ffmpeg needed to build HLS fixture");
        Path hlsDir = Files.createTempDirectory("airplay-gst-hls-");
        GstPlayer player = new GstPlayer();
        CountDownLatch presentedLatch = new CountDownLatch(1);
        player.setObserver(new Playback.Observer() {
            @Override
            public void onEnded() {
            }

            @Override
            public void onPresented() {
                presentedLatch.countDown();
            }
        });

        try {
            player.onVideoFormat(new VideoStreamInfo("pre-hls"));
            PlaybackFixture.playVideo(player, PlaybackFixture.WATCH_FRAMES);
            assertTrue(player.isVideoPipelinePlaying());
            player.onVideoSrcDisconnect();
            player.onPresentationEnded();

            // Long enough that pause/seek finish before ENDLIST. Feed .ts (same playbin path);
            // local m3u8 demux is flaky for first-picture probes on some Linux runners.
            PlaybackFixture.HlsFixture hls = PlaybackFixture.generateHlsPlaylist(hlsDir, 20);
            player.onPlaylist(hls.mediaUri());
            player.onPlaylistContent(hls.playlistUri(),
                    "#EXTM3U\n#EXTINF:20.0,\nsmoke.ts\n#EXT-X-ENDLIST\n");

            boolean presented = presentedLatch.await(20, TimeUnit.SECONDS);
            PlaybackFixture.awaitTrue(player::isHlsActive, 15_000, "HLS never became active");
            PlaybackFixture.awaitPosition(() -> player.info().position(), 3.0, 25_000);
            assertTrue(presented, "HLS never showed a picture");
            assertTrue(player.info().position() >= 3.0, "HLS clock did not advance");

            double beforePause = player.info().position();
            assertTrue(presented, "HLS never showed a picture");
            assertTrue(beforePause >= 3.0 && beforePause < 10.0,
                    "clock must be mid-item before pause, got " + beforePause);
            player.onPause();
            Thread.sleep(2_000);
            double duringPause = player.info().position();
            assertTrue(Math.abs(duringPause - beforePause) < 0.5,
                    "position should hold while paused: " + beforePause + " -> " + duringPause);

            player.onResume();
            PlaybackFixture.awaitPosition(() -> player.info().position(), duringPause + 0.25, 15_000);

            player.onSeek(3.0);
            PlaybackFixture.awaitNear(() -> player.info().position(), 3.0, 2.0, 20_000);

            player.onPlaylistRemoved();
            PlaybackFixture.awaitTrue(() -> !player.isHlsActive(), 10_000, "HLS still active after remove");
            Thread.sleep(300);

            player.onVideoFormat(new VideoStreamInfo("post-hls"));
            PlaybackFixture.playVideo(player, PlaybackFixture.WATCH_FRAMES);
            assertTrue(player.isVideoPipelinePlaying(), "mirror did not restart after HLS");
        } finally {
            player.onPlaylistRemoved();
            player.onVideoSrcDisconnect();
            player.onPresentationEnded();
            PlaybackLifecycleHarness.deleteQuietly(hlsDir);
        }
    }

    @Test
    @Timeout(20)
    void briefMirrorDisconnectDuringHoldKeepsTheHoldTimer() throws Exception {
        System.setProperty("airplay.gst.appsink", "true");
        System.setProperty("airplay.gst.hls.headless", "true");
        GstPlayer player = new GstPlayer();
        try {
            player.onPlaylist("http://127.0.0.1:9/missing.m3u8");
            assertTrue(player.isHlsActive());
            player.onPlaylistRemoved();
            player.onVideoFormat(new VideoStreamInfo("brief-mirror"));
            player.onVideoSrcDisconnect();
            Thread.sleep(400);
            assertTrue(player.isHlsActive(), "hold must survive a brief mirror disconnect");
            PlaybackFixture.awaitTrue(() -> !player.isHlsActive(), 5_000,
                    "hold must clear when nothing follows the brief mirror");
        } finally {
            player.onPresentationEnded();
        }
    }

    @Test
    @Timeout(20)
    void nextPlaylistCancelsTheHold() throws Exception {
        System.setProperty("airplay.gst.appsink", "true");
        System.setProperty("airplay.gst.hls.headless", "true");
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

    private static PlaybackLifecycleHarness.Probe probe(GstPlayer player) {
        return new PlaybackLifecycleHarness.Probe() {
            @Override
            public Playback player() {
                return player;
            }

            @Override
            public BooleanSupplier videoAlive() {
                return player::isVideoPipelinePlaying;
            }

            @Override
            public BooleanSupplier audioAlive() {
                return player::isAudioPipelinePlaying;
            }

            @Override
            public BooleanSupplier hlsActive() {
                return player::isHlsActive;
            }

            @Override
            public DoubleSupplier position() {
                return () -> player.info().position();
            }
        };
    }

    private static boolean forceAppsink() {
        return Boolean.parseBoolean(System.getProperty("airplay.gst.appsink", "false"))
                || Boolean.parseBoolean(System.getenv().getOrDefault("AIRPLAY_GST_APPSINK", "false"));
    }
}
