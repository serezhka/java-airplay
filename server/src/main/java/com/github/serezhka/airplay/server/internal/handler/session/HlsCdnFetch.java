package com.github.serezhka.airplay.server.internal.handler.session;

import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * HTTP/1.1 fetch that connects to an address from {@link HlsHostResolver}.
 * The JDK HTTP client always does a dual-stack lookup, which can stall the first segment.
 */
final class HlsCdnFetch {

    private static final int CONNECT_TIMEOUT_MS = 10_000;
    private static final int READ_TIMEOUT_MS = 20_000;
    private static final int MAX_REDIRECTS = 5;

    private HlsCdnFetch() {
    }

    static HlsCdnProxy.Fetched get(String upstream, Optional<String> range) throws IOException {
        URI uri = URI.create(upstream);
        Optional<String> rangeHeader = range;
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            HlsCdnProxy.Fetched response = getOnce(uri, rangeHeader);
            if (!isRedirect(response.status())) {
                return response;
            }
            String location = response.location();
            if (location == null || location.isBlank()) {
                return response;
            }
            uri = uri.resolve(location);
            if (!HlsCdnProxy.isAllowedUpstream(uri.toString())) {
                throw new IOException("redirect to disallowed upstream " + uri);
            }
            if (response.status() == 303) {
                rangeHeader = Optional.empty();
            }
        }
        throw new IOException("too many redirects for " + upstream);
    }

    private static boolean isRedirect(int status) {
        return status == 301 || status == 302 || status == 303 || status == 307 || status == 308;
    }

    private static HlsCdnProxy.Fetched getOnce(URI uri, Optional<String> range) throws IOException {
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            throw new IOException("unsupported scheme " + scheme);
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new IOException("missing host");
        }
        int port = uri.getPort();
        if (port < 0) {
            port = "https".equals(scheme) ? 443 : 80;
        }
        IOException last = null;
        for (InetAddress address : HlsHostResolver.resolve(host)) {
            try {
                return exchange(uri, scheme, host, port, address, range);
            } catch (IOException e) {
                last = e;
            }
        }
        throw last != null ? last : new IOException("no address for " + host);
    }

    private static HlsCdnProxy.Fetched exchange(URI uri, String scheme, String host, int port,
                                                InetAddress address, Optional<String> range) throws IOException {
        try (Socket socket = open(scheme, host, port, address)) {
            socket.setSoTimeout(READ_TIMEOUT_MS);
            OutputStream out = socket.getOutputStream();
            out.write(requestBytes(uri, host, port, scheme, range));
            out.flush();
            return readResponse(socket.getInputStream());
        }
    }

    private static Socket open(String scheme, String host, int port, InetAddress address) throws IOException {
        Socket plain = new Socket();
        try {
            plain.connect(new InetSocketAddress(address, port), CONNECT_TIMEOUT_MS);
            if (!"https".equals(scheme)) {
                return plain;
            }
            SSLSocketFactory factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
            SSLSocket ssl = (SSLSocket) factory.createSocket(plain, host, port, true);
            SSLParameters parameters = ssl.getSSLParameters();
            parameters.setEndpointIdentificationAlgorithm("HTTPS");
            parameters.setServerNames(List.of(new SNIHostName(host)));
            ssl.setSSLParameters(parameters);
            ssl.startHandshake();
            return ssl;
        } catch (IOException e) {
            try {
                plain.close();
            } catch (IOException ignored) {
                // The connect or handshake already failed.
            }
            throw e;
        }
    }

    private static byte[] requestBytes(URI uri, String host, int port, String scheme, Optional<String> range) {
        String path = uri.getRawPath();
        if (path == null || path.isEmpty()) {
            path = "/";
        }
        if (uri.getRawQuery() != null) {
            path = path + "?" + uri.getRawQuery();
        }
        boolean defaultPort = ("https".equals(scheme) && port == 443) || ("http".equals(scheme) && port == 80);
        String hostHeader = defaultPort ? host : host + ":" + port;
        StringBuilder request = new StringBuilder(256);
        request.append("GET ").append(path).append(" HTTP/1.1\r\n");
        request.append("Host: ").append(hostHeader).append("\r\n");
        request.append("User-Agent: airplay-hls-cdn-proxy\r\n");
        request.append("Accept: */*\r\n");
        request.append("Accept-Encoding: identity\r\n");
        request.append("Connection: close\r\n");
        range.filter(value -> !value.isBlank()).ifPresent(value -> request.append("Range: ").append(value).append("\r\n"));
        request.append("\r\n");
        return request.toString().getBytes(StandardCharsets.US_ASCII);
    }

    private static HlsCdnProxy.Fetched readResponse(InputStream in) throws IOException {
        String statusLine = readLine(in);
        if (statusLine == null || !statusLine.startsWith("HTTP/")) {
            throw new IOException("bad status line");
        }
        String[] parts = statusLine.split(" ", 3);
        if (parts.length < 2) {
            throw new IOException("bad status line");
        }
        int status = Integer.parseInt(parts[1]);
        String contentType = "application/octet-stream";
        String contentRange = null;
        String location = null;
        int contentLength = -1;
        boolean chunked = false;
        while (true) {
            String line = readLine(in);
            if (line == null || line.isEmpty()) {
                break;
            }
            int colon = line.indexOf(':');
            if (colon <= 0) {
                continue;
            }
            String name = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
            String value = line.substring(colon + 1).trim();
            switch (name) {
                case "content-type" -> contentType = value;
                case "content-range" -> contentRange = value;
                case "location" -> location = value;
                case "content-length" -> contentLength = Integer.parseInt(value);
                case "transfer-encoding" -> chunked = value.toLowerCase(Locale.ROOT).contains("chunked");
                default -> {
                }
            }
        }
        byte[] body = chunked ? readChunked(in) : readBody(in, contentLength);
        if (body.length > HlsCdnProxy.MAX_BYTES) {
            throw new IOException("response too large");
        }
        return new HlsCdnProxy.Fetched(status, body, contentType, contentRange, location);
    }

    private static byte[] readBody(InputStream in, int contentLength) throws IOException {
        if (contentLength == 0) {
            return new byte[0];
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(contentLength > 0 ? contentLength : 8192);
        byte[] buf = new byte[16_384];
        int remaining = contentLength;
        while (contentLength < 0 || remaining > 0) {
            int want = contentLength < 0 ? buf.length : Math.min(buf.length, remaining);
            int n = in.read(buf, 0, want);
            if (n < 0) {
                break;
            }
            out.write(buf, 0, n);
            if (out.size() > HlsCdnProxy.MAX_BYTES) {
                throw new IOException("response too large");
            }
            if (contentLength >= 0) {
                remaining -= n;
            }
        }
        return out.toByteArray();
    }

    private static byte[] readChunked(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        while (true) {
            String line = readLine(in);
            if (line == null) {
                throw new IOException("truncated chunk");
            }
            int semi = line.indexOf(';');
            String hex = (semi < 0 ? line : line.substring(0, semi)).trim();
            int size = Integer.parseInt(hex, 16);
            if (size == 0) {
                while (true) {
                    String trailer = readLine(in);
                    if (trailer == null || trailer.isEmpty()) {
                        break;
                    }
                }
                break;
            }
            byte[] chunk = in.readNBytes(size);
            if (chunk.length != size) {
                throw new IOException("truncated chunk body");
            }
            out.write(chunk);
            if (out.size() > HlsCdnProxy.MAX_BYTES) {
                throw new IOException("response too large");
            }
            readLine(in);
        }
        return out.toByteArray();
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream(128);
        while (true) {
            int b = in.read();
            if (b < 0) {
                return line.size() == 0 ? null : line.toString(StandardCharsets.US_ASCII);
            }
            if (b == '\n') {
                break;
            }
            if (b != '\r') {
                line.write(b);
            }
            if (line.size() > 8192) {
                throw new IOException("header line too long");
            }
        }
        return line.toString(StandardCharsets.US_ASCII);
    }
}
