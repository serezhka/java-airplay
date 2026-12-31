package com.github.serezhka.airplay.app.common.test;

import com.github.serezhka.airplay.app.common.handoff.PictureHandoff;
import com.github.serezhka.airplay.protocol.media.VideoStreamInfo;
import com.github.serezhka.airplay.server.Playback;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.DoubleSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Shared must-have lifecycle scenarios for production {@link Playback} players.
 * Timeline: {@code app/common/src/testFixtures/docs/playback-lifecycle.md}.
 */
public final class PlaybackLifecycleHarness {

    /** Probe hooks that differ between GStreamer and FFmpeg sinks. */
    public interface Probe {
        Playback player();

        BooleanSupplier videoAlive();

        BooleanSupplier audioAlive();

        BooleanSupplier hlsActive();

        /**
         * Last HLS frame is still on screen after remove/disconnect. MSE marks HLS
         * inactive immediately and keeps a hold canvas, so this is not {@link #hlsActive()}.
         */
        default BooleanSupplier holding() {
            return hlsActive();
        }

        DoubleSupplier position();

        /**
         * True once a decoded picture is on screen. MSE {@code isMirrorActive} is true
         * during the hold, so remirror checks must wait for this, not the armed flag.
         */
        default BooleanSupplier pictureReady() {
            return videoAlive();
        }

        /** Mirror NALs are buffered while the HLS hold stays up. */
        default BooleanSupplier mirrorDeferred() {
            return () -> false;
        }

        /** MSE waits for Chromium; native players no-op. */
        default void awaitReady() throws InterruptedException {
        }

        /** URI/path argument {@link Playback#onPlaylist(String)} accepts on this OS. */
        default String playlistArg(PlaybackFixture.HlsFixture hls) {
            return hls.mediaUri();
        }

        /** Multi-segment media playlist URI/path for this OS. */
        default String segmentedPlaylistArg(PlaybackFixture.HlsFixture hls) {
            return hls.playlistUri();
        }
    }

    /** Case E — audio-only (Music) then disconnect. */
    public static void audioOnlyThenDisconnect(Probe probe) throws Exception {
        Playback player = probe.player();
        try {
            player.onAudioFormat(PlaybackFixture.aacLcStreamInfo());
            player.onVolume(0.55);
            assertEquals(0.55, player.volume(), 1e-6);
            PlaybackFixture.playAacLc(player);
            assertTrue(probe.audioAlive().getAsBoolean(), "audio sink never became alive");
        } finally {
            player.onAudioSrcDisconnect();
            player.onPresentationEnded();
        }
        assertFalse(probe.audioAlive().getAsBoolean(), "audio still alive after disconnect");
    }

