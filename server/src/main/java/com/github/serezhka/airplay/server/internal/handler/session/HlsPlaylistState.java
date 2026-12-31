package com.github.serezhka.airplay.server.internal.handler.session;

import com.github.serezhka.airplay.protocol.media.EndListDuration;
import io.lindstrom.m3u8.model.MediaPlaylist;
import io.lindstrom.m3u8.model.MediaSegment;
import io.lindstrom.m3u8.parser.MediaPlaylistParser;
import io.lindstrom.m3u8.parser.ParsingMode;
import io.lindstrom.m3u8.parser.PlaylistParserException;
import lombok.AccessLevel;
import lombok.Getter;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

@Getter
public class HlsPlaylistState {

    /** Odd integers 1,3,5,… — reverse-event {@code sessionID} (distinct from play UUID). */
    private static final AtomicInteger NEXT_REVERSE_SESSION_ID = new AtomicInteger(1);

    private final String remoteMasterUri;
    private final String playlistUriLocal;
    /** Per-item uuid for reverse video events ({@code params.uuid} / typed {@code uuid}). */
    private final String itemUuid;
    /** Integer {@code sessionID} field inside reverse {@code /event} plists for this item. */
    private final int reverseEventSessionId;
    private final List<String> pendingMediaUris = new ArrayList<>();
    /** STREAM-INF / video itag mediadata URIs (prefetch these before audio-language alts). */
    private final List<String> videoMediaUris = new ArrayList<>();
    private final Map<String, String> playlists = new LinkedHashMap<>();
    /** Hashes of last-seen mediadata bodies; survive {@link #invalidatePlaylists()} for EOS compare. */
    private final Map<String, Integer> mediaBodyHashes = new HashMap<>();
    /** Last FCUP refresh nanoTime per remote playlist URI (rate-limit live re-fetch). */
    private final Map<String, Long> lastFcupRefreshNanos = new HashMap<>();

    private int nextMediaUriIndex;
    private int fcupRequestId = 1;
    private boolean masterReceived;
    private boolean playbackStarted;
    private String lastMasterBody;
    /** Unfiltered FCUP master — AVC rewrite can hide ad→content changes. */
    private String lastRawMasterBody;
    /** Media URIs the sender answered with empty/404 FCUP — skip on the next AVC pick. */
    private final Set<String> failedMediaUris = new HashSet<>();
    private volatile boolean waitingForMasterChange;
    private volatile boolean postEosMediaRefreshing;
    private volatile boolean postEosMediaChanged;
    /** After EOS, at most one full mediadata FCUP sweep until the next resweep interval. */
    private volatile boolean postEosMediaSweepDone;
    /** Master polls while waiting for post-EOS change; drives periodic mediadata resweep. */
    private int postEosMasterPollCount;
    /** True once any mediadata lacked {@code #EXT-X-ENDLIST} (sliding live / event window). */
    private volatile boolean livePlaylist;
    private Double pendingSeekSeconds;
    /**
     * Start offset from {@code /play}. Survives {@link #takePendingSeekSeconds()} so
     * {@code /playback-info} can keep the sender on that mark until the first picture.
     */
    private double startPositionSeconds;
    /** Best-effort VOD duration from media playlist {@code #EXTINF} sums. */
    private volatile double mediaDurationSeconds;
    /** AirPlay playback rate: {@code 0} paused, {@code 1} playing. */
    private volatile double playbackRate = 1;
    /**
     * {@code AVPlayerActionAtItemEnd}: 0=advance, 1=pause, 2=none.
     * VOD senders typically set pause (1) — on EOS we must pause and wait for the next {@code /play}.
     */
    private volatile int actionAtItemEnd = 1;
    /** {@code /scrub} until the seek-picture callback or the closing {@code rate=1}. */
    private volatile boolean scrubGesture;
    /**
     * {@code rate=0} not yet classified. Scrub often sends {@code rate=0} then {@code /scrub}
     * up to ~2s later; pause must wait that long or we freeze the timeline before the seek.
     */
    @Getter(AccessLevel.NONE)
    private final HlsRateZeroWindow rateZeroWindow = new HlsRateZeroWindow();
    /**
     * Minimum hold before a bare {@code rate=0} becomes a real pause (scrub gesture gap).
     * @see HlsRateZeroWindow#PAUSE_DELAY_NS
     */
    static final long RATE_ZERO_PAUSE_DELAY_NS = HlsRateZeroWindow.PAUSE_DELAY_NS;
    /** True from pipeline start until the first displayed frame is announced. */
    private final AtomicBoolean presentationPending = new AtomicBoolean();

