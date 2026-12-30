package com.github.serezhka.airplay.app.gstreamer.hls;

import com.github.serezhka.airplay.app.gstreamer.util.GstPlayerUtils;
import org.freedesktop.gstreamer.Gst;
import org.freedesktop.gstreamer.Version;
import org.freedesktop.gstreamer.glib.GLib;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Partial self-test for HLS pause/resume/seek without a phone.
 * Needs GStreamer on PATH (or configured via {@link GstPlayerUtils}).
 */
class GstHlsPipelineSmokeTest {

    @TempDir
    Path temp;

    @BeforeAll
    static void initGst() {
        Assumptions.assumeTrue(gstLaunchAvailable(), "gst-launch-1.0 not available");
        GstPlayerUtils.configurePaths();
        GLib.setEnv("GST_DEBUG_NO_COLOR", "1", true);
        GLib.setEnv("GST_DEBUG", "1", true);
        if (!Gst.isInitialized()) {
            Gst.init(Version.of(1, 10), "GstHlsPipelineSmokeTest");
        }
    }

    @Test
    @Timeout(90)
    void pauseResumeSeekAdvancesPipelineClock() throws Exception {
        Assumptions.assumeTrue(gstLaunchAvailable(), "gst-launch-1.0 not available");

        Path media = temp.resolve("smoke.ts");
        generateSmokeTs(media);
        Assumptions.assumeTrue(Files.size(media) > 1000, "failed to generate smoke.ts");

        System.setProperty("airplay.gst.hls.headless", "true");
        HttpServer http = serve(media);
        String uri = "http://127.0.0.1:" + http.getAddress().getPort() + "/smoke.ts";

        GstHlsPipeline hls = new GstHlsPipeline();
        try {
            hls.start(uri, 1.0);
            awaitPosition(hls, 0.4, 8_000);

            double beforePause = hls.pipelinePositionSeconds();
            hls.pause();
            Thread.sleep(800);
            double duringPause = hls.pipelinePositionSeconds();
            assertTrue(Math.abs(duringPause - beforePause) < 0.35,
                    "position should stay put while paused: " + beforePause + " -> " + duringPause);

            hls.resume();
            awaitAdvance(hls, duringPause + 0.3, 8_000);

            double beforeSeek = hls.pipelinePositionSeconds();
            double target = Math.max(0.5, beforeSeek + 1.5);
            hls.seek(target);
            awaitNear(hls, target, 1.5, 10_000);
            awaitAdvance(hls, target + 0.2, 8_000);
        } finally {
            hls.stop();
            http.stop(0);
            System.clearProperty("airplay.gst.hls.headless");
        }
    }

    /**
     * Local stand-in for a phone YouTube item: multi-segment MPEG-TS, HTTP bodies
     * written in 1000-byte chunks (mid-packet), no live CDN. The reported clock
     * stays at 0 until the first picture, then advances.
     */
    @Test
    @Timeout(90)
    void youtubeLikeChunkedHlsHoldsClockUntilPicture() throws Exception {
        Assumptions.assumeTrue(gstLaunchAvailable(), "gst-launch-1.0 not available");
        Assumptions.assumeTrue(ffmpegAvailable(), "ffmpeg needed to build HLS fixture");

        Path dir = temp.resolve("yt-like");
        Files.createDirectories(dir);
        Path playlist = dir.resolve("mediadata.m3u8");
        Process ffmpeg = new ProcessBuilder(
                "ffmpeg", "-y",
                "-f", "lavfi", "-i", "testsrc=duration=8:size=320x240:rate=25",
                "-f", "lavfi", "-i", "sine=frequency=440:duration=8",
                "-c:v", "libx264", "-pix_fmt", "yuv420p", "-g", "25", "-tune", "zerolatency",
                "-c:a", "aac", "-ac", "2", "-ar", "44100",
                "-f", "hls", "-hls_time", "2", "-hls_playlist_type", "vod",
                "-hls_segment_filename", dir.resolve("seg%03d.ts").toAbsolutePath().toString(),
                playlist.toAbsolutePath().toString()
        ).redirectErrorStream(true).start();
        Assumptions.assumeTrue(ffmpeg.waitFor(45, TimeUnit.SECONDS) && ffmpeg.exitValue() == 0,
                "ffmpeg failed to write chunked HLS fixture");

        System.setProperty("airplay.gst.hls.headless", "true");
        HttpServer http = serveChunkedHls(dir);
        String uri = "http://127.0.0.1:" + http.getAddress().getPort() + "/mediadata.m3u8";

        GstHlsPipeline hls = new GstHlsPipeline();
        java.util.concurrent.CountDownLatch picture = new java.util.concurrent.CountDownLatch(1);
        hls.setOnPresented(picture::countDown);
        try {
            hls.start(uri, 1.0);
            long deadline = System.currentTimeMillis() + 8_000;
            while (!hls.picturePresented() && System.currentTimeMillis() < deadline) {
                assertTrue(hls.currentPositionSeconds() < 0.05,
                        "clock ran before the first picture: " + hls.currentPositionSeconds());
                Thread.sleep(50);
            }
            assertTrue(picture.await(12, TimeUnit.SECONDS), "chunked HLS never showed a picture");
            assertTrue(hls.currentPositionSeconds() < 0.5,
                    "first picture published preroll time: " + hls.currentPositionSeconds());
            awaitReported(hls, 0.4, 12_000);
        } finally {
            hls.stop();
            http.stop(0);
            System.clearProperty("airplay.gst.hls.headless");
        }
    }

