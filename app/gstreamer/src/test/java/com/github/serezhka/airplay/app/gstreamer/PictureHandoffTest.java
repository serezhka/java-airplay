package com.github.serezhka.airplay.app.gstreamer;

import org.junit.jupiter.api.Test;

import static com.github.serezhka.airplay.app.gstreamer.PictureHandoff.Action.CLEAR;
import static com.github.serezhka.airplay.app.gstreamer.PictureHandoff.Action.COMMIT_MIRROR;
import static com.github.serezhka.airplay.app.gstreamer.PictureHandoff.Action.DEFER_MIRROR;
import static com.github.serezhka.airplay.app.gstreamer.PictureHandoff.Action.HIDE_MIRROR;
import static com.github.serezhka.airplay.app.gstreamer.PictureHandoff.Action.HOLD_HLS;
import static com.github.serezhka.airplay.app.gstreamer.PictureHandoff.Action.IGNORE;
import static com.github.serezhka.airplay.app.gstreamer.PictureHandoff.Action.SHOW_MIRROR;
import static com.github.serezhka.airplay.app.gstreamer.PictureHandoff.Action.STOP_NOW;
import static org.junit.jupiter.api.Assertions.assertEquals;

class PictureHandoffTest {

    private final PictureHandoff handoff = new PictureHandoff();

    @Test
    void youtubeItemChangeKeepsHlsAndIgnoresTheBriefMirror() {
        handoff.onPlaylist();
        assertEquals(HOLD_HLS, handoff.onPlaylistRemoved());
        assertEquals(DEFER_MIRROR, handoff.onMirrorFormat());
        assertEquals(IGNORE, handoff.onPlaylist());
        assertEquals(IGNORE, handoff.onMirrorGraceElapsed());
        assertEquals(IGNORE, handoff.onHoldElapsed());
        assertEquals(IGNORE, handoff.onMirrorDisconnected());
    }

    @Test
    void disconnectAfterItemRemoveClearsThePicture() {
        handoff.onPlaylist();
        assertEquals(HOLD_HLS, handoff.onPlaylistRemoved());
        assertEquals(CLEAR, handoff.onHoldElapsed());
    }

    @Test
    void mirrorThatStaysTakesTheScreenAfterGrace() {
        handoff.onPlaylist();
        assertEquals(HOLD_HLS, handoff.onPlaylistRemoved());
        assertEquals(DEFER_MIRROR, handoff.onMirrorFormat());
        assertEquals(COMMIT_MIRROR, handoff.onMirrorGraceElapsed());
        assertEquals(IGNORE, handoff.onHoldElapsed());
    }

    @Test
    void mirrorWithoutHlsShowsImmediately() {
        assertEquals(SHOW_MIRROR, handoff.onMirrorFormat());
        assertEquals(HIDE_MIRROR, handoff.onMirrorDisconnected());
    }

    @Test
    void removeWithoutHlsStopsNow() {
        assertEquals(STOP_NOW, handoff.onPlaylistRemoved());
    }

    @Test
    void playlistAfterShownMirrorHidesMirror() {
        assertEquals(SHOW_MIRROR, handoff.onMirrorFormat());
        assertEquals(HIDE_MIRROR, handoff.onPlaylist());
    }
}
