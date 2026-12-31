package com.github.serezhka.airplay.app.ffmpeg.hls;

import com.github.serezhka.airplay.app.common.hls.HlsPlaybackClock;
import com.github.serezhka.airplay.app.common.hls.HlsPlaybackMath;
import com.github.serezhka.airplay.app.ffmpeg.process.FfplayProcess;
import com.github.serezhka.airplay.app.common.support.NativeProcessLog;
import lombok.extern.slf4j.Slf4j;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * HLS playback via system {@code ffplay} (native SDL video + Pulse audio).
 * Semantics mirror {@code GstHlsPipeline} for AirPlay (position, pause, seek, volume, EOS).
 */
@Slf4j
public final class FfmpegHlsPipeline {

    private static final long EOS_DEBOUNCE_NS = 1_500_000_000L;
    /** Exits faster than this after start are treated as open failures, not real EOS. */
    private static final long MIN_PLAY_BEFORE_EOS_NS = 2_000_000_000L;
    private static final int MAX_EARLY_EXIT_RETRIES = 4;
    private static final double ABSURD_SEEK_SECONDS = HlsPlaybackMath.ABSURD_SEEK_SECONDS;

    private final AtomicBoolean stopRequested = new AtomicBoolean();
    private final AtomicBoolean paused = new AtomicBoolean();
    private final AtomicBoolean ended = new AtomicBoolean();
    private final AtomicBoolean userStopped = new AtomicBoolean();
    private final AtomicLong epoch = new AtomicLong();
    private final AtomicReference<Double> pendingSeekSeconds = new AtomicReference<>();
    private volatile Runnable onEnded = () -> {};
    private volatile Runnable onPresented = () -> {};
    private volatile Runnable onSeekDisplayed = () -> {};
    private volatile boolean replacementClockPending;
    private volatile boolean pictureAnnounced;
    private final Object processLock = new Object();

    private volatile String uri;
    private volatile double volumeLinear = 1.0;
    private volatile boolean fullscreen = true;
    private volatile double playlistDurationSeconds;
    private final HlsPlaybackClock clock = new HlsPlaybackClock();
    /** First status-line clock seen before the picture is actually moving. {@code NaN} = none. */
    private volatile double awaitingAdvanceFrom = Double.NaN;
    private volatile long lastEndedNotifyNanos;
    private volatile Thread playbackThread;
    private volatile Process ffplayProcess;
    /** Frozen window kept on screen until the seek replacement has a picture. */
    private volatile Process heldFrame;
    private volatile AtomicBoolean incomingPicture = new AtomicBoolean();

    /** Exclusive fullscreen ({@code -fs}) vs resizable window ({@code airplay.fullscreen}). */
    public void setFullscreen(boolean fullscreen) {
        this.fullscreen = fullscreen;
    }

    public void start(String playlistUri, double volume) {
        start(playlistUri, volume, 0);
    }

    /**
     * @param initialSeekSeconds position to open at (avoids start-then-seek race that kills the first ffplay)
     */
    public void start(String playlistUri, double volume, double initialSeekSeconds) {
        double seek = initialSeekSeconds > 0.05 && initialSeekSeconds < ABSURD_SEEK_SECONDS
                ? initialSeekSeconds : 0;
        // Soft playlist replace (ad→ad / ad→content): keep the held frame / same thread so the
        // SDL window does not flash closed between items.
        Thread existing = playbackThread;
        if (existing != null && existing.isAlive() && !userStopped.get()) {
            softReplace(playlistUri, volume, seek);
            return;
        }
        stop();
        volumeLinear = HlsPlaybackMath.clampVolume(volume);
        paused.set(false);
        ended.set(false);
        userStopped.set(false);
        stopRequested.set(false);
        playlistDurationSeconds = 0;
        clock.start(seek);
        awaitingAdvanceFrom = Double.NaN;
        lastEndedNotifyNanos = 0;
        pictureAnnounced = false;
        replacementClockPending = false;
        pendingSeekSeconds.set(seek > 0.05 ? seek : null);

        long myEpoch = epoch.get();
        // Bust HTTP cache so ffplay re-fetches playlists after ad→ad / ad→content.
        uri = withCacheBuster(playlistUri, myEpoch);

        Thread thread = new Thread(() -> runPlayback(myEpoch), "ffmpeg-hls");
        thread.setDaemon(true);
        playbackThread = thread;
        thread.start();
        log.info("HLS pipeline started (ffplay) uri={} ss={}", uri,
                seek > 0.05 ? String.format(Locale.US, "%.3f", seek) : "0");
    }