    /** Case K — ALAC audio-only (Music / speaker) then disconnect. */
    public static void alacOnlyThenDisconnect(Probe probe) throws Exception {
        audioCodecOnlyThenDisconnect(probe, PlaybackFixture.alacStreamInfo(), () -> {
            try {
                PlaybackFixture.playAlac(probe.player());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        });
    }

    /** Case L — AAC-ELD audio-only then disconnect. */
    public static void aacEldOnlyThenDisconnect(Probe probe) throws Exception {
        audioCodecOnlyThenDisconnect(probe, PlaybackFixture.aacEldStreamInfo(), () -> {
            try {
                PlaybackFixture.playAacEld(probe.player());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        });
    }

    private static void audioCodecOnlyThenDisconnect(
            Probe probe, com.github.serezhka.airplay.protocol.media.AudioStreamInfo format, Runnable feed)
            throws Exception {
        Playback player = probe.player();
        try {
            player.onAudioFormat(format);
            player.onVolume(0.6);
            feed.run();
            assertTrue(probe.audioAlive().getAsBoolean(),
                    "audio sink never alive for " + format.getCompressionType());
        } finally {
            player.onAudioSrcDisconnect();
            player.onPresentationEnded();
        }
        assertFalse(probe.audioAlive().getAsBoolean(), "audio still alive after disconnect");
    }

    /** Case F — drop audio mid-mirror, reconnect AAC-LC, picture stays up. */
    public static void audioReconnectWhileMirroring(Probe probe) throws Exception {
        Playback player = probe.player();
        try {
            player.onVideoFormat(new VideoStreamInfo("audio-reconnect"));
            player.onAudioFormat(PlaybackFixture.aacLcStreamInfo());

            Thread video = feedVideoAsync(player, PlaybackFixture.WATCH_FRAMES, "av-reconnect-video");
            PlaybackFixture.playAacLc(player);
            assertTrue(probe.videoAlive().getAsBoolean(), "video died while first audio burst ran");
            assertTrue(probe.audioAlive().getAsBoolean(), "first audio sink never alive");

            player.onAudioSrcDisconnect();
            assertFalse(probe.audioAlive().getAsBoolean(), "audio still alive after disconnect");
            assertTrue(probe.videoAlive().getAsBoolean(), "video died when audio disconnected");

            player.onAudioFormat(PlaybackFixture.aacLcStreamInfo());
            PlaybackFixture.playAacLc(player);
            assertTrue(probe.audioAlive().getAsBoolean(), "audio did not restart after reconnect");
            assertTrue(probe.videoAlive().getAsBoolean(), "video died during audio reconnect");
            video.join(15_000);
        } finally {
            player.onAudioSrcDisconnect();
            player.onVideoSrcDisconnect();
            player.onPresentationEnded();
        }
        assertFalse(probe.audioAlive().getAsBoolean());
        assertFalse(probe.videoAlive().getAsBoolean());
    }

    /** Case G — volume clamp to [0, 1]. */
    public static void volumeClamp(Probe probe) {
        Playback player = probe.player();
        player.onVolume(-0.5);
        assertEquals(0.0, player.volume(), 1e-6);
        player.onVolume(1.5);
        assertEquals(1.0, player.volume(), 1e-6);
        player.onVolume(0.25);
        assertEquals(0.25, player.volume(), 1e-6);
    }

    /** Case H — double disconnect must not throw / leave sinks resurrected. */
    public static void idempotentDoubleDisconnect(Probe probe) throws Exception {
        Playback player = probe.player();
        player.onVideoFormat(new VideoStreamInfo("double-disconnect"));
        player.onAudioFormat(PlaybackFixture.aacLcStreamInfo());
        PlaybackFixture.playVideo(player, PlaybackFixture.WATCH_FRAMES);
        player.onVideoSrcDisconnect();
        player.onVideoSrcDisconnect();
        player.onAudioSrcDisconnect();
        player.onAudioSrcDisconnect();
        player.onPresentationEnded();
        assertFalse(probe.videoAlive().getAsBoolean());
        assertFalse(probe.audioAlive().getAsBoolean());
    }

    /**
     * Case I — HLS volume while playing, stop mid-item, return to mirror.
     * Shorter than Case D (no pause/seek).
     */
    public static void hlsVolumeStopMidPlayThenMirror(Probe probe, Path hlsDir, String headlessProperty)
            throws Exception {
        assumeTrue(PlaybackFixture.ffmpegAvailable(), "ffmpeg needed to build HLS fixture");
        Playback player = probe.player();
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
            PlaybackFixture.HlsFixture hls = PlaybackFixture.generateHlsPlaylist(hlsDir, 15);
            player.onPlaylist(probe.playlistArg(hls));
            player.onPlaylistContent(hls.playlistUri(),
                    "#EXTM3U\n#EXTINF:15.0,\nsmoke.ts\n#EXT-X-ENDLIST\n");

            boolean presented = presentedLatch.await(20, TimeUnit.SECONDS);
            PlaybackFixture.awaitTrue(probe.hlsActive(), 10_000, "HLS never became active");
            PlaybackFixture.awaitPosition(probe.position(), 3.0, 25_000);
            assertTrue(presented, "HLS never showed a picture");
            assertTrue(probe.position().getAsDouble() >= 3.0,
                    "HLS clock did not advance");

            player.onVolume(0.2);
            assertEquals(0.2, player.volume(), 1e-6);
            player.onVolume(1.0);
            assertEquals(1.0, player.volume(), 1e-6);

            player.onPlaylistRemoved();
            PlaybackFixture.awaitTrue(() -> !probe.hlsActive().getAsBoolean(), 10_000,
                    "HLS still active after remove");
            assertEquals(0.0, player.info().position(), 0.01);
            assertEquals(0.0, player.info().duration(), 0.01);

            remirrorAndRequirePicture(probe, "post-hls-midstop");
        } finally {
            player.onPlaylistRemoved();
            player.onVideoSrcDisconnect();
            player.onPresentationEnded();
            deleteQuietly(hlsDir);
        }
    }

    /**
     * Case K — multi-segment VOD HLS (phone video item). The reported clock must
     * follow wall time; a stuck timeline is the sender/receiver desync.
     */
    public static void segmentedHlsClockTracksWall(Probe probe, Path hlsDir) throws Exception {
        assumeTrue(PlaybackFixture.ffmpegAvailable(), "ffmpeg needed to build HLS fixture");
        Playback player = probe.player();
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
            PlaybackFixture.HlsFixture hls = PlaybackFixture.generateSegmentedHlsPlaylist(hlsDir, 16);
            String playlistBody = Files.readString(Path.of(java.net.URI.create(hls.playlistUri())));
            player.onPlaylist(probe.segmentedPlaylistArg(hls));
            player.onPlaylistContent(hls.playlistUri(), playlistBody);

            boolean presented = presentedLatch.await(25, TimeUnit.SECONDS);
            PlaybackFixture.awaitTrue(probe.hlsActive(), 15_000, "segmented HLS never became active");
            assertTrue(presented, "segmented HLS never showed a picture");
            PlaybackFixture.awaitPosition(probe.position(), 2.0, 25_000);

            double duration = player.info().duration();
            assertTrue(duration >= 15.0 && duration <= 18.0,
                    "segmented HLS duration should match the playlist, got " + duration);

            double t0 = probe.position().getAsDouble();
            long wall0 = System.nanoTime();
            Thread.sleep(4_000);
            double t1 = probe.position().getAsDouble();
            double wall = (System.nanoTime() - wall0) / 1_000_000_000.0;
            assertTrue(t1 + 0.05 >= t0,
                    "HLS clock walked backward: " + t0 + " -> " + t1);
            assertTrue(t1 >= t0 + 2.0,
                    "HLS clock stuck or lagged: " + t0 + " -> " + t1 + " over " + wall + "s");
            assertTrue((t1 - t0) > wall * 0.45,
                    "HLS clock drifted from wall time: media " + (t1 - t0) + "s vs wall " + wall + "s");
            assertEquals(1.0, player.info().rate(), 0.001);
        } finally {
            player.onPlaylistRemoved();
            player.onVideoSrcDisconnect();
            player.onPresentationEnded();
            deleteQuietly(hlsDir);
        }
    }

