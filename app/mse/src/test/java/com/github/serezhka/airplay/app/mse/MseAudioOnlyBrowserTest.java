package com.github.serezhka.airplay.app.mse;

import com.github.serezhka.airplay.app.common.test.PlaybackFixture;
import com.github.serezhka.airplay.protocol.media.VideoStreamInfo;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Music alone must not open a fullscreen Chromium window. Mirror / HLS still do.
 */
class MseAudioOnlyBrowserTest {

    @Test
    @Timeout(45)
    void audioOnlyStartsHeadlessThenVideoSwitchesToHeaded() throws Exception {
        Assumptions.assumeFalse(
                Boolean.parseBoolean(System.getProperty("airplay.mse.headless", "false")),
                "CI already forces headless Chromium");
        try (MsePlayer player = new MsePlayer(30)) {
            Assumptions.assumeTrue(player.isBrowserAlive() || browserLikelyPresent(),
                    "Chromium/Chrome required");
            player.preparePresentation();
            Thread.sleep(300);
            assertFalse(player.isBrowserAlive(), "pair-verify must not open Chromium before the mode is known");

            player.onAudioFormat(PlaybackFixture.alacStreamInfo());
            waitUntil(player::isBrowserAlive, 15_000);
            assertTrue(player.isBrowserAlive(), "audio-only still needs Chromium to decode");
            assertTrue(player.isBrowserHeadless(), "audio-only Chromium must stay headless");

            player.onVideoFormat(new VideoStreamInfo("audio-then-mirror"));
            waitUntil(() -> player.isBrowserAlive() && !player.isBrowserHeadless(), 15_000);
            assertTrue(player.isBrowserAlive());
            assertFalse(player.isBrowserHeadless(), "mirror must reopen a headed fullscreen window");
        }
    }

    private static boolean browserLikelyPresent() {
        return MseBrowsers.resolveForPlayback() != null;
    }

    private static void waitUntil(Check check, long timeoutMs) throws InterruptedException {
        long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
        while (System.nanoTime() < deadline) {
            if (check.ok()) {
                return;
            }
            Thread.sleep(50);
        }
    }

    @FunctionalInterface
    private interface Check {
        boolean ok();
    }
}
