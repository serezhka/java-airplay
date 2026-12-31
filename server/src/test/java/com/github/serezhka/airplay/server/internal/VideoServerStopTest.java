package com.github.serezhka.airplay.server.internal;

import com.github.serezhka.airplay.protocol.media.AudioStreamInfo;
import com.github.serezhka.airplay.protocol.media.VideoStreamInfo;
import com.github.serezhka.airplay.server.Playback;
import com.github.serezhka.airplay.server.internal.handler.session.Session;
import com.github.serezhka.airplay.server.internal.handler.session.SessionManager;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

class VideoServerStopTest {

    @Test
    void stopClosesAnAcceptedMirrorSocket() throws Exception {
        // Connect returns as soon as TCP is up; initChannel may still be racing stop().
        for (int i = 0; i < 20; i++) {
            Session session = new SessionManager().getSession("video-stop-" + i);
            session.getVideoServer().start(noopPlayback(), 1, () -> 1);
            int port = session.getVideoServer().getPort();
            try (Socket client = new Socket()) {
                client.connect(new InetSocketAddress("127.0.0.1", port), 2_000);
                assertTrue(client.isConnected());
                session.getVideoServer().stop();
                client.setSoTimeout(2_000);
                assertClosedByServer(client);
            }
        }
    }

    /** FIN returns -1; Linux often answers a server close with RST instead. */
    private static void assertClosedByServer(Socket client) throws IOException {
        try {
            assertEquals(-1, client.getInputStream().read(),
                    "accepted mirror TCP must close with the server");
        } catch (SocketTimeoutException e) {
            fail("accepted mirror TCP stayed open after VideoServer.stop()");
        } catch (SocketException e) {
            String message = e.getMessage() == null ? "" : e.getMessage().toLowerCase();
            assertTrue(message.contains("reset") || message.contains("closed"),
                    "closed socket should EOF or reset, got: " + e);
        }
    }

    private static Playback noopPlayback() {
        return new Playback() {
            @Override
            public void onVideoFormat(VideoStreamInfo videoStreamInfo) {
            }

            @Override
            public void onVideo(byte[] bytes) {
            }

            @Override
            public void onVideoSrcDisconnect() {
            }

            @Override
            public void onAudioFormat(AudioStreamInfo audioStreamInfo) {
            }

            @Override
            public void onAudio(byte[] bytes) {
            }

            @Override
            public void onAudioSrcDisconnect() {
            }
        };
    }
}
