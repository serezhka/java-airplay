package com.github.serezhka.airplay.server.internal.handler.session;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HlsCdnProxyTest {

    @Test
    void rewriteLeavesRelativeFixtureSegmentsAlone() {
        String body = """
                #EXTM3U
                #EXTINF:1.0,
                seg000.ts
                """;
        String out = HlsCdnProxy.rewritePlaylistForProxy(
                body, "https://cdn.invalid/", "http://127.0.0.1:9/playlist/cdn?session=s&u=");
        assertTrue(out.contains("seg000.ts"));
        assertFalse(out.contains("/cdn?"));
    }

    @Test
    void rewriteWrapsHttpsSegmentsLeavesLocal() {
        String body = """
                #EXTM3U
                #EXTINF:5.0,
                https://rr1---sn-example.googlevideo.com/videoplayback/seg0
                #EXTINF:3.0,
                http://127.0.0.1:9/playlist/cdn?session=s&u=already
                """;
        String prefix = "http://127.0.0.1:9/playlist/cdn?session=s&u=";
        String out = HlsCdnProxy.rewritePlaylistForProxy(body, "https://cdn.invalid/", prefix);

        List<String> cdnLines = out.lines()
                .filter(l -> l.startsWith(prefix))
                .filter(l -> {
                    String u = URLDecoder.decode(l.substring(prefix.length()), StandardCharsets.UTF_8);
                    return u.startsWith("https://");
                })
                .toList();
        assertEquals(1, cdnLines.size());
        String upstream = URLDecoder.decode(cdnLines.getFirst().substring(prefix.length()), StandardCharsets.UTF_8);
        assertTrue(upstream.contains("googlevideo.com/videoplayback/seg0"));
        assertTrue(out.contains("http://127.0.0.1:9/playlist/cdn?session=s&u=already"));
        assertFalse(HlsCdnProxy.shouldProxy("http://127.0.0.1:9/x"));
        assertTrue(HlsCdnProxy.shouldProxy("https://rr1---sn-example.googlevideo.com/x"));
    }

    @Test
    void looksLikePlaylistSniffsExtm3uNotUrl() {
        assertTrue(HlsCdnProxy.looksLikePlaylist("application/octet-stream",
                "#EXTM3U\n#EXTINF:1,\nseg".getBytes(StandardCharsets.UTF_8)));
        assertFalse(HlsCdnProxy.looksLikePlaylist("application/octet-stream",
                new byte[]{0x47, 0x40, 0x00, 0x10}));
    }

    @Test
    void proxyPrefixShape() {
        assertEquals("http://127.0.0.1:7000/playlist/cdn?session=abc&u=",
                HlsCdnProxy.proxyPrefix("http://127.0.0.1:7000/playlist", "abc"));
    }

    @Test
    void allowedUpstreamHttpsAndLoopbackHttp() {
        assertTrue(HlsCdnProxy.isAllowedUpstream("https://cdn.example/seg.ts"));
        assertTrue(HlsCdnProxy.isAllowedUpstream("http://127.0.0.1:9/x"));
        assertFalse(HlsCdnProxy.isAllowedUpstream("http://evil.example/x"));
        assertFalse(HlsCdnProxy.isAllowedUpstream("file:///tmp/x"));
    }

    @Test
    void resolveLoopbackWithoutDualStackStall() throws Exception {
        long started = System.nanoTime();
        List<InetAddress> addresses = HlsHostResolver.resolve("localhost");
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        assertFalse(addresses.isEmpty());
        assertTrue(elapsedMs < 1_000, "localhost lookup took " + elapsedMs + "ms");
    }

    @Test
    void fetchFollowsRedirectAndHonorsRange() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/seg.ts", exchange -> {
            byte[] body = "abcdef".getBytes(StandardCharsets.US_ASCII);
            String range = exchange.getRequestHeaders().getFirst("Range");
            if (range != null && range.startsWith("bytes=")) {
                exchange.getResponseHeaders().set("Content-Range", "bytes 2-4/6");
                exchange.sendResponseHeaders(206, 3);
                exchange.getResponseBody().write(body, 2, 3);
            } else {
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
            exchange.close();
        });
        server.createContext("/go", exchange -> {
            exchange.getResponseHeaders().set("Location", "/seg.ts");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            HlsCdnProxy.Fetched byName = HlsCdnProxy.fetchAsync(
                    "http://localhost:" + server.getAddress().getPort() + "/seg.ts", Optional.empty())
                    .get(5, TimeUnit.SECONDS);
            assertEquals(200, byName.status());

            HlsCdnProxy.Fetched redirected = HlsCdnProxy.fetchAsync(base + "/go", Optional.empty())
                    .get(5, TimeUnit.SECONDS);
            assertEquals(200, redirected.status());
            assertArrayEquals("abcdef".getBytes(StandardCharsets.US_ASCII), redirected.body());

            HlsCdnProxy.Fetched partial = HlsCdnProxy.fetchAsync(base + "/seg.ts", Optional.of("bytes=2-4"))
                    .get(5, TimeUnit.SECONDS);
            assertEquals(206, partial.status());
            assertArrayEquals("cde".getBytes(StandardCharsets.US_ASCII), partial.body());
            assertEquals("bytes 2-4/6", partial.contentRange());
        } finally {
            server.stop(0);
        }
    }
}
