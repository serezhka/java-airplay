package com.github.serezhka.airplay.server.internal.handler.session;

import org.junit.jupiter.api.Test;

import java.util.Base64;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HlsUriRewriteTest {

    @Test
    void absoluteHttpContentLocationPassesThrough() {
        String http = "http://127.0.0.1:18765/ad1/index.m3u8";
        String https = "https://cdn.example/vod.m3u8?token=1";
        assertEquals(http, HlsUriRewrite.toLocalUri(http, "http://127.0.0.1:9/playlist", "sess"));
        assertEquals(https, HlsUriRewrite.toLocalUri(https, "http://127.0.0.1:9/playlist", "sess"));
    }

    @Test
    void rewriteMasterPlaylistWithXtagsPaths() {
        String master = """
                #EXTM3U
                #EXT-X-MEDIA:URI="mlhls://localhost/itag/234/xtags/ChQKBWFjb250EgtkdWJiZWQtYXV0bwoNCgRsYW5nEgVlbi1VUw/mediadata.m3u8",TYPE=AUDIO,GROUP-ID="234"
                #EXT-X-STREAM-INF:BANDWIDTH=783222,CODECS="avc1.4D401E,mp4a.40.2",RESOLUTION=640x360,AUDIO="234"
                mlhls://localhost/itag/230/mediadata.m3u8
                """;

        String rewritten = HlsUriRewrite.rewritePlaylist(master, "http://localhost:9/playlist", "sess-1");

        assertTrue(rewritten.contains("http://localhost:9/playlist/itag/230/mediadata.m3u8?session=sess-1"));
        assertTrue(rewritten.contains("http://localhost:9/playlist/itag/234/xtags/ChQKBWFjb250EgtkdWJiZWQtYXV0bwoNCgRsYW5nEgVlbi1VUw/mediadata.m3u8?session=sess-1"));
        assertFalse(rewritten.contains("mlhls://"));
    }

    @Test
    void preferAvcVariantsDropsVp9AndSubtitles() {
        String master = """
                #EXTM3U
                #EXT-X-INDEPENDENT-SEGMENTS
                #EXT-X-MEDIA:URI="http://localhost/a233.m3u8",TYPE=AUDIO,GROUP-ID="233",NAME="he-aac"
                #EXT-X-MEDIA:URI="http://localhost/a234.m3u8",TYPE=AUDIO,GROUP-ID="234",NAME="aac-lc"
                #EXT-X-MEDIA:URI="https://example/subs.m3u8",TYPE=SUBTITLES,GROUP-ID="vtt",NAME="en"
                #EXT-X-STREAM-INF:BANDWIDTH=1000,CODECS="avc1.4D401E,mp4a.40.2",RESOLUTION=640x360,AUDIO="234"
                http://localhost/avc.m3u8
                #EXT-X-STREAM-INF:BANDWIDTH=2000,CODECS="vp09.00.31.08,mp4a.40.2",RESOLUTION=1280x720,AUDIO="234"
                http://localhost/vp9.m3u8
                """;

        String filtered = HlsUriRewrite.preferAvcVariants(master);

        assertTrue(filtered.contains("avc.m3u8"));
        assertTrue(filtered.contains("GROUP-ID=\"234\""));
        assertFalse(filtered.contains("vp9.m3u8"));
        assertFalse(filtered.contains("TYPE=SUBTITLES"));
        // AUDIO 233 unused by remaining AVC variants
        assertFalse(filtered.contains("GROUP-ID=\"233\""));
    }

    @Test
    void preferAvcVariantsKeepsOnlyDefaultAudioPerGroup() {
        String master = """
                #EXTM3U
                #EXT-X-MEDIA:URI="mlhls://localhost/itag/234/xtags/ar/mediadata.m3u8",TYPE=AUDIO,GROUP-ID="234",DEFAULT=NO,NAME="ar"
                #EXT-X-MEDIA:URI="mlhls://localhost/itag/234/xtags/en/mediadata.m3u8",TYPE=AUDIO,GROUP-ID="234",DEFAULT=YES,NAME="en"
                #EXT-X-MEDIA:URI="mlhls://localhost/itag/234/xtags/de/mediadata.m3u8",TYPE=AUDIO,GROUP-ID="234",DEFAULT=NO,NAME="de"
                #EXT-X-MEDIA:URI="https://example/subs.m3u8",TYPE=SUBTITLES,GROUP-ID="vtt",NAME="en"
                #EXT-X-STREAM-INF:BANDWIDTH=1000,CODECS="avc1.4D401E,mp4a.40.2",AUDIO="234"
                mlhls://localhost/itag/232/mediadata.m3u8
                """;

        String filtered = HlsUriRewrite.preferAvcVariants(master);

        assertTrue(filtered.contains("xtags/en/"));
        assertFalse(filtered.contains("xtags/ar/"));
        assertFalse(filtered.contains("xtags/de/"));
        assertFalse(filtered.contains("TYPE=SUBTITLES"));
        assertEquals(1, filtered.split("#EXT-X-MEDIA:", -1).length - 1);
    }

    @Test
    void preferAvcVariantsKeepsOnlyTheHighestBandwidthVideo() {
        String master = """
                #EXTM3U
                #EXT-X-MEDIA:URI="http://localhost/a.m3u8",TYPE=AUDIO,GROUP-ID="234",DEFAULT=YES
                #EXT-X-STREAM-INF:BANDWIDTH=500000,CODECS="avc1.4D401E,mp4a.40.2",AUDIO="234"
                http://localhost/low.m3u8
                #EXT-X-STREAM-INF:BANDWIDTH=2500000,CODECS="avc1.640028,mp4a.40.2",AUDIO="234"
                http://localhost/high.m3u8
                #EXT-X-STREAM-INF:BANDWIDTH=1200000,CODECS="avc1.4D401F,mp4a.40.2",AUDIO="234"
                http://localhost/mid.m3u8
                """;

        String filtered = HlsUriRewrite.preferAvcVariants(master);

        assertTrue(filtered.contains("high.m3u8"));
        assertFalse(filtered.contains("low.m3u8"));
        assertFalse(filtered.contains("mid.m3u8"));
        assertEquals(1, filtered.split("#EXT-X-STREAM-INF:", -1).length - 1);
    }

    @Test
    void startupPickStaysUnderUnmeasuredBandwidthBudget() {
        String master = """
                #EXTM3U
                #EXT-X-MEDIA:URI="mlhls://localhost/itag/234/xtags/en/mediadata.m3u8",TYPE=AUDIO,GROUP-ID="234",DEFAULT=YES
                #EXT-X-STREAM-INF:BANDWIDTH=802665,CODECS="avc1.4D401E,mp4a.40.2",RESOLUTION=640x360,AUDIO="234",FRAME-RATE=25
                mlhls://localhost/itag/230/mediadata.m3u8
                #EXT-X-STREAM-INF:BANDWIDTH=1354055,CODECS="avc1.4D401E,mp4a.40.2",RESOLUTION=854x480,AUDIO="234",FRAME-RATE=25
                mlhls://localhost/itag/231/mediadata.m3u8
                #EXT-X-STREAM-INF:BANDWIDTH=4600537,CODECS="avc1.4D4020,mp4a.40.2",RESOLUTION=1280x720,AUDIO="234",FRAME-RATE=50
                mlhls://localhost/itag/311/mediadata.m3u8
                #EXT-X-STREAM-INF:BANDWIDTH=8083730,CODECS="avc1.64002A,mp4a.40.2",RESOLUTION=1920x1080,AUDIO="234",FRAME-RATE=50
                mlhls://localhost/itag/312/mediadata.m3u8
                """;

        String filtered = HlsUriRewrite.preferAvcVariants(master);

        assertTrue(filtered.contains("itag/231/mediadata.m3u8"), filtered);
        assertFalse(filtered.contains("itag/312/"));
        assertFalse(filtered.contains("itag/311/"));
        assertFalse(filtered.contains("itag/230/"));
    }

    @Test
    void failedStartupRungFallsBackToLargestDisplayFit() {
        String master = """
                #EXTM3U
                #EXT-X-MEDIA:URI="mlhls://localhost/itag/234/xtags/en/mediadata.m3u8",TYPE=AUDIO,GROUP-ID="234",DEFAULT=YES
                #EXT-X-STREAM-INF:BANDWIDTH=802665,CODECS="avc1.4D401E,mp4a.40.2",RESOLUTION=640x360,AUDIO="234",FRAME-RATE=25
                mlhls://localhost/itag/230/mediadata.m3u8
                #EXT-X-STREAM-INF:BANDWIDTH=1354055,CODECS="avc1.4D401E,mp4a.40.2",RESOLUTION=854x480,AUDIO="234",FRAME-RATE=25
                mlhls://localhost/itag/231/mediadata.m3u8
                #EXT-X-STREAM-INF:BANDWIDTH=4600537,CODECS="avc1.4D4020,mp4a.40.2",RESOLUTION=1280x720,AUDIO="234",FRAME-RATE=50
                mlhls://localhost/itag/311/mediadata.m3u8
                #EXT-X-STREAM-INF:BANDWIDTH=8083730,CODECS="avc1.64002A,mp4a.40.2",RESOLUTION=1920x1080,AUDIO="234",FRAME-RATE=50
                mlhls://localhost/itag/312/mediadata.m3u8
                """;

        String filtered = HlsUriRewrite.preferAvcVariants(
                master, Set.of("mlhls://localhost/itag/231/mediadata.m3u8"));

        assertTrue(filtered.contains("itag/312/mediadata.m3u8"), filtered);
        assertFalse(filtered.contains("itag/231/"));
        assertFalse(filtered.contains("itag/230/"));
        assertFalse(filtered.contains("itag/311/"));
    }

    @Test
    void startupPickUsesLowestRungWhenEntireLadderExceedsBudget() {
        String master = """
                #EXTM3U
                #EXT-X-STREAM-INF:BANDWIDTH=4000000,CODECS="avc1.4D401E,mp4a.40.2",RESOLUTION=1280x720,FRAME-RATE=30
                mlhls://localhost/itag/low.m3u8
                #EXT-X-STREAM-INF:BANDWIDTH=8000000,CODECS="avc1.640028,mp4a.40.2",RESOLUTION=1920x1080,FRAME-RATE=30
                mlhls://localhost/itag/high.m3u8
                """;

        String filtered = HlsUriRewrite.preferAvcVariants(master);

        assertTrue(filtered.contains("itag/low.m3u8"), filtered);
        assertFalse(filtered.contains("itag/high.m3u8"));
    }

    @Test
    void startupPickRespectsAdvertisedDisplay() {
        String master = """
                #EXTM3U
                #EXT-X-STREAM-INF:BANDWIDTH=800000,CODECS="avc1.4D401E,mp4a.40.2",RESOLUTION=854x480,FRAME-RATE=30
                mlhls://localhost/itag/480.m3u8
                #EXT-X-STREAM-INF:BANDWIDTH=1500000,CODECS="avc1.4D401F,mp4a.40.2",RESOLUTION=1280x720,FRAME-RATE=30
                mlhls://localhost/itag/720.m3u8
                """;

        String filtered = HlsUriRewrite.preferAvcVariants(
                master, Set.of(), HlsUriRewrite.VariantConstraints.startup(854, 480, 30));

        assertTrue(filtered.contains("itag/480.m3u8"), filtered);
        assertFalse(filtered.contains("itag/720.m3u8"));
    }

    @Test
    void preferAvcVariantsSkipsExcludedVideoUris() {
        String master = """
                #EXTM3U
                #EXT-X-MEDIA:URI="http://localhost/a.m3u8",TYPE=AUDIO,GROUP-ID="234",DEFAULT=YES
                #EXT-X-STREAM-INF:BANDWIDTH=500000,CODECS="avc1.4D401E,mp4a.40.2",AUDIO="234"
                http://localhost/low.m3u8
                #EXT-X-STREAM-INF:BANDWIDTH=2500000,CODECS="avc1.640028,mp4a.40.2",AUDIO="234"
                http://localhost/high.m3u8
                #EXT-X-STREAM-INF:BANDWIDTH=1200000,CODECS="avc1.4D401F,mp4a.40.2",AUDIO="234"
                http://localhost/mid.m3u8
                """;

        String filtered = HlsUriRewrite.preferAvcVariants(master, Set.of("http://localhost/high.m3u8"));

        assertTrue(filtered.contains("mid.m3u8"));
        assertFalse(filtered.contains("high.m3u8"));
        assertFalse(filtered.contains("low.m3u8"));
    }

    @Test
    void extractMediaUrisFromSampleMasterPlaylist() throws Exception {
        var listBase64 = "I0VYVE0zVQojRVhULVgtSU5ERVBFTkRFTlQtU0VHTUVOVFMKI0VYVC1YLU1FRElBOlVSST0ibWxobHM6Ly9sb2NhbGhvc3QvaXRhZy8yMzMvbWVkaWFkYXRhLm0zdTgiLFRZUEU9QVVESU8sR1JPVVAtSUQ9IjIzMyIsREVGQVVMVD1ZRVMsQVVUT1NFTEVDVD1ZRVMsTkFNRT0iRGVmYXVsdCIKI0VYVC1YLU1FRElBOlVSST0ibWxobHM6Ly9sb2NhbGhvc3QvaXRhZy8yMzQvbWVkaWFkYXRhLm0zdTgiLFRZUEU9QVVESU8sR1JPVVAtSUQ9IjIzNCIsREVGQVVMVD1ZRVMsQVVUT1NFTEVDVD1ZRVMsTkFNRT0iRGVmYXVsdCIKI0VYVC1YLVNUUkVBTS1JTkY6QkFORFdJRFRIPTEyMDk4NjIsQ09ERUNTPSJhdmMxLjRENDAxRSxtcDRhLjQwLjIiLFJFU09MVVRJT049NjQweDM2MCxBVURJTz0iMjM0IixGUkFNRS1SQVRFPTMwLFZJREVPLVJBTkdFPVNEUixDTE9TRUQtQ0FQVElPTlM9Tk9ORQptbGhsczovL2xvY2FsaG9zdC9pdGFnLzIzMC9tZWRpYWRhdGEubTN1OAojRVhULVgtU1RSRUFNLUlORjpCQU5EV0lEVEg9NTQ2MjM5LENPREVDUz0iYXZjMS40RDQwMTUsbXA0YS40MC41IixSRVNPTFVUSU9OPTQyNngyNDAsQVVESU89IjIzMyIsRlJBTUUtUkFURT0zMCxWSURFTy1SQU5HRT1TRFIsQ0xPU0VELUNBUFRJT05TPU5PTkUKbWxobHM6Ly9sb2NhbGhvc3QvaXRhZy8yMjkvbWVkaWFkYXRhLm0zdTgKI0VYVC1YLVNUUkVBTS1JTkY6QkFORFdJRFRIPTYzMDIzOSxDT0RFQ1M9ImF2YzEuNEQ0MDE1LG1wNGEuNDAuMiIsUkVTT0xVVElPTj00MjZ4MjQwLEFVRElPPSIyMzQiLEZSQU1FLVJBVEU9MzAsVklERU8tUkFOR0U9U0RSLENMT1NFRC1DQVBUSU9OUz1OT05FCm1saGxzOi8vbG9jYWxob3N0L2l0YWcvMjI5L21lZGlhZGF0YS5tM3U4CiNFWFQtWC1TVFJFQU0tSU5GOkJBTkRXSURUSD0xNTY4NzI2LENPREVDUz0iYXZjMS40RDQwMUYsbXA0YS40MC4yIixSRVNPTFVUSU9OPTE5MjB4MTA4MCxBVURJTy0iMjM0IixGUkFNRS1SQVRFPTYwLFZJREVPLVJBTkdFPVNEUixDTE9TRUQtQ0FQVElPTlM9Tk9ORQptbGhsczovL2xvY2FsaG9zdC9pdGFnLzMxMS9tZWRpYWRhdGEubTN1OAo=";
        var master = new String(Base64.getDecoder().decode(listBase64));

        List<String> uris = HlsUriRewrite.extractMediaUris(master);

        assertFalse(uris.isEmpty());
        assertTrue(uris.stream().anyMatch(uri -> uri.contains("/itag/233/mediadata.m3u8")));
    }
}
