package com.github.serezhka.airplay.app.gstreamer.hls;

import com.github.serezhka.airplay.app.gstreamer.util.GstPlayerUtils;
import org.freedesktop.gstreamer.Bus;
import org.freedesktop.gstreamer.Element;
import org.freedesktop.gstreamer.Gst;
import org.freedesktop.gstreamer.Pipeline;
import org.freedesktop.gstreamer.Version;
import org.freedesktop.gstreamer.glib.GLib;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A normal MPEG-TS must still expose a program after the continuity probe.
 * The rewrite is for broken fragment cuts; it must not hide the PAT.
 */
class MpegTsContinuityFixProbeTest {

    @BeforeAll
    static void initGst() {
        try {
            GstPlayerUtils.configurePaths();
            GLib.setEnv("GST_DEBUG_NO_COLOR", "1", true);
            if (!Gst.isInitialized()) {
                Gst.init(Version.of(1, 10), "MpegTsContinuityFixProbeTest");
            }
        } catch (Throwable t) {
            Assumptions.assumeTrue(false, "GStreamer native libs not available: " + t);
        }
    }

    @Test
    @Timeout(40)
    void probeKeepsProgramOnNormalTs() throws Exception {
        Assumptions.assumeTrue(ffmpegAvailable(), "ffmpeg needed to build a TS fixture");
        Path dir = Files.createTempDirectory("ts-probe-");
        Path ts = dir.resolve("smoke.ts");
        try {
            Process ffmpeg = new ProcessBuilder(
                    "ffmpeg", "-y",
                    "-f", "lavfi", "-i", "testsrc=duration=3:size=320x240:rate=30",
                    "-f", "lavfi", "-i", "sine=frequency=440:duration=3",
                    "-c:v", "libx264", "-pix_fmt", "yuv420p", "-tune", "zerolatency",
                    "-c:a", "aac", "-ac", "2", "-ar", "44100",
                    "-shortest", "-f", "mpegts", ts.toString()
            ).redirectErrorStream(true).start();
            Assumptions.assumeTrue(ffmpeg.waitFor(30, TimeUnit.SECONDS) && ffmpeg.exitValue() == 0,
                    "ffmpeg failed to write TS");

            AtomicInteger errors = new AtomicInteger();
            String loc = ts.toAbsolutePath().toString().replace('\\', '/');
            Pipeline pipe = (Pipeline) Gst.parseLaunch(
                    "filesrc location=\"" + loc + "\" ! tsdemux name=d ! fakesink sync=false");
            Element demux = pipe.getElementByName("d");
            new MpegTsContinuityFix().install(demux);
            pipe.getBus().connect((Bus.ERROR) (source, code, message) -> errors.incrementAndGet());
            pipe.getBus().connect((Bus.WARNING) (source, code, message) -> {
                if (message != null && message.contains("No program")) {
                    errors.incrementAndGet();
                }
            });
            pipe.play();
            Thread.sleep(2_500);
            pipe.stop();
            assertEquals(0, errors.get(), "continuity probe hid the program on a normal TS");
        } finally {
            Files.deleteIfExists(ts);
            Files.deleteIfExists(dir);
        }
    }

    @Test
    @Timeout(40)
    void splitBuffersDoNotBreakDemux() throws Exception {
        Assumptions.assumeTrue(ffmpegAvailable(), "ffmpeg needed to build a TS fixture");
        Path dir = Files.createTempDirectory("ts-split-");
        Path ts = dir.resolve("smoke.ts");
        try {
            Process ffmpeg = new ProcessBuilder(
                    "ffmpeg", "-y",
                    "-f", "lavfi", "-i", "testsrc=duration=3:size=320x240:rate=30",
                    "-f", "lavfi", "-i", "sine=frequency=440:duration=3",
                    "-c:v", "libx264", "-pix_fmt", "yuv420p", "-tune", "zerolatency",
                    "-c:a", "aac", "-ac", "2", "-ar", "44100",
                    "-shortest", "-f", "mpegts", ts.toString()
            ).redirectErrorStream(true).start();
            Assumptions.assumeTrue(ffmpeg.waitFor(30, TimeUnit.SECONDS) && ffmpeg.exitValue() == 0,
                    "ffmpeg failed to write TS");

            AtomicInteger continuity = new AtomicInteger();
            AtomicInteger errors = new AtomicInteger();
            String loc = ts.toAbsolutePath().toString().replace('\\', '/');
            // blocksize 1000 splits mid-188-byte packet, same as HLS HTTP chunks.
            Pipeline pipe = (Pipeline) Gst.parseLaunch(
                    "filesrc location=\"" + loc + "\" blocksize=1000 ! tsdemux name=d ! fakesink sync=false");
            Element demux = pipe.getElementByName("d");
            new MpegTsContinuityFix().install(demux);
            pipe.getBus().connect((Bus.ERROR) (source, code, message) -> errors.incrementAndGet());
            pipe.getBus().connect((Bus.WARNING) (source, code, message) -> {
                if (message != null && (message.contains("CONTINUITY") || message.contains("No program"))) {
                    continuity.incrementAndGet();
                }
            });
            pipe.play();
            Thread.sleep(2_500);
            pipe.stop();
            assertEquals(0, errors.get(), "split TS buffers produced a pipeline error");
            assertEquals(0, continuity.get(), "split TS buffers produced continuity warnings");
        } finally {
            Files.deleteIfExists(ts);
            Files.deleteIfExists(dir);
        }
    }

    private static boolean ffmpegAvailable() {
        try {
            Process p = new ProcessBuilder("ffmpeg", "-version").redirectErrorStream(true).start();
            return p.waitFor(5, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }
}
