package com.github.serezhka.airplay.app.gstreamer.clock;

/**
 * After a seek the demux clock can snap to an earlier keyframe. Hold the scrub
 * target (and keep advancing) until the demux clock catches up beside it.
 */
public final class ScrubClock {

    private volatile boolean hold;
    private volatile double floor;
    private volatile double armedAt;
    /** Last demux sample, so a frozen query does not pin the sender timeline. */
    private double lastClock = Double.NaN;
    private int repeatedClock;

    public void arm(double targetSeconds) {
        armedAt = targetSeconds;
        floor = targetSeconds;
        hold = true;
        lastClock = Double.NaN;
        repeatedClock = 0;
    }

    public void clear() {
        hold = false;
        floor = 0;
        armedAt = 0;
        lastClock = Double.NaN;
        repeatedClock = 0;
    }

    public double report(double clockSeconds, double wallSeconds) {
        if (hold) {
            boolean caughtUp = clockSeconds >= armedAt + 0.5
                    && Math.abs(clockSeconds - wallSeconds) <= 0.25;
            if (caughtUp) {
                hold = false;
                floor = clockSeconds;
                lastClock = clockSeconds;
                repeatedClock = 0;
                return clockSeconds;
            }
            double chosen = Math.max(floor, wallSeconds);
            floor = chosen;
            return chosen;
        }
        double moving = clockSeconds;
        if (!Double.isNaN(lastClock) && Math.abs(clockSeconds - lastClock) < 0.05) {
            repeatedClock++;
            // Same demux sample across polls while the wall clock moved: the query is stuck.
            if (repeatedClock >= 2 && wallSeconds > clockSeconds + 1.0) {
                moving = wallSeconds;
            }
        } else {
            repeatedClock = 0;
            lastClock = clockSeconds;
        }
        if (moving + 0.05 < floor) {
            return floor;
        }
        if (moving > floor) {
            floor = moving;
        }
        return moving;
    }
}
