package com.github.serezhka.airplay.app.ffmpeg;

import com.github.serezhka.airplay.app.common.handoff.PictureHandoff;
import com.github.serezhka.airplay.app.common.hls.HlsPlaybackMath;
import com.github.serezhka.airplay.app.common.support.NativeProcessLog;
import com.github.serezhka.airplay.app.ffmpeg.audio.FfplayPcmSink;
import com.github.serezhka.airplay.app.ffmpeg.decode.LibavAacDecoder;
import com.github.serezhka.airplay.app.ffmpeg.decode.LibavAlacDecoder;
import com.github.serezhka.airplay.app.ffmpeg.hls.FfmpegHlsPipeline;
import com.github.serezhka.airplay.app.ffmpeg.process.FfplayProcess;
import com.github.serezhka.airplay.protocol.media.AudioStreamInfo;
import com.github.serezhka.airplay.protocol.media.EndListDuration;
import com.github.serezhka.airplay.protocol.media.VideoStreamInfo;
import com.github.serezhka.airplay.server.Playback;
import lombok.extern.slf4j.Slf4j;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

@Slf4j
public class FFmpegPlayer implements Playback {

    private static final long VIDEO_FLUSH_INTERVAL_NS = TimeUnit.MILLISECONDS.toNanos(8);
    /** Let the next fullscreen window map before the previous ffplay is destroyed. */
    private static final long WINDOW_COVER_MS = 400;
    /** Safety: a parked mirror window must not stay up if the next picture never arrives. */
    private static final long COVER_TIMEOUT_MS = 12_000;
    private static final int DEFER_CAP = 6 * 1024 * 1024;

