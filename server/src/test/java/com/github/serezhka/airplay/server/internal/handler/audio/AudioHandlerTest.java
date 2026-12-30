package com.github.serezhka.airplay.server.internal.handler.audio;

import com.github.serezhka.airplay.protocol.media.AudioStreamInfo;
import com.github.serezhka.airplay.server.Playback;
import com.github.serezhka.airplay.server.internal.packet.AudioPacket;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AudioHandlerTest {

    @Test
    void contiguousSeqEmitsInOrder() {
        List<Integer> emitted = new ArrayList<>();
        AudioHandler handler = handler(recording(emitted), new AtomicLong());

        handler.offer(packet(10));
        handler.offer(packet(11));
        handler.offer(packet(12));

        assertEquals(List.of(10, 11, 12), emitted);
    }

    @Test
    void lateFillBeforeGiveUpEmitsInOrder() {
        List<Integer> emitted = new ArrayList<>();
        AtomicLong clock = new AtomicLong(0L);
        AudioHandler handler = handler(recording(emitted), clock);

        handler.offer(packet(100));
        handler.offer(packet(103));
        assertEquals(List.of(100), emitted);

        handler.offer(packet(101));
        handler.offer(packet(102));
        assertEquals(List.of(100, 101, 102, 103), emitted);
        assertEquals(0, handler.missingCount());
    }

    @Test
    void smallExpiredGapSkipsWithoutDiscontinuity() {
        List<Integer> emitted = new ArrayList<>();
        AtomicInteger discontinuities = new AtomicInteger();
        AtomicInteger gaps = new AtomicInteger();
        AtomicLong clock = new AtomicLong(0L);
        AudioHandler handler = handler(recording(emitted, discontinuities, gaps), clock);

        handler.offer(packet(100));
        handler.offer(packet(102));
        assertEquals(List.of(100), emitted);

        clock.set(AudioRtpBuffer.GIVE_UP_NS);
        handler.offer(packet(103));

        assertTrue(emitted.contains(102), emitted.toString());
        assertTrue(emitted.contains(103), emitted.toString());
        assertEquals(1, gaps.get());
        assertEquals(0, discontinuities.get(), "single-packet hole is soft-concealed");
    }

    @Test
    void largeExpiredGapSignalsDiscontinuity() {
        List<Integer> emitted = new ArrayList<>();
        AtomicInteger discontinuities = new AtomicInteger();
        AtomicInteger gaps = new AtomicInteger();
        AtomicLong clock = new AtomicLong(0L);
        AudioHandler handler = handler(recording(emitted, discontinuities, gaps), clock);

        handler.offer(packet(100));
        handler.offer(packet(109)); // 8 missing: 101..108
        clock.set(AudioRtpBuffer.GIVE_UP_NS);
        handler.offer(packet(110));

        assertEquals(1, gaps.get());
        assertEquals(1, discontinuities.get());
        assertTrue(emitted.contains(109), emitted.toString());
        assertTrue(emitted.contains(110), emitted.toString());
    }

    @Test
    void uint16WrapContinuesEmitting() {
        List<Integer> emitted = new ArrayList<>();
        AudioHandler handler = handler(recording(emitted), new AtomicLong());

        handler.offer(packet(65534));
        handler.offer(packet(65535));
        handler.offer(packet(0));
        handler.offer(packet(1));

        assertEquals(List.of(65534, 65535, 0, 1), emitted);
    }

    @Test
    void largeSeqRestartAcceptsNewTimeline() {
        List<Integer> emitted = new ArrayList<>();
        AudioHandler handler = handler(recording(emitted), new AtomicLong());

        handler.offer(packet(5000));
        handler.offer(packet(5001));
        handler.offer(packet(40));
        handler.offer(packet(41));

        assertEquals(List.of(5000, 5001, 40, 41), emitted);
    }

    @Test
    void resetClearsTimelineLikeFlush() {
        List<Integer> emitted = new ArrayList<>();
        AudioHandler handler = handler(recording(emitted), new AtomicLong());

        handler.offer(packet(200));
        handler.reset();
        handler.offer(packet(5));

        assertEquals(List.of(200, 5), emitted);
        assertEquals(6, handler.nextRead());
    }

    @Test
    void flushWithSeqDropsBufferedAndResumesAtTarget() {
        List<Integer> emitted = new ArrayList<>();
        AudioHandler handler = handler(recording(emitted), new AtomicLong());

        handler.offer(packet(10));
        handler.offer(packet(11));
        handler.flush(AudioRtpInfo.of(40, null));
        handler.offer(packet(40));

        assertEquals(List.of(10, 11, 40), emitted);
        assertEquals(41, handler.nextRead());
    }

    @Test
    void decryptFailureDoesNotMuteFollowingFrames() {
        List<Integer> emitted = new ArrayList<>();
        AtomicInteger decryptCalls = new AtomicInteger();
        AtomicLong clock = new AtomicLong();
        AudioHandler handler = new AudioHandler((a, n) -> {
            if (decryptCalls.incrementAndGet() == 2) {
                throw new IllegalStateException("boom");
            }
        }, recording(emitted), clock::get);

        handler.offer(packet(1));
        handler.offer(packet(2));
        handler.offer(packet(3));

        assertEquals(List.of(1, 3), emitted);
    }

    @Test
    void aacEldRedundantCopiesDoNotRestartTimeline() {
        List<Integer> emitted = new ArrayList<>();
        AudioHandler handler = handler(recording(emitted), new AtomicLong());
        // Mirror AAC-ELD repeats recent sequence numbers: 10, 10, 11, 10, 11, 12, 11, 12, 13.
        int[] seqs = {10, 10, 11, 10, 11, 12, 11, 12, 13};
        for (int seq : seqs) {
            handler.offer(packet(seq));
        }
        assertEquals(List.of(10, 11, 12, 13), emitted);
    }

    @Test
    void noDataMarkerIsNotDelivered() {
        List<Integer> emitted = new ArrayList<>();
        AtomicInteger decrypts = new AtomicInteger();
        AudioHandler handler = new AudioHandler((a, n) -> decrypts.incrementAndGet(),
                recording(emitted), new AtomicLong()::get);
        byte[] marker = new byte[]{0x00, 0x68, 0x34, 0x00};
        AudioPacket p = AudioPacket.builder().sequenceNumber(1).available(true).encodedAudioSize(4).build();
        p.encodedAudio(buf -> System.arraycopy(marker, 0, buf, 0, 4));
        handler.offer(p);
        handler.offer(packet(2));
        assertEquals(1, decrypts.get());
        assertEquals(List.of(2), emitted);
    }

    @Test
    void giveUpTimerDrainsAHoleWithoutAnotherPacket() throws Exception {
        List<Integer> emitted = new ArrayList<>();
        AtomicLong clock = new AtomicLong(0L);
        AudioHandler handler = handler(recording(emitted), clock);

        handler.offer(packet(100));
        handler.offer(packet(102));
        assertEquals(List.of(100), emitted);

        clock.set(AudioRtpBuffer.GIVE_UP_NS);
        long deadline = System.nanoTime() + 500_000_000L;
        while (System.nanoTime() < deadline && !emitted.contains(102)) {
            Thread.sleep(10);
        }
        assertEquals(List.of(100, 102), emitted);
    }

    @Test
    void aacEldDropsAesZeroPadding() {
        assertEquals(20, AudioHandler.auLength(padded(20, 32), 32, AudioStreamInfo.CompressionType.AAC_ELD));
        assertEquals(32, AudioHandler.auLength(padded(32, 32), 32, AudioStreamInfo.CompressionType.ALAC));
        byte[] exact = new byte[]{1, 2, 3};
        assertEquals(3, AudioHandler.auLength(exact, 3, AudioStreamInfo.CompressionType.AAC));
    }

    private static byte[] padded(int payload, int size) {
        byte[] audio = new byte[size];
        for (int i = 0; i < payload; i++) {
            audio[i] = 1;
        }
        return audio;
    }

    private static AudioHandler handler(Playback playback, AtomicLong clock) {
        return new AudioHandler((a, n) -> {
        }, playback, clock::get);
    }

    private static AudioPacket packet(int seq) {
        byte[] payload = new byte[]{
                (byte) ((seq >> 8) & 0xff),
                (byte) (seq & 0xff)
        };
        AudioPacket p = AudioPacket.builder()
                .sequenceNumber(seq)
                .available(true)
                .encodedAudioSize(payload.length)
                .build();
        p.encodedAudio(buf -> System.arraycopy(payload, 0, buf, 0, payload.length));
        return p;
    }

    private static Playback recording(List<Integer> emittedSeqs) {
        return recording(emittedSeqs, null, null);
    }

    private static Playback recording(List<Integer> emittedSeqs,
                                      AtomicInteger discontinuities,
                                      AtomicInteger gaps) {
        return new Playback() {
            @Override
            public void onAudio(byte[] bytes) {
                onAudio(bytes, 0, bytes == null ? 0 : bytes.length);
            }

            @Override
            public void onAudio(byte[] bytes, int offset, int length) {
                int seq = ((bytes[offset] & 0xff) << 8) | (bytes[offset + 1] & 0xff);
                emittedSeqs.add(seq);
            }

            @Override
            public void onAudioDiscontinuity() {
                if (discontinuities != null) {
                    discontinuities.incrementAndGet();
                }
            }

            @Override
            public void onAudioGap(int packetsSkipped) {
                if (gaps != null) {
                    gaps.incrementAndGet();
                }
                Playback.super.onAudioGap(packetsSkipped);
            }

            @Override
            public void onVideoFormat(com.github.serezhka.airplay.protocol.media.VideoStreamInfo videoStreamInfo) {
            }

            @Override
            public void onVideo(byte[] bytes) {
            }

            @Override
            public void onVideoSrcDisconnect() {
            }

            @Override
            public void onAudioFormat(com.github.serezhka.airplay.protocol.media.AudioStreamInfo audioStreamInfo) {
            }

            @Override
            public void onAudioSrcDisconnect() {
            }
        };
    }
}
