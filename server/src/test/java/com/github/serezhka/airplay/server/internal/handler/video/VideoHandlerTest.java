package com.github.serezhka.airplay.server.internal.handler.video;

import com.github.serezhka.airplay.protocol.media.AudioStreamInfo;
import com.github.serezhka.airplay.protocol.media.VideoStreamInfo;
import com.github.serezhka.airplay.server.Playback;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

class VideoHandlerTest {

    @Test
    void currentMirrorSocketCloseHidesPicture() {
        AtomicInteger hides = new AtomicInteger();
        VideoHandler handler = new VideoHandler(null, playback(hides), 2, () -> 2);
        EmbeddedChannel channel = new EmbeddedChannel(handler);
        channel.close();
        assertEquals(1, hides.get());
    }

    @Test
    void staleMirrorSocketCloseLeavesCurrentPicture() {
        AtomicInteger hides = new AtomicInteger();
        VideoHandler handler = new VideoHandler(null, playback(hides), 1, () -> 2);
        EmbeddedChannel channel = new EmbeddedChannel(handler);
        channel.close();
        assertEquals(0, hides.get());
    }

    @Test
    void stoppedServerCloseDoesNotHidePicture() {
        AtomicInteger hides = new AtomicInteger();
        VideoHandler handler = new VideoHandler(null, playback(hides), 2, () -> 2, () -> false);
        EmbeddedChannel channel = new EmbeddedChannel(handler);
        channel.close();
        assertEquals(0, hides.get());
    }

    private static Playback playback(AtomicInteger hides) {
        return new Playback() {
            @Override
            public void onVideoFormat(VideoStreamInfo videoStreamInfo) {
            }

            @Override
            public void onVideo(byte[] bytes) {
            }

            @Override
            public void onVideoSrcDisconnect() {
                hides.incrementAndGet();
            }

            @Override
            public void onAudioFormat(AudioStreamInfo audioStreamInfo) {
            }

            @Override
            public void onAudio(byte[] bytes) {
            }

            @Override
            public void onAudioSrcDisconnect() {
            }
        };
    }
}