    /**
     * Swap the playlist without tearing down the playback thread / SDL window.
     * Freezes the current picture, then the loop opens the new URI as a held-frame replace.
     */
    private void softReplace(String playlistUri, double volume, double seekSeconds) {
        volumeLinear = HlsPlaybackMath.clampVolume(volume);
        paused.set(false);
        ended.set(false);
        userStopped.set(false);
        stopRequested.set(false);
        playlistDurationSeconds = 0;
        clock.start(seekSeconds);
        awaitingAdvanceFrom = Double.NaN;
        lastEndedNotifyNanos = 0;
        pictureAnnounced = false;
        replacementClockPending = true;
        // Non-null forces a new ffplay even when opening at 0 (URI change).
        pendingSeekSeconds.set(seekSeconds);
        uri = withCacheBuster(playlistUri, epoch.get());
        signalFfplay("STOP");
        log.info("HLS soft-replace uri={} ss={}", uri,
                seekSeconds > 0.05 ? String.format(Locale.US, "%.3f", seekSeconds) : "0");
    }

    public void stop() {
        epoch.incrementAndGet();
        userStopped.set(true);
        stopRequested.set(true);
        paused.set(false);
        ended.set(false);
        pendingSeekSeconds.set(null);
        destroyFfplay();
        destroyLoose(heldFrame);
        Thread thread = playbackThread;
        playbackThread = null;
        uri = null;
        playlistDurationSeconds = 0;
        clock.stop();
        awaitingAdvanceFrom = Double.NaN;
        if (thread != null && thread.isAlive()) {
            thread.interrupt();
            try {
                thread.join(3_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (thread.isAlive()) {
                log.warn("HLS thread still alive after join; epoch={} will ignore its updates", epoch.get());
            }
        }
    }

    public void pause() {
        if (!isActive() || ended.get()) {
            return;
        }
        clock.pauseAt(currentPositionSeconds());
        paused.set(true);
        // Freeze ffplay in place. Destroying it closes the SDL window (desktop shows through)
        // and a following /scrub has to reopen from scratch. Unix SIGSTOP / Windows NtSuspend
        // keep the last frame; only fall back to destroy when freeze is unavailable.
        if (!signalFfplay("STOP")) {
            destroyFfplay();
        }
        log.debug("HLS paused at {}s", clock.positionSeconds());
    }

    public void resume() {
        if (!isActive()) {
            return;
        }
        if (ended.get()) {
            log.debug("HLS resume ignored at EOS ({}s); waiting for next playlist", clock.positionSeconds());
            return;
        }
        paused.set(false);
        clock.resume();
        if (!signalFfplay("CONT")) {
            pendingSeekSeconds.set(clock.positionSeconds());
            log.debug("HLS resume reopening from {}s", clock.positionSeconds());
        } else {
            log.debug("HLS resumed from {}s", clock.positionSeconds());
        }
    }

    public void seek(double positionSeconds) {
        if (HlsPlaybackMath.isAbsurdSeek(positionSeconds)) {
            if (positionSeconds > ABSURD_SEEK_SECONDS) {
                log.warn("Ignoring absurd HLS seek to {}s", positionSeconds);
            }
            return;
        }
        ended.set(false);
        paused.set(false);
        // Stay on the scrub target until the replacement picture is moving.
        // Starting the wall clock here made the sender timeline run while the
        // window was still showing the previous frame.
        clock.seekUntilPicture(positionSeconds);
        awaitingAdvanceFrom = Double.NaN;
        replacementClockPending = true;
        pendingSeekSeconds.set(positionSeconds);
        // Leave the current ffplay stopped so its window stays up. The playback thread
        // opens the replacement and closes this one only after the new picture is up.
        signalFfplay("STOP");
        Process running;
        synchronized (processLock) {
            running = ffplayProcess;
        }
        if ((running == null || !running.isAlive()) && (heldFrame == null || !heldFrame.isAlive())) {
            log.debug("HLS seek queued to {}s", positionSeconds);
            return;
        }
        log.info("HLS seek requested to {}s", positionSeconds);
    }

    public void noteMediaDuration(double seconds) {
        if (seconds > playlistDurationSeconds) {
            playlistDurationSeconds = seconds;
        }
    }

    public void setVolume(double volume) {
        double next = HlsPlaybackMath.clampVolume(volume);
        if (Math.abs(next - volumeLinear) < 0.01) {
            return;
        }
        volumeLinear = next;
        // Live sink / session gain only — never reopen ffplay for volume (window flash).
        Process running = ffplayProcess;
        if (running != null && running.isAlive()) {
            if (!FfplayProcess.setLiveVolume(running.pid(), next)) {
                log.debug("Live volume unavailable for pid={}; keeping window, next spawn uses -volume={}",
                        running.pid(), Math.round(next * 100));
            }
        }
    }

    public boolean isActive() {
        return uri != null || (playbackThread != null && playbackThread.isAlive());
    }

    public boolean isPaused() {
        return paused.get() || ended.get();
    }

    public boolean isEnded() {
        return ended.get();
    }

    public double currentPositionSeconds() {
        if (ended.get()) {
            double dur = durationSeconds();
            return dur > 0 ? dur : clock.positionSeconds();
        }
        if (playlistDurationSeconds > 0) {
            clock.setDurationSeconds(playlistDurationSeconds);
        }
        // Wall clock only after a picture is on screen. Running it while ffplay is
        // still opening left the sender timeline ahead of the window.
        return clock.positionSeconds();
    }

    public double durationSeconds() {
        if (playlistDurationSeconds > 0) {
            return playlistDurationSeconds;
        }
        return 0;
    }

    /** Smoke tests: ffplay child still alive (A/V in one process). */
    public boolean audioSinkAlive() {
        return playerPid() > 0;
    }

    /** Smoke tests: same pid across a hold means the window was not closed. */
    public long playerPid() {
        Process p = ffplayProcess;
        return p != null && p.isAlive() ? p.pid() : -1;
    }

    /** Smoke tests: pid of the frozen window kept across a seek, or -1. */
    long heldFramePid() {
        Process p = heldFrame;
        return p != null && p.isAlive() ? p.pid() : -1;
    }

    /** ffplay prints {@code M-A:} / {@code M-V:} once a clock is running. {@code nan} is not a picture. */
    public static boolean ffplayStatusShowsPicture(String statusLine) {
        return statusClockSeconds(statusLine) != null;
    }

    /** Leading clock on an ffplay status line, or null when it is missing or {@code nan}. */
    public static Double statusClockSeconds(String statusLine) {
        if (statusLine == null) {
            return null;
        }
        int mark = markerIndex(statusLine);
        if (mark <= 0) {
            return null;
        }
        String head = statusLine.substring(0, mark).trim();
        if (head.isEmpty() || head.equalsIgnoreCase("nan")) {
            return null;
        }
        try {
            double value = Double.parseDouble(head);
            if (Double.isNaN(value) || value < 0 || value > ABSURD_SEEK_SECONDS) {
                return null;
            }
            return value;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static int markerIndex(String statusLine) {
        for (String marker : new String[]{" M-A:", " M-V:", " A-V:"}) {
            int at = statusLine.indexOf(marker);
            if (at >= 0) {
                return at;
            }
        }
        return -1;
    }

    private void runPlayback(long myEpoch) {
        int earlyExitRetries = 0;
        while (epoch.get() == myEpoch && !stopRequested.get() && !userStopped.get()) {
            if (paused.get() && pendingSeekSeconds.get() == null) {
                sleepQuiet(40);
                continue;
            }
            String playlistUri = uri;
            if (playlistUri == null) {
                break;
            }

            Process existing;
            synchronized (processLock) {
                existing = ffplayProcess;
            }
            boolean reuseFrozen = existing != null && existing.isAlive() && pendingSeekSeconds.get() == null;
            Process process;
            long startedAtNanos;
            double startAt;
            if (reuseFrozen) {
                process = existing;
                startAt = clock.positionSeconds();
                startedAtNanos = System.nanoTime();
                clock.latch(startAt);
            } else {
                Double seek = pendingSeekSeconds.getAndSet(null);
                startAt = seek != null && seek > 0.05 ? seek : clock.positionSeconds();
                if (startAt > 0.05) {
                    clock.seekUntilPicture(startAt);
                } else if (!clock.isPresented()) {
                    clock.start(0);
                }
                if (existing != null && existing.isAlive()) {
                    Process alreadyHeld = heldFrame;
                    if (alreadyHeld != null && alreadyHeld.isAlive() && alreadyHeld != existing) {
                        // A newer seek arrived before the previous replacement had a picture.
                        destroyLoose(existing);
                    } else {
                        heldFrame = existing;
                        synchronized (processLock) {
                            if (ffplayProcess == existing) {
                                ffplayProcess = null;
                            }
                        }
                    }
                }
                AtomicBoolean picture;
                try {
                    process = startFfplay(playlistUri, startAt, volumeLinear);
                    picture = incomingPicture;
                    startedAtNanos = System.nanoTime();
                } catch (Exception e) {
                    log.warn("HLS ffplay start failed, retrying: {}", e.toString());
                    if (seek != null && seek > 0.05) {
                        pendingSeekSeconds.compareAndSet(null, seek);
                    }
                    sleepQuiet(300);
                    continue;
                }
                synchronized (processLock) {
                    if (epoch.get() != myEpoch || stopRequested.get() || userStopped.get()) {
                        process.destroyForcibly();
                        continue;
                    }
                    // Publish pid before the first-picture wait. MPEG-TS clocks often
                    // latch at the container start PTS (~1.4s) during that window.
                    ffplayProcess = process;
                }
                sleepQuiet(150);
                if (!process.isAlive()) {
                    synchronized (processLock) {
                        if (ffplayProcess == process) {
                            ffplayProcess = null;
                        }
                    }
                    process.destroyForcibly();
                    log.warn("HLS ffplay exited immediately for {}", playlistUri);
                    if (seek != null && seek > 0.05) {
                        pendingSeekSeconds.compareAndSet(null, seek);
                    }
                    sleepQuiet(300);
                    continue;
                }
                log.debug("HLS ffplay started pid={} ss={} volume={}", process.pid(),
                        startAt > 0.05 ? String.format(Locale.US, "%.3f", startAt) : "0",
                        Math.round(volumeLinear * 100));
                Process held = heldFrame;
                if (held != null && held.isAlive() && held != process) {
                    boolean shown = waitForPicture(picture, process, myEpoch);
                    if (epoch.get() != myEpoch || stopRequested.get() || userStopped.get()) {
                        destroyLoose(process);
                        destroyLoose(held);
                        heldFrame = null;
                        continue;
                    }
                    if (!shown && !process.isAlive()) {
                        log.warn("HLS replacement exited before a picture; keeping the held frame");
                        synchronized (processLock) {
                            if (ffplayProcess == process) {
                                ffplayProcess = null;
                            }
                        }
                        continue;
                    }
                    if (pendingSeekSeconds.get() != null && !shown) {
                        destroyLoose(process);
                        synchronized (processLock) {
                            if (ffplayProcess == process) {
                                ffplayProcess = null;
                            }
                        }
                        continue;
                    }
                    if (shown || !process.isAlive()) {
                        destroyLoose(held);
                        if (heldFrame == held) {
                            heldFrame = null;
                        }
                        log.debug("HLS previous frame dropped (replacement picture={})", shown);
                    } else {
                        log.debug("HLS replacement still opening; keeping the held frame");
                    }
                } else if (Boolean.parseBoolean(System.getProperty("airplay.ffmpeg.hls.headless", "false"))) {
                    // Brief wait for a real status-line latch before the headless fallback.
                    long deadline = System.nanoTime() + 2_000_000_000L;
                    while (System.nanoTime() < deadline && !clock.isPresented()
                            && process.isAlive()
                            && epoch.get() == myEpoch
                            && !stopRequested.get()) {
                        sleepQuiet(40);
                    }
                }
                // Some Windows -nodisp builds never print fd=/vq= lines; still advance the
                // wall clock so /playback-info and headless CI are not stuck at 0 forever.
                latchHeadlessWallClockIfNeeded(startAt, process);
            }

            try {
                while (epoch.get() == myEpoch && !stopRequested.get() && !userStopped.get()
                        && !paused.get() && pendingSeekSeconds.get() == null && process.isAlive()) {
                    long livedNs = System.nanoTime() - startedAtNanos;
                    if (livedNs >= MIN_PLAY_BEFORE_EOS_NS) {
                        earlyExitRetries = 0;
                    }
                    double dur = durationSeconds();
                    // Only trust wall-clock ENDLIST after ffplay has actually been playing a bit;
                    // otherwise a stale duration + failed open looks like EOS at t=0.
                    if (livedNs >= MIN_PLAY_BEFORE_EOS_NS
                            && dur > 0 && currentPositionSeconds() >= dur - 0.05) {
                        markEndedAndRefresh("ENDLIST", myEpoch);
                        destroyFfplay();
                        return;
                    }
                    Process held = heldFrame;
                    if (held != null && held != process && clock.isPresented()) {
                        destroyLoose(held);
                        if (heldFrame == held) {
                            heldFrame = null;
                        }
                    }
                    sleepQuiet(50);
                }
                if (stopRequested.get() || userStopped.get() || epoch.get() != myEpoch) {
                    destroyFfplay();
                    destroyLoose(heldFrame);
                    continue;
                }
                if (pendingSeekSeconds.get() != null) {
                    Process held = heldFrame;
                    if (held != null && held.isAlive() && held != process) {
                        destroyLoose(process);
                        synchronized (processLock) {
                            if (ffplayProcess == process) {
                                ffplayProcess = null;
                            }
                        }
                    }
                    // Otherwise keep this process; the next iteration freezes it as the held frame.
                    continue;
                }
                if (paused.get()) {
                    // Keep the frozen window. The next loop iteration waits until resume or seek.
                    continue;
                }
                // Process exited on its own.
                int code = process.waitFor();
                long livedNs = System.nanoTime() - startedAtNanos;
                if (epoch.get() != myEpoch || userStopped.get() || stopRequested.get() || paused.get()) {
                    continue;
                }
                if (livedNs < MIN_PLAY_BEFORE_EOS_NS && earlyExitRetries < MAX_EARLY_EXIT_RETRIES) {
                    earlyExitRetries++;
                    // Keep the intended -ss so we do not reopen at 0 after a failed seek open.
                    if (startAt > 0.05) {
                        pendingSeekSeconds.compareAndSet(null, startAt);
                    }
                    log.warn("HLS ffplay exited early code={} after {}ms (ss={}); retry {}/{}",
                            code, livedNs / 1_000_000L,
                            startAt > 0.05 ? String.format(Locale.US, "%.3f", startAt) : "0",
                            earlyExitRetries, MAX_EARLY_EXIT_RETRIES);
                    sleepQuiet(250);
                    continue;
                }
                log.debug("HLS ffplay exited code={} after {}ms", code, livedNs / 1_000_000L);
                markEndedAndRefresh("EOS", myEpoch);
                return;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                destroyFfplay();
                break;
            }
        }
    }

    private Process startFfplay(String playlistUri, double startAt, double volume) throws Exception {
        boolean headless = Boolean.parseBoolean(System.getProperty("airplay.ffmpeg.hls.headless", "false"));
        AtomicBoolean picture = new AtomicBoolean();
        incomingPicture = picture;
        Process process = FfplayProcess.startHls(playlistUri, startAt, volume, headless, fullscreen);
        synchronized (processLock) {
            ffplayProcess = process;
        }
        Thread pump = new Thread(() -> pumpFfplayLog(process.getInputStream(), picture), "ffmpeg-hls-log");
        pump.setDaemon(true);
        pump.start();
        return process;
    }

    /** @return true when the signal was delivered. */
    private boolean signalFfplay(String signal) {
        Process process;
        synchronized (processLock) {
            process = ffplayProcess;
        }
        return FfplayProcess.signal(process, signal);
    }

    private static final long HELD_FRAME_TIMEOUT_MS = 12_000;

    private boolean waitForPicture(AtomicBoolean picture, Process process, long myEpoch) {
        long deadline = System.nanoTime() + HELD_FRAME_TIMEOUT_MS * 1_000_000L;
        while (System.nanoTime() < deadline) {
            if (picture != null && picture.get()) {
                return true;
            }
            if (process == null || !process.isAlive()) {
                return false;
            }
            if (epoch.get() != myEpoch || stopRequested.get() || userStopped.get()) {
                return false;
            }
            if (pendingSeekSeconds.get() != null) {
                return false;
            }
            sleepQuiet(40);
        }
        return picture != null && picture.get();
    }

    private void pumpFfplayLog(InputStream in, AtomicBoolean picture) {
        Path logFile = NativeProcessLog.playerLogFile("ffmpeg");
        try {
            Path parent = logFile.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
        } catch (IOException e) {
            log.debug("HLS log dir: {}", e.toString());
        }
        try (InputStream input = in;
             OutputStream out = Files.newOutputStream(
                     logFile,
                     StandardOpenOption.CREATE,
                     StandardOpenOption.APPEND)) {
            byte[] buf = new byte[2048];
            ByteArrayOutputStream line = new ByteArrayOutputStream();
            int n;
            while ((n = input.read(buf)) >= 0) {
                for (int i = 0; i < n; i++) {
                    byte b = buf[i];
                    if (b == '\r' || b == '\n') {
                        String text = line.toString(StandardCharsets.UTF_8).replace("\u001b[2K", "");
                        line.reset();
                        if (text.isBlank()) {
                            continue;
                        }
                        if (text.contains("fd=") && text.contains("vq=")) {
                            Double clock = statusClockSeconds(text);
                            if (clock != null) {
                                picture.set(true);
                                noteClock(clock);
                            }
                            continue;
                        }
                        out.write(text.getBytes(StandardCharsets.UTF_8));
                        out.write('\n');
                    } else {
                        line.write(b);
                    }
                }
            }
        } catch (IOException e) {
            log.debug("HLS ffplay log pump ended: {}", e.toString());
        }
    }

    private void destroyFfplay() {
        Process process;
        synchronized (processLock) {
            process = ffplayProcess;
            ffplayProcess = null;
        }
        destroyLoose(process);
    }

    private void destroyLoose(Process process) {
        if (process == null) {
            return;
        }
        synchronized (processLock) {
            if (ffplayProcess == process) {
                ffplayProcess = null;
            }
            if (heldFrame == process) {
                heldFrame = null;
            }
        }
        FfplayProcess.destroy(process);
    }

    private void markEndedAndRefresh(String reason, long myEpoch) {
        if (epoch.get() != myEpoch || userStopped.get() || uri == null) {
            return;
        }
        long now = System.nanoTime();
        if (now - lastEndedNotifyNanos < EOS_DEBOUNCE_NS) {
            log.debug("Skipping duplicate HLS end notify ({})", reason);
            return;
        }
        lastEndedNotifyNanos = now;
        ended.set(true);
        double dur = durationSeconds();
        if (dur > 0) {
            clock.setDurationSeconds(dur);
        }
        clock.markEnded();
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

    /**
     * Headless CI / some Windows builds never emit ffplay status lines. Once the
     * process is alive, start the wall clock so pause/resume/seek tests (and
     * {@code /playback-info}) are not stuck at position 0.
     */
    private void latchHeadlessWallClockIfNeeded(double startAt, Process process) {
        boolean headless = Boolean.parseBoolean(System.getProperty("airplay.ffmpeg.hls.headless", "false"));
        if (!headless || clock.isPresented() || process == null || !process.isAlive()) {
            return;
        }
        log.info("HLS headless: wall-clock latch without ffplay status line (ss={})",
                startAt > 0.05 ? String.format(Locale.US, "%.3f", startAt) : "0");
        clock.latch(Math.max(0, startAt));
        notePicture();
    }

    /** First real ffplay clock. Until the picture is moving, the reported position does not advance. */
    private void noteClock(double clockSeconds) {
        if (replacementClockPending) {
            double target = clock.positionSeconds();
            // Preroll often prints the container start while the window is still on the old frame.
            if (target > 1.0 && clockSeconds + 0.75 < target) {
                return;
            }
        }
        if (clock.isPresented() && !replacementClockPending) {
            notePicture();
            return;
        }
        // One sample is the demux clock, not a frame on screen. Wait until it moves.
        if (Double.isNaN(awaitingAdvanceFrom)) {
            awaitingAdvanceFrom = clockSeconds;
            return;
        }
        if (clockSeconds < awaitingAdvanceFrom + 0.12) {
            return;
        }
        if (replacementClockPending) {
            replacementClockPending = false;
            log.debug("HLS seek picture at {}s", String.format(Locale.US, "%.3f", clockSeconds));
            try {
                onSeekDisplayed.run();
            } catch (RuntimeException e) {
                log.warn("HLS seek picture callback failed: {}", e.toString());
            }
        } else {
            log.debug("HLS clock latched at {}s", String.format(Locale.US, "%.3f", clockSeconds));
        }
        clock.latch(clockSeconds);
        awaitingAdvanceFrom = Double.NaN;
        notePicture();
    }

    private void notePicture() {
        if (pictureAnnounced) {
            return;
        }
        pictureAnnounced = true;
        log.info("HLS first picture");
        try {
            onPresented.run();
        } catch (RuntimeException e) {
            log.warn("HLS picture callback failed: {}", e.toString());
        }
    }

    private static void sleepQuiet(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static String withCacheBuster(String playlistUri, long epoch) {
        if (playlistUri == null || playlistUri.isBlank()) {
            return playlistUri;
        }
        String lower = playlistUri.toLowerCase(Locale.ROOT);
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
            return playlistUri;
        }
        String sep = playlistUri.contains("?") ? "&" : "?";
        return playlistUri + sep + "_airplay_epoch=" + epoch;
    }
}
