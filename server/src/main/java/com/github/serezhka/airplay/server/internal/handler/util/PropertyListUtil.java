package com.github.serezhka.airplay.server.internal.handler.util;

import com.dd.plist.BinaryPropertyListWriter;
import com.dd.plist.NSArray;
import com.dd.plist.NSData;
import com.dd.plist.NSDictionary;
import com.github.serezhka.airplay.protocol.media.AirPlayStreamType;
import com.github.serezhka.airplay.server.discovery.AdvertisedReceiver;
import com.github.serezhka.airplay.server.AirPlayConfig;
import com.github.serezhka.airplay.server.Playback;
import lombok.extern.slf4j.Slf4j;

import java.nio.charset.StandardCharsets;

@Slf4j
public class PropertyListUtil {

    /**
     * Bitmask of audio codecs listed under {@code GET /info} {@code audioFormats}
     * ({@code audioInputFormats} / {@code audioOutputFormats}).
     */
    private static final int INFO_AUDIO_FORMATS_MASK = 0x3FFFFFC;

    /** {@code type} values pairing {@code audioFormats} / {@code audioLatencies} entries. */
    private static final int INFO_AUDIO_DESCRIPTOR_TYPE_A = 100;
    private static final int INFO_AUDIO_DESCRIPTOR_TYPE_B = 101;

    /**
     * {@code displays[].features} in {@code GET /info}
     * (width / height / pixels capability bits).
     */
    private static final int INFO_DISPLAY_FEATURES = 0xE;

    private static final int INFO_DISPLAY_REFRESH_RATE_HZ = 60;

    private static final double SERVER_INFO_PROTOVERS = 1.0;

    /** FCUP reverse-request client identity fields (wire constants). */
    private static final int FCUP_CLIENT_INFO = 1;
    private static final int FCUP_CLIENT_REF = 40_030_004;

    public static byte[] prepareInfoResponse(AirPlayConfig airPlayConfig, byte[] pairingPublicKey) throws Exception {
        NSDictionary audioFormat100 = new NSDictionary();
        audioFormat100.put("audioInputFormats", INFO_AUDIO_FORMATS_MASK);
        audioFormat100.put("audioOutputFormats", INFO_AUDIO_FORMATS_MASK);
        audioFormat100.put("type", INFO_AUDIO_DESCRIPTOR_TYPE_A);

        NSDictionary audioFormat101 = new NSDictionary();
        audioFormat101.put("audioInputFormats", INFO_AUDIO_FORMATS_MASK);
        audioFormat101.put("audioOutputFormats", INFO_AUDIO_FORMATS_MASK);
        audioFormat101.put("type", INFO_AUDIO_DESCRIPTOR_TYPE_B);

        NSArray audioFormats = new NSArray(audioFormat100, audioFormat101);

        NSDictionary audioLatency100 = new NSDictionary();
        audioLatency100.put("audioType", "default");
        audioLatency100.put("inputLatencyMicros", false);
        audioLatency100.put("type", INFO_AUDIO_DESCRIPTOR_TYPE_A);

        NSDictionary audioLatency101 = new NSDictionary();
        audioLatency101.put("audioType", "default");
        audioLatency101.put("inputLatencyMicros", false);
        audioLatency101.put("type", INFO_AUDIO_DESCRIPTOR_TYPE_B);

        NSArray audioLatencies = new NSArray(audioLatency100, audioLatency101);

        NSDictionary display = new NSDictionary();
        display.put("features", INFO_DISPLAY_FEATURES);
        display.put("height", airPlayConfig.getHeight());
        display.put("heightPhysical", false);
        display.put("heightPixels", airPlayConfig.getHeight());
        display.put("maxFPS", airPlayConfig.getFps());
        display.put("overscanned", false);
        display.put("refreshRate", INFO_DISPLAY_REFRESH_RATE_HZ);
        display.put("rotation", false);
        display.put("uuid", "e5f7a68d-7b0f-4305-984b-974f677a150b");
        display.put("width", airPlayConfig.getWidth());
        display.put("widthPhysical", false);
        display.put("widthPixels", airPlayConfig.getWidth());

        NSArray displays = new NSArray(display);

        NSDictionary response = new NSDictionary();
        response.put("audioFormats", audioFormats);
        response.put("audioLatencies", audioLatencies);
        response.put("displays", displays);
        response.put("features", AdvertisedReceiver.features(airPlayConfig.isHlsEnabled()));
        response.put("keepAliveSendStatsAsBody", 1);
        response.put("model", AdvertisedReceiver.MODEL);
        response.put("name", "Apple TV");
        response.put("pi", "b08f5a79-db29-4384-b456-a4784d9e6055");
        response.put("sourceVersion", AdvertisedReceiver.SOURCE_VERSION);
        response.put("statusFlags", AdvertisedReceiver.STATUS_FLAGS);
        response.put("vv", AdvertisedReceiver.VV);
        response.put("pk", new NSData(pairingPublicKey));

        return BinaryPropertyListWriter.writeToArray(response);
    }