    /**
     * Case L — YouTube app closes, then the phone remirrors. NALs that arrived
     * during the hold must still decode after commit; later P-frames alone are
     * not enough, and {@code isMirrorActive} is not a picture.
     */
    public static void hlsClientCloseThenRemirror(Probe probe, Path hlsDir) throws Exception {
        hlsStopThenRemirror(probe, hlsDir, true);
    }

    /**
     * Case M — in-app YouTube close ({@code playlistRemove} / {@code /stop}), then remirror
     * on the same AirPlay session.
     */
    public static void hlsPlaylistRemoveThenRemirror(Probe probe, Path hlsDir) throws Exception {
        hlsStopThenRemirror(probe, hlsDir, false);
    }

    /**
     * Case N — YouTube ad → content: playlistRemove, brief mirror flash, next playlist.
     * The next item must take the screen; the brief mirror must not stick.
     */
    public static void hlsItemChangeIgnoresBriefMirror(Probe probe, Path hlsDir) throws Exception {
        assumeTrue(PlaybackFixture.ffmpegAvailable(), "ffmpeg needed to build HLS fixture");
        Playback player = probe.player();
        try {
            startMirrorBurst(probe, "pre-item-change");
            startHlsAndAwaitPicture(probe, hlsDir.resolve("ad"), 8);

            player.onPlaylistRemoved();
            player.onVideoFormat(new VideoStreamInfo("item-change-flash"));
            PlaybackFixture.playVideo(player, 8);
            player.onVideoSrcDisconnect();

            CountDownLatch presented = watchPresented(player);
            PlaybackFixture.HlsFixture next = PlaybackFixture.generateHlsPlaylist(hlsDir.resolve("main"), 8);
            player.onPlaylist(probe.playlistArg(next));
            probe.awaitReady();
            player.onPlaylistContent(next.playlistUri(),
                    "#EXTM3U\n#EXTINF:8.0,\nsmoke.ts\n#EXT-X-ENDLIST\n");
            PlaybackFixture.awaitTrue(probe.hlsActive(), 15_000, "next item never became active");
            assertTrue(presented.await(45, TimeUnit.SECONDS), "next item never showed a picture");
            Thread.sleep(PictureHandoff.MIRROR_GRACE_MS + 400);
            assertTrue(probe.hlsActive().getAsBoolean(), "brief mirror stole the next item");
            assertFalse(probe.mirrorDeferred().getAsBoolean(),
                    "deferred mirror survived the next playlist");
        } finally {
            player.onPlaylistRemoved();
            player.onVideoSrcDisconnect();
            player.onPresentationEnded();
            deleteQuietly(hlsDir);
        }
    }

