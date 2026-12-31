package com.github.serezhka.airplay.app.ffmpeg;

import com.github.serezhka.airplay.app.common.harness.PlaybackBench;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

@Tag("bench")
class FfmpegBenchTest {

    @Test
    @Timeout(value = 10, unit = TimeUnit.MINUTES)
    void fiveMinutePlayerBench() throws Exception {
        assumeTrue(PlaybackBench.onPath("ffplay"), "ffplay not on PATH");
        FFmpegPlayer player = new FFmpegPlayer(30);
        try {
            PlaybackBench.run("ffmpeg", player, player::videoProcessPid);
        } finally {
            player.onAudioSrcDisconnect();
            player.onVideoSrcDisconnect();
            player.onPresentationEnded();
        }
    }
}