    /** A second item reuses the playbin and window; the clock still moves. */
    @Test
    @Timeout(90)
    void secondStartRetargetsTheSamePipeline() throws Exception {
        Assumptions.assumeTrue(gstLaunchAvailable(), "gst-launch-1.0 not available");

        Path media = temp.resolve("smoke.ts");
        generateSmokeTs(media);
        Assumptions.assumeTrue(Files.size(media) > 1000, "failed to generate smoke.ts");

        System.setProperty("airplay.gst.hls.headless", "true");
        HttpServer http = serve(media);
        String uri = "http://127.0.0.1:" + http.getAddress().getPort() + "/smoke.ts";

        GstHlsPipeline hls = new GstHlsPipeline();
        try {
            hls.start(uri, 1.0);
            awaitPosition(hls, 0.3, 8_000);
            assertEquals(1, hls.pipelineBuilds());
            assertEquals(0, hls.uriRetargets());

            awaitPosition(hls, 3.0, 10_000);
            hls.pause();
            hls.start(uri, 1.0);
            assertEquals(1, hls.pipelineBuilds(), "item change rebuilt the playbin");
            assertEquals(1, hls.uriRetargets());
            assertTrue(hls.currentPositionSeconds() < 1.0,
                    "new item kept the previous minute: reported=" + hls.currentPositionSeconds()
                            + " pipeline=" + hls.pipelinePositionSeconds());
            awaitPipelineBelow(hls, 2.0, 8_000);
            awaitPosition(hls, 0.3, 12_000);
            awaitPosition(hls, 1.2, 8_000);
            // An explicit seek during the reset window must be published. Hiding it
            // makes the sender pull the new item back to 0.
            hls.seek(2.0);
            assertTrue(hls.currentPositionSeconds() > 1.0,
                    "seek during item change stayed hidden, reported=" + hls.currentPositionSeconds());
            awaitNear(hls, 2.0, 1.2, 8_000);
        } finally {
            hls.stop();
            http.stop(0);
            System.clearProperty("airplay.gst.hls.headless");
        }
    }

