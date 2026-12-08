package com.github.serezhka.airplay.server.internal;

import com.github.serezhka.airplay.protocol.FairPlaySession;
import com.github.serezhka.airplay.server.Playback;
import com.github.serezhka.airplay.server.internal.decoder.VideoDecoder;
import com.github.serezhka.airplay.server.internal.handler.video.VideoHandler;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.handler.timeout.IdleStateHandler;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.net.InetSocketAddress;
import java.util.concurrent.TimeUnit;
import java.util.function.IntSupplier;

@Slf4j
@RequiredArgsConstructor
public class VideoServer implements Runnable {

    /**
     * No mirror bytes (video or the sender's heartbeat) for this long means the phone
     * is gone. A static screen still sends heartbeats, so this does not trip on a still image.
     */
    static final int CLIENT_READ_IDLE_SECONDS = 8;

    private final FairPlaySession airPlay;

    private Thread thread;
    private Playback airPlayConsumer;
    private int clientEpoch;
    private IntSupplier currentEpoch = () -> 0;
    private volatile Channel serverChannel;

    @Getter
    private int port;

    public void start(Playback airPlayConsumer, int epoch, IntSupplier currentEpoch) throws InterruptedException {
        this.clientEpoch = epoch;
        this.currentEpoch = currentEpoch == null ? () -> epoch : currentEpoch;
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
        if (thread != null) {
            thread.interrupt();
            thread = null;
            airPlayConsumer = null;
        }
    }

    /** True while the accept thread is alive (mirror video path). */
    public boolean isRunning() {
        return thread != null && thread.isAlive();
    }

    @Override
    public void run() {
        var serverBootstrap = new ServerBootstrap();
        EventLoopGroup bossGroup = NettyEventLoops.sharedBoss();
        EventLoopGroup workerGroup = NettyEventLoops.sharedWorker();
        try {
            serverBootstrap
                    .group(bossGroup, workerGroup)
                    .channel(NettyEventLoops.serverSocketChannelClass())
                    .localAddress(new InetSocketAddress(0))
                    .childHandler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        public void initChannel(final SocketChannel ch) {
                            ch.pipeline().addLast("videoIdle",
                                    new IdleStateHandler(CLIENT_READ_IDLE_SECONDS, 0, 0, TimeUnit.SECONDS));
                            ch.pipeline().addLast("videoDecoder", new VideoDecoder());
                            ch.pipeline().addLast("videoHandler",
                                    new VideoHandler(airPlay, airPlayConsumer, clientEpoch, currentEpoch));
                        }
                    })
                    .childOption(ChannelOption.TCP_NODELAY, true)
                    .childOption(ChannelOption.SO_REUSEADDR, true)
                    .childOption(ChannelOption.SO_KEEPALIVE, true);
            var channelFuture = serverBootstrap.bind().sync();
            serverChannel = channelFuture.channel();

            log.info("AirPlay video server listening on port: {}",
                    port = ((InetSocketAddress) channelFuture.channel().localAddress()).getPort());

            synchronized (this) {
                this.notify();
            }

            channelFuture.channel().closeFuture().sync();
        } catch (InterruptedException e) {
            log.debug("AirPlay video server interrupted");
            Thread.currentThread().interrupt();
        } finally {
            log.debug("AirPlay video server stopped");
            serverChannel = null;
            // Shared event loops stay alive for the process.
        }
    }
}
