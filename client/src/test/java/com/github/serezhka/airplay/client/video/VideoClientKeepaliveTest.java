package com.github.serezhka.airplay.client.video;

import com.github.serezhka.airplay.client.capture.CaptureSources;
import com.github.serezhka.airplay.protocol.mirror.MirrorPacketLayout;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.timeout.IdleState;
import io.netty.handler.timeout.IdleStateEvent;
import io.netty.handler.timeout.IdleStateHandler;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VideoClientKeepaliveTest {

    @Test
    void slowCaptureDoesNotTripReceiverIdleClose() throws Exception {
        CountDownLatch captureStarted = new CountDownLatch(1);
        CaptureSources.install(onAnnexB -> {
            captureStarted.countDown();
            try {
                Thread.sleep(5_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return () -> {};
        });

        AtomicInteger bytesRead = new AtomicInteger();
        AtomicBoolean idleClosed = new AtomicBoolean();
        CountDownLatch accepted = new CountDownLatch(1);

        EventLoopGroup boss = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        EventLoopGroup worker = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        Channel server = null;
        VideoClient client = null;
        try {
            server = new ServerBootstrap()
                    .group(boss, worker)
                    .channel(NioServerSocketChannel.class)
                    .childHandler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel ch) {
                            ch.pipeline().addLast(new IdleStateHandler(3, 0, 0, TimeUnit.SECONDS));
                            ch.pipeline().addLast(new ChannelInboundHandlerAdapter() {
                                @Override
                                public void channelActive(ChannelHandlerContext ctx) {
                                    accepted.countDown();
                                }

                                @Override
                                public void channelRead(ChannelHandlerContext ctx, Object msg) {
                                    ByteBuf buf = (ByteBuf) msg;
                                    bytesRead.addAndGet(buf.readableBytes());
                                    buf.release();
                                }

                                @Override
                                public void userEventTriggered(ChannelHandlerContext ctx, Object evt) {
                                    if (evt instanceof IdleStateEvent idle
                                            && idle.state() == IdleState.READER_IDLE) {
                                        idleClosed.set(true);
                                        ctx.close();
                                    }
                                }
                            });
                        }
                    })
                    .bind(new InetSocketAddress("127.0.0.1", 0))
                    .sync()
                    .channel();

            int port = ((InetSocketAddress) server.localAddress()).getPort();
            client = new VideoClient("127.0.0.1", port, null);

            assertTrue(accepted.await(5, TimeUnit.SECONDS), "video TCP accept");
            assertTrue(captureStarted.await(5, TimeUnit.SECONDS), "capture open started");
            Thread.sleep(4_000);

            assertFalse(idleClosed.get(), "receiver idle-closed while capture was still starting");
            assertTrue(bytesRead.get() >= MirrorPacketLayout.HEADER_BYTES,
                    "expected keepalive bytes, got " + bytesRead.get());
        } finally {
            if (client != null) {
                client.close();
            }
            if (server != null) {
                server.close().syncUninterruptibly();
            }
            boss.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();
            worker.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();
        }
    }
}
