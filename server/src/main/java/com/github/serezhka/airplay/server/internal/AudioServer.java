package com.github.serezhka.airplay.server.internal;

import com.github.serezhka.airplay.protocol.FairPlaySession;
import com.github.serezhka.airplay.protocol.media.AudioStreamInfo;
import com.github.serezhka.airplay.server.Playback;
import com.github.serezhka.airplay.server.internal.decoder.AudioDecoder;
import com.github.serezhka.airplay.server.internal.handler.audio.AudioHandler;
import com.github.serezhka.airplay.server.internal.handler.audio.AudioRtpInfo;
import io.netty.bootstrap.Bootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.socket.DatagramChannel;
import io.netty.handler.codec.DatagramPacketDecoder;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.net.InetSocketAddress;

@Slf4j
@RequiredArgsConstructor
public class AudioServer implements Runnable {

    /** WiFi ALAC bursts overrun the default ~208 KiB UDP rcvbuf (seen as socket drops). */
    private static final int UDP_RCVBUF_BYTES = 2 * 1024 * 1024;

    private final FairPlaySession airPlay;

    private volatile AudioStreamInfo.CompressionType compressionType;
    private Thread thread;
    private Playback airPlayConsumer;
    private volatile Channel serverChannel;
    private volatile AudioHandler audioHandler;

    @Getter
    private int port;

    public void compressionType(AudioStreamInfo.CompressionType compressionType) {
        this.compressionType = compressionType;
    }

    public void start(Playback airPlayConsumer) throws InterruptedException {
        this.airPlayConsumer = airPlayConsumer;
        thread = new Thread(this);
        thread.start();
        synchronized (this) {
            wait();
        }
    }

    public void stop() {
        Channel ch = serverChannel;
        if (ch != null) {
            ch.close();
            serverChannel = null;
        }
        audioHandler = null;
        if (thread != null) {
            thread.interrupt();
            thread = null;
            airPlayConsumer = null;
        }
    }

    public boolean isRunning() {
        Channel ch = serverChannel;
        return ch != null && ch.isActive();
    }

    public void resetReorder() {
        flushReorder(AudioRtpInfo.empty());
    }

    public void flushReorder(AudioRtpInfo info) {
        AudioHandler handler = audioHandler;
        if (handler != null) {
            handler.flush(info != null ? info : AudioRtpInfo.empty());
        }
    }

    @Override
    public void run() {
        var bootstrap = new Bootstrap();
        EventLoopGroup workerGroup = NettyEventLoops.sharedWorker();

        try {
            bootstrap
                    .group(workerGroup)
                    .channel(NettyEventLoops.datagramChannelClass())
                    .option(ChannelOption.SO_RCVBUF, UDP_RCVBUF_BYTES)
                    .localAddress(new InetSocketAddress(0))
                    .handler(new ChannelInitializer<DatagramChannel>() {
                        @Override
                        public void initChannel(final DatagramChannel ch) {
                            AudioHandler handler = new AudioHandler(airPlay, airPlayConsumer);
                            handler.compressionType(compressionType);
                            audioHandler = handler;
                            ch.pipeline().addLast("audioDecoder", new DatagramPacketDecoder(new AudioDecoder()));
                            ch.pipeline().addLast("audioHandler", handler);
                        }
                    });
            var channelFuture = bootstrap.bind().sync();
            serverChannel = channelFuture.channel();

            log.info("AirPlay audio server listening on port: {}",
                    port = ((InetSocketAddress) channelFuture.channel().localAddress()).getPort());

            synchronized (this) {
                this.notify();
            }

            channelFuture.channel().closeFuture().sync();
        } catch (InterruptedException e) {
            log.debug("AirPlay audio server interrupted");
            Thread.currentThread().interrupt();
        } finally {
            log.debug("AirPlay audio server stopped");
            serverChannel = null;
        }
    }
}
