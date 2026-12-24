package com.github.serezhka.airplay.app.gstreamer.display;

import com.sun.jna.Native;
import org.freedesktop.gstreamer.Bin;
import org.freedesktop.gstreamer.BusSyncReply;
import org.freedesktop.gstreamer.Element;
import org.freedesktop.gstreamer.Gst;
import org.freedesktop.gstreamer.Pipeline;
import org.freedesktop.gstreamer.Version;
import org.freedesktop.gstreamer.interfaces.VideoOverlay;

import java.awt.Canvas;
import java.awt.Color;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Synthetic pictures (two test patterns), no sender.
 * <p>
 * Fails if a sink opens a second viewable window, or the stage leaves fullscreen
 * while the picture swaps from one pattern to the other and back.
 * Run on a real display: {@code DISPLAY=:0 java ... SyntheticStageSwitch}.
 */
public final class SyntheticStageSwitch {

    public static void main(String[] args) throws Exception {
        if (GraphicsCheck.headless()) {
            throw new IllegalStateException("need a display");
        }
        Gst.init(Version.of(1, 10), "stage-switch");
        String sink = GstVideoSinkFactory.hasXimage() ? "ximagesink" : null;
        if (sink == null) {
            throw new IllegalStateException("ximagesink is required for this check");
        }
        Canvas front = canvas();
        Canvas back = canvas();
        Pipeline smpte = pipeline("smpte", sink);
        Pipeline ball = pipeline("ball", sink);
        List<String> failures = new ArrayList<>();
        int baseline = strayViewableWindows();
        System.out.println("BASE stray=" + baseline);
        System.out.flush();
        try {
            GstFullscreenWindow.placeFront(front);
            bind(smpte, front);
            smpte.play();
            sleep(700);
            check("front-only", baseline, failures);

            GstFullscreenWindow.holdStill();
            // A stream replaces the current picture: the sink stops, then the next one
            // maps. The stage must stay mapped and fullscreen the whole time.
            List<String> gaps = new ArrayList<>();
            Thread sampler = sampler(gaps);
            sampler.start();
            smpte.stop();
            GstFullscreenWindow.placeUnder(back);
            bind(ball, back);
            ball.play();
            sleep(700);
            sampler.interrupt();
            sampler.join(1000);
            if (!gaps.isEmpty()) {
                failures.add("desktop gap while switching: " + gaps);
            }
            check("back-mounted", baseline, failures);

            GstFullscreenWindow.cutTo(back);
            sleep(500);
            check("cut-to-back", baseline, failures);

            GstFullscreenWindow.holdStill();
            GstFullscreenWindow.placeFront(front);
            sleep(400);
            GstFullscreenWindow.releaseStill();
            sleep(400);
            check("back-to-front", baseline, failures);
        } finally {
            try {
                smpte.stop();
                ball.stop();
            } catch (RuntimeException ignored) {
            }
            GstFullscreenWindow.hide(GstFullscreenWindow.host());
            sleep(200);
        }
        if (!failures.isEmpty()) {
            for (String failure : failures) {
                System.out.println("FAIL " + failure);
            }
            System.exit(1);
        }
        System.out.println("OK synthetic stage switch kept a single fullscreen window");
        System.exit(0);
    }

    private static void check(String step, int baseline, List<String> failures) throws Exception {
        if (!GstFullscreenWindow.stageFullscreen()) {
            failures.add(step + " stage is not covering the screen");
        }
        if (!windowManagerFullscreen()) {
            failures.add(step + " window manager did not mark the stage fullscreen");
        }
        if (GstFullscreenWindow.visibleWindowCount() != 1) {
            failures.add(step + " swing windows=" + GstFullscreenWindow.visibleWindowCount());
        }
        int stray = strayViewableWindows();
        if (stray > baseline) {
            failures.add(step + " new sink windows=" + (stray - baseline));
        }
        System.out.println("CHECK " + step
                + " fullscreen=" + GstFullscreenWindow.stageFullscreen()
                + " wm=" + windowManagerFullscreen()
                + " swing=" + GstFullscreenWindow.visibleWindowCount()
                + " stray=" + stray);
        System.out.flush();
    }

