package com.github.serezhka.airplay.server;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NowPlayingArtworkTest {

    @Test
    void detectsJpegAndPngContentTypes() {
        assertTrue(NowPlayingArtwork.isArtworkContentType("image/jpeg"));
        assertTrue(NowPlayingArtwork.isArtworkContentType("image/jpeg; charset=binary"));
        assertTrue(NowPlayingArtwork.isArtworkContentType("image/png"));
        assertFalse(NowPlayingArtwork.isArtworkContentType("text/parameters"));
        assertFalse(NowPlayingArtwork.isArtworkContentType("application/x-dmap-tagged"));
        assertFalse(NowPlayingArtwork.isArtworkContentType(null));
    }

    @Test
    void normalizesMime() {
        assertEquals("image/jpeg", new NowPlayingArtwork("image/jpeg; foo=bar", new byte[]{1}).mimeType());
        assertEquals("image/png", new NowPlayingArtwork("IMAGE/PNG", new byte[]{1}).mimeType());
    }
}
