package com.github.serezhka.airplay.app.gstreamer.hls;

import com.github.serezhka.airplay.app.common.hls.HlsPlaybackMath;
import com.github.serezhka.airplay.app.gstreamer.clock.ScrubClock;
import com.github.serezhka.airplay.app.gstreamer.display.GstFullscreenWindow;
import com.github.serezhka.airplay.app.gstreamer.display.GstVideoSinkFactory;
import com.sun.jna.Native;
import lombok.extern.slf4j.Slf4j;
import org.freedesktop.gstreamer.Bus;
import org.freedesktop.gstreamer.BusSyncReply;
import org.freedesktop.gstreamer.Element;
import org.freedesktop.gstreamer.ElementFactory;
import org.freedesktop.gstreamer.Format;
import org.freedesktop.gstreamer.Gst;
import org.freedesktop.gstreamer.Pad;
import org.freedesktop.gstreamer.PadProbeReturn;
import org.freedesktop.gstreamer.PadProbeType;
import org.freedesktop.gstreamer.Pipeline;
import org.freedesktop.gstreamer.State;
import org.freedesktop.gstreamer.event.SeekFlags;
import org.freedesktop.gstreamer.event.SeekType;
import org.freedesktop.gstreamer.interfaces.VideoOverlay;

import java.awt.Canvas;
import java.util.EnumSet;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * HLS URI playback via GStreamer {@code playbin3} + {@code hlsdemux2}.
 * <p>
 * Requires streams-aware {@code hlsdemux2} (do not demote it). Short VOD ENDLIST ads often
 * never post bus EOS — {@link #checkPositionAtEnd()} covers that.
 * <p>
 * Autoplug ({@link GstHlsAutoplug}): payload-aware {@link MpegTsContinuityFix} on
 * {@code tsdemux}, or {@code ignore-continuity-counter} when the element supports it.
 * <p>
 * Never {@code setState(NULL)} / {@code dispose()} a live adaptive playbin: the HTTP
 * stack underneath can abort the JVM on teardown ({@code playlistRemove}). {@link #stop()}
 * only pauses and orphans the native pipeline; {@link #start} builds a new one on
 * {@link Gst#getExecutor()}.
 * <p>
 * Orphans must stay strongly referenced: if the Java {@link Pipeline} is GC'd while still
 * PAUSED, the NativeObject reaper calls {@code dispose} and can hard-fault
 * ({@code Invalid memory access}) and stall the GStreamer service thread.
 */
@Slf4j
public final class GstHlsPipeline {

    /**
     * Soft-stopped playbins kept alive for the process lifetime. Do not clear or dispose.
     */
    private static final List<Pipeline> ORPHANED_PIPELINES = new CopyOnWriteArrayList<>();

    private final ScheduledExecutorService seekScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "hls-seek-retry");
        t.setDaemon(true);
        return t;
    });

    private volatile Runnable onEnded = () -> {};
    private volatile Runnable onPresented = () -> {};
    private volatile Runnable onSeekDisplayed = () -> {};
    /** Set when a user seek is accepted; cleared on the following ASYNC_DONE. */
    private volatile boolean seekPicturePending;
    private final AtomicBoolean presented = new AtomicBoolean();
    private Pipeline pipeline;
    private Element videoSink;
    private Canvas hlsCanvas;
    private VideoOverlay hlsOverlay;
    private String uri;
    private volatile Double pendingSeekSeconds;
    private final AtomicInteger seekAttempts = new AtomicInteger();
    private ScheduledFuture<?> seekRetry;
    private ScheduledFuture<?> endWatch;
    private volatile boolean paused;
    private volatile boolean ended;
    private volatile double positionBaseSeconds;
    private volatile long positionAnchorNanos;
    private volatile double playlistDurationSeconds;
    private volatile long lastEndedNotifyNanos;
    private volatile long startedAtNanos;
    /** Wall-clock position must not run until the pipeline reports a real media clock. */
    private volatile boolean mediaClockTrusted;
    private final ScrubClock scrubClock = new ScrubClock();
    private volatile double volumeLinear = 1.0;
    private volatile int pipelineGeneration;
    /** Ignore bus EOS/errors while a new item URI is applied on the same playbin. */
    private volatile long ignoreBusUntilNanos;
    /**
     * playbin keeps the previous item's PTS across a URI change until a seek to 0 lands.
     * Reporting that PTS makes the sender start the next item at the old minute.
     */
    private volatile boolean positionResetPending;
    /** Ignore a transient near-zero query while the playbin is still leaving READY. */
    private volatile long acceptResetAfterNanos;
    private int positionResetTries;
    private boolean positionResetSawLow;
    private int pipelineBuilds;
    private int uriRetargets;
    private final Object pipelineLock = new Object();
    /** CONTINUITY bus spam can stall the JVM logger; coalesce. */
    private long lastContinuityLogNanos;
    private int continuitySuppressed;

    public void start(String playlistUri, double volumeLinear) {
        // Build on the GStreamer service thread — never on Netty (same rule as teardown).
        Runnable build = () -> {
            synchronized (pipelineLock) {
                if (pipeline != null) {
                    retargetLocked(playlistUri, volumeLinear);
                    return;
                }
                orphanPipelineLocked("replace");
                uri = playlistUri;
                paused = false;
                ended = false;
                positionBaseSeconds = 0;
                // Wall clock starts with the first picture, not with pipeline preroll.
                positionAnchorNanos = 0;
                startedAtNanos = System.nanoTime();
                lastEndedNotifyNanos = 0;
                mediaClockTrusted = false;
                continuitySuppressed = 0;
                lastContinuityLogNanos = 0;
                this.volumeLinear = HlsPlaybackMath.clampVolume(volumeLinear);
                buildPipeline();
            }
        };
        if (Thread.currentThread().getName().startsWith("gstreamer service thread")) {
            build.run();
            return;
        }
        try {
            Gst.getExecutor().submit(build).get(20, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("HLS start interrupted");
        } catch (ExecutionException | TimeoutException e) {
            log.warn("HLS start failed: {}", e.toString());
        }
    }

    private void buildPipeline() {
        boolean headless = Boolean.parseBoolean(System.getProperty("airplay.gst.hls.headless", "false"));
        GstVideoSinkFactory.Result display = null;
        if (headless) {
            videoSink = ElementFactory.make("fakesink", "hls-sink");
            // Keep clock sync in headless smoke tests too.
            videoSink.set("sync", true);
            videoSink.set("async", false);
        } else {
            // sync=true: share pipeline clock with playbin audio (avoids free-run desync).
            display = GstVideoSinkFactory.create("hls", true);
            videoSink = display.sink();
            disableQos(videoSink);
        }

        final int generation = ++pipelineGeneration;
        if (org.freedesktop.gstreamer.Registry.get().lookupFeature("playbin3") == null) {
            throw new IllegalStateException("playbin3 is required for HLS (install gstreamer1.0-plugins-base)");
        }
        pipeline = (Pipeline) Gst.parseLaunch("playbin3 name=hls");
        pipeline.set("uri", uri);
        pipeline.set("volume", volumeLinear);
        pipeline.set("video-sink", videoSink);
        if (headless) {
            // Mirror already forces fakesink audio under airplay.gst.appsink; HLS must too —
            // autoaudiosink/pulsesink on headless runners can stall preroll (POSITION stays 0).
            Element audioSink = ElementFactory.make("fakesink", "hls-audio-sink");
            audioSink.set("sync", true);
            audioSink.set("async", false);
            pipeline.set("audio-sink", audioSink);
        }
        GstHlsAutoplug.install(pipeline);
        watchFirstPicture(videoSink);
        log.info("HLS pipeline using playbin3 headless={}", headless);

        if (!headless && display != null && display.overlay() && display.canvas() != null) {
            hlsCanvas = display.canvas();
            Element overlaySink = GstVideoSinkFactory.overlayTarget(videoSink, "hls-sink");
            hlsOverlay = VideoOverlay.wrap(overlaySink);
            pipeline.getBus().setSyncHandler(message -> {
                if (!VideoOverlay.isPrepareWindowHandleMessage(message)) {
                    return BusSyncReply.PASS;
                }
                // Never invokeAndWait(EDT) from a GST sync handler — deadlocks d3d11 on Windows.
                bindHlsOverlay();
                return BusSyncReply.DROP;
            });
            presentHlsWindow();
        }

        pipelineBuilds++;
        pipeline.getBus().connect((Bus.EOS) source -> {
            if (generation != pipelineGeneration || uri == null || busIgnored()) {
                return;
            }
            markEndedAndRefresh("EOS");
        });
        pipeline.getBus().connect((Bus.ERROR) (source, code, message) -> {
            if (generation != pipelineGeneration || uri == null || ended || busIgnored()) {
                return;
            }
            log.error("HLS pipeline error: code={} message={}", code, message);
            // Demux "Invalid manifest" after ad often never delivers bus EOS — treat as end.
            if (message != null && message.toLowerCase().contains("manifest")) {
                markEndedAndRefresh("ERROR " + message);
            }
        });
        pipeline.getBus().connect((Bus.WARNING) (source, code, message) -> {
            if (generation != pipelineGeneration) {
                return;
            }
            if (message != null && message.contains("CONTINUITY")) {
                continuitySuppressed++;
                long now = System.nanoTime();
                if (now - lastContinuityLogNanos < 2_000_000_000L) {
                    return;
                }
                log.warn("HLS CONTINUITY x{} (latest: {})", continuitySuppressed, message);
                continuitySuppressed = 0;
                lastContinuityLogNanos = now;
                return;
            }
            // VA "code not implemented" / invalid buffer storms map 1:1 to periodic smear.
            if (message != null && (message.contains("code not implemented")
                    || message.contains("invalid video buffer"))) {
                continuitySuppressed++;
                long now = System.nanoTime();
                if (now - lastContinuityLogNanos < 2_000_000_000L) {
                    return;
                }
                log.warn("HLS decode/display warn x{} (latest: {})", continuitySuppressed, message);
                continuitySuppressed = 0;
                lastContinuityLogNanos = now;
                return;
            }
            log.warn("HLS pipeline warning: code={} message={}", code, message);
        });
        pipeline.getBus().connect((Bus.ASYNC_DONE) source -> {
            if (generation != pipelineGeneration) {
                return;
            }
            tryPendingSeek("async-done");
            ensurePlaying("async-done");
            noteSeekPicture();
        });
        pipeline.getBus().connect((Bus.DURATION_CHANGED) source -> {
            if (generation != pipelineGeneration) {
                return;
            }
            tryPendingSeek("duration");
        });
        pipeline.getBus().connect((Bus.STATE_CHANGED) (source, old, current, pending) -> {
            if (generation != pipelineGeneration) {
                return;
            }
            if (source == pipeline && current == State.PLAYING) {
                tryPendingSeek("playing");
            }
        });

        pipeline.play();
        tryPendingSeek("start");
        // Short VOD ENDLIST items often never post bus EOS; poll duration vs position.
        endWatch = seekScheduler.scheduleAtFixedRate(this::checkPositionAtEnd, 400, 200, TimeUnit.MILLISECONDS);
        log.info("HLS pipeline started uri={}", uri);
    }

    /**
     * Pause and detach the native playbin without {@code setState(NULL)}.
     * Caller must hold {@link #pipelineLock}. Safe from any thread for the Java-side
     * bookkeeping; the pause itself is best-effort if GST is mid-callback.
     */
    private void orphanPipelineLocked(String reason) {
        pipelineGeneration++;
        cancelSeekRetry();
        cancelEndWatch();
        Pipeline orphan = pipeline;
        pipeline = null;
        videoSink = null;
        // Leave the shared frame up. The next stream or mirror replaces the child.
        hlsCanvas = null;
        hlsOverlay = null;
        if (orphan == null) {
            return;
        }
        boolean disposeOrphans = Boolean.getBoolean("airplay.gst.test.disposeOrphans");
        if (disposeOrphans) {
            log.info("HLS pipeline disposing orphan ({}) for test teardown", reason);
            try {
                orphan.setState(State.NULL);
                orphan.dispose();
            } catch (Throwable t) {
                log.debug("HLS dispose-on-orphan failed: {}", t.toString());
            }
            return;
        }
        log.info("HLS pipeline orphaned ({}); skipping setState(NULL)", reason);
        try {
            orphan.setState(State.PAUSED);
        } catch (Throwable t) {
            log.debug("HLS pause-on-orphan failed: {}", t.toString());
        }
        // Pin the Java wrapper: otherwise GC → NativeObject reaper dispose on PAUSED → crash.
        ORPHANED_PIPELINES.add(orphan);
        if (ORPHANED_PIPELINES.size() == 8 || ORPHANED_PIPELINES.size() % 32 == 0) {
            log.warn("HLS soft-stop orphan count={}", ORPHANED_PIPELINES.size());
        }
    }

    public void stop() {
        Runnable stop = () -> {
            synchronized (pipelineLock) {
                pendingSeekSeconds = null;
                seekAttempts.set(0);
                paused = false;
                ended = false;
                positionBaseSeconds = 0;
                positionAnchorNanos = 0;
                playlistDurationSeconds = 0;
                lastEndedNotifyNanos = 0;
                startedAtNanos = 0;
                mediaClockTrusted = false;
                scrubClock.clear();
                presented.set(false);
                seekPicturePending = false;
                uri = null;
                orphanPipelineLocked("stop");
            }
        };
        if (Thread.currentThread().getName().startsWith("gstreamer service thread")) {
            stop.run();
            return;
        }
        try {
            Gst.getExecutor().submit(stop).get(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("HLS stop interrupted");
            synchronized (pipelineLock) {
                uri = null;
                orphanPipelineLocked("stop-interrupted");
            }
        } catch (ExecutionException | TimeoutException e) {
            log.warn("HLS stop deferred: {}", e.toString());
            synchronized (pipelineLock) {
                uri = null;
                orphanPipelineLocked("stop-deferred");
            }
        }
    }

    public void pause() {
        if (pipeline == null || ended) {
            return;
        }
        // Anchor on the position we already told the sender. A raw demux query
        // here is the earlier keyframe and would walk the timeline backward.
        double reported = currentPositionSeconds();
        positionBaseSeconds = reported > 0 ? reported : positionBaseSeconds;
        paused = true;
        pipeline.pause();
        log.debug("HLS paused at {}s", positionBaseSeconds);
    }

    public void resume() {
        if (pipeline == null) {
            return;
        }
        boolean wasPaused = paused;
        ended = false;
        paused = false;
        positionAnchorNanos = System.nanoTime();
        double pos = positionBaseSeconds;
        pipeline.play();
        // Flush seek after PAUSED→PLAYING so the picture does not stay frozen.
        // Only when leaving pause — never on redundant rate=1 while already playing.
        if (wasPaused && pos > 0.05) {
            pendingSeekSeconds = pos;
            seekAttempts.set(0);
            tryPendingSeek("resume");
        }
        log.debug("HLS resumed from {}s (wasPaused={})", pos, wasPaused);
    }

    public void seek(double positionSeconds) {
        if (HlsPlaybackMath.isAbsurdSeek(positionSeconds)) {
            if (positionSeconds > HlsPlaybackMath.ABSURD_SEEK_SECONDS) {
                log.warn("Ignoring absurd HLS seek to {}s", positionSeconds);
            }
            return;
        }
        ended = false;
        positionBaseSeconds = positionSeconds;
        positionAnchorNanos = System.nanoTime();
        // A caller asked for this position. Stop hiding the previous item's clock,
        // or a resume/start offset stays pinned at 0 and the sender seeks back.
        positionResetPending = false;
        acceptResetAfterNanos = 0;
        // Demux often answers with the previous picture or an earlier keyframe.
        // Hold the scrub clock so /playback-info does not step backward.
        scrubClock.arm(positionSeconds);
        paused = false;
        if (pipeline != null) {
            pipeline.play();
        }
        pendingSeekSeconds = positionSeconds;
        seekAttempts.set(0);
        tryPendingSeek("request");
    }

    public void noteMediaDuration(double seconds) {
        if (seconds > playlistDurationSeconds) {
            playlistDurationSeconds = seconds;
        }
    }

    public void setVolume(double volumeLinear) {
        this.volumeLinear = HlsPlaybackMath.clampVolume(volumeLinear);
        if (pipeline != null) {
            pipeline.set("volume", this.volumeLinear);
        }
    }

    public boolean isActive() {
        return pipeline != null || uri != null;
    }

    /** How many playbins were constructed (a URI change on the same one does not count). */
    int pipelineBuilds() {
        return pipelineBuilds;
    }

    /** How many times a new item replaced the URI without closing the window. */
    int uriRetargets() {
        return uriRetargets;
    }

    private void retargetLocked(String playlistUri, double volumeLinear) {
        // Hide the old minute before any playback-info read can observe it.
        positionResetPending = true;
        acceptResetAfterNanos = System.nanoTime() + 5_000_000_000L;
        positionResetTries = 0;
        positionResetSawLow = false;
        uri = playlistUri;
        paused = false;
        ended = false;
        positionBaseSeconds = 0;
        positionAnchorNanos = 0;
        startedAtNanos = System.nanoTime();
        lastEndedNotifyNanos = 0;
        mediaClockTrusted = false;
        playlistDurationSeconds = 0;
        continuitySuppressed = 0;
        lastContinuityLogNanos = 0;
        this.volumeLinear = HlsPlaybackMath.clampVolume(volumeLinear);
        presented.set(false);
        // The first-picture probe removes itself. A retarget must arm it again or the
        // next item never announces a frame and the sender stays on the spinner.
        watchFirstPicture(videoSink);
        seekPicturePending = false;
        scrubClock.clear();
        pendingSeekSeconds = null;
        cancelSeekRetry();
        // Old item's PTS must not meet the new item's clock (QoS then drops every frame).
        ignoreBusUntilNanos = System.nanoTime() + 1_500_000_000L;
        uriRetargets++;
        presentHlsWindow();
        log.info("HLS retarget uri={} (same window)", playlistUri);
        try {
            pipeline.setState(State.READY);
            pipeline.set("uri", playlistUri);
            pipeline.set("volume", volumeLinear);
            pipeline.setState(State.PAUSED);
            pendingSeekSeconds = 0.0;
            seekAttempts.set(0);
            tryPendingSeek("retarget");
            pipeline.play();
            seekScheduler.schedule(this::confirmPositionReset, 400, TimeUnit.MILLISECONDS);
        } catch (RuntimeException e) {
            log.warn("HLS retarget failed, rebuilding: {}", e.toString());
            orphanPipelineLocked("retarget-failed");
            uri = playlistUri;
            buildPipeline();
        }
    }

    /** Put the stream canvas back into the shared frame and rebind the overlay. */
    private void presentHlsWindow() {
        if (hlsCanvas == null) {
            return;
        }
        GstFullscreenWindow.placeFront(hlsCanvas);
        bindHlsOverlay();
    }

    private void bindHlsOverlay() {
        if (hlsOverlay == null || hlsCanvas == null) {
            return;
        }
        long hwnd = Native.getComponentID(hlsCanvas);
        if (hwnd != 0) {
            hlsOverlay.setWindowHandle(hwnd);
        }
        // The sink raises its own window as it maps. Put the held frame back above it.
        GstFullscreenWindow.raiseHold();
    }

    /** Drop the reset guard only after the playbin clock is actually near zero. */
    private void confirmPositionReset() {
        if (!positionResetPending || pipeline == null) {
            return;
        }
        double gst = querySeconds(false);
        boolean playing = false;
        try {
            playing = pipeline.isPlaying();
        } catch (RuntimeException ignored) {
            playing = false;
        }
        if (playing && gst > 0.05 && gst < 1.0) {
            if (positionResetSawLow) {
                positionResetPending = false;
                acceptResetAfterNanos = 0;
                scrubClock.clear();
                positionBaseSeconds = gst;
                positionAnchorNanos = System.nanoTime();
                return;
            }
            positionResetSawLow = true;
            seekScheduler.schedule(this::confirmPositionReset, 400, TimeUnit.MILLISECONDS);
            return;
        }
        positionResetSawLow = false;
        if (++positionResetTries > 15) {
            log.warn("HLS retarget position stayed at {}s", gst);
            positionResetPending = false;
            return;
        }
        pendingSeekSeconds = 0.0;
        tryPendingSeek("retarget");
        seekScheduler.schedule(this::confirmPositionReset, 400, TimeUnit.MILLISECONDS);
    }

    private boolean busIgnored() {
        return System.nanoTime() < ignoreBusUntilNanos;
    }

    /** Late frames on a fresh item (large source PTS, young clock) must not be discarded. */
    private static void disableQos(Element sink) {
        if (sink == null) {
            return;
        }
        try {
            sink.set("qos", false);
        } catch (RuntimeException ignored) {
            // fakesink and some bins have no qos property
        }
    }

    public double currentPositionSeconds() {
        // Phone /playback-info must not run ahead of the first visible frame.
        // An explicit seek still publishes its target so the sender does not snap back to 0.
        if (!presented.get() && !ended) {
            return heldStartPositionSeconds();
        }
        // For a few seconds after a URI change, never publish the previous item's minute.
        if (System.nanoTime() < acceptResetAfterNanos) {
            scrubClock.clear();
            double gst = querySeconds(false);
            if (gst > 0.05 && gst < 1.0) {
                return gst;
            }
            return 0;
        }
        if (positionResetPending) {
            // Same rule after the timed window: one low sample must not clear the
            // guard. A later read of the old minute would stick in the scrub floor.
            scrubClock.clear();
            double gst = querySeconds(false);
            if (gst > 0.05 && gst < 1.0) {
                return gst;
            }
            return 0;
        }
        if (ended) {
            double dur = durationSeconds();
            return dur > 0 ? dur : positionBaseSeconds;
        }
        maybeTrustWallClockFallback();
        double pos = scrubClock.report(rawPositionSeconds(), wallClockSeconds());
        checkPositionAtEnd(pos);
        return ended ? durationSeconds() : pos;
    }

    /** Seek target, or the start offset already accepted, until the first picture. */
    private double heldStartPositionSeconds() {
        Double seek = pendingSeekSeconds;
        if (seek != null && seek >= 0.05) {
            return seek;
        }
        if (positionBaseSeconds >= 0.05) {
            return positionBaseSeconds;
        }
        return 0;
    }

    /** Raw pipeline clock position (0 if unknown) — for smoke tests. */
    double pipelinePositionSeconds() {
        return querySeconds(false);
    }

    public double durationSeconds() {
        // Playlist ENDLIST sum is the item length the sender expects. Pipeline duration for HLS ads
        // is often hours (wrong demux timeline) and must not win.
        if (playlistDurationSeconds > 0) {
            return playlistDurationSeconds;
        }
        double gst = querySeconds(true);
        if (gst > 0 && gst <= 86_400) {
            return gst;
        }
        return 0;
    }

    public boolean isPaused() {
        return paused || ended;
    }

    /** True after VOD/EOS — {@code /playback-info} should still report rate=1 (playing at end). */
    public boolean isEnded() {
        return ended;
    }

    private void checkPositionAtEnd() {
        if (ended || uri == null || paused) {
            return;
        }
        maybeTrustWallClockFallback();
        checkPositionAtEnd(rawPositionSeconds());
    }

    private void checkPositionAtEnd(double pos) {
        if (ended || uri == null || paused || !mediaClockTrusted || positionResetPending) {
            return;
        }
        double playlist = playlistDurationSeconds;
        // Need a real ENDLIST length and a bit of play time so a bad open/seek isn't EOS at t=0.
        if (playlist <= 0.5 || startedAtNanos == 0) {
            return;
        }
        if (System.nanoTime() - startedAtNanos < 1_500_000_000L) {
            return;
        }
        if (pos >= playlist - 0.05) {
            markEndedAndRefresh("position-at-end");
        }
    }

    private double wallClockSeconds() {
        if (paused || positionAnchorNanos == 0) {
            return positionBaseSeconds;
        }
        double elapsed = (System.nanoTime() - positionAnchorNanos) / 1_000_000_000.0;
        double wall = Math.max(0, positionBaseSeconds + elapsed);
        double playlist = playlistDurationSeconds;
        return playlist > 0 ? Math.min(wall, playlist) : wall;
    }

    private double rawPositionSeconds() {
        double playlist = playlistDurationSeconds;
        double gst = querySeconds(false);
        if (positionResetPending) {
            return 0;
        }
        // Ignore GST positions past the VOD length — hlsdemux2 sometimes uses a huge media clock.
        if (gst > 0 && (playlist <= 0 || gst <= playlist + 1.0)) {
            trustMediaClock("gst-position");
            return gst;
        }
        // Until trusted, do not invent progress from wall-clock (false EOS before picture).
        if (!mediaClockTrusted) {
            return 0;
        }
        if (paused || positionAnchorNanos == 0) {
            return positionBaseSeconds;
        }
        double elapsed = (System.nanoTime() - positionAnchorNanos) / 1_000_000_000.0;
        double wall = Math.max(0, positionBaseSeconds + elapsed);
        return playlist > 0 ? Math.min(wall, playlist) : wall;
    }

    /**
     * playbin3 on some GStreamer builds never exposes a usable POSITION (and headless
     * fakesink may skip BUFFER probes). After the first picture, wall clock is a safe
     * playback-info source.
     */
    private void maybeTrustWallClockFallback() {
        if (mediaClockTrusted || uri == null || paused || ended) {
            return;
        }
        if (presented.get()) {
            trustMediaClock("first-picture");
        }
        // Wall clock before the first picture made the sender timeline run while
        // the sink was still blank.
    }

    boolean picturePresented() {
        return presented.get();
    }

    private void trustMediaClock(String reason) {
        if (mediaClockTrusted) {
            return;
        }
        mediaClockTrusted = true;
        if (positionAnchorNanos == 0) {
            positionAnchorNanos = System.nanoTime();
        }
        log.debug("HLS media clock trusted ({})", reason);
    }

    private void markEndedAndRefresh(String reason) {
        long now = System.nanoTime();
        if (now - lastEndedNotifyNanos < 1_500_000_000L) {
            log.debug("Skipping duplicate HLS end notify ({})", reason);
            return;
        }
        lastEndedNotifyNanos = now;
        ended = true;
        cancelEndWatch();
        double dur = durationSeconds();
        if (dur > 0) {
            positionBaseSeconds = dur;
        }
        // Local player stop at item end.
        // Do not call Playback.onPause — that emits reverse "paused"
        // and the sender treats it as a user pause (blocks playlistRemove).
        if (pipeline != null) {
            try {
                pipeline.pause();
            } catch (Throwable t) {
                log.debug("HLS pause-at-end failed: {}", t.toString());
            }
        }
        paused = true;
        log.info("HLS ended ({}), requesting playlist refresh for {}", reason, uri);
        onEnded.run();
    }

    public void setOnEnded(Runnable onEnded) {
        this.onEnded = onEnded == null ? () -> {} : onEnded;
    }

    public void setOnPresented(Runnable onPresented) {
        this.onPresented = onPresented == null ? () -> {} : onPresented;
    }

    public void setOnSeekDisplayed(Runnable onSeekDisplayed) {
        this.onSeekDisplayed = onSeekDisplayed == null ? () -> {} : onSeekDisplayed;
    }

    /** First buffer on the sink is the frame that is about to be shown. */
    private void watchFirstPicture(Element sink) {
        if (sink == null) {
            return;
        }
        Pad pad = sink.getStaticPad("sink");
        if (pad == null) {
            log.warn("HLS sink has no sink pad; picture announcement will use the fallback");
            return;
        }
        pad.addProbe(PadProbeType.BUFFER, (probed, info) -> {
            notePresented();
            return PadProbeReturn.REMOVE;
        });
    }

    private void notePresented() {
        if (uri == null || !presented.compareAndSet(false, true)) {
            return;
        }
        // Preroll must not be published as playback time. The picture is the start mark.
        positionAnchorNanos = System.nanoTime();
        trustMediaClock("first-picture");
        log.info("HLS first picture");
        try {
            onPresented.run();
        } catch (RuntimeException e) {
            log.warn("HLS picture callback failed: {}", e.toString());
        }
    }

    /** New picture after a user seek. Sends {@code playing} with the scrub clock. */
    private void noteSeekPicture() {
        if (!seekPicturePending || uri == null) {
            return;
        }
        seekPicturePending = false;
        log.debug("HLS seek picture at {}s", currentPositionSeconds());
        try {
            onSeekDisplayed.run();
        } catch (RuntimeException e) {
            log.warn("HLS seek picture callback failed: {}", e.toString());
        }
    }

    private void cancelEndWatch() {
        ScheduledFuture<?> future = endWatch;
        endWatch = null;
        if (future != null) {
            future.cancel(false);
        }
    }

    private void ensurePlaying(String reason) {
        if (pipeline == null || paused) {
            return;
        }
        pipeline.play();
        log.debug("HLS ensure PLAYING ({})", reason);
    }

    private void tryPendingSeek(String reason) {
        Double seek = pendingSeekSeconds;
        Pipeline pipe = pipeline;
        if (seek == null || pipe == null) {
            return;
        }
        if (seek < 0.05 && !positionResetPending
                && ("start".equals(reason) || reason.startsWith("retry-"))) {
            pendingSeekSeconds = null;
            seekAttempts.set(0);
            cancelSeekRetry();
            positionBaseSeconds = 0;
            positionAnchorNanos = System.nanoTime();
            log.debug("Skipping no-op HLS seek to {}s ({})", seek, reason);
            return;
        }
        long ns = (long) (seek * 1_000_000_000L);
        boolean ok = pipe.seek(
                1.0,
                Format.TIME,
                EnumSet.of(SeekFlags.FLUSH, SeekFlags.KEY_UNIT),
                SeekType.SET,
                ns,
                SeekType.NONE,
                -1);
        log.debug("HLS seek to {}s -> {} ({})", seek, ok, reason);
        if (ok) {
            pendingSeekSeconds = null;
            seekAttempts.set(0);
            cancelSeekRetry();
            positionBaseSeconds = seek;
            positionAnchorNanos = System.nanoTime();
            if (!paused) {
                pipe.play();
            }
            if ("request".equals(reason) || reason.startsWith("retry-")) {
                seekPicturePending = true;
            }
            return;
        }
        int attempt = seekAttempts.incrementAndGet();
        if (attempt > 40) {
            log.warn("Giving up HLS seek to {}s after {} attempts", seek, attempt);
            pendingSeekSeconds = null;
            cancelSeekRetry();
            return;
        }
        cancelSeekRetry();
        seekRetry = seekScheduler.schedule(() -> tryPendingSeek("retry-" + attempt), 250, TimeUnit.MILLISECONDS);
    }

    private void cancelSeekRetry() {
        ScheduledFuture<?> future = seekRetry;
        seekRetry = null;
        if (future != null) {
            future.cancel(false);
        }
    }

    private double querySeconds(boolean duration) {
        Pipeline pipe = pipeline;
        if (pipe == null) {
            return 0;
        }
        try {
            long nanos = duration
                    ? pipe.queryDuration(TimeUnit.NANOSECONDS)
                    : pipe.queryPosition(TimeUnit.NANOSECONDS);
            if (nanos <= 0 || nanos == Long.MAX_VALUE) {
                return 0;
            }
            return nanos / 1_000_000_000.0;
        } catch (Exception e) {
            return 0;
        }
    }

}

