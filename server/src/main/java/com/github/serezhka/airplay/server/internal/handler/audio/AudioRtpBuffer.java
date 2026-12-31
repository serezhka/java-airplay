package com.github.serezhka.airplay.server.internal.handler.audio;

import com.github.serezhka.airplay.server.internal.packet.AudioPacket;

import java.util.Arrays;
import java.util.Optional;

/**
 * Power-of-two RTP reorder window for live audio: mark gaps, accept late fills within a
 * short window, then skip missing slots (audible gap) instead of waiting for retransmits.
 */
final class AudioRtpBuffer {

    static final int CAPACITY = 512;
    /** How far behind the read head a sequence may sit and still be a redundant copy. */
    static final int REDUNDANT_BACKSTEP = 32;
    /** ~40 ms reorder wait, then drop the hole — keeps Music/mirror low-latency. */
    static final long GIVE_UP_NS = 40_000_000L;

    private static final byte EMPTY = 0;
    private static final byte MISSING = 1;
    private static final byte READY = 2;
    private static final long NO_PENDING_FLUSH = -1L;

    private final AudioPacket[] packets = new AudioPacket[CAPACITY];
    private final byte[] state = new byte[CAPACITY];
    private final long[] missingSinceNs = new long[CAPACITY];

    /** Next sequence to emit; {@code -1} before the first packet. */
    private int nextRead = -1;
    /** One past the highest contiguous received (or marked) sequence. */
    private int writeNext = -1;
    /**
     * When set, drop inbound packets with RTP timestamp strictly before this value
     * (FLUSH/RECORD {@code rtptime=} point, exclusive keep).
     */
    private long pendingFlushRtp = NO_PENDING_FLUSH;

    void reset() {
        Arrays.fill(state, EMPTY);
        Arrays.fill(packets, null);
        Arrays.fill(missingSinceNs, 0L);
        nextRead = -1;
        writeNext = -1;
        pendingFlushRtp = NO_PENDING_FLUSH;
    }

    long giveUpNs() {
        return GIVE_UP_NS;
    }

    /**
     * Apply RTSP FLUSH/RECORD {@link AudioRtpInfo}.
     * Prefer {@code seq=} (re-anchor empty window at that seq); also honor {@code rtptime=}
     * so late pre-flush packets are discarded. With neither field, full {@link #reset()}.
     *
     * @return packets discarded from the window (0 if only pending / empty)
     */
    int flush(AudioRtpInfo info) {
        if (info == null || info.isEmpty()) {
            reset();
            return 0;
        }
        int dropped = 0;
        if (info.rtpTime().isPresent()) {
            pendingFlushRtp = info.rtpTime().get();
            dropped += dropReadyBeforeRtp(pendingFlushRtp);
        }
        if (info.seq().isPresent()) {
            dropped += reanchorAtSeq(info.seq().get());
        } else if (info.rtpTime().isPresent() && nextRead >= 0) {
            skipEmptyAtHead();
        }
        return dropped;
    }

    void offer(AudioPacket packet, long nowNs) {
        if (packet == null) {
            return;
        }
        if (pendingFlushRtp != NO_PENDING_FLUSH) {
            long ts = packet.getTimestamp() & 0xFFFF_FFFFL;
            if (signedTsDiff(ts, pendingFlushRtp) > 0) {
                packet.available(false);
                return;
            }
            pendingFlushRtp = NO_PENDING_FLUSH;
        }

        int seq = packet.getSequenceNumber() & 0xFFFF;
        if (nextRead < 0) {
            placeReady(seq, packet);
            nextRead = seq;
            writeNext = succ(seq);
            return;
        }

        int aheadOfWrite = seqDiff(writeNext, seq);
        if (aheadOfWrite == 0) {
            placeReady(seq, packet);
            writeNext = succ(writeNext);
            return;
        }
        if (aheadOfWrite > 0 && aheadOfWrite < CAPACITY - 1) {
            for (int i = 0; i < aheadOfWrite; i++) {
                markMissing((writeNext + i) & 0xFFFF, nowNs);
            }
            placeReady(seq, packet);
            writeNext = succ(seq);
            return;
        }

        int fromRead = seqDiff(nextRead, seq);
        if (fromRead >= 0 && fromRead < CAPACITY) {
            byte cur = state[idx(seq)];
            if (cur == MISSING || cur == EMPTY) {
                placeReady(seq, packet);
            }
            return;
        }
        // Mirror AAC-ELD repeats the last few sequence numbers (redundant copies).
        // A short rewind is a duplicate. Resetting the timeline here replays old
        // frames into the decoder and the sound breaks up.
        if (fromRead < 0 && fromRead >= -REDUNDANT_BACKSTEP) {
            return;
        }

        // Far outside the window (track change / new timeline).
        long keepPending = pendingFlushRtp;
        reset();
        pendingFlushRtp = keepPending;
        offer(packet, nowNs);
    }

