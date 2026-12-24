package com.github.serezhka.airplay.app.gstreamer.display;

import lombok.extern.slf4j.Slf4j;
import org.freedesktop.gstreamer.Bin;
import org.freedesktop.gstreamer.Element;
import org.freedesktop.gstreamer.ElementFactory;
import org.freedesktop.gstreamer.GhostPad;
import org.freedesktop.gstreamer.Pad;
import org.freedesktop.gstreamer.Registry;

import java.awt.Canvas;
import java.awt.Color;

/**
 * Shared fullscreen video sinks for mirroring and HLS (d3d11 / ximage / auto).
 */
@Slf4j
public final class GstVideoSinkFactory {

    public record Result(Element sink, Canvas canvas, boolean overlay) {
    }

    public static boolean hasD3d11() {
        return Registry.get().lookupFeature("d3d11videosink") != null;
    }

    public static boolean hasXimage() {
        if (Registry.get().lookupFeature("ximagesink") == null) {
            return false;
        }
        // The plugin can be installed while no X display is available (macOS
        // without XQuartz). ximagesink then fails to open and the pipeline dies.
        String display = System.getenv("DISPLAY");
        return display != null && !display.isBlank();
    }

    /**
     * @param sync clock-sync to the pipeline (prefer true when audio+video share one pipeline)
     */
    public static Result create(String namePrefix, boolean sync) {
        if (hasD3d11()) {
            Canvas canvas = newCanvas();
            Element sink = createD3d11Bin(namePrefix, sync);
            return new Result(sink, canvas, true);
        }
        if (hasXimage()) {
            Canvas canvas = newCanvas();
            Element sink = ElementFactory.make("ximagesink", namePrefix + "-sink");
            applySinkProps(sink, sync);
            return new Result(sink, canvas, true);
        }
        Element sink = ElementFactory.make("autovideosink", namePrefix + "-sink");
        applySinkProps(sink, sync);
        return new Result(sink, null, false);
    }

    /** Leaf sink used for VideoOverlay (inside a bin when d3d11). */
    public static Element overlayTarget(Element sinkOrBin, String leafName) {
        if (sinkOrBin instanceof Bin bin) {
            Element inner = bin.getElementByName(leafName);
            return inner != null ? inner : sinkOrBin;
        }
        return sinkOrBin;
    }

    private static Element createD3d11Bin(String namePrefix, boolean sync) {
        Bin bin = new Bin(namePrefix + "-bin");
        Element upload = ElementFactory.make("d3d11upload", namePrefix + "-upload");
        Element convert = ElementFactory.make("d3d11convert", namePrefix + "-convert");
        Element sink = ElementFactory.make("d3d11videosink", namePrefix + "-sink");
        if (upload == null || convert == null || sink == null) {
            Element fallback = ElementFactory.make("autovideosink", namePrefix + "-sink");
            applySinkProps(fallback, sync);
            return fallback;
        }
        applySinkProps(sink, sync);
        bin.addMany(upload, convert, sink);
        if (!Element.linkMany(upload, convert, sink)) {
            log.warn("Failed to link d3d11 sink chain, falling back to autovideosink");
            Element fallback = ElementFactory.make("autovideosink", namePrefix + "-sink");
            applySinkProps(fallback, sync);
            return fallback;
        }
        Pad sinkPad = upload.getStaticPad("sink");
        bin.addPad(new GhostPad("sink", sinkPad));
        return bin;
    }

    private static void applySinkProps(Element sink, boolean sync) {
        if (sink == null) {
            return;
        }
        sink.set("sync", sync);
        try {
            sink.set("force-aspect-ratio", true);
        } catch (Exception ignored) {
            // not all sinks support it
        }
    }

    private static Canvas newCanvas() {
        Canvas canvas = new Canvas();
        canvas.setBackground(Color.BLACK);
        return canvas;
    }

    private GstVideoSinkFactory() {
    }
}