    /**
     * A slow first fragment must not move the sender clock, and a start seek must
     * stay published until the picture arrives.
     */
    @Test
    @Timeout(90)
    void delayedFirstSegmentHoldsStartSeekUntilPicture() throws Exception {
        Assumptions.assumeTrue(gstLaunchAvailable(), "gst-launch-1.0 not available");
        Assumptions.assumeTrue(ffmpegAvailable(), "ffmpeg needed to build HLS fixture");

        Path dir = temp.resolve("yt-delay");
        Files.createDirectories(dir);
        Path playlist = dir.resolve("mediadata.m3u8");
        Process ffmpeg = new ProcessBuilder(
                "ffmpeg", "-y",
                "-f", "lavfi", "-i", "testsrc=duration=8:size=320x240:rate=25",
                "-f", "lavfi", "-i", "sine=frequency=440:duration=8",
                "-c:v", "libx264", "-pix_fmt", "yuv420p", "-g", "25", "-tune", "zerolatency",
                "-c:a", "aac", "-ac", "2", "-ar", "44100",
                "-f", "hls", "-hls_time", "2", "-hls_playlist_type", "vod",
                "-hls_segment_filename", dir.resolve("seg%03d.ts").toAbsolutePath().toString(),
                playlist.toAbsolutePath().toString()
        ).redirectErrorStream(true).start();
        Assumptions.assumeTrue(ffmpeg.waitFor(45, TimeUnit.SECONDS) && ffmpeg.exitValue() == 0,
                "ffmpeg failed to write delayed HLS fixture");

        System.setProperty("airplay.gst.hls.headless", "true");
        HttpServer http = serveChunkedHls(dir, 1_500);
        String uri = "http://127.0.0.1:" + http.getAddress().getPort() + "/mediadata.m3u8";

        GstHlsPipeline hls = new GstHlsPipeline();
        java.util.concurrent.CountDownLatch picture = new java.util.concurrent.CountDownLatch(1);
        hls.setOnPresented(picture::countDown);
        try {
            hls.start(uri, 1.0);
            hls.seek(2.0);
            long deadline = System.currentTimeMillis() + 8_000;
            while (!hls.picturePresented() && System.currentTimeMillis() < deadline) {
                assertTrue(Math.abs(hls.currentPositionSeconds() - 2.0) < 0.05,
                        "start seek dropped before the first picture: " + hls.currentPositionSeconds());
                Thread.sleep(50);
            }
            assertTrue(picture.await(12, TimeUnit.SECONDS), "delayed HLS never showed a picture");
            assertTrue(Math.abs(hls.currentPositionSeconds() - 2.0) < 0.6,
                    "first picture jumped away from the start seek: " + hls.currentPositionSeconds());
        } finally {
            hls.stop();
            http.stop(0);
            System.clearProperty("airplay.gst.hls.headless");
        }
    }