    public HlsPlaylistState(String remoteMasterUri, String playlistUriLocal) {
        this(remoteMasterUri, playlistUriLocal, null);
    }

    /**
     * @param clientItemUuid item {@code uuid} from {@code POST /play}; reverse {@code playing}
     *                       must carry this value or the sender keeps the pause UI after a scrub
     */
    public HlsPlaylistState(String remoteMasterUri, String playlistUriLocal, String clientItemUuid) {
        this.remoteMasterUri = remoteMasterUri;
        this.playlistUriLocal = playlistUriLocal;
        this.itemUuid = clientItemUuid != null && !clientItemUuid.isBlank()
                ? clientItemUuid
                : UUID.randomUUID().toString().toUpperCase();
        this.reverseEventSessionId = NEXT_REVERSE_SESSION_ID.getAndAdd(2);
    }

    /** Pipeline is up; do not tell the sender {@code playing} until a frame is visible. */
    public void awaitPresentation() {
        presentationPending.set(true);
    }

    /** @return true the first time a visible frame (or the fallback) may be announced */
    public boolean claimPresentation() {
        return presentationPending.compareAndSet(true, false);
    }

    /** Sender must stay on {@code loading} until {@link #claimPresentation()} succeeds. */
    public boolean isAwaitingPresentation() {
        return presentationPending.get();
    }

    public void beginScrubGesture() {
        scrubGesture = true;
    }

    public boolean isScrubGesture() {
        return scrubGesture;
    }

    public void endScrubGesture() {
        scrubGesture = false;
    }

    public void armRateZero() {
        rateZeroWindow.arm();
    }

    /** True while a bare {@code rate=0} is held open for a possible following {@code /scrub}. */
    public boolean isRateZeroPending() {
        return rateZeroWindow.isPending();
    }

    public void clearRateZero() {
        rateZeroWindow.clear();
    }

    /**
     * @return true when this poll may commit a pause: at least two playback-info probes
     *         <b>and</b> {@link #RATE_ZERO_PAUSE_DELAY_NS} since arm (scrub window).
     */
    public boolean notePlaybackInfoForPause() {
        return rateZeroWindow.notePlaybackInfoForPause();
    }

    /** Test helper: pretend {@code elapsedNs} already passed since arm. */
    void advanceRateZeroArmForTest(long elapsedNs) {
        rateZeroWindow.advanceForTest(elapsedNs);
    }

    public void setPendingSeekSeconds(Double pendingSeekSeconds) {
        this.pendingSeekSeconds = pendingSeekSeconds;
        if (pendingSeekSeconds != null && pendingSeekSeconds > 0) {
            this.startPositionSeconds = pendingSeekSeconds;
        }
    }

    public Double getPendingSeekSeconds() {
        return pendingSeekSeconds;
    }

    public Double takePendingSeekSeconds() {
        Double seek = pendingSeekSeconds;
        pendingSeekSeconds = null;
        return seek;
    }

    public int nextFcupRequestId() {
        return fcupRequestId++;
    }

    public void putPlaylist(String remoteUri, String body) {
        String key = normalizeUri(remoteUri);
        playlists.put(key, body);
        if (remoteUri.contains("mediadata.m3u8")) {
            boolean endList = body.contains("#EXT-X-ENDLIST");
            if (!endList) {
                livePlaylist = true;
                mediaDurationSeconds = 0;
            } else if (!livePlaylist && !waitingForMasterChange) {
                // Only finite VOD may raise duration. Live windows must not.
                // Freeze duration while waiting for playlistRemove — post-EOS FCUP can
                // deliver a longer next-item body and poison /playback-info (7s ad → 15.6).
                double duration = sumMediaDurationSeconds(body);
                if (duration > 0 && duration > mediaDurationSeconds) {
                    mediaDurationSeconds = duration;
                }
            }
            int hash = body.hashCode();
            Integer prev = mediaBodyHashes.put(key, hash);
            if (postEosMediaRefreshing && prev != null && prev != hash) {
                postEosMediaChanged = true;
            }
        }
    }

    public boolean isLivePlaylist() {
        return livePlaylist;
    }

    /**
     * @return true if a FCUP refresh for this URI should be sent now (rate-limited).
     */
    public boolean shouldRefreshPlaylist(String remoteUri, long minIntervalNanos) {
        String key = normalizeUri(remoteUri);
        long now = System.nanoTime();
        Long prev = lastFcupRefreshNanos.get(key);
        if (prev != null && now - prev < minIntervalNanos) {
            return false;
        }
        lastFcupRefreshNanos.put(key, now);
        return true;
    }

