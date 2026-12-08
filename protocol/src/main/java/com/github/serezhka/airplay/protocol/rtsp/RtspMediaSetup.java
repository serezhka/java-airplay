package com.github.serezhka.airplay.protocol.rtsp;

import com.dd.plist.BinaryPropertyListParser;
import com.dd.plist.NSDictionary;
import com.github.serezhka.airplay.protocol.media.AirPlayStreamType;
import com.github.serezhka.airplay.protocol.media.AudioStreamInfo;
import com.github.serezhka.airplay.protocol.media.MediaStreamInfo;
import com.github.serezhka.airplay.protocol.media.VideoStreamInfo;
import lombok.extern.slf4j.Slf4j;
import net.i2p.crypto.eddsa.Utils;

import java.io.InputStream;
import java.util.HashMap;
import java.util.Optional;

@Slf4j
public class RtspMediaSetup {

    private byte[] ekey;
    private byte[] eiv;

    private String streamConnectionID;

    /** True when the last {@link #setup} replaced FairPlay {@code ekey}/{@code eiv}. */
    private boolean keyMaterialUpdated;

    public Optional<MediaStreamInfo> setup(InputStream rtspSetupPayload) throws Exception {
        keyMaterialUpdated = false;
        var setup = (NSDictionary) BinaryPropertyListParser.parse(rtspSetupPayload);
        if (setup.containsKey("ekey") || setup.containsKey("eiv")) {
            keyMaterialUpdated = true;
            ekey = (byte[]) setup.get("ekey").toJavaObject();
            eiv = (byte[]) setup.get("eiv").toJavaObject();
            if (log.isDebugEnabled()) {
                log.debug("Encrypted AES key: {}, iv: {}", Utils.bytesToHex(ekey), Utils.bytesToHex(eiv));
            }
            return Optional.empty();
        } else if (setup.containsKey("streams")) {
            if (log.isDebugEnabled()) {
                log.debug("RTSP SETUP streams:\n{}", setup.toXMLPropertyList());
            }
            return Optional.ofNullable(getMediaStreamInfo(setup));
        } else {
            if (log.isDebugEnabled()) {
                log.error("Unknown RTSP setup content\n{}", setup.toXMLPropertyList());
            } else {
                log.error("Unknown RTSP setup content");
            }
            return Optional.empty();
        }
    }

    public Optional<MediaStreamInfo> teardown(InputStream rtspTeardownPayload) throws Exception {
        var teardown = (NSDictionary) BinaryPropertyListParser.parse(rtspTeardownPayload);
        if (log.isDebugEnabled()) {
            log.debug("RTSP TEARDOWN streams:\n{}", teardown.toXMLPropertyList());
        }
        if (teardown.containsKey("streams")) {
            return Optional.ofNullable(getMediaStreamInfo(teardown));
        }
        return Optional.empty();
    }

    private MediaStreamInfo getMediaStreamInfo(NSDictionary request) {
        var streams = ((Object[]) request.get("streams").toJavaObject());
        if (streams.length > 1) {
            log.warn("Request contains more than one stream info");
        }

        //noinspection rawtypes
        HashMap stream = (HashMap) streams[0];
        int type = (int) stream.get("type");
        switch (type) {

            // video stream (screen mirroring)
            case AirPlayStreamType.SCREEN -> {
                if (stream.containsKey("streamConnectionID")) {
                    Object rawId = stream.get("streamConnectionID");
                    long id = rawId instanceof Number n ? n.longValue() : Long.parseLong(rawId.toString());
                    streamConnectionID = Long.toUnsignedString(id);
                }
                return new VideoStreamInfo(streamConnectionID);
            }

            // realtime audio
            case AirPlayStreamType.AUDIO_REALTIME -> {
                AudioStreamInfo.AudioStreamInfoBuilder builder = new AudioStreamInfo.AudioStreamInfoBuilder();
                if (stream.containsKey("ct")) {
                    int compressionType = (int) stream.get("ct");
                    builder.compressionType(AudioStreamInfo.CompressionType.fromCode(compressionType));
                }
                if (stream.containsKey("audioFormat")) {
                    Object rawFormat = stream.get("audioFormat");
                    long audioFormatCode = rawFormat instanceof Number n
                            ? n.longValue()
                            : Long.parseLong(String.valueOf(rawFormat));
                    builder.audioFormat(AudioStreamInfo.AudioFormat.fromCode(audioFormatCode));
                }
                if (stream.containsKey("spf")) {
                    int samplesPerFrame = (int) stream.get("spf");
                    builder.samplesPerFrame(samplesPerFrame);
                }
                return builder.build();
            }

            default -> {
                log.error("Unknown stream type: {}", type);
                return null;
            }
        }
    }

    public String getStreamConnectionID() {
        return streamConnectionID;
    }

    public byte[] getEkey() {
        return ekey;
    }

    public byte[] getEiv() {
        return eiv;
    }

    public boolean wasKeyMaterialUpdated() {
        return keyMaterialUpdated;
    }
}
