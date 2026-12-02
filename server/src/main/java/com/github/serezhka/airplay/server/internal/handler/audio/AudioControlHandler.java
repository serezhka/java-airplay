package com.github.serezhka.airplay.server.internal.handler.audio;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.socket.DatagramPacket;
import lombok.extern.slf4j.Slf4j;

/**
 * Inbound audio-control UDP (timing sync, etc.). Live path does not request or inject
 * RTP retransmits — packets are logged at debug only.
 */
@Slf4j
public class AudioControlHandler extends SimpleChannelInboundHandler<DatagramPacket> {

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, DatagramPacket msg) {
        ByteBuf content = msg.content();
        int readable = content.readableBytes();
        if (readable < 2) {
            return;
        }
        int typeByte = content.getByte(content.readerIndex() + 1) & 0x7F;
        log.debug("Audio control packet type={} len={} from={}", typeByte, readable, msg.sender());
    }
}
