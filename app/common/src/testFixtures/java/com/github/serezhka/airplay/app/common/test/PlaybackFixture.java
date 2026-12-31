package com.github.serezhka.airplay.app.common.test;

import com.github.serezhka.airplay.protocol.media.AudioStreamInfo;
import com.github.serezhka.airplay.protocol.media.VideoStreamInfo;
import com.github.serezhka.airplay.server.Playback;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.DoubleSupplier;

/**
 * Shared Annex-B / audio fixtures and feed helpers for player integration tests.
 * Audio regen notes: {@code fixtures/audio/README.md}.
 */
public final class PlaybackFixture {

    /** Wall-clock length of one synthetic watch. Short bursts miss stalls that show up after a second. */
    public static final int WATCH_SECONDS = 4;
    private static final long FRAME_DELAY_MILLIS = 33;
    public static final int WATCH_FRAMES = (int) (WATCH_SECONDS * 1000 / FRAME_DELAY_MILLIS);

    public static byte[] h264() {
        return resourceBytes("/test-pattern.h264");
    }

    /**
     * Annex-B NAL units from {@link #h264()}, each slice including its start code.
     * Bench feeds must not split mid-NAL (native decoders SIGSEGV); ffplay stdin must
     * not receive the whole clip per tick (pipe back-pressure stalls the run).
     */
    public static List<byte[]> annexBNalUnits() {
        byte[] blob = h264();
        List<Integer> starts = new ArrayList<>();
        for (int i = 0; i < blob.length; i++) {
            if (annexBStartCodeLength(blob, i) != 0) {
                starts.add(i);
            }
        }
        if (starts.isEmpty()) {
            return List.of(blob);
        }
        List<byte[]> nals = new ArrayList<>(starts.size());
        for (int s = 0; s < starts.size(); s++) {
            int from = starts.get(s);
            int to = s + 1 < starts.size() ? starts.get(s + 1) : blob.length;
            nals.add(Arrays.copyOfRange(blob, from, to));
        }
        return nals;
    }

    /** Stereo AAC-LC ADTS sine at 44.1 kHz ({@code fixtures/audio/sine-44100-aac-lc.adts}). */
    public static byte[] aacLcAdts() {
        return resourceBytes("/fixtures/audio/sine-44100-aac-lc.adts");
    }

    /** Complete ADTS frames from {@link #aacLcAdts()}. Players decode one AU at a time. */
    public static List<byte[]> aacLcAdtsFrames() {
        return splitAdtsFrames(aacLcAdts());
    }

    /** AAC-LC access units with the ADTS header stripped (raw AAC for ASC decoders). */
    public static List<byte[]> aacLcRawFrames() {
        List<byte[]> adts = aacLcAdtsFrames();
        List<byte[]> raw = new ArrayList<>(adts.size());
        for (byte[] frame : adts) {
            int header = adtsHeaderLength(frame);
            raw.add(Arrays.copyOfRange(frame, header, frame.length));
        }
        return raw;
    }

    /**
     * Length-prefixed ({@code u32 BE} + payload) raw ALAC frames
     * ({@code fixtures/audio/sine-44100-alac.lp}).
     */
    public static List<byte[]> alacFrames() {
        return lengthPrefixedFrames("/fixtures/audio/sine-44100-alac.lp");
    }

    /**
     * Length-prefixed raw AAC-ELD frames ({@code fixtures/audio/sine-44100-aac-eld.lp}).
     */
    public static List<byte[]> aacEldFrames() {
        return lengthPrefixedFrames("/fixtures/audio/sine-44100-aac-eld.lp");
    }

    public static AudioStreamInfo aacLcStreamInfo() {
        return new AudioStreamInfo.AudioStreamInfoBuilder()
                .compressionType(AudioStreamInfo.CompressionType.AAC)
                .audioFormat(AudioStreamInfo.AudioFormat.AAC_LC_44100_2)
                .samplesPerFrame(1024)
                .build();
    }

    public static AudioStreamInfo alacStreamInfo() {
        return new AudioStreamInfo.AudioStreamInfoBuilder()
                .compressionType(AudioStreamInfo.CompressionType.ALAC)
                .audioFormat(AudioStreamInfo.AudioFormat.ALAC_44100_16_2)
                .samplesPerFrame(4096)
                .build();
    }