    /**
     * Case O — rapid next/prev: three items in a row. Each must present; the hold
     * must not stick between them.
     */
    public static void rapidHlsItemSwitch(Probe probe, Path hlsDir) throws Exception {
        assumeTrue(PlaybackFixture.ffmpegAvailable(), "ffmpeg needed to build HLS fixture");
        Playback player = probe.player();
        try {
            for (int i = 0; i < 3; i++) {
                startHlsAndAwaitPicture(probe, hlsDir.resolve("item-" + i), 8);
                if (i < 2) {
                    player.onPlaylistRemoved();
                }
            }
            assertTrue(probe.hlsActive().getAsBoolean(), "last item died during rapid switch");
        } finally {
            player.onPlaylistRemoved();
            player.onVideoSrcDisconnect();
            player.onPresentationEnded();
            deleteQuietly(hlsDir);
        }
    }

    /**
     * Case P — YouTube closes and the phone does not remirror. The hold must
     * clear; a stuck last frame is the frozen-TV bug.
     */
    public static void hlsCloseWithoutRemirrorClearsHold(Probe probe, Path hlsDir) throws Exception {
        assumeTrue(PlaybackFixture.ffmpegAvailable(), "ffmpeg needed to build HLS fixture");
        Playback player = probe.player();
        try {
            startHlsAndAwaitPicture(probe, hlsDir, 8);
            player.onHlsClientDisconnected();
            PlaybackFixture.awaitTrue(() -> !probe.holding().getAsBoolean()
                            && !probe.hlsActive().getAsBoolean(), 8_000,
                    "hold never cleared after YouTube closed with no remirror");
            assertFalse(probe.videoAlive().getAsBoolean(), "mirror appeared with no remirror SETUP");
        } finally {
            player.onPlaylistRemoved();
            player.onVideoSrcDisconnect();
            player.onPresentationEnded();
            deleteQuietly(hlsDir);
        }
    }

    /**
     * Case Q — the user opens and closes YouTube twice on one session.
     */
    public static void youtubeCycleTwice(Probe probe, Path hlsDir) throws Exception {
        assumeTrue(PlaybackFixture.ffmpegAvailable(), "ffmpeg needed to build HLS fixture");
        Playback player = probe.player();
        try {
            startMirrorBurst(probe, "cycle-0");
            for (int i = 0; i < 2; i++) {
                startHlsAndAwaitPicture(probe, hlsDir.resolve("cycle-" + i), 8);
                if (i == 0) {
                    player.onHlsClientDisconnected();
                } else {
                    player.onPlaylistRemoved();
                }
                remirrorAndRequirePicture(probe, "cycle-remirror-" + i);
                player.onVideoSrcDisconnect();
            }
        } finally {
            player.onPlaylistRemoved();
            player.onVideoSrcDisconnect();
            player.onPresentationEnded();
            deleteQuietly(hlsDir);
        }
    }

