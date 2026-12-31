package com.github.serezhka.airplay.app.gstreamer;

import com.github.serezhka.airplay.app.common.handoff.PictureHandoff;
import com.github.serezhka.airplay.app.common.hls.HlsPlaybackMath;
import com.github.serezhka.airplay.app.common.support.NativeProcessLog;
import com.github.serezhka.airplay.app.gstreamer.display.GstFullscreenWindow;
import com.github.serezhka.airplay.app.gstreamer.display.GstVideoSinkFactory;
import com.github.serezhka.airplay.app.gstreamer.hls.GstHlsPipeline;
import com.github.serezhka.airplay.app.gstreamer.util.GstPluginFeatureProbe;
import com.github.serezhka.airplay.app.gstreamer.util.GstPlayerUtils;
import com.github.serezhka.airplay.protocol.media.AudioStreamInfo;
import com.github.serezhka.airplay.protocol.media.EndListDuration;
import com.github.serezhka.airplay.protocol.media.VideoStreamInfo;
import com.github.serezhka.airplay.server.Playback;
import com.sun.jna.Native;
import lombok.extern.slf4j.Slf4j;
import org.freedesktop.gstreamer.Buffer;
import org.freedesktop.gstreamer.BusSyncReply;
import org.freedesktop.gstreamer.Caps;
import org.freedesktop.gstreamer.Element;
import org.freedesktop.gstreamer.Format;
import org.freedesktop.gstreamer.Gst;
import org.freedesktop.gstreamer.Pad;
import org.freedesktop.gstreamer.PadProbeReturn;
import org.freedesktop.gstreamer.PadProbeType;
import org.freedesktop.gstreamer.Pipeline;
import org.freedesktop.gstreamer.Version;
import org.freedesktop.gstreamer.elements.AppSink;
import org.freedesktop.gstreamer.elements.AppSrc;
import org.freedesktop.gstreamer.glib.GLib;
import org.freedesktop.gstreamer.interfaces.VideoOverlay;
import org.freedesktop.gstreamer.swing.GstVideoComponent;

import javax.swing.JFrame;
import java.awt.Canvas;
import java.awt.Color;
import java.awt.Component;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

@Slf4j
public class GstPlayer implements Playback {

    static {
        GstPlayerUtils.configurePaths();
        GLib.setEnv("GST_DEBUG_NO_COLOR", "1", true);
        GLib.setEnv("GST_DEBUG_FILE", NativeProcessLog.playerLogFile("gstreamer").toString(), true);
        GLib.setEnv("GST_DEBUG", System.getProperty("airplay.gst.debug", "3"), true);
        Gst.init(Version.of(1, 10), "java-airplay");
        // Ranks after init: probe curl/NV instead of blind demote (Windows curl hang, CUDA).
        // Do not demote hlsdemux2 — playbin3 needs the streams-aware demuxer.
        GstPluginFeatureProbe.tuneAfterInit();
    }

    private final Pipeline h264Pipeline;
    private final Pipeline alacPipeline;
    private final Pipeline aacEldPipeline;
    private final Pipeline aacLcPipeline;
    private final JFrame window;
    private final Component mirrorView;
    private final Runnable attachWindow;
    private final boolean fullscreen;
    private final boolean useD3d11;

    private final AppSrc h264Src;
    private final AppSrc alacSrc;
    private final AppSrc aacEldSrc;
    private final AppSrc aacLcSrc;