    private final int fps;
    private final boolean fullscreen;
    private final FfmpegHlsPipeline hls = new FfmpegHlsPipeline();
    private final PictureHandoff handoff = new PictureHandoff();
    private final ScheduledExecutorService handoffExec = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "ffmpeg-handoff");
        thread.setDaemon(true);
        return thread;
    });
    private final AtomicLong holdGen = new AtomicLong();
    private final AtomicLong coverGen = new AtomicLong();
    private final Object coverLock = new Object();
    private final Object videoLock = new Object();
    private final Object audioLock = new Object();
    private volatile Playback.Observer observer = Playback.Observer.NONE;
    private Process h264Process;
    private OutputStream h264Out;
    /** Mirror bytes received while the HLS window is being held. */
    private ByteArrayOutputStream deferredVideo;
    /** Frozen mirror ffplay kept on screen until the next picture replaces it. */
    private Process cover;
    private OutputStream coverOut;
    private long lastVideoFlushNanos;
    private LibavAlacDecoder alacDecoder;
    private LibavAacDecoder aacDecoder;
    private FfplayPcmSink pcmSink;
    private AudioStreamInfo.CompressionType audioCompressionType;
    private volatile double volumeLinear = 1.0;
    private volatile Double pendingStartSeekSeconds;

    public FFmpegPlayer() {
        this(60, true);
    }

    public FFmpegPlayer(int fps) {
        this(fps, true);
    }

    public FFmpegPlayer(int fps, boolean fullscreen) {
        this.fps = fps;
        this.fullscreen = fullscreen;
        hls.setFullscreen(fullscreen);
        hls.setOnEnded(() -> observer.onEnded());
        hls.setOnPresented(() -> {
            releaseCoverAfter(0);
            observer.onPresented();
        });
        hls.setOnSeekDisplayed(() -> observer.onSeekDisplayed());
        Runtime.getRuntime().addShutdownHook(new Thread(this::shutdownQuietly, "ffmpeg-player-shutdown"));
        log.info("FFmpeg debug log: {}; fullscreen={}", NativeProcessLog.playerLogFile("ffmpeg"), fullscreen);
    }

    /** Parked/paused ffplay ignores SIGTERM until CONT; tear children down if the JVM exits. */
    private void shutdownQuietly() {
        try {
            onPresentationEnded();
        } catch (Throwable ignored) {
            // JVM is exiting.
        }
    }

    @Override
    public void onVideoFormat(VideoStreamInfo videoStreamInfo) {
        if (handoff.onMirrorFormat() == PictureHandoff.Action.DEFER_MIRROR) {
            // A following playlist usually arrives within the hold. Starting mirror
            // now would cover the held frame and then close it again.
            synchronized (videoLock) {
                deferredVideo = new ByteArrayOutputStream();
            }
            if (!handoff.isHolding()) {
                long gen = holdGen.incrementAndGet();
                handoffExec.schedule(() -> deferredMirrorElapsed(gen),
                        PictureHandoff.MIRROR_GRACE_MS, TimeUnit.MILLISECONDS);
            }
            return;
        }
        discardDeferred();
        beginMirror();
        releaseCoverAfter(WINDOW_COVER_MS);
        if (hls.isActive()) {
            scheduleReleaseHls();
        }
    }

    @Override
    public void onVideo(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            return;
        }
        synchronized (videoLock) {
            if (deferredVideo != null) {
                if (deferredVideo.size() < DEFER_CAP) {
                    deferredVideo.write(bytes, 0, bytes.length);
                }
                return;
            }
            if (h264Process == null || !h264Process.isAlive() || h264Out == null) {
                throw new IllegalStateException("ffplay is not running");
            }
            try {
                h264Out.write(bytes);
                long now = System.nanoTime();
                if (now - lastVideoFlushNanos >= VIDEO_FLUSH_INTERVAL_NS) {
                    h264Out.flush();
                    lastVideoFlushNanos = now;
                }
            } catch (IOException e) {
                throw new IllegalStateException("Failed to send video data to ffplay", e);
            }
        }
    }

    @Override
    public void onVideoSrcDisconnect() {
        discardDeferred();
        handoff.onMirrorDisconnected();
        Process frozen;
        OutputStream frozenOut;
        synchronized (videoLock) {
            frozen = h264Process;
            frozenOut = h264Out;
            h264Process = null;
            h264Out = null;
        }
        if (frozen != null && frozen.isAlive()) {
            parkCover(frozen, frozenOut);
            return;
        }
        if (frozen != null) {
            FfplayProcess.destroy(frozen);
        }
    }

    @Override
    public void onPresentationEnded() {
        holdGen.incrementAndGet();
        handoff.reset();
        discardDeferred();
        hls.stop();
        synchronized (videoLock) {
            stopVideoProcessLocked();
        }
        releaseCoverAfter(0);
    }

    @Override
    public void onAudioFormat(AudioStreamInfo audioStreamInfo) {
        synchronized (audioLock) {
            this.audioCompressionType = audioStreamInfo.getCompressionType();
            stopAudioProcessLocked();
            switch (audioCompressionType) {
                case ALAC -> startAlacProcess(audioStreamInfo);
                case AAC -> startAacLcProcess(audioStreamInfo);
                case AAC_ELD -> startAacEldProcess(audioStreamInfo);
                default -> log.warn("Unsupported audio compression {}", audioCompressionType);
            }
        }
    }

    @Override
    public void onAudio(byte[] bytes) {
        onAudio(bytes, 0, bytes == null ? 0 : bytes.length);
    }

    @Override
    public void onAudio(byte[] bytes, int offset, int length) {
        synchronized (audioLock) {
            if (pcmSink == null || bytes == null || length <= 0) {
                return;
            }
            try {
                byte[] packet = (offset == 0 && length == bytes.length)
                        ? bytes
                        : copyRange(bytes, offset, length);
                if (alacDecoder != null) {
                    alacDecoder.decode(packet, pcmSink);
                } else if (aacDecoder != null) {
                    aacDecoder.decode(packet, pcmSink);
                }
            } catch (IOException e) {
                throw new IllegalStateException("Failed to decode/play audio", e);
            }
        }
    }

    @Override
    public void onAudioSrcDisconnect() {
        synchronized (audioLock) {
            stopAudioProcessLocked();
            audioCompressionType = null;
        }
    }

    @Override
    public void setObserver(Playback.Observer observer) {
        this.observer = observer == null ? Playback.Observer.NONE : observer;
    }

    @Override
    public void onPlaylist(String playlistUri) {
        holdGen.incrementAndGet();
        handoff.onPlaylist();
        discardDeferred();
        Double seek = pendingStartSeekSeconds;
        pendingStartSeekSeconds = null;
        hls.start(playlistUri, volumeLinear, seek != null ? seek : 0);
    }

    @Override
    public void onPlaylistRemoved() {
        pendingStartSeekSeconds = null;
        if (!hls.isActive() || hls.isEnded()) {
            hls.stop();
            return;
        }
        // Freeze the fullscreen window. The next item replaces it in place;
        // a real mirror wins after the hold; otherwise the window closes.
        hls.pause();
        handoff.onPlaylistRemoved();
        long gen = holdGen.incrementAndGet();
        handoffExec.schedule(() -> holdElapsed(gen), PictureHandoff.HOLD_MS, TimeUnit.MILLISECONDS);
    }

    @Override
    public void onHlsClientDisconnected() {
        pendingStartSeekSeconds = null;
        // Keep the last frame. Destroying ffplay here opens the desktop until mirror maps.
        // Pause stops the clip; the window stays until mirror covers it or the hold ends.
        if (hls.isActive() && !hls.isEnded()) {
            hls.pause();
        }
        handoff.onPlaylistRemoved();
        long gen = holdGen.incrementAndGet();
        handoffExec.schedule(() -> holdElapsed(gen), PictureHandoff.HOLD_MS, TimeUnit.MILLISECONDS);
        log.info("HLS client disconnected, last frame held");
    }

    @Override
    public void onPlaylistContent(String playlistUri, String content) {
        if (playlistUri == null || !playlistUri.contains("mediadata.m3u8") || content == null) {
            return;
        }
        double sum = EndListDuration.sumSeconds(content);
        if (sum > 0) {
            hls.noteMediaDuration(sum);
        }
    }

    @Override
    public void onPause() {
        hls.pause();
    }

    @Override
    public void onResume() {
        hls.resume();
    }

    @Override
    public void onSeek(double positionSeconds) {
        if (!hls.isActive()) {
            pendingStartSeekSeconds = positionSeconds;
            return;
        }
        hls.seek(positionSeconds);
    }

    @Override
    public void onVolume(double volumeLinear) {
        this.volumeLinear = HlsPlaybackMath.clampVolume(volumeLinear);
        synchronized (audioLock) {
            if (pcmSink != null) {
                pcmSink.setVolume(this.volumeLinear);
            }
        }
        hls.setVolume(this.volumeLinear);
        log.info("Volume set to {}", this.volumeLinear);
    }

    @Override
    public double volume() {
        return volumeLinear;
    }

    @Override
    public Playback.Info info() {
        if (!hls.isActive()) {
            return Playback.super.info();
        }
        double duration = hls.durationSeconds();
        double position = hls.currentPositionSeconds();
        if (duration > 0) {
            position = Math.min(position, duration);
        }
        // VOD EOS is paused locally; report rate=1 (rate=0 looks like user pause).
        double rate = (hls.isPaused() && !hls.isEnded()) ? 0 : 1;
        return new Playback.Info(duration, position, rate);
    }

    boolean isHlsActive() {
        return hls.isActive();
    }

    boolean isHolding() {
        return handoff.isHolding();
    }

    boolean isVideoProcessAlive() {
        synchronized (videoLock) {
            return h264Process != null && h264Process.isAlive();
        }
    }

    boolean isMirrorDeferred() {
        synchronized (videoLock) {
            return deferredVideo != null;
        }
    }

    boolean isCoverAlive() {
        synchronized (coverLock) {
            return cover != null && cover.isAlive();
        }
    }

    boolean isAudioSinkAlive() {
        synchronized (audioLock) {
            return pcmSink != null && pcmSink.isAlive();
        }
    }

    /** PID of the ffplay video process, or {@code -1} if not running. */
    public long videoProcessPid() {
        synchronized (videoLock) {
            return h264Process != null && h264Process.isAlive() ? h264Process.pid() : -1L;
        }
    }

    private void startAlacProcess(AudioStreamInfo audioStreamInfo) {
        try {
            alacDecoder = new LibavAlacDecoder(audioStreamInfo);
            pcmSink = FfplayPcmSink.start(alacDecoder.sampleRate(), alacDecoder.channels());
            pcmSink.setVolume(volumeLinear);
        } catch (Exception e) {
            closeAudioDecoders();
            throw new IllegalStateException("Failed to start libav ALAC → ffplay PCM sink", e);
        }
    }

    private void startAacLcProcess(AudioStreamInfo audioStreamInfo) {
        try {
            aacDecoder = new LibavAacDecoder(audioStreamInfo);
            pcmSink = FfplayPcmSink.start(aacDecoder.sampleRate(), aacDecoder.channels());
            pcmSink.setVolume(volumeLinear);
            log.info("AAC-LC: using libav → ffplay PCM sink");
        } catch (Exception e) {
            closeAudioDecoders();
            throw new IllegalStateException("Failed to start libav AAC-LC → ffplay PCM sink", e);
        }
    }

    private void startAacEldProcess(AudioStreamInfo audioStreamInfo) {
        try {
            aacDecoder = new LibavAacDecoder(audioStreamInfo);
            pcmSink = FfplayPcmSink.start(aacDecoder.sampleRate(), aacDecoder.channels());
            pcmSink.setVolume(volumeLinear);
            log.info("AAC-ELD: using libav → ffplay PCM sink");
        } catch (Exception e) {
            closeAudioDecoders();
            throw new IllegalStateException("Failed to start libav AAC-ELD → ffplay PCM sink", e);
        }
    }

    private void beginMirror() {
        synchronized (videoLock) {
            beginMirrorLocked();
        }
    }

    private void beginMirrorLocked() {
        stopVideoProcessLocked();
        try {
            // Video-only: -an + dummy SDL audio (see FfplayProcess.applyDisplayEnv).
            h264Process = FfplayProcess.startH264Pipe(this.fps, this.fullscreen);
            h264Out = h264Process.getOutputStream();
            lastVideoFlushNanos = 0;
        } catch (IOException e) {
            h264Process = null;
            h264Out = null;
            throw new IllegalStateException("Failed to start ffplay. Make sure it is available on PATH.", e);
        }
    }

    private void scheduleReleaseHls() {
        long gen = holdGen.incrementAndGet();
        boolean headless = Boolean.getBoolean("airplay.ffmpeg.hls.headless");
        long delay = headless ? 0 : WINDOW_COVER_MS;
        handoffExec.schedule(() -> {
            if (holdGen.get() != gen) {
                return;
            }
            hls.stop();
            releaseCoverAfter(0);
        }, delay, TimeUnit.MILLISECONDS);
    }

    private void deferredMirrorElapsed(long gen) {
        if (holdGen.get() != gen) {
            return;
        }
        boolean startMirror;
        synchronized (videoLock) {
            startMirror = deferredVideo != null && handoff.isMirrorWaiting();
        }
        if (!startMirror) {
            discardDeferred();
            return;
        }
        holdElapsed(gen);
    }

    private void holdElapsed(long gen) {
        if (!holdGen.compareAndSet(gen, gen + 1)) {
            return;
        }
        boolean startMirror;
        synchronized (videoLock) {
            startMirror = deferredVideo != null && handoff.isMirrorWaiting();
        }
        PictureHandoff.Action elapsed = handoff.onHoldElapsed();
        if (!startMirror) {
            discardDeferred();
            if (elapsed == PictureHandoff.Action.CLEAR || hls.isActive()) {
                hls.stop();
            }
            releaseCoverAfter(0);
            return;
        }
        handoff.onMirrorGraceElapsed();
        synchronized (videoLock) {
            beginMirrorLocked();
            ByteArrayOutputStream buffered = deferredVideo;
            deferredVideo = null;
            if (buffered != null && buffered.size() > 0 && h264Out != null) {
                try {
                    h264Out.write(buffered.toByteArray());
                    h264Out.flush();
                } catch (IOException e) {
                    log.debug("Deferred mirror flush failed: {}", e.toString());
                }
            }
        }
        scheduleReleaseHls();
    }

    private void discardDeferred() {
        synchronized (videoLock) {
            deferredVideo = null;
        }
    }

    /** SIGSTOP keeps the last mirror frame. Closing stdin would make ffplay exit and show the desktop. */
    private void parkCover(Process process, OutputStream out) {
        FfplayProcess.signal(process, "STOP");
        Process previous;
        OutputStream previousOut;
        long gen;
        synchronized (coverLock) {
            previous = cover;
            previousOut = coverOut;
            cover = process;
            coverOut = out;
            gen = coverGen.incrementAndGet();
        }
        if (previous != null && previous != process) {
            destroyParked(previous, previousOut);
        }
        handoffExec.schedule(() -> {
            synchronized (coverLock) {
                if (coverGen.get() != gen || cover != process) {
                    return;
                }
            }
            releaseCoverAfter(0);
        }, COVER_TIMEOUT_MS, TimeUnit.MILLISECONDS);
    }

    private void releaseCoverAfter(long delayMs) {
        Process parked;
        OutputStream parkedOut;
        synchronized (coverLock) {
            coverGen.incrementAndGet();
            parked = cover;
            parkedOut = coverOut;
            cover = null;
            coverOut = null;
        }
        if (parked == null) {
            return;
        }
        if (delayMs <= 0) {
            destroyParked(parked, parkedOut);
            return;
        }
        handoffExec.schedule(() -> destroyParked(parked, parkedOut), delayMs, TimeUnit.MILLISECONDS);
    }

    private static void destroyParked(Process process, OutputStream out) {
        if (out != null) {
            try {
                out.close();
            } catch (IOException ignored) {
                // The window is going away.
            }
        }
        FfplayProcess.signal(process, "CONT");
        FfplayProcess.destroy(process);
    }

    private void stopVideoProcessLocked() {
        if (h264Process == null) {
            return;
        }
        try {
            if (h264Out != null) {
                h264Out.flush();
                h264Out.close();
            }
        } catch (IOException e) {
            log.debug("Failed to close ffplay input", e);
        }
        FfplayProcess.destroy(h264Process);
        h264Process = null;
        h264Out = null;
    }

    private void stopAudioProcessLocked() {
        closeAudioDecoders();
    }

    private void closeAudioDecoders() {
        if (pcmSink != null) {
            pcmSink.close();
            pcmSink = null;
        }
        if (alacDecoder != null) {
            alacDecoder.close();
            alacDecoder = null;
        }
        if (aacDecoder != null) {
            aacDecoder.close();
            aacDecoder = null;
        }
    }

    private static byte[] copyRange(byte[] bytes, int offset, int length) {
        byte[] copy = new byte[length];
        System.arraycopy(bytes, offset, copy, 0, length);
        return copy;
    }
}