    /**
     * Case R — screen mirror, then Music, then mirror again.
     */
    public static void mirrorThenMusicThenMirror(Probe probe) throws Exception {
        Playback player = probe.player();
        try {
            startMirrorBurst(probe, "pre-music");
            player.onVideoSrcDisconnect();
            player.onAudioFormat(PlaybackFixture.aacLcStreamInfo());
            PlaybackFixture.playAacLc(player);
            assertTrue(probe.audioAlive().getAsBoolean(), "Music never started after mirror");
            player.onAudioSrcDisconnect();
            remirrorAndRequirePicture(probe, "post-music");
        } finally {
            player.onAudioSrcDisconnect();
            player.onVideoSrcDisconnect();
            player.onPresentationEnded();
        }
    }

    /**
     * Case S — YouTube closes, Music plays, then the phone remirrors.
     */
    public static void hlsThenMusicThenMirror(Probe probe, Path hlsDir) throws Exception {
        assumeTrue(PlaybackFixture.ffmpegAvailable(), "ffmpeg needed to build HLS fixture");
        Playback player = probe.player();
        try {
            startHlsAndAwaitPicture(probe, hlsDir, 8);
            player.onPlaylistRemoved();
            PlaybackFixture.awaitTrue(() -> !probe.holding().getAsBoolean()
                            && !probe.hlsActive().getAsBoolean(), 8_000,
                    "HLS hold never cleared before Music");
            player.onAudioFormat(PlaybackFixture.alacStreamInfo());
            PlaybackFixture.playAlac(player);
            assertTrue(probe.audioAlive().getAsBoolean(), "Music never started after YouTube");
            player.onAudioSrcDisconnect();
            remirrorAndRequirePicture(probe, "post-hls-music");
        } finally {
            player.onAudioSrcDisconnect();
            player.onPlaylistRemoved();
            player.onVideoSrcDisconnect();
            player.onPresentationEnded();
            deleteQuietly(hlsDir);
        }
    }

    /**
     * Case T — pause and seek, then close the item and remirror. The held frame
     * must still yield a live picture.
     */
    public static void hlsPauseSeekThenRemirror(Probe probe, Path hlsDir) throws Exception {
        assumeTrue(PlaybackFixture.ffmpegAvailable(), "ffmpeg needed to build HLS fixture");
        Playback player = probe.player();
        try {
            startHlsAndAwaitPicture(probe, hlsDir, 16);
            PlaybackFixture.awaitPosition(probe.position(), 1.0, 20_000);
            player.onPause();
            Thread.sleep(700);
            player.onResume();
            player.onSeek(2.0);
            PlaybackFixture.awaitNear(probe.position(), 2.0, 2.5, 15_000);
            player.onPlaylistRemoved();
            remirrorAndRequirePicture(probe, "post-pause-seek");
        } finally {
            player.onPlaylistRemoved();
            player.onVideoSrcDisconnect();
            player.onPresentationEnded();
            deleteQuietly(hlsDir);
        }
    }

    /** Hold-only: next playlist during the hold replaces the item in place. */
    public static void nextPlaylistCancelsTheHold(Probe probe) throws Exception {
        Playback player = probe.player();
        try {
            player.onPlaylist("http://127.0.0.1:9/missing-a.m3u8");
            assertTrue(probe.hlsActive().getAsBoolean(), "first missing playlist never armed HLS");
            player.onPlaylistRemoved();
            player.onPlaylist("http://127.0.0.1:9/missing-b.m3u8");
            Thread.sleep(PictureHandoff.HOLD_MS + 400);
            assertTrue(probe.hlsActive().getAsBoolean(), "the next item must replace the held window");
            assertFalse(probe.holding().getAsBoolean(), "hold stayed up after the next playlist");
        } finally {
            player.onPresentationEnded();
        }
    }

