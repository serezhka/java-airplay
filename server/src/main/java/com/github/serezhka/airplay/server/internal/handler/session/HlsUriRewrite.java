package com.github.serezhka.airplay.server.internal.handler.session;

import io.lindstrom.m3u8.model.AlternativeRendition;
import io.lindstrom.m3u8.model.MultivariantPlaylist;
import io.lindstrom.m3u8.model.Variant;
import io.lindstrom.m3u8.parser.MultivariantPlaylistParser;
import io.lindstrom.m3u8.parser.PlaylistParserException;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class HlsUriRewrite {

    private static final Pattern MLHLS_URI = Pattern.compile("mlhls://localhost[^\\s\"']+");
    private static final Pattern MEDIA_URI = Pattern.compile("mlhls://localhost[^\\s\"']+/mediadata\\.m3u8");
    private static final java.util.concurrent.ConcurrentHashMap<String, Pattern> ATTR_PATTERNS =
            new java.util.concurrent.ConcurrentHashMap<>();

    private HlsUriRewrite() {
    }

    public static String toLocalUri(String remoteUri, String baseUrl, String sessionId) {
        if (remoteUri.startsWith("http://") || remoteUri.startsWith("https://")) {
            return remoteUri;
        }
        String path = remoteUri.replace("mlhls://localhost", "");
        if (!path.startsWith("/")) {
            path = "/" + path;
        }
        int queryIndex = path.indexOf('?');
        if (queryIndex >= 0) {
            path = path.substring(0, queryIndex);
        }
        return baseUrl + path + "?session=" + sessionId;
    }

    public static String rewritePlaylist(String playlist, String baseUrl, String sessionId) {
        Matcher matcher = MLHLS_URI.matcher(playlist);
        StringBuilder rewritten = new StringBuilder();
        while (matcher.find()) {
            matcher.appendReplacement(rewritten, Matcher.quoteReplacement(toLocalUri(matcher.group(), baseUrl, sessionId)));
        }
        matcher.appendTail(rewritten);
        return rewritten.toString();
    }

    /**
     * No CDN byte has been timed when the master arrives. First rung is the highest
     * AVC variant at or below this BANDWIDTH that fits the advertised display.
     * A ladder that is entirely above the budget starts at its lowest fitting rung:
     * opening the top of an unmeasured ladder has been answered with FCUP 404, after
     * which every later mediadata in that session also 404'd.
     */
    public static final long STARTUP_BANDWIDTH_BPS = 2_500_000L;

    /** Display caps plus the startup bandwidth budget. Zero display fields mean "no cap". */
    public record VariantConstraints(int maxWidth, int maxHeight, double maxFps, long maxBandwidthBps) {
        public static VariantConstraints startup(int maxWidth, int maxHeight, int maxFps) {
            return new VariantConstraints(maxWidth, maxHeight, maxFps, STARTUP_BANDWIDTH_BPS);
        }
    }

    private static final VariantConstraints DEFAULT_CONSTRAINTS = VariantConstraints.startup(1920, 1080, 60);

    /**
     * Keep H.264 ({@code avc1}) variants only. Some masters mix AVC + VP9/AV1; a single
     * HLS consumer cannot switch video codecs mid-playlist.
     * <p>
     * Drops subtitles and every audio rendition except one default per {@code GROUP-ID}
     * referenced by the remaining variant ({@code DEFAULT=YES}, else the first). Keeps a
     * single AVC video variant chosen by {@link #pickStartupVariant(List, VariantConstraints)}.
     * Extra renditions make some demuxers probe every playlist before the first frame,
     * and each probe is a reverse FCUP.
     */
    public static String preferAvcVariants(String masterPlaylist) {
        return preferAvcVariants(masterPlaylist, Set.of(), DEFAULT_CONSTRAINTS);
    }

    /**
     * Same as {@link #preferAvcVariants(String)}, but skip video URIs the sender already
     * answered with FCUP 404 (or empty body).
     */
    public static String preferAvcVariants(String masterPlaylist, Set<String> excludeVideoUris) {
        return preferAvcVariants(masterPlaylist, excludeVideoUris, DEFAULT_CONSTRAINTS);
    }

    public static String preferAvcVariants(String masterPlaylist, Set<String> excludeVideoUris,
                                           VariantConstraints constraints) {
        VariantConstraints limits = constraints == null ? DEFAULT_CONSTRAINTS : constraints;
        Set<String> excluded = normalizeExclude(excludeVideoUris);
        String[] lines = masterPlaylist.split("\\R", -1);
        List<String> headers = new ArrayList<>();
        List<String> audioMedia = new ArrayList<>();
        List<String> variants = new ArrayList<>();
        Set<String> audioGroups = new LinkedHashSet<>();

        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (line.startsWith("#EXT-X-STREAM-INF:")) {
                String info = line;
                String uri = (i + 1 < lines.length) ? lines[++i] : "";
                if (isAvcStreamInfo(info) && !excluded.contains(stripQuery(uri))) {
                    variants.add(info);
                    variants.add(uri);
                    extractAttr(info, "AUDIO").ifPresent(audioGroups::add);
                }
                continue;
            }
            if (line.startsWith("#EXT-X-MEDIA:")) {
                String type = extractAttr(line, "TYPE").orElse("");
                if ("AUDIO".equalsIgnoreCase(type)) {
                    audioMedia.add(line);
                }
                // drop SUBTITLES / CLOSED-CAPTIONS / other
                continue;
            }
            if (!line.isEmpty() || headers.isEmpty()) {
                headers.add(line);
            }
        }

        if (variants.isEmpty()) {
            // Every AVC URI was excluded (or none existed) — leave the body unchanged.
            return masterPlaylist;
        }
        // First pick stays inside the startup budget. After that URI 404s, the sender
        // may only have built the playlist for the largest rung the display can show.
        int best = excluded.isEmpty()
                ? pickStartupVariant(variants, limits)
                : pickHighestFitting(variants, limits);
        String chosenInfo = variants.get(best);
        String chosenUri = variants.get(best + 1);
        audioGroups.clear();
        extractAttr(chosenInfo, "AUDIO").ifPresent(audioGroups::add);

        StringBuilder out = new StringBuilder();
        for (String header : headers) {
            if (header.isEmpty() && out.isEmpty()) {
                continue;
            }
            out.append(header).append('\n');
        }
        for (String media : defaultAudioOnly(audioMedia, audioGroups)) {
            out.append(media).append('\n');
        }
        out.append(chosenInfo).append('\n');
        out.append(chosenUri).append('\n');
        return out.toString();
    }

    /**
     * Highest BANDWIDTH at or below the startup budget among variants that fit the
     * display. If every fitting rung is above the budget, the lowest fitting rung.
     * If none fit the display, the same rule over the whole AVC list.
     */
    static int pickStartupVariant(List<String> variants, VariantConstraints limits) {
        List<Integer> fitting = new ArrayList<>();
        for (int i = 0; i < variants.size(); i += 2) {
            if (fitsDisplay(variants.get(i), limits)) {
                fitting.add(i);
            }
        }
        if (fitting.isEmpty()) {
            for (int i = 0; i < variants.size(); i += 2) {
                fitting.add(i);
            }
        }
        int bestUnder = -1;
        long bestUnderBandwidth = -1;
        int lowest = fitting.get(0);
        long lowestBandwidth = Long.MAX_VALUE;
        long budget = limits.maxBandwidthBps() > 0 ? limits.maxBandwidthBps() : Long.MAX_VALUE;
        for (int index : fitting) {
            long bandwidth = extractAttr(variants.get(index), "BANDWIDTH")
                    .map(HlsUriRewrite::parseLong)
                    .orElse(0L);
            if (bandwidth < lowestBandwidth) {
                lowestBandwidth = bandwidth;
                lowest = index;
            }
            if (bandwidth <= budget && bandwidth >= bestUnderBandwidth) {
                bestUnderBandwidth = bandwidth;
                bestUnder = index;
            }
        }
        return bestUnder >= 0 ? bestUnder : lowest;
    }

    /** Largest BANDWIDTH that fits the display. Used once the startup rung has failed. */
    static int pickHighestFitting(List<String> variants, VariantConstraints limits) {
        int bestFit = -1;
        long bestFitBandwidth = -1;
        int bestAny = 0;
        long bestAnyBandwidth = -1;
        for (int i = 0; i < variants.size(); i += 2) {
            long bandwidth = extractAttr(variants.get(i), "BANDWIDTH")
                    .map(HlsUriRewrite::parseLong)
                    .orElse(0L);
            if (bandwidth >= bestAnyBandwidth) {
                bestAnyBandwidth = bandwidth;
                bestAny = i;
            }
            if (fitsDisplay(variants.get(i), limits) && bandwidth >= bestFitBandwidth) {
                bestFitBandwidth = bandwidth;
                bestFit = i;
            }
        }
        return bestFit >= 0 ? bestFit : bestAny;
    }

    private static boolean fitsDisplay(String streamInf, VariantConstraints limits) {
        if (limits.maxHeight() > 0 && height(streamInf) > limits.maxHeight()) {
            return false;
        }
        if (limits.maxWidth() > 0 && width(streamInf) > limits.maxWidth()) {
            return false;
        }
        return limits.maxFps() <= 0 || frameRate(streamInf) <= limits.maxFps();
    }

    private static double frameRate(String streamInf) {
        return extractAttr(streamInf, "FRAME-RATE")
                .map(HlsUriRewrite::parseDouble)
                .orElse(0.0);
    }

    private static int height(String streamInf) {
        return resolutionPart(streamInf, false);
    }

    private static int width(String streamInf) {
        return resolutionPart(streamInf, true);
    }

    private static int resolutionPart(String streamInf, boolean width) {
        String res = extractAttr(streamInf, "RESOLUTION").orElse("");
        int x = res.indexOf('x');
        if (x < 0) {
            return 0;
        }
        String part = width ? res.substring(0, x) : (x + 1 < res.length() ? res.substring(x + 1) : "");
        try {
            return Integer.parseInt(part.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static double parseDouble(String value) {
        try {
            return Double.parseDouble(value);
        } catch (NumberFormatException e) {
            return 0.0;
        }
    }

    private static long parseLong(String value) {
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    private static Set<String> normalizeExclude(Set<String> excludeVideoUris) {
        if (excludeVideoUris == null || excludeVideoUris.isEmpty()) {
            return Set.of();
        }
        Set<String> out = new LinkedHashSet<>();
        for (String uri : excludeVideoUris) {
            if (uri != null && !uri.isBlank()) {
                out.add(stripQuery(uri));
            }
        }
        return out;
    }

    private static String stripQuery(String uri) {
        if (uri == null) {
            return "";
        }
        int q = uri.indexOf('?');
        return q >= 0 ? uri.substring(0, q) : uri;
    }

    /** One audio rendition per referenced group: {@code DEFAULT=YES}, otherwise the first. */
    private static List<String> defaultAudioOnly(List<String> audioMedia, Set<String> audioGroups) {
        java.util.Map<String, String> chosen = new java.util.LinkedHashMap<>();
        java.util.Map<String, Boolean> chosenIsDefault = new java.util.LinkedHashMap<>();
        for (String media : audioMedia) {
            String group = extractAttr(media, "GROUP-ID").orElse("");
            if (!audioGroups.isEmpty() && !audioGroups.contains(group)) {
                continue;
            }
            boolean isDefault = extractAttr(media, "DEFAULT").orElse("").equalsIgnoreCase("YES");
            if (!chosen.containsKey(group) || (isDefault && !chosenIsDefault.getOrDefault(group, false))) {
                chosen.put(group, media);
                chosenIsDefault.put(group, isDefault);
            }
        }
        return new ArrayList<>(chosen.values());
    }

    private static boolean isAvcStreamInfo(String streamInf) {
        String codecs = extractAttr(streamInf, "CODECS").orElse("").toLowerCase();
        if (codecs.isBlank()) {
            return true;
        }
        boolean avc = codecs.contains("avc1") || codecs.contains("avc3");
        boolean vp9 = codecs.contains("vp09") || codecs.contains("vp9");
        boolean av1 = codecs.contains("av01") || codecs.contains("av1.");
        return avc && !vp9 && !av1;
    }

    private static java.util.Optional<String> extractAttr(String line, String name) {
        Pattern p = ATTR_PATTERNS.computeIfAbsent(name,
                n -> Pattern.compile(n + "=(?:\"([^\"]*)\"|([^,]*))", Pattern.CASE_INSENSITIVE));
        Matcher m = p.matcher(line);
        if (!m.find()) {
            return java.util.Optional.empty();
        }
        String v = m.group(1) != null ? m.group(1) : m.group(2);
        return java.util.Optional.ofNullable(v).map(String::trim).filter(s -> !s.isEmpty());
    }

    public static List<String> extractMediaUris(String masterPlaylist) throws PlaylistParserException {
        try {
            return extractMediaUrisParsed(masterPlaylist);
        } catch (PlaylistParserException parserError) {
            List<String> uris = extractMediaUrisLenient(masterPlaylist);
            if (uris.isEmpty()) {
                throw parserError;
            }
            return uris;
        }
    }

    private static List<String> extractMediaUrisParsed(String masterPlaylist) throws PlaylistParserException {
        var parser = new MultivariantPlaylistParser();
        MultivariantPlaylist playlist = parser.readPlaylist(masterPlaylist);
        Set<String> uris = new LinkedHashSet<>();
        for (Variant variant : playlist.variants()) {
            addUri(uris, variant.uri());
        }
        for (AlternativeRendition rendition : playlist.alternativeRenditions()) {
            rendition.uri().ifPresent(uri -> addUri(uris, uri));
        }
        return new ArrayList<>(uris);
    }

    private static List<String> extractMediaUrisLenient(String masterPlaylist) {
        Set<String> uris = new LinkedHashSet<>();
        Matcher matcher = MEDIA_URI.matcher(masterPlaylist);
        while (matcher.find()) {
            addUri(uris, matcher.group());
        }
        return new ArrayList<>(uris);
    }

    private static void addUri(Set<String> uris, String uri) {
        if (uri == null || uri.isBlank()) {
            return;
        }
        uris.add(uri.split("\\?")[0]);
    }
}