    public void setPlaybackRate(double playbackRate) {
        this.playbackRate = playbackRate <= 0 ? 0 : 1;
    }

    public void setActionAtItemEnd(int actionAtItemEnd) {
        this.actionAtItemEnd = actionAtItemEnd;
    }

    public int getActionAtItemEnd() {
        return actionAtItemEnd;
    }

    public void invalidatePlaylists() {
        playlists.clear();
        lastFcupRefreshNanos.clear();
        mediaDurationSeconds = 0;
    }

    static double sumMediaDurationSeconds(String mediaPlaylistBody) {
        if (mediaPlaylistBody == null || mediaPlaylistBody.isBlank()) {
            return 0;
        }
        try {
            MediaPlaylist playlist = new MediaPlaylistParser(ParsingMode.LENIENT).readPlaylist(mediaPlaylistBody);
            double sum = 0;
            for (MediaSegment segment : playlist.mediaSegments()) {
                sum += segment.duration();
            }
            if (sum > 0) {
                return sum;
            }
        } catch (Exception ignored) {
            // fall through to line scan
        }
        // Same EXTINF scan as protocol (caller paths are ENDLIST VOD bodies).
        return EndListDuration.sumSeconds(mediaPlaylistBody);
    }

    public void updateMasterPlaylist(String rewrittenMaster) {
        putPlaylist(remoteMasterUri, rewrittenMaster);
    }

    public boolean recordMasterIfChanged(String rewrittenMaster) {
        if (lastMasterBody != null && rewrittenMaster.equals(lastMasterBody)) {
            return false;
        }
        lastMasterBody = rewrittenMaster;
        updateMasterPlaylist(rewrittenMaster);
        return true;
    }

    /** Track raw (pre-AVC-filter) master; returns true when bytes differ from last EOS cycle. */
    public boolean recordRawMasterIfChanged(String rawMaster) {
        if (rawMaster == null) {
            return false;
        }
        if (lastRawMasterBody != null && rawMaster.equals(lastRawMasterBody)) {
            return false;
        }
        lastRawMasterBody = rawMaster;
        return true;
    }

    public String getLastRawMasterBody() {
        return lastRawMasterBody;
    }

    public Set<String> failedMediaUris() {
        return Set.copyOf(failedMediaUris);
    }

    /** @return true if this URI was not already marked failed */
    public boolean noteFailedMediaUri(String remoteUri) {
        if (remoteUri == null || remoteUri.isBlank()) {
            return false;
        }
        return failedMediaUris.add(normalizeUri(remoteUri));
    }

    public boolean isFailedMediaUri(String remoteUri) {
        return remoteUri != null && failedMediaUris.contains(normalizeUri(remoteUri));
    }

    /**
     * After ad EOS the sender often keeps the same master URI list and only updates mediadata.
     * Re-queue media FCUP so we can detect that and restart.
     */
    public void beginPostEosMediaRefresh(List<String> remoteMediaUris) {
        postEosMediaRefreshing = true;
        postEosMediaChanged = false;
        pendingMediaUris.clear();
        if (remoteMediaUris != null) {
            for (String uri : remoteMediaUris) {
                pendingMediaUris.add(normalizeUri(uri));
            }
        }
        nextMediaUriIndex = 0;
    }

    public boolean isPostEosMediaRefreshing() {
        return postEosMediaRefreshing;
    }

    /** @return true if any mediadata body changed during the refresh */
    public boolean finishPostEosMediaRefresh() {
        postEosMediaRefreshing = false;
        boolean changed = postEosMediaChanged;
        postEosMediaChanged = false;
        return changed;
    }

    public void cancelPostEosMediaRefresh() {
        postEosMediaRefreshing = false;
        postEosMediaChanged = false;
    }

    public void resetPostEosMediaSweep() {
        postEosMediaSweepDone = false;
        postEosMasterPollCount = 0;
    }

    public void markPostEosMediaSweepDone() {
        postEosMediaSweepDone = true;
    }

    public boolean isPostEosMediaSweepDone() {
        return postEosMediaSweepDone;
    }

    /**
     * Count a master-only poll while waiting after EOS. Every {@code everyN} polls (inclusive),
     * allow another mediadata FCUP sweep — senders often keep the same master and only update
     * VOD mediadata on ad→content.
     *
     * @param everyN must be &gt;= 1; values &lt;= 0 disable periodic resweep
     */
    public boolean noteMasterPollAndShouldResweepMedia(int everyN) {
        if (everyN <= 0) {
            return false;
        }
        postEosMasterPollCount++;
        if (postEosMasterPollCount % everyN != 0) {
            return false;
        }
        postEosMediaSweepDone = false;
        return true;
    }