    /** Samples the stage while a sink is stopped and the next one starts. */
    private static Thread sampler(List<String> gaps) {
        return new Thread(() -> {
            String id = null;
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    if (id == null) {
                        for (String candidate : command("xdotool", "search", "--name", "JavaAirPlay")) {
                            if (!candidate.isBlank()) {
                                id = candidate.trim();
                            }
                        }
                    }
                    if (id != null) {
                        String info = String.join(" ", command("xwininfo", "-id", id));
                        String state = String.join(" ", command("xprop", "-id", id, "_NET_WM_STATE"));
                        if (!info.contains("IsViewable") || !state.contains("_NET_WM_STATE_FULLSCREEN")) {
                            gaps.add("unmapped-or-not-fullscreen");
                        }
                    }
                    Thread.sleep(20);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                } catch (Exception e) {
                    gaps.add(e.getClass().getSimpleName());
                }
            }
        }, "stage-sampler");
    }

    /** True when the stage window carries the fullscreen window-manager state. */
    static boolean windowManagerFullscreen() throws Exception {
        List<String> ids = command("xdotool", "search", "--name", "JavaAirPlay");
        for (String id : ids) {
            if (id.isBlank()) {
                continue;
            }
            String state = String.join(" ", command("xprop", "-id", id, "_NET_WM_STATE"));
            if (state.contains("_NET_WM_STATE_FULLSCREEN")) {
                return true;
            }
        }
        return false;
    }

    /**
     * Viewable {@code wrapper-2.0} windows on the root. A sink that opens its own
     * window raises this count above the baseline taken before the stage is shown.
     */
    static int strayViewableWindows() throws Exception {
        List<String> lines = command("xwininfo", "-root", "-children");
        int stray = 0;
        for (String line : lines) {
            if (line.contains("wrapper-2.0")) {
                stray++;
            }
        }
        return stray;
    }

    private static List<String> command(String... args) throws Exception {
        List<String> timed = new ArrayList<>();
        timed.add("timeout");
        timed.add("3");
        timed.addAll(List.of(args));
        Process process = new ProcessBuilder(timed).redirectErrorStream(true).start();
        List<String> lines = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                lines.add(line);
            }
        }
        process.waitFor();
        return lines;
    }

    private static Canvas canvas() {
        Canvas canvas = new Canvas();
        canvas.setBackground(Color.BLACK);
        return canvas;
    }

    private static Pipeline pipeline(String pattern, String sink) {
        return (Pipeline) Gst.parseLaunch(
                "videotestsrc pattern=" + pattern + " is-live=true ! videoconvert ! videoscale"
                        + " ! video/x-raw,format=BGRx ! " + sink + " name=sink sync=false force-aspect-ratio=true");
    }

    private static void bind(Pipeline pipeline, Canvas canvas) {
        Element sink = overlayTarget(pipeline.getElementByName("sink"));
        VideoOverlay overlay = VideoOverlay.wrap(sink);
        pipeline.getBus().setSyncHandler(message -> {
            if (!VideoOverlay.isPrepareWindowHandleMessage(message)) {
                return BusSyncReply.PASS;
            }
            long hwnd = Native.getComponentID(canvas);
            if (hwnd != 0) {
                overlay.setWindowHandle(hwnd);
            }
            return BusSyncReply.DROP;
        });
        GstFullscreenWindow.onEdt(() -> {
            long hwnd = Native.getComponentID(canvas);
            if (hwnd != 0) {
                overlay.setWindowHandle(hwnd);
            }
        });
    }

    private static Element overlayTarget(Element sink) {
        if (sink instanceof Bin bin) {
            Element inner = bin.getElementByName("sink");
            return inner != null ? inner : sink;
        }
        return sink;
    }

    private static void sleep(long millis) throws InterruptedException {
        Thread.sleep(millis);
    }

    private SyntheticStageSwitch() {
    }

    /** Split out so the class loads on a headless compile without touching the stage. */
    static final class GraphicsCheck {
        static boolean headless() {
            return java.awt.GraphicsEnvironment.isHeadless();
        }

        static int screenArea() {
            java.awt.Rectangle bounds = java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment()
                    .getDefaultScreenDevice().getDefaultConfiguration().getBounds();
            return bounds.width * bounds.height;
        }
    }
}