    public static AudioStreamInfo aacEldStreamInfo() {
        return new AudioStreamInfo.AudioStreamInfoBuilder()
                .compressionType(AudioStreamInfo.CompressionType.AAC_ELD)
                .audioFormat(AudioStreamInfo.AudioFormat.AAC_ELD_44100_2)
                .samplesPerFrame(480)
                .build();
    }

    public static void play(Playback player) throws InterruptedException {
        playVideo(player, WATCH_FRAMES);
    }

    /**
     * Feed whole Annex-B NALs, looping the one-second fixture until {@code frameCount}
     * ticks. A byte split mid-NAL is not a decodable access unit.
     */
    public static void playVideo(Playback player, int frameCount) throws InterruptedException {
        List<byte[]> units = annexBAccessUnits();
        for (int i = 0; i < frameCount; i++) {
            player.onVideo(units.get(i % units.size()));
            Thread.sleep(FRAME_DELAY_MILLIS);
        }
    }

    /** Feed full access units (SPS/IDR included) for a wall-clock window. */
    public static void playVideoForMillis(Playback player, long millis) throws InterruptedException {
        List<byte[]> units = annexBAccessUnits();
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(0, millis));
        int i = 0;
        while (System.nanoTime() < deadline) {
            player.onVideo(units.get(i++ % units.size()));
            Thread.sleep(FRAME_DELAY_MILLIS);
        }
    }

    /**
     * After a remirror commit the phone keeps sending P-frames. A player that
     * dropped the deferred GOP never paints from these units alone.
     */
    public static void playVideoDeltasOnly(Playback player, int frameCount) throws InterruptedException {
        List<byte[]> deltas = new ArrayList<>();
        for (byte[] unit : annexBAccessUnits()) {
            if (!accessUnitHasRandomAccess(unit)) {
                deltas.add(unit);
            }
        }
        if (deltas.isEmpty()) {
            throw new AssertionError("H264 fixture has no P-frame access units");
        }
        for (int i = 0; i < frameCount; i++) {
            player.onVideo(deltas.get(i % deltas.size()));
            Thread.sleep(FRAME_DELAY_MILLIS);
        }
    }

    /**
     * Group Annex-B NALs into access units. Parameter sets stay with the next slice,
     * so a player sees a decodable frame rather than a lone NAL.
     */
    public static List<byte[]> annexBAccessUnits() {
        List<byte[]> nals = annexBNalUnits();
        List<byte[]> units = new ArrayList<>();
        java.io.ByteArrayOutputStream current = new java.io.ByteArrayOutputStream();
        for (byte[] nal : nals) {
            current.write(nal, 0, nal.length);
            if (isVclNal(nal)) {
                units.add(current.toByteArray());
                current.reset();
            }
        }
        if (current.size() > 0) {
            units.add(current.toByteArray());
        }
        if (units.isEmpty()) {
            return List.of(h264());
        }
        return units;
    }

    private static boolean isVclNal(byte[] nal) {
        int type = nalType(nal);
        return type >= 1 && type <= 5;
    }

    /** True when the access unit carries SPS, PPS, or IDR — a decoder can start here. */
    public static boolean accessUnitHasRandomAccess(byte[] au) {
        if (au == null || au.length < 4) {
            return false;
        }
        int i = 0;
        while (i + 3 < au.length) {
            int sc = annexBStartCodeLength(au, i);
            if (sc == 0) {
                i++;
                continue;
            }
            int type = (i + sc < au.length) ? au[i + sc] & 0x1f : -1;
            if (type == 5 || type == 7 || type == 8) {
                return true;
            }
            i += sc;
        }
        return false;
    }

    static int nalType(byte[] nal) {
        int i = annexBStartCodeLength(nal, 0);
        if (i == 0 || i >= nal.length) {
            return -1;
        }
        return nal[i] & 0x1f;
    }

    /** Push complete AAC-LC ADTS frames (~23 ms), looping only if the fixture is shorter than the watch. */
    public static void playAacLc(Playback player) throws InterruptedException {
        playRawAudioFrames(player, aacLcAdtsFrames(), 23);
    }

    /** Push raw ALAC AUs (~frame duration at 44.1 kHz / 4096), looping until the watch length. */
    public static void playAlac(Playback player) throws InterruptedException {
        playRawAudioFrames(player, alacFrames(), 93);
    }

    /** Push raw AAC-ELD AUs (~frame duration at 44.1 kHz / 480), looping until the watch length. */
    public static void playAacEld(Playback player) throws InterruptedException {
        playRawAudioFrames(player, aacEldFrames(), 11);
    }

    private static void playRawAudioFrames(Playback player, List<byte[]> frames, long delayMs)
            throws InterruptedException {
        long deadline = watchDeadline();
        do {
            for (byte[] frame : frames) {
                player.onAudio(frame);
                Thread.sleep(delayMs);
            }
        } while (System.nanoTime() < deadline);
    }

    private static long watchDeadline() {
        return System.nanoTime() + TimeUnit.SECONDS.toNanos(WATCH_SECONDS);
    }

    static List<byte[]> splitAdtsFrames(byte[] data) {
        List<byte[]> frames = new ArrayList<>();
        int i = 0;
        while (i + 7 <= data.length) {
            if ((data[i] & 0xFF) != 0xFF || (data[i + 1] & 0xF0) != 0xF0) {
                throw new IllegalStateException("ADTS sync lost at " + i);
            }
            int header = adtsHeaderLength(data, i);
            int frameLen = ((data[i + 3] & 0x03) << 11)
                    | ((data[i + 4] & 0xFF) << 3)
                    | ((data[i + 5] & 0xE0) >> 5);
            if (frameLen < header || i + frameLen > data.length) {
                throw new IllegalStateException("Corrupt ADTS frame at " + i + " len=" + frameLen);
            }
            frames.add(Arrays.copyOfRange(data, i, i + frameLen));
            i += frameLen;
        }
        if (frames.isEmpty()) {
            throw new IllegalStateException("Empty ADTS fixture");
        }
        return frames;
    }

    static int adtsHeaderLength(byte[] frame) {
        return adtsHeaderLength(frame, 0);
    }

    private static int adtsHeaderLength(byte[] data, int offset) {
        return (data[offset + 1] & 0x01) == 1 ? 7 : 9;
    }

    private static List<byte[]> lengthPrefixedFrames(String path) {
        byte[] blob = resourceBytes(path);
        ByteBuffer buf = ByteBuffer.wrap(blob).order(ByteOrder.BIG_ENDIAN);
        List<byte[]> frames = new ArrayList<>();
        while (buf.remaining() >= 4) {
            int len = buf.getInt();
            if (len <= 0 || len > buf.remaining()) {
                throw new IllegalStateException("Corrupt length-prefixed fixture " + path
                        + " at " + buf.position() + " len=" + len);
            }
            byte[] frame = new byte[len];
            buf.get(frame);
            frames.add(frame);
        }
        if (frames.isEmpty()) {
            throw new IllegalStateException("Empty length-prefixed fixture " + path);
        }
        return frames;
    }

    public static void startMirror(Playback player) {
        player.onVideoFormat(new VideoStreamInfo("playback-test"));
    }

    public static void stopMirror(Playback player) {
        player.onVideoSrcDisconnect();
    }

    /**
     * Local VOD fixture: MPEG-TS + {@code mediadata.m3u8} (needs {@code ffmpeg} on PATH).
     *
     * @param seconds media duration; use ≥15 so pause/seek tests do not race ENDLIST
     */
    public static HlsFixture generateHlsPlaylist(Path dir, int seconds) throws Exception {
        Files.createDirectories(dir);
        Path media = dir.resolve("smoke.ts").toAbsolutePath().normalize();
        Path playlist = dir.resolve("mediadata.m3u8").toAbsolutePath().normalize();
        Process p = new ProcessBuilder(
                "ffmpeg", "-y",
                "-f", "lavfi", "-i", "testsrc=duration=" + seconds + ":size=320x240:rate=30",
                "-f", "lavfi", "-i", "sine=frequency=440:duration=" + seconds,
                "-c:v", "libx264", "-pix_fmt", "yuv420p", "-tune", "zerolatency",
                "-c:a", "aac", "-ac", "2", "-ar", "44100",
                "-shortest", "-f", "mpegts", media.toString()
        ).redirectErrorStream(true).start();
        String output = new String(p.getInputStream().readAllBytes());
        boolean finished = p.waitFor(45, TimeUnit.SECONDS);
        if (!finished || p.exitValue() != 0) {
            throw new IllegalStateException("ffmpeg failed generating HLS fixture: " + output);
        }
        Files.writeString(playlist, """
                #EXTM3U
                #EXT-X-VERSION:3
                #EXT-X-TARGETDURATION:%d
                #EXTINF:%d.0,
                smoke.ts
                #EXT-X-ENDLIST
                """.formatted(seconds + 1, seconds));
        return new HlsFixture(playlist.toUri().toString(), media.toUri().toString(), seconds);
    }

    /**
     * Multi-segment VOD HLS like a phone video item: several MPEG-TS files behind
     * one ENDLIST media playlist. Segment cuts reset continuity counters.
     */
    public static HlsFixture generateSegmentedHlsPlaylist(Path dir, int seconds) throws Exception {
        Files.createDirectories(dir);
        Path playlist = dir.resolve("mediadata.m3u8").toAbsolutePath().normalize();
        Process p = new ProcessBuilder(
                "ffmpeg", "-y",
                "-f", "lavfi", "-i", "testsrc=duration=" + seconds + ":size=640x360:rate=25",
                "-f", "lavfi", "-i", "sine=frequency=440:duration=" + seconds,
                "-c:v", "libx264", "-pix_fmt", "yuv420p", "-g", "25", "-tune", "zerolatency",
                "-c:a", "aac", "-ac", "2", "-ar", "44100",
                "-f", "hls", "-hls_time", "4", "-hls_playlist_type", "vod",
                "-hls_segment_filename", dir.resolve("seg%03d.ts").toAbsolutePath().toString(),
                playlist.toString()
        ).redirectErrorStream(true).start();
        String output = new String(p.getInputStream().readAllBytes());
        boolean finished = p.waitFor(60, TimeUnit.SECONDS);
        if (!finished || p.exitValue() != 0) {
            throw new IllegalStateException("ffmpeg failed generating segmented HLS fixture: " + output);
        }
        Path first = dir.resolve("seg000.ts").toAbsolutePath().normalize();
        return new HlsFixture(playlist.toUri().toString(), first.toUri().toString(), seconds);
    }

    /** {@link #generateHlsPlaylist} result — playlist for GST; media URI is a reliable ffplay latch. */
    public record HlsFixture(String playlistUri, String mediaUri, int durationSeconds) {
    }

    public static boolean ffmpegAvailable() {
        try {
            Process p = new ProcessBuilder("ffmpeg", "-version").redirectErrorStream(true).start();
            return p.waitFor(5, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    public static void awaitTrue(BooleanSupplier condition, long timeoutMs, String message)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(100);
        }
        throw new AssertionError(message);
    }

    public static void awaitPosition(DoubleSupplier position, double min, long timeoutMs)
            throws InterruptedException {
        awaitTrue(() -> position.getAsDouble() >= min, timeoutMs,
                "position never reached " + min + ", last=" + position.getAsDouble());
    }

    public static void awaitNear(DoubleSupplier position, double target, double slack, long timeoutMs)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            double pos = position.getAsDouble();
            if (Math.abs(pos - target) <= slack || pos >= target - 0.1) {
                return;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("seek did not land near " + target + ", last=" + position.getAsDouble());
    }

    private static int annexBStartCodeLength(byte[] blob, int offset) {
        if (offset + 4 <= blob.length && blob[offset] == 0 && blob[offset + 1] == 0 && blob[offset + 2] == 0
                && blob[offset + 3] == 1) {
            return 4;
        }
        if (offset + 3 <= blob.length && blob[offset] == 0 && blob[offset + 1] == 0 && blob[offset + 2] == 1) {
            return 3;
        }
        return 0;
    }

    private static byte[] resourceBytes(String path) {
        try (InputStream input = PlaybackFixture.class.getResourceAsStream(path)) {
            return Objects.requireNonNull(input, "Missing fixture " + path).readAllBytes();
        } catch (IOException e) {
            throw new IllegalStateException("Failed to read fixture " + path, e);
        }
    }

    private PlaybackFixture() {
    }
}