    public int getPostEosMasterPollCount() {
        return postEosMasterPollCount;
    }

    public boolean isWaitingForMasterChange() {
        return waitingForMasterChange;
    }

    public void setWaitingForMasterChange(boolean waitingForMasterChange) {
        this.waitingForMasterChange = waitingForMasterChange;
        if (!waitingForMasterChange) {
            cancelPostEosMediaRefresh();
            postEosMediaSweepDone = false;
            postEosMasterPollCount = 0;
        }
    }

    public String getPlaylist(String remoteUri) {
        return playlists.get(normalizeUri(remoteUri));
    }

    public void storeMasterPlaylist(String rewrittenMaster, List<String> remoteMediaUris) throws PlaylistParserException {
        // rewrittenMaster uses local http URLs for the media consumer; remoteMediaUris stay
        // mlhls://… so FCUP prefetch talks to the AirPlay client, not loopback.
        if (remoteMediaUris == null || remoteMediaUris.isEmpty()) {
            throw new PlaylistParserException("No media playlists found in master playlist");
        }
        masterReceived = true;
        lastMasterBody = rewrittenMaster;
        putPlaylist(remoteMasterUri, rewrittenMaster);
        pendingMediaUris.clear();
        videoMediaUris.clear();
        List<String> audioOrOther = new ArrayList<>();
        for (String uri : remoteMediaUris) {
            String normalized = normalizeUri(uri);
            if (HlsMediaUriClassifier.isLikelyVideo(normalized)) {
                videoMediaUris.add(normalized);
            } else {
                audioOrOther.add(normalized);
            }
        }
        // Plain video URI first. A language-bound video path is not in the master and
        // comes back empty (206); the listed itag is the one the sender fills.
        pendingMediaUris.addAll(videoMediaUris);
        pendingMediaUris.addAll(audioOrOther);
        nextMediaUriIndex = 0;
    }

    /** True when at least one video mediadata body is cached (safe to start the player). */
    public boolean hasCachedVideoMedia() {
        for (String uri : videoMediaUris) {
            if (playlists.containsKey(uri)) {
                return true;
            }
        }
        for (String key : playlists.keySet()) {
            if (HlsMediaUriClassifier.isLikelyVideo(key)) {
                return true;
            }
        }
        return false;
    }

    public int videoMediaUriCount() {
        return videoMediaUris.size();
    }

    /** @see HlsMediaUriClassifier#isLikelyVideo(String) */
    static boolean isLikelyVideoMediaUri(String uri) {
        return HlsMediaUriClassifier.isLikelyVideo(uri);
    }

    public boolean hasMoreMediaUris() {
        return nextMediaUriIndex < pendingMediaUris.size();
    }

    private int videoFallbackAttempts;

    /**
     * One lower rung after a video FCUP 404. A longer walk was answered with 404
     * on every remaining mediadata URI in that session.
     */
    public boolean tryConsumeVideoFallback() {
        if (videoFallbackAttempts >= 1) {
            return false;
        }
        videoFallbackAttempts++;
        return true;
    }

    /** Stop FCUP media prefetch (e.g. on EOS) so late responses don't starve master refresh. */
    public void abortMediaPrefetch() {
        nextMediaUriIndex = pendingMediaUris.size();
    }

    public String nextMediaUri() {
        if (!hasMoreMediaUris()) {
            return null;
        }
        return pendingMediaUris.get(nextMediaUriIndex++);
    }

    public boolean allPlaylistsFetched() {
        return masterReceived && !pendingMediaUris.isEmpty() && nextMediaUriIndex >= pendingMediaUris.size();
    }

    public boolean isPlaybackStarted() {
        return playbackStarted;
    }

    public void markPlaybackStarted() {
        playbackStarted = true;
    }

    static List<String> extractMediaUris(String masterPlaylist) throws PlaylistParserException {
        return HlsUriRewrite.extractMediaUris(masterPlaylist);
    }

    private static String normalizeUri(String uri) {
        return uri.split("\\?")[0];
    }

    public int pendingMediaUriCount() {
        return pendingMediaUris.size();
    }

    public int fetchedMediaPlaylistCount() {
        return Math.max(0, nextMediaUriIndex);
    }

    @Override
    public String toString() {
        return "HlsPlaylistState{master=" + masterReceived
                + ", mediaUris=" + pendingMediaUris.size()
                + ", fetched=" + fetchedMediaPlaylistCount()
                + ", playlists=" + playlists.size()
                + ", localUri=" + playlistUriLocal + "}";
    }
}