    public static byte[] prepareSetupAudioResponse(int dataPort, int controlPort) throws Exception {
        NSArray streams = new NSArray(1);
        NSDictionary dataStream = new NSDictionary();
        dataStream.put("dataPort", dataPort);
        dataStream.put("type", AirPlayStreamType.AUDIO_REALTIME);
        dataStream.put("controlPort", controlPort);
        streams.setValue(0, dataStream);

        NSDictionary response = new NSDictionary();
        response.put("streams", streams);

        return BinaryPropertyListWriter.writeToArray(response);
    }

    public static byte[] prepareSetupVideoResponse(int dataPort, int eventPort, int timingPort) throws Exception {
        NSArray streams = new NSArray(1);
        NSDictionary dataStream = new NSDictionary();
        dataStream.put("dataPort", dataPort);
        dataStream.put("type", AirPlayStreamType.SCREEN);
        streams.setValue(0, dataStream);

        NSDictionary response = new NSDictionary();
        response.put("streams", streams);
        response.put("eventPort", eventPort);
        response.put("timingPort", timingPort);

        return BinaryPropertyListWriter.writeToArray(response);
    }

    /**
     * {@code GET /server-info} — compact HLS probe profile
     * ({@link AdvertisedReceiver#SERVER_INFO_FEATURES}), not the mDNS /
     * {@code GET /info} identity. See {@link AdvertisedReceiver}.
     */
    public static byte[] prepareServerInfoResponse() {
        NSDictionary response = new NSDictionary();
        response.put("features", AdvertisedReceiver.SERVER_INFO_FEATURES);
        response.put("protovers", SERVER_INFO_PROTOVERS);
        response.put("srcvers", Double.parseDouble(AdvertisedReceiver.SERVER_INFO_SOURCE_VERSION));
        return response.toXMLPropertyList().getBytes(StandardCharsets.UTF_8);
    }