    private final GstHlsPipeline hls = new GstHlsPipeline();
    private final PictureHandoff handoff = new PictureHandoff();
    private final ScheduledExecutorService handoffExec = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "picture-handoff");
        t.setDaemon(true);
        return t;
    });
    private final AtomicLong holdGen = new AtomicLong();
    private ScheduledFuture<?> hlsHoldTask;
    private ScheduledFuture<?> mirrorGraceTask;
    private final Object videoLock = new Object();
    /**
     * Accept mirror AUs once SETUP has opened the picture. {@code pipeline.isPlaying()}
     * stays false until the async state change finishes, and the first SPS/IDR
     * arrives in that window — dropping it leaves a black screen.
     */
    private boolean videoAccepting;
    /** A mirror frame is in the under layer, so raising it does not show black. */
    private volatile boolean mirrorFrameReady;
    private int mirrorRevealWaits;
    private volatile Playback.Observer observer = Playback.Observer.NONE;
    private volatile double volumeLinear = 1.0;

    private AudioStreamInfo.CompressionType audioCompressionType;

    public GstPlayer() {
        this(60, true);
    }

    public GstPlayer(int fps) {
        this(fps, true);
    }

    public GstPlayer(int fps, boolean fullscreen) {
        log.info("GStreamer debug log: {}", NativeProcessLog.playerLogFile("gstreamer"));
        hls.setOnEnded(() -> observer.onEnded());
        hls.setOnPresented(() -> {
            GstFullscreenWindow.releaseStill();
            observer.onPresented();
        });
        hls.setOnSeekDisplayed(() -> observer.onSeekDisplayed());
        useD3d11 = GstVideoSinkFactory.hasD3d11();
        boolean useXimage = GstVideoSinkFactory.hasXimage();
        boolean forceAppsink = Boolean.parseBoolean(System.getProperty("airplay.gst.appsink", "false"))
                || Boolean.parseBoolean(System.getenv().getOrDefault("AIRPLAY_GST_APPSINK", "false"));
        this.fullscreen = fullscreen && !forceAppsink;
        GstFullscreenWindow.preferExclusive(this.fullscreen);
        hls.setFullscreen(this.fullscreen);
        String sinkLaunch;
        if (forceAppsink) {
            sinkLaunch = " ! fakesink name=sink sync=false async=false";
        } else if (useD3d11) {
            sinkLaunch = " ! d3d11upload ! d3d11convert"
                    + " ! d3d11videosink name=sink sync=false force-aspect-ratio=true";
        } else if (useXimage) {
            sinkLaunch = " ! videoscale add-borders=true ! video/x-raw,format=BGRx"
                    + " ! ximagesink name=sink sync=false force-aspect-ratio=true";
        } else {
            sinkLaunch = " ! appsink name=sink sync=false";
        }
        // Headless CI (appsink/fakesink video) has no usable audio device either.
        // Live low-latency: tiny leaky queue + is-live — bad WiFi → drop/gap, not multi-second buffer.
        String audioSink = forceAppsink
                ? "fakesink sync=false async=false"
                : "autoaudiosink sync=false";
        log.info("GStreamer video sink: {}; audio sink: {}; fullscreen={}",
                forceAppsink ? "fakesink(forced)" : useD3d11 ? "d3d11videosink" : useXimage ? "ximagesink" : "appsink",
                forceAppsink ? "fakesink(forced)" : "autoaudiosink",
                this.fullscreen);
        // Never leaky before avdec — mid-GOP drops freeze / ghost the picture.
        // Cap display latency after decode; videoflip kept for orientation.
        h264Pipeline = (Pipeline) Gst.parseLaunch(
                "appsrc name=h264-src ! h264parse config-interval=-1 ! avdec_h264"
                        + " ! videoflip video-direction=auto ! videoconvert"
                        + " ! queue max-size-buffers=2 max-size-time=0 max-size-bytes=0"
                        + " leaky=downstream"
                        + sinkLaunch);

        h264Src = (AppSrc) h264Pipeline.getElementByName("h264-src");
        h264Src.setStreamType(AppSrc.StreamType.STREAM);
        h264Src.setCaps(Caps.fromString(
                "video/x-h264,colorimetry=bt709,stream-format=(string)byte-stream,alignment=(string)nal,framerate="
                        + fps + "/1"));
        h264Src.set("is-live", true);
        h264Src.set("format", Format.TIME);
        h264Src.set("do-timestamp", true);
        h264Src.set("emit-signals", true);
        h264Src.set("block", false);
        h264Src.set("max-bytes", 2L * 1024 * 1024);

        final String liveAudioQueue = "queue max-size-buffers=8 leaky=downstream";
        alacPipeline = (Pipeline) Gst.parseLaunch(
                "appsrc name=alac-src ! " + liveAudioQueue
                        + " ! avdec_alac ! audioconvert ! audioresample"
                        + " ! volume name=alac-vol ! " + audioSink);
        alacSrc = (AppSrc) alacPipeline.getElementByName("alac-src");
        alacSrc.setStreamType(AppSrc.StreamType.STREAM);
        alacSrc.setCaps(Caps.fromString("audio/x-alac,mpegversion=(int)4,channels=(int)2,rate=(int)44100,stream-format=raw,codec_data=(buffer)00000024616c616300000000000001600010280a0e0200ff00000000000000000000ac44"));
        configureLiveAudioAppSrc(alacSrc);

        aacEldPipeline = (Pipeline) Gst.parseLaunch(
                "appsrc name=aac-eld-src ! " + liveAudioQueue
                        + " ! avdec_aac ! audioconvert ! audioresample"
                        + " ! volume name=aac-eld-vol ! " + audioSink);
        aacEldSrc = (AppSrc) aacEldPipeline.getElementByName("aac-eld-src");
        aacEldSrc.setStreamType(AppSrc.StreamType.STREAM);
        // AirPlay mirror AAC-ELD ASC used by iOS senders (do not "fix" for CAF aace fixtures).
        aacEldSrc.setCaps(Caps.fromString("audio/mpeg,mpegversion=(int)4,channels=(int)2,rate=(int)44100,stream-format=raw,codec_data=(buffer)f8e85000"));
        configureLiveAudioAppSrc(aacEldSrc);

        aacLcPipeline = (Pipeline) Gst.parseLaunch(
                "appsrc name=aac-lc-src ! " + liveAudioQueue
                        + " ! aacparse ! avdec_aac ! audioconvert ! audioresample"
                        + " ! volume name=aac-lc-vol ! " + audioSink);
        aacLcSrc = (AppSrc) aacLcPipeline.getElementByName("aac-lc-src");
        aacLcSrc.setStreamType(AppSrc.StreamType.STREAM);
        aacLcSrc.setCaps(Caps.fromString("audio/mpeg,mpegversion=(int)4,stream-format=adts,channels=(int)2,rate=(int)44100"));
        configureLiveAudioAppSrc(aacLcSrc);

        Element sink = h264Pipeline.getElementByName("sink");
        watchMirrorFrames(sink);
        if (forceAppsink) {
            window = null;
            mirrorView = null;
            attachWindow = () -> {
            };
        } else if (useD3d11 || useXimage) {
            Canvas canvas = new Canvas();
            canvas.setBackground(Color.BLACK);
            window = GstFullscreenWindow.host();
            mirrorView = canvas;
            VideoOverlay overlay = VideoOverlay.wrap(sink);
            attachWindow = () -> {
                long hwnd = Native.getComponentID(canvas);
                // A zero handle makes the sink open its own window beside the stage.
                if (hwnd != 0) {
                    overlay.setWindowHandle(hwnd);
                }
                GstFullscreenWindow.raiseHold();
            };
            h264Pipeline.getBus().setSyncHandler(message -> {
                if (!VideoOverlay.isPrepareWindowHandleMessage(message)) {
                    return BusSyncReply.PASS;
                }
                attachWindow.run();
                return BusSyncReply.DROP;
            });
        } else {
            GstVideoComponent video = new GstVideoComponent((AppSink) sink);
            video.setBackground(Color.BLACK);
            window = GstFullscreenWindow.host();
            mirrorView = video;
            attachWindow = () -> {
            };
        }
    }

    @Override
    public void onVideoFormat(VideoStreamInfo videoStreamInfo) {
        // Keep Music ALAC running. Mirror audio SETUP replaces the codec; stopping
        // here silences the track and the sender treats the dead audio port as pause.
        cancel(hlsHoldTask);
        hlsHoldTask = null;
        holdGen.incrementAndGet();
        if (handoff.onMirrorFormat() == PictureHandoff.Action.DEFER_MIRROR) {
            // Decode into the stage, under the held frame. No second window.
            armMirrorPipeline(false);
            rescheduleMirrorGrace();
            return;
        }
        cancelHandoffTasks();
        armMirrorPipeline(true);
        hls.stop();
    }

    private void rescheduleMirrorGrace() {
        cancel(mirrorGraceTask);
        long gen = holdGen.get();
        mirrorGraceTask = handoffExec.schedule(() -> mirrorGraceElapsed(gen),
                PictureHandoff.MIRROR_GRACE_MS, TimeUnit.MILLISECONDS);
    }

    private void mirrorGraceElapsed(long gen) {
        if (holdGen.get() != gen) {
            return;
        }
        if (!mirrorFrameReady && mirrorRevealWaits < 40) {
            // Keep the held frame until mirror has a picture to cut to.
            mirrorRevealWaits++;
            mirrorGraceTask = handoffExec.schedule(() -> mirrorGraceElapsed(gen), 50, TimeUnit.MILLISECONDS);
            return;
        }
        mirrorRevealWaits = 0;
        if (handoff.onMirrorGraceElapsed() == PictureHandoff.Action.COMMIT_MIRROR) {
            showMirrorWindow();
            hls.stop();
        }
    }

    private void armMirrorPipeline(boolean show) {
        synchronized (videoLock) {
            videoAccepting = false;
            mirrorFrameReady = false;
            // Fresh decoder state — a previous session / mid-GOP drop leaves avdec with
            // bad refs and paints ghosted / duplicated-looking frames.
            h264Pipeline.stop();
            mountMirror(show);
            h264Pipeline.play();
            videoAccepting = true;
        }
    }

    private void showMirrorWindow() {
        synchronized (videoLock) {
            if (mirrorView != null) {
                GstFullscreenWindow.cutTo(mirrorView);
                GstFullscreenWindow.onEdt(attachWindow);
            }
            h264Pipeline.play();
            videoAccepting = true;
        }
    }

    /** Mount the mirror canvas before PLAYING so the sink inherits the stage window. */
    private void mountMirror(boolean front) {
        if (mirrorView == null) {
            return;
        }
        if (front) {
            GstFullscreenWindow.placeFront(mirrorView);
        } else {
            GstFullscreenWindow.placeUnder(mirrorView);
        }
        GstFullscreenWindow.onEdt(attachWindow);
    }

    private void watchMirrorFrames(Element sink) {
        Pad pad = sink == null ? null : sink.getStaticPad("sink");
        if (pad == null) {
            return;
        }
        pad.addProbe(PadProbeType.BUFFER, (probed, info) -> {
            mirrorFrameReady = true;
            return PadProbeReturn.OK;
        });
    }

    private void stopMirrorPipeline(boolean hide) {
        synchronized (videoLock) {
            videoAccepting = false;
            h264Pipeline.stop();
            if (hide && window != null) {
                GstFullscreenWindow.hide(window);
            }
        }
    }

    private void scheduleHold() {
        cancel(hlsHoldTask);
        long gen = holdGen.incrementAndGet();
        hlsHoldTask = handoffExec.schedule(() -> holdElapsed(gen), PictureHandoff.HOLD_MS, TimeUnit.MILLISECONDS);
    }

    private void holdElapsed(long gen) {
        if (holdGen.get() != gen) {
            return;
        }
        if (handoff.onHoldElapsed() != PictureHandoff.Action.CLEAR) {
            return;
        }
        hls.stop();
        synchronized (videoLock) {
            // The next mirror can start while this hold is finishing. Do not stop it.
            // videoAccepting is the Java flag; gst_element_get_state can block forever
            // if a state change is in flight, and onVideo needs this lock.
            if (videoAccepting) {
                return;
            }
        }
        stopMirrorPipeline(true);
    }

    private void cancelHandoffTasks() {
        holdGen.incrementAndGet();
        cancel(hlsHoldTask);
        cancel(mirrorGraceTask);
        hlsHoldTask = null;
        mirrorGraceTask = null;
    }

    private static void cancel(ScheduledFuture<?> task) {
        if (task != null) {
            task.cancel(false);
        }
    }

    @Override
    public void onVideo(byte[] bytes) {
        synchronized (videoLock) {
            // A leftover mirror socket can still deliver after close; pushing then
            // lets the sink map the window again and freeze the last frame.
            if (!videoAccepting || bytes == null || bytes.length == 0) {
                return;
            }
            Buffer buf = new Buffer(bytes.length);
            buf.map(true).put(bytes);
            buf.unmap();
            h264Src.pushBuffer(buf);
        }
    }

    @Override
    public void onVideoSrcDisconnect() {
        cancel(mirrorGraceTask);
        mirrorGraceTask = null;
        // The mirror socket closes when a stream replaces it. Hiding the stage
        // uncovers the desktop until the next picture. Keep the last frame;
        // the stage closes only when the presentation ends.
        boolean wasShown = handoff.onMirrorDisconnected() == PictureHandoff.Action.HIDE_MIRROR;
        if (wasShown) {
            GstFullscreenWindow.holdStill();
        }
        stopMirrorPipeline(false);
        if (handoff.isHolding()) {
            // The brief item-change mirror cancelled the hold timer. Put it back
            // so a dead session cannot leave the last frame up forever.
            scheduleHold();
        }
    }

    @Override
    public void onPresentationEnded() {
        cancelHandoffTasks();
        handoff.reset();
        hls.stop();
        stopMirrorPipeline(true);
    }

    @Override
    public void onAudioFormat(AudioStreamInfo audioStreamInfo) {
        this.audioCompressionType = audioStreamInfo.getCompressionType();
        // Only one audio codec pipeline may run — Music→Mirror left ALAC PLAYING and
        // sounded like ~0.25× when AAC-ELD started on top.
        stopAudioPipelines();
        if (audioCompressionType == AudioStreamInfo.CompressionType.ALAC) {
            alacPipeline.play();
        } else if (audioCompressionType == AudioStreamInfo.CompressionType.AAC_ELD) {
            applyAacEldCaps(audioStreamInfo);
            aacEldPipeline.play();
        } else if (audioCompressionType == AudioStreamInfo.CompressionType.AAC) {
            aacLcPipeline.play();
        } else {
            log.warn("Unsupported audio compression {}", audioCompressionType);
        }
    }

    @Override
    public void onAudio(byte[] bytes) {
        onAudio(bytes, 0, bytes == null ? 0 : bytes.length);
    }

    @Override
    public void onAudio(byte[] bytes, int offset, int length) {
        if (bytes == null || length <= 0 || audioCompressionType == null) {
            return;
        }
        Buffer buf = new Buffer(length);
        buf.map(true).put(bytes, offset, length);
        buf.unmap();
        switch (audioCompressionType) {
            case ALAC -> alacSrc.pushBuffer(buf);
            case AAC_ELD -> aacEldSrc.pushBuffer(buf);
            case AAC -> aacLcSrc.pushBuffer(buf);
            default -> {
            }
        }
    }

    @Override
    public void onAudioSrcDisconnect() {
        stopAudioPipelines();
        audioCompressionType = null;
    }

    /**
     * iOS mirror AAC-ELD is 44.1 kHz ({@code f8e85000}) or 48 kHz ({@code f8e65000}).
     * Decoding 48 kHz frames with the 44.1 kHz config is noise.
     */
    private void applyAacEldCaps(AudioStreamInfo info) {
        AudioStreamInfo.AudioFormat format = info == null ? null : info.getAudioFormat();
        boolean hz48 = format == AudioStreamInfo.AudioFormat.AAC_ELD_48000_2
                || format == AudioStreamInfo.AudioFormat.AAC_ELD_48000_1;
        int rate = hz48 ? 48000 : 44100;
        String asc = hz48 ? "f8e65000" : "f8e85000";
        int channels = format == AudioStreamInfo.AudioFormat.AAC_ELD_44100_1
                || format == AudioStreamInfo.AudioFormat.AAC_ELD_48000_1
                || format == AudioStreamInfo.AudioFormat.AAC_ELD_16000_1
                || format == AudioStreamInfo.AudioFormat.AAC_ELD_24000_1 ? 1 : 2;
        aacEldSrc.setCaps(Caps.fromString(
                "audio/mpeg,mpegversion=(int)4,channels=(int)" + channels
                        + ",rate=(int)" + rate
                        + ",stream-format=raw,codec_data=(buffer)" + asc));
        log.info("AAC-ELD {} Hz x{}", rate, channels);
    }

    private void stopAudioPipelines() {
        alacPipeline.stop();
        aacEldPipeline.stop();
        aacLcPipeline.stop();
    }

    @Override
    public void setObserver(Playback.Observer observer) {
        this.observer = observer == null ? Playback.Observer.NONE : observer;
    }

    @Override
    public void onPlaylist(String playlistUri) {
        PictureHandoff.Action hide = handoff.onPlaylist();
        boolean mirrorArmed;
        synchronized (videoLock) {
            mirrorArmed = videoAccepting;
        }
        if (hide == PictureHandoff.Action.HIDE_MIRROR || mirrorArmed) {
            GstFullscreenWindow.holdStill();
            stopMirrorPipeline(false);
        }
        cancelHandoffTasks();
        hls.start(playlistUri, volumeLinear);
    }

    @Override
    public void onPlaylistRemoved() {
        if (handoff.onPlaylistRemoved() == PictureHandoff.Action.HOLD_HLS) {
            GstFullscreenWindow.holdStill();
            hls.pause();
            scheduleHold();
            return;
        }
        hls.stop();
    }

    @Override
    public void onHlsClientDisconnected() {
        // App closed: the item-change hold only pauses, and a slow pause left the clip playing.
        GstFullscreenWindow.holdStill();
        hls.stop();
        handoff.onPlaylistRemoved();
        scheduleHold();
        log.info("HLS client disconnected, playback stopped");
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
        hls.seek(positionSeconds);
    }

    @Override
    public void onVolume(double volumeLinear) {
        this.volumeLinear = HlsPlaybackMath.clampVolume(volumeLinear);
        applyVolume(alacPipeline, "alac-vol");
        applyVolume(aacEldPipeline, "aac-eld-vol");
        applyVolume(aacLcPipeline, "aac-lc-vol");
        hls.setVolume(this.volumeLinear);
        log.info("Volume set to {}", this.volumeLinear);
    }

    private void applyVolume(Pipeline pipeline, String elementName) {
        Element vol = pipeline.getElementByName(elementName);
        if (vol != null) {
            vol.set("volume", volumeLinear);
        }
    }

    /** Live Music/mirror: no multi-second pre-roll. */
    private static void configureLiveAudioAppSrc(AppSrc src) {
        src.set("is-live", true);
        src.set("format", Format.TIME);
        src.set("emit-signals", true);
        src.set("block", false);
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

    boolean isVideoPipelinePlaying() {
        synchronized (videoLock) {
            return videoAccepting;
        }
    }

    boolean isMirrorFrameReady() {
        return mirrorFrameReady;
    }

    boolean isMirrorWaiting() {
        return handoff.isMirrorWaiting();
    }

    boolean isAudioPipelinePlaying() {
        return alacPipeline.isPlaying() || aacEldPipeline.isPlaying() || aacLcPipeline.isPlaying();
    }

    boolean isHlsActive() {
        return hls.isActive();
    }

    boolean isHolding() {
        return handoff.isHolding();
    }

    boolean isFullscreenConfigured() {
        return fullscreen && window != null && window.isUndecorated() && !window.isResizable();
    }
}
