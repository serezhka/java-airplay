package com.github.serezhka.airplay.app.common.hls;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HlsPlaybackClockTest {

    @Test
    void clockStaysAtStartUntilTheFirstPicture() throws Exception {
        HlsPlaybackClock clock = new HlsPlaybackClock();
        clock.start(0);
        Thread.sleep(250);
        assertEquals(0.0, clock.positionSeconds(), 0.02);
        assertEquals(0.0, clock.rate(), 0.0);
        assertFalse(clock.isPresented());

        clock.notePresented();
        assertTrue(clock.isPresented());
        assertEquals(1.0, clock.rate(), 0.0);
        Thread.sleep(200);
        assertTrue(clock.positionSeconds() >= 0.15, "clock should run after the picture");
    }

    @Test
    void startSeekStaysVisibleUntilTheFirstPicture() throws Exception {
        HlsPlaybackClock clock = new HlsPlaybackClock();
        clock.start(0);
        clock.seek(4.54);
        Thread.sleep(200);
        assertEquals(4.54, clock.positionSeconds(), 0.02);
        clock.notePresented();
        assertEquals(4.54, clock.positionSeconds(), 0.05);
    }

    @Test
    void pauseFreezesAndResumeContinues() throws Exception {
        HlsPlaybackClock clock = new HlsPlaybackClock();
        clock.start(0);
        clock.notePresented();
        Thread.sleep(150);
        clock.pause();
        double pausedAt = clock.positionSeconds();
        Thread.sleep(150);
        assertEquals(pausedAt, clock.positionSeconds(), 0.02);
        assertEquals(0.0, clock.rate(), 0.0);
        clock.resume();
        Thread.sleep(150);
        assertTrue(clock.positionSeconds() > pausedAt + 0.08);
    }

    @Test
    void backwardMediaSampleDoesNotWalkTheClockBack() {
        HlsPlaybackClock clock = new HlsPlaybackClock();
        clock.start(0);
        clock.latch(2.30);
        assertFalse(clock.noteMediaSample(0.68));
        assertTrue(clock.positionSeconds() >= 2.30);
        assertTrue(clock.noteMediaSample(2.40));
        assertEquals(2.40, clock.positionSeconds(), 0.05);
    }

    @Test
    void seekUntilPictureHoldsTheTarget() throws Exception {
        HlsPlaybackClock clock = new HlsPlaybackClock();
        clock.start(0);
        clock.notePresented();
        clock.seekUntilPicture(33.0);
        Thread.sleep(150);
        assertEquals(33.0, clock.positionSeconds(), 0.02);
        clock.latch(33.1);
        assertTrue(clock.positionSeconds() >= 33.1);
    }

    @Test
    void endedPinsDurationAndKeepsRateOne() {
        HlsPlaybackClock clock = new HlsPlaybackClock();
        clock.start(0);
        clock.setDurationSeconds(12);
        clock.notePresented();
        clock.markEnded();
        assertEquals(12.0, clock.positionSeconds(), 0.0);
        assertEquals(1.0, clock.rate(), 0.0);
        assertTrue(clock.isEnded());
    }
}