    /**
     * Serve the TS over HTTP. A {@code file:} URI makes {@code tsdemux} pull, and the
     * continuity probe on that pad returns EOS before a program is seen. Phone playlists are HTTP push.
     */
    private static HttpServer serve(Path media) throws IOException {
        byte[] body = Files.readAllBytes(media);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/smoke.ts", exchange -> {
            int start = 0;
            int end = body.length - 1;
            boolean partial = false;
            String range = exchange.getRequestHeaders().getFirst("Range");
            if (range != null && range.startsWith("bytes=")) {
                String spec = range.substring("bytes=".length()).split(",")[0];
                int dash = spec.indexOf('-');
                if (dash >= 0) {
                    if (dash > 0) {
                        start = Integer.parseInt(spec.substring(0, dash));
                    }
                    if (dash + 1 < spec.length()) {
                        end = Integer.parseInt(spec.substring(dash + 1));
                    }
                    partial = true;
                }
            }
            start = Math.max(0, Math.min(start, body.length));
            end = Math.max(start - 1, Math.min(end, body.length - 1));
            int len = end >= start ? end - start + 1 : 0;
            exchange.getResponseHeaders().set("Content-Type", "video/mp2t");
            exchange.getResponseHeaders().set("Accept-Ranges", "bytes");
            if (partial) {
                exchange.getResponseHeaders().set("Content-Range",
                        "bytes " + start + "-" + end + "/" + body.length);
                exchange.sendResponseHeaders(206, len);
            } else {
                exchange.sendResponseHeaders(200, len);
            }
            try (OutputStream out = exchange.getResponseBody()) {
                if (len > 0) {
                    out.write(body, start, len);
                }
            }
        });
        server.start();
        return server;
    }

    /** Serve playlist + segments, flushing every 1000 bytes so TS packets split like HLS HTTP. */
    private static HttpServer serveChunkedHls(Path dir) throws IOException {
        return serveChunkedHls(dir, 0);
    }

    private static HttpServer serveChunkedHls(Path dir, long segmentDelayMs) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        server.createContext("/", exchange -> {
            String name = exchange.getRequestURI().getPath();
            if (name.startsWith("/")) {
                name = name.substring(1);
            }
            Path file = dir.resolve(name).normalize();
            if (!file.startsWith(dir) || !Files.isRegularFile(file)) {
                exchange.sendResponseHeaders(404, -1);
                exchange.close();
                return;
            }
            if (segmentDelayMs > 0 && name.endsWith(".ts")) {
                try {
                    Thread.sleep(segmentDelayMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            byte[] body = Files.readAllBytes(file);
            String type = name.endsWith(".m3u8") ? "application/vnd.apple.mpegurl" : "video/mp2t";
            exchange.getResponseHeaders().set("Content-Type", type);
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                int off = 0;
                while (off < body.length) {
                    int n = Math.min(1000, body.length - off);
                    out.write(body, off, n);
                    out.flush();
                    off += n;
                }
            }
        });
        server.start();
        return server;
    }

    private static boolean ffmpegAvailable() {
        try {
            Process p = new ProcessBuilder("ffmpeg", "-version").redirectErrorStream(true).start();
            return p.waitFor(5, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean gstLaunchAvailable() {
        try {
            GstPlayerUtils.configurePaths();
            Process p = new ProcessBuilder(gstLaunchCommand(), "--version")
                    .redirectErrorStream(true)
                    .start();
            boolean finished = p.waitFor(5, TimeUnit.SECONDS);
            return finished && p.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    private static String gstLaunchCommand() {
        String fromEnv = System.getenv("GSTREAMER_1_0_ROOT_MSVC_X86_64");
        if (fromEnv != null && !fromEnv.isBlank()) {
            Path candidate = Path.of(fromEnv, "bin", "gst-launch-1.0.exe");
            if (Files.isRegularFile(candidate)) {
                return candidate.toString();
            }
        }
        return "gst-launch-1.0";
    }

    private static void generateSmokeTs(Path out) throws Exception {
        String location = out.toAbsolutePath().toString().replace('\\', '/');
        List<String> cmd = new ArrayList<>();
        cmd.add(gstLaunchCommand());
        cmd.add("-e");
        cmd.add("videotestsrc");
        cmd.add("num-buffers=180");
        cmd.add("is-live=false");
        cmd.add("!");
        cmd.add("video/x-raw,framerate=30/1,width=320,height=240");
        cmd.add("!");
        cmd.add("videoconvert");
        cmd.add("!");
        cmd.add("x264enc");
        cmd.add("tune=zerolatency");
        cmd.add("!");
        cmd.add("h264parse");
        cmd.add("!");
        cmd.add("mpegtsmux");
        cmd.add("!");
        cmd.add("filesink");
        cmd.add("location=" + location);
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String output = new String(p.getInputStream().readAllBytes());
        boolean finished = p.waitFor(45, TimeUnit.SECONDS);
        Assumptions.assumeTrue(finished && p.exitValue() == 0,
                "gst-launch failed generating smoke.ts: " + output);
    }

    private static void awaitPipelineBelow(GstHlsPipeline hls, double max, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            double pos = hls.pipelinePositionSeconds();
            if (pos > 0 && pos < max) {
                return;
            }
            Thread.sleep(100);
        }
        assertTrue(false, "playbin did not rewind below " + max + ", last=" + hls.pipelinePositionSeconds());
    }

    private static void awaitReported(GstHlsPipeline hls, double min, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (hls.currentPositionSeconds() >= min) {
                return;
            }
            Thread.sleep(100);
        }
        assertTrue(false, "reported position never reached " + min + ", last=" + hls.currentPositionSeconds());
    }

    private static void awaitPosition(GstHlsPipeline hls, double min, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (hls.pipelinePositionSeconds() >= min) {
                return;
            }
            Thread.sleep(100);
        }
        assertTrue(false, "position never reached " + min + ", last=" + hls.pipelinePositionSeconds());
    }

    private static void awaitAdvance(GstHlsPipeline hls, double min, long timeoutMs) throws InterruptedException {
        awaitPosition(hls, min, timeoutMs);
    }

    private static void awaitNear(GstHlsPipeline hls, double target, double slack, long timeoutMs)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            double pos = hls.pipelinePositionSeconds();
            if (Math.abs(pos - target) <= slack || pos >= target - 0.1) {
                return;
            }
            Thread.sleep(100);
        }
        assertTrue(false, "seek did not land near " + target + ", last=" + hls.pipelinePositionSeconds());
    }
}