    /** Hold-only: brief mirror disconnect during the hold must not cancel the hold timer. */
    public static void briefMirrorDisconnectDuringHoldKeepsTheHoldTimer(Probe probe) throws Exception {
        Playback player = probe.player();
        try {
            player.onPlaylist("http://127.0.0.1:9/missing.m3u8");
            assertTrue(probe.hlsActive().getAsBoolean(), "missing playlist never armed HLS");
            player.onPlaylistRemoved();
            assertTrue(probe.holding().getAsBoolean(), "remove must hold the last frame");
            player.onVideoFormat(new VideoStreamInfo("brief-mirror"));
            player.onVideoSrcDisconnect();
            Thread.sleep(400);
            assertTrue(probe.holding().getAsBoolean(),
                    "brief mirror disconnect must leave the hold in place");
            PlaybackFixture.awaitTrue(() -> !probe.holding().getAsBoolean()
                            && !probe.hlsActive().getAsBoolean()
                            && !probe.videoAlive().getAsBoolean(), 8_000,
                    "hold must clear when nothing follows the brief mirror");
        } finally {
            player.onPresentationEnded();
        }
    }

    /** Hold-only: playlistRemove with nothing after it clears the picture. */
    public static void holdClearsWhenNothingFollows(Probe probe) throws Exception {
        Playback player = probe.player();
        try {
            player.onPlaylist("http://127.0.0.1:9/missing.m3u8");
            player.onPlaylistRemoved();
            Thread.sleep(400);
            assertTrue(probe.holding().getAsBoolean(), "hold must outlast a short gap between items");
            PlaybackFixture.awaitTrue(() -> !probe.holding().getAsBoolean()
                            && !probe.hlsActive().getAsBoolean(), 8_000,
                    "hold must close the window when nothing follows");
        } finally {
            player.onPresentationEnded();
        }
    }

    /**
     * Case J — starting mirror while HLS is active must tear the playlist sink
     * (shared display / GPU).
     */
    public static void mirrorTearsActiveHls(Probe probe, Path hlsDir, String headlessProperty)
            throws Exception {
        assumeTrue(PlaybackFixture.ffmpegAvailable(), "ffmpeg needed to build HLS fixture");
        Playback player = probe.player();
        try {
            PlaybackFixture.HlsFixture hls = PlaybackFixture.generateHlsPlaylist(hlsDir, 12);
            player.onPlaylist(probe.playlistArg(hls));
            player.onPlaylistContent(hls.playlistUri(),
                    "#EXTM3U\n#EXTINF:12.0,\nsmoke.ts\n#EXT-X-ENDLIST\n");
            PlaybackFixture.awaitTrue(probe.hlsActive(), 10_000, "HLS never became active");
            PlaybackFixture.awaitPosition(probe.position(), 3.0, 25_000);

            player.onVideoFormat(new VideoStreamInfo("tear-hls"));
            probe.awaitReady();
            PlaybackFixture.awaitTrue(() -> !probe.hlsActive().getAsBoolean(), 10_000,
                    "HLS still active after onVideoFormat");
            PlaybackFixture.playVideoForMillis(player, PictureHandoff.MIRROR_GRACE_MS + 500);
            PlaybackFixture.awaitTrue(() -> probe.videoAlive().getAsBoolean()
                            && !probe.mirrorDeferred().getAsBoolean(), 10_000,
                    "mirror never committed after tearing HLS");
            PlaybackFixture.playVideoDeltasOnly(player, 45);
            PlaybackFixture.awaitTrue(probe.pictureReady(), 10_000,
                    "mirror never showed a picture after tearing HLS");
        } finally {
            player.onPlaylistRemoved();
            player.onVideoSrcDisconnect();
            player.onPresentationEnded();
            deleteQuietly(hlsDir);
        }
    }

    /** Native path on Windows; {@code file:} URI elsewhere (ffplay). */
    public static String ffplayMediaArg(String mediaUri) {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (!os.contains("win")) {
            return mediaUri;
        }
        try {
            return Path.of(URI.create(mediaUri)).toAbsolutePath().toString();
        } catch (Exception e) {
            return mediaUri;
        }
    }

