package com.github.serezhka.airplay.server.internal.handler.audio;

import com.github.serezhka.airplay.protocol.FairPlaySession;
import com.github.serezhka.airplay.protocol.media.AudioStreamInfo;
import com.github.serezhka.airplay.server.Playback;
import com.github.serezhka.airplay.server.internal.packet.AudioPacket;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import lombok.extern.slf4j.Slf4j;

import java.util.function.LongSupplier;

@Slf4j
public class AudioHandler extends ChannelInboundHandlerAdapter {

    @FunctionalInterface
    interface FrameDecryptor {
        void decrypt(byte[] audio, int length) throws Exception;
    }

    private final FrameDecryptor decryptor;
    private final Playback playback;
    private final LongSupplier clock;
    private final AudioRtpBuffer buffer = new AudioRtpBuffer();
    private volatile AudioStreamInfo.CompressionType compressionType;

    public AudioHandler(FairPlaySession airPlay, Playback playback) {
        this(airPlay::decryptAudio, playback, System::nanoTime);
    }

    AudioHandler(FrameDecryptor decryptor, Playback playback, LongSupplier clock) {
        this.decryptor = decryptor;
        this.playback = playback;
        this.clock = clock != null ? clock : System::nanoTime;
    }

    AudioHandler(FrameDecryptor decryptor, Playback playback) {
        this(decryptor, playback, System::nanoTime);
    }

    public void compressionType(AudioStreamInfo.CompressionType compressionType) {
        this.compressionType = compressionType;
    }

    public synchronized void reset() {
        buffer.reset();
    }

    /**
     * RTSP FLUSH/RECORD with {@code RTP-Info}: drop pre-flush audio and re-anchor the window.
     */
    public synchronized void flush(AudioRtpInfo info) {
        buffer.flush(info != null ? info : AudioRtpInfo.empty());
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) {
        offer((AudioPacket) msg);
    }

    /** Data-port RTP — reorder, then emit or skip expired holes. */
    public void offer(AudioPacket packet) {
        if (packet == null) {
            return;
        }
        synchronized (this) {
            long now = clock.getAsLong();
            buffer.offer(packet, now);
            drain(now);
        }
    }

    private void drain(long nowNs) {
        while (true) {
            var ready = buffer.pollReady();
            if (ready.isPresent()) {
                emit(ready.get());
                continue;
            }
            int skipped = buffer.skipExpiredMissing(nowNs);
            if (skipped <= 0) {
                return;
            }
            log.debug("Audio RTP gave up on {} missing packet(s)", skipped);
            try {
                playback.onAudioGap(skipped);
            } catch (Exception e) {
                log.debug("onAudioGap: {}", e.toString());
            }
        }
    }

    private void emit(AudioPacket packet) {
        int seq = packet.getSequenceNumber() & 0xFFFF;
        int size = packet.getEncodedAudioSize();
        if (size <= 0 || isNoDataMarker(packet.getEncodedAudio(), size)) {
            return;
        }
        try {
            decryptor.decrypt(packet.getEncodedAudio(), size);
            int au = auLength(packet.getEncodedAudio(), size, compressionType);
            playback.onAudio(packet.getEncodedAudio(), 0, au);
        } catch (Exception e) {
            log.warn("Audio decrypt/deliver failed seq={} size={}: {}", seq, size, e.toString());
        }
    }

    int nextRead() {
        return buffer.nextRead();
    }

    int missingCount() {
        return buffer.missingCount();
    }

    /**
     * AES-CBC audio payloads are padded with zeros to a 16-byte block. ALAC frames
     * carry their own length; AAC treats the extra zeros as another frame (hiss).
     */
    /** Plaintext stand-in some senders emit before the first real AAC-ELD frame. */
    static boolean isNoDataMarker(byte[] audio, int size) {
        return audio != null && size == 4
                && audio[0] == 0x00 && audio[1] == 0x68 && audio[2] == 0x34 && audio[3] == 0x00;
    }

    static int auLength(byte[] audio, int size, AudioStreamInfo.CompressionType type) {
        if (audio == null || size <= 0) {
            return 0;
        }
        int limit = Math.min(size, audio.length);
        if (type != AudioStreamInfo.CompressionType.AAC
                && type != AudioStreamInfo.CompressionType.AAC_ELD) {
            return limit;
        }
        if (limit < 16 || (limit & 15) != 0) {
            return limit;
        }
        int end = limit;
        int min = Math.max(1, limit - 15);
        while (end > min && audio[end - 1] == 0) {
            end--;
        }
        return end;
    }
}