    Optional<AudioPacket> pollReady() {
        if (nextRead < 0) {
            return Optional.empty();
        }
        skipEmptyAtHead();
        if (state[idx(nextRead)] != READY) {
            return Optional.empty();
        }
        int seq = nextRead;
        AudioPacket packet = packets[idx(seq)];
        clear(seq);
        nextRead = succ(seq);
        skipEmptyAtHead();
        return Optional.ofNullable(packet);
    }

    /**
     * If the read head has been missing past give-up, drop the contiguous hole.
     *
     * @return number of sequences skipped (0 if still waiting)
     */
    int skipExpiredMissing(long nowNs) {
        if (nextRead < 0) {
            return 0;
        }
        skipEmptyAtHead();
        if (state[idx(nextRead)] != MISSING) {
            return 0;
        }
        if (nowNs - missingSinceNs[idx(nextRead)] < GIVE_UP_NS) {
            return 0;
        }
        int skipped = 0;
        while (skipped < CAPACITY && nextRead != writeNext && state[idx(nextRead)] == MISSING) {
            clear(nextRead);
            nextRead = succ(nextRead);
            skipped++;
        }
        skipEmptyAtHead();
        return skipped;
    }

    /** True when the read head is a hole that still has later packets behind it. */
    boolean headMissing() {
        if (nextRead < 0) {
            return false;
        }
        skipEmptyAtHead();
        return nextRead != writeNext && state[idx(nextRead)] == MISSING;
    }

    long missingHeadAgeNs(long nowNs) {
        if (!headMissing()) {
            return 0L;
        }
        return Math.max(0L, nowNs - missingSinceNs[idx(nextRead)]);
    }

    int nextRead() {
        return nextRead;
    }

    int missingCount() {
        if (nextRead < 0 || writeNext < 0) {
            return 0;
        }
        int n = 0;
        for (int seq = nextRead; seq != writeNext; seq = succ(seq)) {
            if (state[idx(seq)] == MISSING) {
                n++;
            }
        }
        return n;
    }

    long pendingFlushRtp() {
        return pendingFlushRtp;
    }

    private int reanchorAtSeq(int nextSeq) {
        int target = nextSeq & 0xFFFF;
        int dropped = 0;
        if (nextRead < 0) {
            nextRead = target;
            writeNext = target;
            return 0;
        }
        for (int seq = nextRead; seq != writeNext; seq = succ(seq)) {
            if (state[idx(seq)] != EMPTY) {
                dropped++;
            }
            clear(seq);
        }
        nextRead = target;
        writeNext = target;
        return dropped;
    }

    private int dropReadyBeforeRtp(long rtpExclusive) {
        if (nextRead < 0 || writeNext < 0) {
            return 0;
        }
        int dropped = 0;
        for (int seq = nextRead; seq != writeNext; seq = succ(seq)) {
            int i = idx(seq);
            if (state[i] == READY) {
                AudioPacket p = packets[i];
                long ts = p != null ? p.getTimestamp() & 0xFFFF_FFFFL : 0L;
                if (signedTsDiff(ts, rtpExclusive) > 0) {
                    clear(seq);
                    dropped++;
                }
            }
            // MISSING slots have no timestamp. Leave them so a hole cannot become an
            // EMPTY stall in front of later READY packets; give-up still skips them.
        }
        skipEmptyAtHead();
        return dropped;
    }

    private void skipEmptyAtHead() {
        while (nextRead >= 0 && nextRead != writeNext && state[idx(nextRead)] == EMPTY) {
            nextRead = succ(nextRead);
        }
    }

    private void placeReady(int seq, AudioPacket packet) {
        int i = idx(seq);
        packets[i] = packet;
        state[i] = READY;
        missingSinceNs[i] = 0L;
    }

    private void markMissing(int seq, long nowNs) {
        int i = idx(seq);
        if (state[i] == READY && (packets[i].getSequenceNumber() & 0xFFFF) == seq) {
            return;
        }
        packets[i] = null;
        state[i] = MISSING;
        missingSinceNs[i] = nowNs;
    }

    private void clear(int seq) {
        int i = idx(seq);
        AudioPacket p = packets[i];
        if (p != null) {
            p.available(false);
        }
        packets[i] = null;
        state[i] = EMPTY;
        missingSinceNs[i] = 0L;
    }

    private static int idx(int seq) {
        return seq & (CAPACITY - 1);
    }

    private static int succ(int seq) {
        return (seq + 1) & 0xFFFF;
    }

    /** Signed distance {@code to - from} on the uint16 circle. */
    static int seqDiff(int from, int to) {
        return (short) ((to - from) & 0xFFFF);
    }

    /** Signed distance {@code to - from} on the uint32 RTP timestamp circle. */
    static int signedTsDiff(long from, long to) {
        return (int) ((to - from) & 0xFFFF_FFFFL);
    }
}
