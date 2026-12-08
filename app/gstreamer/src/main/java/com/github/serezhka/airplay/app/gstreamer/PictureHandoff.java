package com.github.serezhka.airplay.app.gstreamer;

/**
 * What to do with the picture when a streamed item changes or screen mirror starts.
 * <p>
 * A video change removes the playlist, briefly opens mirror, then plays the next item.
 * Tearing the HLS window down for that gap flashes black. Hold the last frame and let a
 * following playlist replace the URI in place. A real mirror (no next item) wins after a
 * short grace. A disconnect with nothing after the hold clears the picture.
 */
final class PictureHandoff {

    enum Action {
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

    Action onPlaylist() {
        Action hide = mirrorShown ? Action.HIDE_MIRROR : Action.IGNORE;
        holding = false;
        mirrorWaiting = false;
        mirrorShown = false;
        hlsUp = true;
        return hide;
    }

    Action onPlaylistRemoved() {
        if (!hlsUp) {
            return Action.STOP_NOW;
        }
        holding = true;
        return Action.HOLD_HLS;
    }

    Action onMirrorFormat() {
        if (hlsUp || holding) {
            mirrorWaiting = true;
            return Action.DEFER_MIRROR;
        }
        mirrorShown = true;
        hlsUp = false;
        holding = false;
        return Action.SHOW_MIRROR;
    }

    Action onMirrorGraceElapsed() {
        if (!mirrorWaiting) {
            return Action.IGNORE;
        }
        mirrorWaiting = false;
        holding = false;
        hlsUp = false;
        mirrorShown = true;
        return Action.COMMIT_MIRROR;
    }

    Action onHoldElapsed() {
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
    Action onMirrorDisconnected() {
        mirrorWaiting = false;
        if (!mirrorShown) {
            return Action.IGNORE;
        }
        mirrorShown = false;
        return Action.HIDE_MIRROR;
    }
}
