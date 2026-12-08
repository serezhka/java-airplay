package com.github.serezhka.airplay.server.internal.handler.session;

/**
 * Classifies mediadata playlist URIs as video vs audio-alternative.
 * Audio alternatives use itag 233/234 (with or without {@code /xtags/}).
 * Other itags are video, including a video itag bound to a language {@code /xtags/} path.
 */
public final class HlsMediaUriClassifier {

    private HlsMediaUriClassifier() {
    }

    public static boolean isLikelyVideo(String uri) {
        if (uri == null || !uri.contains("mediadata")) {
            return false;
        }
        // 233/234 are audio, including language /xtags/ renditions.
        // A video itag with /xtags/ is that video bound to the selected language.
        if (uri.contains("/itag/233/") || uri.contains("/itag/234/")) {
            return false;
        }
        return true;
    }
}
