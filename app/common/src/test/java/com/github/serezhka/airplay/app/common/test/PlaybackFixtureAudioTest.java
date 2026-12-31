package com.github.serezhka.airplay.app.common.test;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PlaybackFixtureAudioTest {

    @Test
    void aacLcFixtureSplitsIntoCompleteAdtsFrames() {
        byte[] blob = PlaybackFixture.aacLcAdts();
        List<byte[]> frames = PlaybackFixture.aacLcAdtsFrames();
        assertTrue(frames.size() > 100, "expected a multi-second AAC-LC fixture, frames=" + frames.size());
        int total = 0;
        for (byte[] frame : frames) {
            assertTrue(frame.length >= 7, "short ADTS frame");
            assertEquals((byte) 0xFF, frame[0]);
            assertEquals(0xF0, frame[1] & 0xF0);
            total += frame.length;
        }
        assertEquals(blob.length, total);
        List<byte[]> raw = PlaybackFixture.aacLcRawFrames();
        assertEquals(frames.size(), raw.size());
        assertTrue(raw.get(0).length < frames.get(0).length);
    }

    @Test
    void alacAndEldFixturesHaveSeveralSecondsOfFrames() {
        assertTrue(PlaybackFixture.alacFrames().size() >= 40, "ALAC fixture too short");
        assertTrue(PlaybackFixture.aacEldFrames().size() >= 400, "AAC-ELD fixture too short");
    }
}