    public static byte[] preparePlaybackInfoResponse(Playback.Info playbackInfo) {
        NSDictionary response = new NSDictionary();
        double duration = Math.max(0, playbackInfo.duration());
        double position = Math.max(0, playbackInfo.position());
        if (duration > 0) {
            position = Math.min(position, duration);
        }
        double rate = playbackInfo.rate() <= 0 ? 0 : 1;
        response.put("duration", duration);
        NSDictionary loadedTimeRanges = new NSDictionary();
        loadedTimeRanges.put("duration", duration);
        loadedTimeRanges.put("start", 0.0);
        response.put("loadedTimeRanges", new NSArray(loadedTimeRanges));
        boolean hasDuration = duration > 0;
        // Moving clock → full buffer. At end keep empty so VOD ad removal can proceed.
        boolean atEnd = hasDuration && position + 0.25 >= duration;
        if (hasDuration && rate > 0 && !atEnd) {
            response.put("playbackBufferEmpty", false);
            response.put("playbackBufferFull", true);
            response.put("playbackLikelyToKeepUp", true);
            response.put("readyToPlay", true);
        } else if (hasDuration) {
            response.put("playbackBufferEmpty", true);
            response.put("playbackBufferFull", false);
            response.put("playbackLikelyToKeepUp", true);
            response.put("readyToPlay", true);
        } else {
            response.put("playbackBufferEmpty", true);
            response.put("playbackBufferFull", false);
            response.put("playbackLikelyToKeepUp", false);
            response.put("readyToPlay", false);
        }
        response.put("position", position);
        response.put("rate", rate);
        NSDictionary seekableTimeRanges = new NSDictionary();
        seekableTimeRanges.put("duration", duration);
        seekableTimeRanges.put("start", 0.0);
        response.put("seekableTimeRanges", new NSArray(seekableTimeRanges));
        log.debug("Playback info: duration={} position={} rate={}", duration, position, rate);
        return response.toXMLPropertyList().getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Playback state event sent to the client over the reverse HTTP channel.
     * States: {@code loading}, {@code playing}, {@code paused}, {@code stopped}.
     */
    public static byte[] preparePlaybackStateEvent(String state) {
        return preparePlaybackStateEvent(state, 1, null, null);
    }

    /**
     * Reverse {@code POST /event} with {@code category=video} and a {@code state}.
     *
     * @param reason optional; working VOD EOS uses {@code "ended"} with {@code stopped}
     * @param itemUuid optional playlist-item uuid under {@code params}
     */
    public static byte[] preparePlaybackStateEvent(String state, int reverseSessionId,
                                                   String itemUuid, String reason) {
        return preparePlaybackStateEvent(state, reverseSessionId, itemUuid, reason, null);
    }

    /**
     * Reverse {@code POST /event} with {@code category=video} and a {@code state}.
     * When {@code playback} is set for {@code playing}, clock fields go under {@code params}
     * (top-level copies are ignored by the sender and leave the pause UI stuck).
     */
    public static byte[] preparePlaybackStateEvent(String state, int reverseSessionId,
                                                   String itemUuid, String reason,
                                                   Playback.Info playback) {
        NSDictionary event = new NSDictionary();
        event.put("category", "video");
        event.put("sessionID", reverseSessionId);
        event.put("state", state);
        if (reason != null) {
            event.put("reason", reason);
        }
        NSDictionary params = new NSDictionary();
        boolean hasParams = false;
        if (itemUuid != null) {
            params.put("uuid", itemUuid);
            hasParams = true;
        }
        if (playback != null && playback.duration() > 0 && "playing".equals(state)) {
            double duration = playback.duration();
            double position = Math.max(0, Math.min(playback.position(), duration));
            params.put("duration", duration);
            params.put("position", position);
            params.put("rate", 1.0);
            params.put("readyToPlay", true);
            params.put("stallCount", 0);
            params.put("playbackBufferEmpty", false);
            params.put("playbackBufferFull", true);
            params.put("playbackLikelyToKeepUp", true);
            params.put("loadedTimeRanges", new NSArray(timeRange(duration, 0)));
            params.put("seekableTimeRanges", new NSArray(timeRange(duration, 0)));
            hasParams = true;
        }
        if (hasParams) {
            event.put("params", params);
        }
        return event.toXMLPropertyList().getBytes(StandardCharsets.UTF_8);
    }

    private static NSDictionary timeRange(double duration, double start) {
        NSDictionary range = new NSDictionary();
        range.put("duration", duration);
        range.put("start", start);
        return range;
    }

    /**
     * Typed video event ({@code itemPlayedToEnd}, etc.) with top-level {@code uuid}.
     */
    public static byte[] prepareVideoTypedEvent(String type, int reverseSessionId, String itemUuid) {
        NSDictionary event = new NSDictionary();
        event.put("category", "video");
        event.put("sessionID", reverseSessionId);
        event.put("type", type);
        if (itemUuid != null) {
            event.put("uuid", itemUuid);
        }
        return event.toXMLPropertyList().getBytes(StandardCharsets.UTF_8);
    }

    /**
     * {@code itemRemoved}: {@code sessionID} is the play UUID string (X-Apple-Session-ID), not the
     * integer reverse-event session id.
     */
    public static byte[] prepareItemRemovedEvent(String playSessionId, String itemUuid) {
        NSDictionary event = new NSDictionary();
        event.put("category", "video");
        event.put("sessionID", playSessionId);
        event.put("type", "itemRemoved");
        if (itemUuid != null) {
            event.put("uuid", itemUuid);
        }
        return event.toXMLPropertyList().getBytes(StandardCharsets.UTF_8);
    }

    public static byte[] prepareCurrentItemChangedEvent(int reverseSessionId) {
        NSDictionary event = new NSDictionary();
        event.put("category", "video");
        event.put("sessionID", reverseSessionId);
        event.put("type", "currentItemChanged");
        return event.toXMLPropertyList().getBytes(StandardCharsets.UTF_8);
    }

    public static byte[] prepareEmptyPropertyResponse() {
        return new NSDictionary().toXMLPropertyList().getBytes(StandardCharsets.UTF_8);
    }

    public static byte[] prepareEventRequest(String sessionId, String listUri, int requestId) {
        return prepareEventRequest(sessionId, listUri, requestId, 1);
    }

    /**
     * @param reverseSessionId same integer as the item's reverse {@code loading}/{@code playing}
     *                         events. A hardcoded {@code 1} does not match later items.
     */
    public static byte[] prepareEventRequest(String sessionId, String listUri, int requestId,
                                             int reverseSessionId) {
        NSDictionary headers = new NSDictionary();
        headers.put("X-Playback-Session-Id", sessionId);
        headers.put("User-Agent", "AppleCoreMedia/1.0.0.11B554a (Apple TV; U; CPU OS 7_0_4 like Mac OS X; en_us)");

        NSDictionary request = new NSDictionary();
        request.put("FCUP_Response_ClientInfo", FCUP_CLIENT_INFO);
        request.put("FCUP_Response_ClientRef", FCUP_CLIENT_REF);
        request.put("FCUP_Response_Headers", headers);
        request.put("FCUP_Response_RequestID", requestId);
        request.put("FCUP_Response_URL", listUri);
        request.put("sessionID", reverseSessionId);

        NSDictionary wrapper = new NSDictionary();
        wrapper.put("request", request);
        wrapper.put("sessionID", reverseSessionId);
        wrapper.put("type", "unhandledURLRequest");

        return wrapper.toXMLPropertyList().getBytes(StandardCharsets.UTF_8);
    }
}
