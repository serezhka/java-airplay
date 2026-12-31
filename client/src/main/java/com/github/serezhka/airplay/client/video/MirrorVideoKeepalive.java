package com.github.serezhka.airplay.client.video;

import com.github.serezhka.airplay.client.capture.CaptureSource;
import com.github.serezhka.airplay.client.capture.CaptureSources;
import com.github.serezhka.airplay.protocol.mirror.MirrorPacketHeaders;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import lombok.extern.slf4j.Slf4j;

import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Mirror video sockets idle-close after a few seconds without inbound bytes.
 * Browser capture can take longer than that to emit the first AU, so the
 * sender writes header-only keepalives and opens {@link CaptureSource} off
 * the Netty event loop.
 */
@Slf4j
final class MirrorVideoKeepalive {

    static final long INTERVAL_MS = 2_000;

    private MirrorVideoKeepalive() {
    }

    static ScheduledFuture<?> start(ChannelHandlerContext ctx, AtomicBoolean closed) {
        send(ctx, closed);
        return ctx.executor().scheduleAtFixedRate(
                () -> send(ctx, closed), INTERVAL_MS, INTERVAL_MS, TimeUnit.MILLISECONDS);
    }

    static void send(ChannelHandlerContext ctx, AtomicBoolean closed) {
        if (closed.get() || ctx == null || !ctx.channel().isActive()) {
            return;
        }
        ctx.writeAndFlush(Unpooled.wrappedBuffer(MirrorPacketHeaders.heartbeat()));
    }

    static void cancel(ScheduledFuture<?> keepalive) {
        if (keepalive != null) {
            keepalive.cancel(false);
        }
    }

    /**
     * {@link CaptureSources#open} can block for tens of seconds (Chromium +
     * first Annex-B). Running it on {@code channelActive} stalls the event
     * loop so keepalives never leave the socket.
     */
    static void openCaptureAsync(
            ChannelHandlerContext ctx,
            AtomicBoolean closed,
            Consumer<byte[]> onAnnexB,
            Consumer<CaptureSource> onOpened) {
        Thread t = new Thread(() -> {
            CaptureSource src = null;
            try {
                src = CaptureSources.open(onAnnexB);
                if (closed.get() || !ctx.channel().isActive()) {
                    closeQuietly(src);
                    return;
                }
                onOpened.accept(src);
            } catch (Exception e) {
                closeQuietly(src);
                log.warn("Capture start failed: {}", e.toString());
                ctx.close();
            }
        }, "airplay-video-capture");
        t.setDaemon(true);
        t.start();
    }

    private static void closeQuietly(CaptureSource src) {
        if (src == null) {
            return;
        }
        try {
            src.close();
        } catch (Exception e) {
            log.debug("CaptureSource stop: {}", e.toString());
        }
    }
}