    public static void deleteQuietly(Path dir) {
        try {
            if (dir == null || !Files.exists(dir)) {
                return;
            }
            try (var walk = Files.walk(dir)) {
                walk.sorted((a, b) -> b.getNameCount() - a.getNameCount()).forEach(p -> {
                    try {
                        Files.deleteIfExists(p);
                    } catch (Exception ignored) {
                    }
                });
            }
        } catch (Exception ignored) {
        }
    }

    private static void hlsStopThenRemirror(Probe probe, Path hlsDir, boolean clientGone)
            throws Exception {
        assumeTrue(PlaybackFixture.ffmpegAvailable(), "ffmpeg needed to build HLS fixture");
        Playback player = probe.player();
        try {
            startMirrorBurst(probe, clientGone ? "pre-youtube-close" : "pre-youtube-stop");
            startHlsAndAwaitPicture(probe, hlsDir, 8);
            if (clientGone) {
                player.onHlsClientDisconnected();
            } else {
                player.onPlaylistRemoved();
            }
            remirrorAndRequirePicture(probe, clientGone ? "post-youtube-close" : "post-youtube-stop");
        } finally {
            player.onVideoSrcDisconnect();
            player.onPresentationEnded();
            deleteQuietly(hlsDir);
        }
    }

    private static void startMirrorBurst(Probe probe, String id) throws Exception {
        Playback player = probe.player();
        player.onVideoFormat(new VideoStreamInfo(id));
        probe.awaitReady();
        PlaybackFixture.playVideo(player, 24);
        assertTrue(probe.videoAlive().getAsBoolean(), "mirror never started for " + id);
        player.onVideoSrcDisconnect();
    }

    private static void startHlsAndAwaitPicture(Probe probe, Path hlsDir, int seconds) throws Exception {
        Files.createDirectories(hlsDir);
        Playback player = probe.player();
        CountDownLatch presented = watchPresented(player);
        PlaybackFixture.HlsFixture hls = PlaybackFixture.generateHlsPlaylist(hlsDir, seconds);
        player.onPlaylist(probe.playlistArg(hls));
        // MSE starts Chromium on the first playlist. Windows cold-start can miss a 20 s picture wait.
        probe.awaitReady();
        player.onPlaylistContent(hls.playlistUri(),
                "#EXTM3U\n#EXTINF:" + seconds + ".0,\nsmoke.ts\n#EXT-X-ENDLIST\n");
        PlaybackFixture.awaitTrue(probe.hlsActive(), 15_000, "HLS never became active");
        assertTrue(presented.await(45, TimeUnit.SECONDS), "HLS never showed a picture");
    }

    /**
     * Remirror during the HLS hold: feed a GOP while deferred, then only P-frames.
     * A wiped parameter set leaves the held frame up even if mirror looks armed.
     */
    private static void remirrorAndRequirePicture(Probe probe, String id) throws Exception {
        Playback player = probe.player();
        player.onVideoFormat(new VideoStreamInfo(id));
        probe.awaitReady();
        PlaybackFixture.playVideoForMillis(player, PictureHandoff.MIRROR_GRACE_MS + 500);
        PlaybackFixture.awaitTrue(() -> probe.videoAlive().getAsBoolean()
                        && !probe.mirrorDeferred().getAsBoolean(), 10_000,
                "mirror never committed after " + id);
        PlaybackFixture.playVideoDeltasOnly(player, 45);
        PlaybackFixture.awaitTrue(probe.pictureReady(), 10_000,
                "mirror never showed a picture after " + id);
        PlaybackFixture.awaitTrue(() -> !probe.hlsActive().getAsBoolean(), 10_000,
                "HLS still active after remirror " + id);
    }

    private static CountDownLatch watchPresented(Playback player) {
        CountDownLatch presented = new CountDownLatch(1);
        player.setObserver(new Playback.Observer() {
            @Override
            public void onEnded() {
            }

            @Override
            public void onPresented() {
                presented.countDown();
            }
        });
        return presented;
    }

    private static Thread feedVideoAsync(Playback player, int frames, String name) {
        Thread video = new Thread(() -> {
            try {
                PlaybackFixture.playVideo(player, frames);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, name);
        video.start();
        return video;
    }

    private PlaybackLifecycleHarness() {
    }
}
