package com.github.serezhka.airplay.server;

import java.util.Locale;
import java.util.Objects;

/**
 * Album / track artwork from RTSP {@code SET_PARAMETER} ({@code image/jpeg}, {@code image/png}).
 * Delivered via {@link Playback#onArtwork(NowPlayingArtwork)}; display is optional (players
 * may hold or dump it without rendering a cover).
 */
public record NowPlayingArtwork(String contentType, byte[] bytes) {

    public NowPlayingArtwork {
        contentType = contentType == null ? "application/octet-stream" : contentType.trim();
        bytes = bytes == null ? new byte[0] : bytes;
    }

    public boolean isEmpty() {
        return bytes.length == 0;
    }

    public String mimeType() {
        String lower = contentType.toLowerCase(Locale.ROOT);
        int semi = lower.indexOf(';');
        if (semi >= 0) {
            lower = lower.substring(0, semi).trim();
        }
        if (lower.contains("png")) {
            return "image/png";
        }
        if (lower.contains("jpeg") || lower.contains("jpg")) {
            return "image/jpeg";
        }
        return lower.isEmpty() ? "application/octet-stream" : lower;
    }

    public static boolean isArtworkContentType(String contentType) {
        if (contentType == null || contentType.isBlank()) {
            return false;
        }
        String lower = contentType.toLowerCase(Locale.ROOT);
        return lower.startsWith("image/jpeg")
                || lower.startsWith("image/jpg")
                || lower.startsWith("image/png")
                || lower.contains("image/jpeg")
                || lower.contains("image/png");
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof NowPlayingArtwork that)) {
            return false;
        }
        return Objects.equals(mimeType(), that.mimeType()) && java.util.Arrays.equals(bytes, that.bytes);
    }

    @Override
    public int hashCode() {
        return 31 * mimeType().hashCode() + java.util.Arrays.hashCode(bytes);
    }
}
