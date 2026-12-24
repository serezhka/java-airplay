package com.github.serezhka.airplay.server.internal.handler.session;

import org.junit.jupiter.api.Test;

import java.util.Base64;
import java.util.List;

import com.github.serezhka.airplay.server.internal.handler.util.PropertyListUtil;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HlsPlaylistStateTest {

    @Test
    void extractMediaUrisFromSampleMasterPlaylist() throws Exception {
        var listBase64 = "I0VYVE0zVQojRVhULVgtSU5ERVBFTkRFTlQtU0VHTUVOVFMKI0VYVC1YLU1FRElBOlVSST0ibWxobHM6Ly9sb2NhbGhvc3QvaXRhZy8yMzMvbWVkaWFkYXRhLm0zdTgiLFRZUEU9QVVESU8sR1JPVVAtSUQ9IjIzMyIsREVGQVVMVD1ZRVMsQVVUT1NFTEVDVD1ZRVMsTkFNRT0iRGVmYXVsdCIKI0VYVC1YLU1FRElBOlVSST0ibWxobHM6Ly9sb2NhbGhvc3QvaXRhZy8yMzQvbWVkaWFkYXRhLm0zdTgiLFRZUEU9QVVESU8sR1JPVVAtSUQ9IjIzNCIsREVGQVVMVD1ZRVMsQVVUT1NFTEVDVD1ZRVMsTkFNRT0iRGVmYXVsdCIKI0VYVC1YLVNUUkVBTS1JTkY6QkFORFdJRFRIPTEyMDk4NjIsQ09ERUNTPSJhdmMxLjRENDAxRSxtcDRhLjQwLjIiLFJFU09MVVRJT049NjQweDM2MCxBVURJTz0iMjM0IixGUkFNRS1SQVRFPTMwLFZJREVPLVJBTkdFPVNEUixDTE9TRUQtQ0FQVElPTlM9Tk9ORQptbGhsczovL2xvY2FsaG9zdC9pdGFnLzIzMC9tZWRpYWRhdGEubTN1OAojRVhULVgtU1RSRUFNLUlORjpCQU5EV0lEVEg9NTQ2MjM5LENPREVDUz0iYXZjMS40RDQwMTUsbXA0YS40MC41IixSRVNPTFVUSU9OPTQyNngyNDAsQVVESU89IjIzMyIsRlJBTUUtUkFURT0zMCxWSURFTy1SQU5HRT1TRFIsQ0xPU0VELUNBUFRJT05TPU5PTkUKbWxobHM6Ly9sb2NhbGhvc3QvaXRhZy8yMjkvbWVkaWFkYXRhLm0zdTgKI0VYVC1YLVNUUkVBTS1JTkY6QkFORFdJRFRIPTYzMDIzOSxDT0RFQ1M9ImF2YzEuNEQ0MDE1LG1wNGEuNDAuMiIsUkVTT0xVVElPTj00MjZ4MjQwLEFVRElPPSIyMzQiLEZSQU1FLVJBVEU9MzAsVklERU8tUkFOR0U9U0RSLENMT1NFRC1DQVBUSU9OUz1OT05FCm1saGxzOi8vbG9jYWxob3N0L2l0YWcvMjI5L21lZGlhZGF0YS5tM3U4CiNFWFQtWC1TVFJFQU0tSU5GOkJBTkRXSURUSD0xNTY4NzI2LENPREVDUz0iYXZjMS40RDQwMUYsbXA0YS40MC4yIixSRVNPTFVUSU9OPTE5MjB4MTA4MCxBVURJTy0iMjM0IixGUkFNRS1SQVRFPTYwLFZJREVPLVJBTkdFPVNEUixDTE9TRUQtQ0FQVElPTlM9Tk9ORQptbGhsczovL2xvY2FsaG9zdC9pdGFnLzMxMS9tZWRpYWRhdGEubTN1OAo=";
        var master = new String(Base64.getDecoder().decode(listBase64));

        List<String> uris = HlsPlaylistState.extractMediaUris(master);

        assertFalse(uris.isEmpty());
        assertTrue(uris.stream().anyMatch(uri -> uri.contains("/itag/233/mediadata.m3u8")));
        assertTrue(uris.stream().anyMatch(uri -> uri.contains("/itag/234/mediadata.m3u8")));
    }

    @Test
    void recordMasterIfChangedDetectsIdenticalAndChangedBodies() {
        var hls = new HlsPlaylistState("mlhls://localhost/master.m3u8", "http://localhost/playlist/master.m3u8?session=x");
        String masterV1 = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\nv1.m3u8\n";
        String masterV2 = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\nv2.m3u8\n";

        assertTrue(hls.recordMasterIfChanged(masterV1));
        assertFalse(hls.recordMasterIfChanged(masterV1));
        assertTrue(hls.recordMasterIfChanged(masterV2));
    }

    @Test
    void keepsClientItemUuid() {
        var hls = new HlsPlaylistState(
                "mlhls://localhost/master.m3u8",
                "http://localhost/playlist/master.m3u8?session=x",
                "65356B1D-FB60-41B8-AF29-5EB862925894");
        assertEquals("65356B1D-FB60-41B8-AF29-5EB862925894", hls.getItemUuid());
    }

    @Test
    void storeMasterPlaylistUsesFilteredAvcOnlyUris() throws Exception {
        String mixed = """
                #EXTM3U
                #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="233",NAME="Default",DEFAULT=YES,URI="mlhls://localhost/itag/233/mediadata.m3u8"
                #EXT-X-STREAM-INF:BANDWIDTH=1000,CODECS="avc1.4D401E,mp4a.40.2",AUDIO="233"
                mlhls://localhost/itag/136/mediadata.m3u8
                #EXT-X-STREAM-INF:BANDWIDTH=2000,CODECS="vp09.00.41.08,mp4a.40.2",AUDIO="233"
                mlhls://localhost/itag/248/mediadata.m3u8
                """;
        String filtered = HlsUriRewrite.preferAvcVariants(mixed);
        List<String> remoteUris = HlsUriRewrite.extractMediaUris(filtered);
        String local = HlsUriRewrite.rewritePlaylist(filtered, "http://localhost:9/playlist", "sess");
        var hls = new HlsPlaylistState("mlhls://localhost/master.m3u8", "http://localhost:9/playlist/master.m3u8?session=sess");
        hls.storeMasterPlaylist(local, remoteUris);

        assertTrue(hls.pendingMediaUriCount() >= 1);
        assertTrue(hls.getPlaylist("mlhls://localhost/master.m3u8").contains("http://localhost:9/playlist"));
        assertFalse(hls.getPlaylist("mlhls://localhost/master.m3u8").contains("vp09"));
        String first = hls.nextMediaUri();
        assertTrue(first.startsWith("mlhls://"), "FCUP URI must stay mlhls, got " + first);
        assertTrue(first.contains("/itag/136/"), "video itags must prefetch before audio, got " + first);
        assertFalse(hls.hasCachedVideoMedia());
        hls.putPlaylist("mlhls://localhost/itag/136/mediadata.m3u8",
                "#EXTM3U\n#EXTINF:6.0,\nv.ts\n#EXT-X-ENDLIST\n");
        assertTrue(hls.hasCachedVideoMedia());
        assertEquals(1, hls.videoMediaUriCount());
    }

    @Test
    void storeMasterPlaylistPrefetchesVideoBeforeXtagsAudio() throws Exception {
        String filtered = """
                #EXTM3U
                #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="234",NAME="en",DEFAULT=YES,URI="mlhls://localhost/itag/234/xtags/en/mediadata.m3u8"
                #EXT-X-STREAM-INF:BANDWIDTH=1000,CODECS="avc1.4D401E,mp4a.40.2",AUDIO="234"
                mlhls://localhost/itag/231/mediadata.m3u8
                """;
        List<String> remoteUris = HlsUriRewrite.extractMediaUris(filtered);
        var hls = new HlsPlaylistState("mlhls://localhost/master.m3u8", "http://localhost:9/playlist/master.m3u8?session=sess");
        hls.storeMasterPlaylist(filtered, remoteUris);

        String first = hls.nextMediaUri();
        assertEquals("mlhls://localhost/itag/231/mediadata.m3u8", first);
        String second = hls.nextMediaUri();
        assertEquals("mlhls://localhost/itag/234/xtags/en/mediadata.m3u8", second);
    }

    @Test
    void fcupRequestUsesTheItemReverseSessionId() {
        String xml = new String(PropertyListUtil.prepareEventRequest(
                "play-1", "mlhls://localhost/itag/231/mediadata.m3u8", 2, 3));
        assertEquals(2, xml.split("<integer>3</integer>", -1).length - 1, xml);
    }

    @Test
    void videoFallbackIsASingleStep() {
        var hls = new HlsPlaylistState("mlhls://localhost/master.m3u8", "http://localhost/playlist/master.m3u8?session=x");
        assertTrue(hls.tryConsumeVideoFallback());
        assertFalse(hls.tryConsumeVideoFallback());
    }

    @Test
    void secondPlaybackInfoAfterRateZeroDoesNotCommitUntilScrubWindowElapsed() {
        var hls = new HlsPlaylistState("mlhls://localhost/master.m3u8", "http://localhost/playlist/master.m3u8?session=x");
        hls.armRateZero();
        assertFalse(hls.notePlaybackInfoForPause());
        // Second probe inside the scrub window must not pause (/scrub can land ~1.8s later).
        assertFalse(hls.notePlaybackInfoForPause());
        hls.advanceRateZeroArmForTest(HlsPlaylistState.RATE_ZERO_PAUSE_DELAY_NS);
        assertTrue(hls.notePlaybackInfoForPause());
        hls.clearRateZero();
        assertFalse(hls.notePlaybackInfoForPause());
    }

    @Test
    void scrubClearsArmedRateZero() {
        var hls = new HlsPlaylistState("mlhls://localhost/master.m3u8", "http://localhost/playlist/master.m3u8?session=x");
        hls.armRateZero();
        hls.notePlaybackInfoForPause();
        hls.clearRateZero();
        hls.beginScrubGesture();
        assertTrue(hls.isScrubGesture());
        assertFalse(hls.notePlaybackInfoForPause());
        hls.endScrubGesture();
        assertFalse(hls.isScrubGesture());
    }

    @Test
    void isLikelyVideoMediaUriFiltersAudioAlts() {
        assertTrue(HlsPlaylistState.isLikelyVideoMediaUri("mlhls://localhost/itag/229/mediadata.m3u8"));
        assertFalse(HlsPlaylistState.isLikelyVideoMediaUri("mlhls://localhost/itag/233/mediadata.m3u8"));
        assertFalse(HlsPlaylistState.isLikelyVideoMediaUri(
                "mlhls://localhost/itag/233/xtags/abc/mediadata.m3u8"));
    }

    @Test
    void sumMediaDurationSecondsFromExtinf() {
        String media = """
                #EXTM3U
                #EXT-X-TARGETDURATION:6
                #EXTINF:5.5,
                a.ts
                #EXTINF:4.5,
                b.ts
                #EXT-X-ENDLIST
                """;
        assertEquals(10.0, HlsPlaylistState.sumMediaDurationSeconds(media), 0.001);
    }

    @Test
    void postEosMediaRefreshDetectsChangedMediadata() {
        var hls = new HlsPlaylistState("mlhls://localhost/master.m3u8", "http://localhost/playlist/master.m3u8?session=x");
        String uri = "mlhls://localhost/itag/229/mediadata.m3u8";
        hls.putPlaylist(uri, "#EXTM3U\n#EXTINF:6.0,\nad.ts\n#EXT-X-ENDLIST\n");
        hls.beginPostEosMediaRefresh(List.of(uri));
        assertTrue(hls.isPostEosMediaRefreshing());
        assertEquals(uri, hls.nextMediaUri());
        hls.putPlaylist(uri, "#EXTM3U\n#EXTINF:6.0,\nad.ts\n#EXT-X-ENDLIST\n");
        assertFalse(hls.finishPostEosMediaRefresh());

        hls.putPlaylist(uri, "#EXTM3U\n#EXTINF:6.0,\nad.ts\n#EXT-X-ENDLIST\n");
        hls.beginPostEosMediaRefresh(List.of(uri));
        hls.nextMediaUri();
        hls.putPlaylist(uri, "#EXTM3U\n#EXTINF:30.0,\ncontent.ts\n#EXT-X-ENDLIST\n");
        assertTrue(hls.finishPostEosMediaRefresh());
    }

    @Test
    void mediaDurationIgnoresLiveWindowAndTakesMaxEndListVod() {
        var hls = new HlsPlaylistState("mlhls://localhost/master.m3u8", "http://localhost/playlist/master.m3u8?session=x");
        hls.putPlaylist("mlhls://localhost/itag/229/mediadata.m3u8",
                "#EXTM3U\n#EXTINF:15.0,\nad.ts\n#EXT-X-ENDLIST\n");
        assertEquals(15.0, hls.getMediaDurationSeconds(), 0.001);
        assertFalse(hls.isLivePlaylist());
        // Sliding window without ENDLIST must not inflate past the ad VOD length.
        hls.putPlaylist("mlhls://localhost/itag/230/mediadata.m3u8",
                "#EXTM3U\n#EXTINF:3600.0,\nlive.ts\n");
        assertTrue(hls.isLivePlaylist());
        assertEquals(0.0, hls.getMediaDurationSeconds(), 0.001);
    }

    @Test
    void shouldRefreshPlaylistRateLimits() {
        var hls = new HlsPlaylistState("mlhls://localhost/master.m3u8", "http://localhost/playlist/master.m3u8?session=x");
        String uri = "mlhls://localhost/itag/229/mediadata.m3u8";
        assertTrue(hls.shouldRefreshPlaylist(uri, 1_000_000_000L));
        assertFalse(hls.shouldRefreshPlaylist(uri, 1_000_000_000L));
    }

    @Test
    void postEosMediaSweepFlag() {
        var hls = new HlsPlaylistState("mlhls://localhost/master.m3u8", "http://localhost/playlist/master.m3u8?session=x");
        hls.resetPostEosMediaSweep();
        assertFalse(hls.isPostEosMediaSweepDone());
        hls.markPostEosMediaSweepDone();
        assertTrue(hls.isPostEosMediaSweepDone());
        hls.setWaitingForMasterChange(false);
        assertFalse(hls.isPostEosMediaSweepDone());
        assertEquals(0, hls.getPostEosMasterPollCount());
    }

    @Test
    void noteMasterPollTriggersMediaResweepEveryNthPoll() {
        var hls = new HlsPlaylistState("mlhls://localhost/master.m3u8", "http://localhost/playlist/master.m3u8?session=x");
        hls.setWaitingForMasterChange(true);
        hls.markPostEosMediaSweepDone();

        assertFalse(hls.noteMasterPollAndShouldResweepMedia(3));
        assertTrue(hls.isPostEosMediaSweepDone());
        assertFalse(hls.noteMasterPollAndShouldResweepMedia(3));
        assertTrue(hls.isPostEosMediaSweepDone());
        assertTrue(hls.noteMasterPollAndShouldResweepMedia(3), "3rd poll should arm another mediadata sweep");
        assertFalse(hls.isPostEosMediaSweepDone());
        assertEquals(3, hls.getPostEosMasterPollCount());

        hls.markPostEosMediaSweepDone();
        assertFalse(hls.noteMasterPollAndShouldResweepMedia(3));
        assertFalse(hls.noteMasterPollAndShouldResweepMedia(3));
        assertTrue(hls.noteMasterPollAndShouldResweepMedia(3));
    }

    @Test
    void noteMasterPollResweepDisabledWhenEveryNNonPositive() {
        var hls = new HlsPlaylistState("mlhls://localhost/master.m3u8", "http://localhost/playlist/master.m3u8?session=x");
        hls.markPostEosMediaSweepDone();
        assertFalse(hls.noteMasterPollAndShouldResweepMedia(0));
        assertFalse(hls.noteMasterPollAndShouldResweepMedia(-1));
        assertTrue(hls.isPostEosMediaSweepDone());
    }

    @Test
    void postEosResweepThenChangedMediadataRestartsCycle() {
        // Dump 20260918-034535: ad VOD ENDLIST ~6s, master URI list stable, mediadata must change.
        var hls = new HlsPlaylistState("mlhls://localhost/master.m3u8", "http://localhost/playlist/master.m3u8?session=x");
        String uri = "mlhls://localhost/itag/232/mediadata.m3u8";
        String ad = "#EXTM3U\n#EXTINF:6.0,\nad.ts\n#EXT-X-ENDLIST\n";
        String content = "#EXTM3U\n#EXTINF:10.0,\ncontent.ts\n#EXTINF:10.0,\nc2.ts\n#EXT-X-ENDLIST\n";
        hls.putPlaylist(uri, ad);
        hls.setWaitingForMasterChange(true);
        hls.resetPostEosMediaSweep();

        hls.beginPostEosMediaRefresh(List.of(uri));
        hls.putPlaylist(uri, ad);
        assertFalse(hls.finishPostEosMediaRefresh());
        hls.markPostEosMediaSweepDone();

        assertFalse(hls.noteMasterPollAndShouldResweepMedia(3));
        assertFalse(hls.noteMasterPollAndShouldResweepMedia(3));
        assertTrue(hls.noteMasterPollAndShouldResweepMedia(3));

        hls.beginPostEosMediaRefresh(List.of(uri));
        hls.putPlaylist(uri, content);
        assertTrue(hls.finishPostEosMediaRefresh());
    }

    @Test
    void actionAtItemEndDefaultsToPause() {
        var hls = new HlsPlaylistState("mlhls://localhost/master.m3u8", "http://localhost/playlist/master.m3u8?session=x");
        assertEquals(1, hls.getActionAtItemEnd());
        hls.setActionAtItemEnd(0);
        assertEquals(0, hls.getActionAtItemEnd());
    }

    @Test
    void mediaDurationFrozenWhileWaitingForPlaylistRemove() {
        var hls = new HlsPlaylistState("mlhls://localhost/master.m3u8", "http://localhost/playlist/master.m3u8?session=x");
        String shortAd = "#EXTM3U\n#EXTINF:7.04,\nad.ts\n#EXT-X-ENDLIST\n";
        String longer = "#EXTM3U\n#EXTINF:15.6,\nnext.ts\n#EXT-X-ENDLIST\n";
        hls.putPlaylist("mlhls://localhost/itag/229/mediadata.m3u8", shortAd);
        assertEquals(7.04, hls.getMediaDurationSeconds(), 0.001);

        hls.setWaitingForMasterChange(true);
        hls.putPlaylist("mlhls://localhost/itag/229/mediadata.m3u8", longer);
        assertEquals(7.04, hls.getMediaDurationSeconds(), 0.001);

        hls.setWaitingForMasterChange(false);
        hls.putPlaylist("mlhls://localhost/itag/229/mediadata.m3u8", longer);
        assertEquals(15.6, hls.getMediaDurationSeconds(), 0.001);
    }

    @Test
    void recordRawMasterIfChangedIgnoresIdenticalBodies() {
        var hls = new HlsPlaylistState("mlhls://localhost/master.m3u8", "http://localhost/playlist/master.m3u8?session=x");
        assertTrue(hls.recordRawMasterIfChanged("raw-v1"));
        assertFalse(hls.recordRawMasterIfChanged("raw-v1"));
        assertTrue(hls.recordRawMasterIfChanged("raw-v2"));
    }
}
