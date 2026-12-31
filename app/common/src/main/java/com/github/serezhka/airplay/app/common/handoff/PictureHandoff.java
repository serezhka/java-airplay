package com.github.serezhka.airplay.app.common.handoff;

/**
 * What to do with the picture when a streamed item changes or screen mirror starts.
 * <p>
 * A video change removes the playlist, briefly opens mirror, then plays the next item.
 * Tearing the picture down for that gap flashes the desktop. Hold the last frame and let a
 * following playlist replace the item in place. A real mirror (no next item) wins after a
 * short grace. A disconnect with nothing after the hold clears the picture.
 */
public final class PictureHandoff {

    /** Last frame stays up across a video change. Longer than an item swap, short enough to clear a dead session. */
    public static final long HOLD_MS = 3_000;
    /** Mirror that arrives during HLS waits this long for the next playlist before covering the picture. */
    public static final long MIRROR_GRACE_MS = 3_000;

    public enum Action {
        STOP_NOW,
        HOLD_HLS,
        SHOW_MIRROR,
        DEFER_MIRROR,
        COMMIT_MIRROR,
        HIDE_MIRROR,
        CLEAR,
        IGNORE
    }

    private boolean hlsUp;
    private boolean holding;
    private boolean mirrorWaiting;
    private boolean mirrorShown;

    public synchronized Action onPlaylist() {
        Action hide = mirrorShown ? Action.HIDE_MIRROR : Action.IGNORE;
        holding = false;
        mirrorWaiting = false;
        mirrorShown = false;
        hlsUp = true;
        return hide;
    }

    public synchronized Action onPlaylistRemoved() {
        if (!hlsUp) {
            return Action.STOP_NOW;
        }
        holding = true;
        return Action.HOLD_HLS;
    }

    public synchronized Action onMirrorFormat() {
        if (hlsUp || holding) {
            mirrorWaiting = true;
            return Action.DEFER_MIRROR;
        }
        mirrorShown = true;
        hlsUp = false;
        holding = false;
        return Action.SHOW_MIRROR;
    }

    public synchronized Action onMirrorGraceElapsed() {
        if (!mirrorWaiting) {
            return Action.IGNORE;
        }
        mirrorWaiting = false;
        holding = false;
        hlsUp = false;
        mirrorShown = true;
        return Action.COMMIT_MIRROR;
    }

    public synchronized Action onHoldElapsed() {
        if (!holding) {
            return Action.IGNORE;
        }
        holding = false;
        if (mirrorWaiting) {
            return Action.IGNORE;
        }
        hlsUp = false;
        return Action.CLEAR;
    }

    /** Mirror socket closed or torn down before it took the screen. */
    public synchronized Action onMirrorDisconnected() {
        mirrorWaiting = false;
        if (!mirrorShown) {
            return Action.IGNORE;
        }
        mirrorShown = false;
        return Action.HIDE_MIRROR;
    }

    public synchronized boolean isHolding() {
        return holding;
    }

    public synchronized boolean isHlsUp() {
        return hlsUp;
    }

    public synchronized boolean isMirrorWaiting() {
        return mirrorWaiting;
    }

    public synchronized boolean isMirrorShown() {
        return mirrorShown;
    }

    public synchronized void reset() {
        hlsUp = false;
        holding = false;
        mirrorWaiting = false;
        mirrorShown = false;
    }
}
