package com.github.serezhka.airplay.app.common.hls;

/**
 * Shared HLS sender clock for GStreamer, FFmpeg, and MSE.
 * <p>
 * The wall clock stays frozen at the start / seek target until the first picture.
 * After that, position is {@code base + elapsed}, clamped to the item duration.
 * A media sample may resync the clock, but a backward sample is ignored so the
 * sender timeline does not jump behind the picture.
 */
public final class HlsPlaybackClock {

    /** Ignore a media sample this far behind the reported clock. */
    public static final double BACKWARD_SLACK_SECONDS = 0.35;
    /** Keep a scrub target visible while the replacement picture is still opening. */
    public static final long SCRUB_HOLD_NANOS = 1_500_000_000L;

    private double baseSeconds;
    private long anchorNanos;
    private boolean paused;
    private boolean ended;
    private boolean presented;
    private double durationSeconds;
    private double scrubHoldSeconds = -1;
    private long scrubHoldUntilNanos;

    public synchronized void start(double startPositionSeconds) {
        reset();
        baseSeconds = Math.max(0, startPositionSeconds);
        presented = false;
        anchorNanos = 0;
    }

    public synchronized void stop() {
        reset();
    }

    public synchronized void notePresented() {
        presented = true;
        scrubHoldSeconds = -1;
        if (!paused && !ended) {
            anchorNanos = System.nanoTime();
        }
    }

    /** Latch the clock to a backend media timestamp once a picture is moving. */
    public synchronized void latch(double positionSeconds) {
        presented = true;
        paused = false;
        ended = false;
        scrubHoldSeconds = -1;
        baseSeconds = Math.max(0, positionSeconds);
        anchorNanos = System.nanoTime();
    }

    public synchronized void pause() {
        pauseAt(positionUnlocked());
    }

    public synchronized void pauseAt(double positionSeconds) {
        baseSeconds = Math.max(0, positionSeconds);
        paused = true;
        anchorNanos = 0;
        scrubHoldSeconds = -1;
    }

    public synchronized void resume() {
        if (ended) {
            return;
        }
        paused = false;
        if (presented) {
            anchorNanos = System.nanoTime();
        }
    }

    /** Hold the scrub target until the replacement picture latches the clock. */
    public synchronized void seekUntilPicture(double positionSeconds) {
        ended = false;
        paused = false;
        presented = false;
        baseSeconds = Math.max(0, positionSeconds);
        anchorNanos = 0;
        scrubHoldSeconds = -1;
    }

    /**
     * Publish the scrub target immediately. Before the first picture the clock stays
     * frozen there; after a picture it holds the target briefly, then runs.
     */
    public synchronized void seek(double positionSeconds) {
        ended = false;
        paused = false;
        baseSeconds = Math.max(0, positionSeconds);
        if (!presented) {
            anchorNanos = 0;
            scrubHoldSeconds = -1;
            return;
        }
        scrubHoldSeconds = baseSeconds;
        scrubHoldUntilNanos = System.nanoTime() + SCRUB_HOLD_NANOS;
        anchorNanos = System.nanoTime();
    }

    /**
     * @return {@code true} if the sample moved the clock
     */
    public synchronized boolean noteMediaSample(double positionSeconds) {
        if (!presented || paused || ended || scrubHoldActive()) {
            return false;
        }
        if (positionSeconds < 0 || Double.isNaN(positionSeconds)) {
            return false;
        }
        double reported = positionUnlocked();
        if (positionSeconds + BACKWARD_SLACK_SECONDS < reported) {
            return false;
        }
        baseSeconds = positionSeconds;
        anchorNanos = System.nanoTime();
        return true;
    }

    public synchronized void markEnded() {
        ended = true;
        paused = true;
        anchorNanos = 0;
        scrubHoldSeconds = -1;
        if (durationSeconds > 0) {
            baseSeconds = durationSeconds;
        }
    }

    public synchronized void setDurationSeconds(double seconds) {
        if (seconds > durationSeconds) {
            durationSeconds = seconds;
        }
    }

    public synchronized double durationSeconds() {
        return durationSeconds;
    }

    public synchronized double positionSeconds() {
        return positionUnlocked();
    }

    public synchronized double rate() {
        if (ended) {
            return 1;
        }
        return paused || !presented ? 0 : 1;
    }

    public synchronized boolean isPresented() {
        return presented;
    }

    public synchronized boolean isPaused() {
        return paused || ended;
    }

    public synchronized boolean isEnded() {
        return ended;
    }

    public synchronized boolean isRunning() {
        return presented && !paused && !ended && anchorNanos != 0 && !scrubHoldActive();
    }

    private void reset() {
        baseSeconds = 0;
        anchorNanos = 0;
        paused = false;
        ended = false;
        presented = false;
        durationSeconds = 0;
        scrubHoldSeconds = -1;
        scrubHoldUntilNanos = 0;
    }

    private boolean scrubHoldActive() {
        if (scrubHoldSeconds < 0) {
            return false;
        }
        if (System.nanoTime() < scrubHoldUntilNanos) {
            return true;
        }
        scrubHoldSeconds = -1;
        return false;
    }

    private double positionUnlocked() {
        if (ended) {
            return durationSeconds > 0 ? durationSeconds : baseSeconds;
        }
        if (scrubHoldActive()) {
            return scrubHoldSeconds;
        }
        if (!presented || paused || anchorNanos == 0) {
            return Math.max(0, baseSeconds);
        }
        double elapsed = (System.nanoTime() - anchorNanos) / 1_000_000_000.0;
        double wall = Math.max(0, baseSeconds + elapsed);
        return durationSeconds > 0 ? Math.min(wall, durationSeconds) : wall;
    }
}
