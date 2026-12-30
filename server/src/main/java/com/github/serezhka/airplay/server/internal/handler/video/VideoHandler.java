package com.github.serezhka.airplay.server.internal.handler.video;

import com.github.serezhka.airplay.protocol.FairPlaySession;
import com.github.serezhka.airplay.protocol.mirror.MirrorPacketLayout;
import com.github.serezhka.airplay.server.Playback;
import com.github.serezhka.airplay.server.internal.packet.VideoPacket;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.handler.timeout.IdleState;
import io.netty.handler.timeout.IdleStateEvent;
import lombok.extern.slf4j.Slf4j;

import java.util.function.BooleanSupplier;
import java.util.function.IntSupplier;

@Slf4j
@ChannelHandler.Sharable
public class VideoHandler extends ChannelInboundHandlerAdapter {

    private final FairPlaySession airPlay;
    private final Playback dataConsumer;
    /** Epoch captured when this socket was accepted. A newer mirror SETUP bumps the current epoch. */
    private final int epoch;
    private final IntSupplier currentEpoch;
    private final BooleanSupplier accepting;

    public VideoHandler(FairPlaySession airPlay, Playback dataConsumer, int epoch, IntSupplier currentEpoch) {
        this(airPlay, dataConsumer, epoch, currentEpoch, () -> true);
    }

    public VideoHandler(FairPlaySession airPlay, Playback dataConsumer, int epoch, IntSupplier currentEpoch,
                        BooleanSupplier accepting) {
        this.airPlay = airPlay;
        this.dataConsumer = dataConsumer;
        this.epoch = epoch;
        this.currentEpoch = currentEpoch;
        this.accepting = accepting == null ? () -> true : accepting;
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        int current = currentEpoch == null ? epoch : currentEpoch.getAsInt();
        if (accepting.getAsBoolean() && current == epoch) {
            log.info("Mirror video socket closed — hiding picture");
            try {
                dataConsumer.onVideoSrcDisconnect();
            } catch (Exception e) {
                log.debug("Video disconnect ignored: {}", e.toString());
            }
        } else {
            log.info("Stale mirror video socket closed (epoch {} current {})", epoch, current);
        }
        super.channelInactive(ctx);
    }

    @Override
    public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
        if (evt instanceof IdleStateEvent idle && idle.state() == IdleState.READER_IDLE) {
            log.info("Mirror video socket idle — sender gone");
            ctx.close();
            return;
        }
        super.userEventTriggered(ctx, evt);
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) {
        VideoPacket packet = (VideoPacket) msg;
        int current = currentEpoch == null ? epoch : currentEpoch.getAsInt();
        if (!accepting.getAsBoolean() || current != epoch) {
            return;
        }
        try {
            if (packet.getPayloadType() == MirrorPacketLayout.PAYLOAD_VIDEO) {
                // Type 0 only: type 1 codec config is not AES-CTR-encrypted on the wire;
                // decrypting it advances the CTR counter and corrupts every later frame.
                // Type 5 is an unencrypted streaming-report plist — same trap.
                airPlay.decryptVideo(packet.getPayload());
                // Never feed partial/corrupt Annex-B to the consumer.
                if (!toAnnexB(packet.getPayload())) {
                    return;
                }
                dataConsumer.onVideo(packet.getPayload());
            } else if (packet.getPayloadType() == MirrorPacketLayout.PAYLOAD_CODEC) {
                byte[] spsPps = prepareSpsPpsNALUnits(packet.getPayload());
                if (spsPps != null) {
                    dataConsumer.onVideo(spsPps);
                }
            }
        } catch (Exception e) {
            // Mirror NALs still arrive for a moment after HLS tears the video process down.
            // A stack trace per packet stalls the event loop and delays /play.
            if (e instanceof IllegalStateException && e.getMessage() != null
                    && e.getMessage().contains("not running")) {
                log.debug("Dropping video packet: {}", e.getMessage());
            } else {
                log.error(e.getMessage(), e);
            }
        }
    }

    /** @return false if length-prefixed NALs are invalid (likely bad decrypt) */
    static boolean toAnnexB(byte[] payload) {
        int idx = 0;
        while (idx + 4 <= payload.length) {
            int naluSize = (payload[idx + 3] & 0xFF)
                    | ((payload[idx + 2] & 0xFF) << 8)
                    | ((payload[idx + 1] & 0xFF) << 16)
                    | ((payload[idx] & 0xFF) << 24);
            if (naluSize <= 0 || idx + 4 + naluSize > payload.length) {
                log.error("Video packet contains corrupted NAL unit. It might be decrypt error");
                return false;
            }
            payload[idx] = 0;
            payload[idx + 1] = 0;
            payload[idx + 2] = 0;
            payload[idx + 3] = 1;
            idx += naluSize + 4;
        }
        return true;
    }

    /**
     * Parse type-1 codec config into Annex-B SPS+PPS.
     * @return null if the payload is empty/truncated (phone may probe with a zero-length type-1)
     */
    static byte[] prepareSpsPpsNALUnits(byte[] payload) {
        if (payload == null || payload.length < 11) {
            // Minimum: 6-byte prefix + 2 spsLen + ≥1 sps + 1 ppsCount + 2 ppsLen
            log.debug("Skipping type-1 codec packet: too short ({})",
                    payload == null ? -1 : payload.length);
            return null;
        }
        ByteBuf payloadBuf = Unpooled.wrappedBuffer(payload);
        try {
            payloadBuf.readerIndex(6);

            int spsLen = payloadBuf.readUnsignedShort();
            if (spsLen <= 0 || payloadBuf.readableBytes() < spsLen + 1 + 2) {
                log.debug("Skipping type-1 codec packet: bad spsLen={}", spsLen);
                return null;
            }
            byte[] sequenceParameterSet = new byte[spsLen];
            payloadBuf.readBytes(sequenceParameterSet);

            payloadBuf.skipBytes(1); // pps count

            int ppsLen = payloadBuf.readUnsignedShort();
            if (ppsLen <= 0 || payloadBuf.readableBytes() < ppsLen) {
                log.debug("Skipping type-1 codec packet: bad ppsLen={}", ppsLen);
                return null;
            }
            byte[] pictureParameterSet = new byte[ppsLen];
            payloadBuf.readBytes(pictureParameterSet);

            int spsPpsLen = spsLen + ppsLen + 8;
            log.debug("SPS PPS length: {}", spsPpsLen);
            byte[] spsPps = new byte[spsPpsLen];
            spsPps[0] = 0;
            spsPps[1] = 0;
            spsPps[2] = 0;
            spsPps[3] = 1;
            System.arraycopy(sequenceParameterSet, 0, spsPps, 4, spsLen);
            spsPps[spsLen + 4] = 0;
            spsPps[spsLen + 5] = 0;
            spsPps[spsLen + 6] = 0;
            spsPps[spsLen + 7] = 1;
            System.arraycopy(pictureParameterSet, 0, spsPps, 8 + spsLen, ppsLen);

            return spsPps;
        } finally {
            payloadBuf.release();
        }
    }
}
